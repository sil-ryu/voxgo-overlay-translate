package com.voxgo.overlaytranslate

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Direction { LISTENING_FRIEND, LISTENING_SELF }

class OverlayTranslationService : Service() {

    private lateinit var windowManager: WindowManager
    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var speechRecognizer: SpeechRecognizer? = null

    private val typingHandler = Handler(Looper.getMainLooper())
    private var typingModeActive = false
    private var pendingTypingTranslation: Runnable? = null

    // source(friend) -> English
    private var forwardTranslator: Translator? = null
    // English -> source(friend), for your replies
    private var reverseTranslator: Translator? = null

    private val restartHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(Dispatchers.Main + Job())

    private var sourceSpeechTag = "ja-JP"
    private var sourceMlkitCode = "ja"
    private var ollamaServerAddress: String? = null
    // Translation and romaji conversion for one utterance are separate async calls that can
    // finish out of order relative to a newer utterance's calls. Without this guard, a slower
    // older utterance can overwrite the "now" card with romaji/translation that doesn't match
    // the original text already shown (history stays correct either way, since each entry is
    // appended atomically with all three fields together).
    private var friendUtteranceSeq = 0
    private var lastFriendOriginal = ""
    private var lastFriendTranslated = ""
    private val romajiSupported get() = sourceMlkitCode == "ja"

    // Japanese gets true continuous, gapless recognition via a bundled offline Vosk model,
    // running the full (higher-accuracy) model in an isolated process - see VoskEngineService -
    // instead of Android's built-in one-shot SpeechRecognizer, so it can both keep up with
    // quick multi-speaker turn-taking and survive a memory-pressure kill without crashing this
    // process. Other languages, and your own English replies, still use the built-in recognizer.
    private val useContinuousJapanese get() = sourceMlkitCode == "ja"

    // Headphone-friendly mode: capture HelloTalk's own audio via MediaProjection instead of the
    // microphone. The actual MediaProjection token is redeemed inside the isolated engine
    // process (that's where the foreground-service type requirement applies) - this process
    // just holds onto the grant to forward it there.
    private var useDirectCapture = false
    private var projectionResultCode: Int = Int.MIN_VALUE
    private var projectionData: Intent? = null

    private var engineMessenger: Messenger? = null
    private var engineBound = false
    private var engineRestartAttempts = 0

    private val engineReplyMessenger = Messenger(Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            VoskEngineProtocol.MSG_MODEL_READY -> {
                engineRestartAttempts = 0
                updateHeaderLabel()
                requestEngineListening()
            }
            VoskEngineProtocol.MSG_MODEL_ERROR -> {
                val error = msg.data?.getString(VoskEngineProtocol.KEY_ERROR) ?: "unknown error"
                updateFriendRow("", "Japanese offline model failed to load: $error")
            }
            VoskEngineProtocol.MSG_PARTIAL -> {
                val text = msg.data?.getString(VoskEngineProtocol.KEY_TEXT).orEmpty()
                if (text.isNotBlank()) updateFriendPartial(text)
            }
            VoskEngineProtocol.MSG_FINAL -> {
                val text = msg.data?.getString(VoskEngineProtocol.KEY_TEXT).orEmpty()
                val audio = readAndDeleteAudioCache(msg.data?.getString(VoskEngineProtocol.KEY_AUDIO_PATH))
                if (text.isNotBlank()) handleFriendUtterance(text, audio)
            }
        }
        true
    })

    /** Reads (then deletes) the utterance audio the isolated engine wrote to the shared cache dir. */
    private fun readAndDeleteAudioCache(path: String?): ByteArray {
        if (path.isNullOrBlank()) return ByteArray(0)
        val file = java.io.File(path)
        return try {
            file.readBytes()
        } catch (e: Exception) {
            Log.e(TAG, "failed to read utterance audio cache", e)
            ByteArray(0)
        } finally {
            file.delete()
        }
    }

    private val engineConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            engineMessenger = Messenger(binder)
            engineBound = true
            val msg = Message.obtain(null, VoskEngineProtocol.MSG_INIT)
            msg.replyTo = engineReplyMessenger
            try {
                engineMessenger?.send(msg)
            } catch (e: RemoteException) {
                Log.e(TAG, "engine init send failed", e)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // The isolated :recognition process died - most likely an OOM kill from the full
            // model under memory pressure. Only that process is gone; reconnect instead of
            // letting it take this (overlay/UI) process down with it.
            engineMessenger = null
            engineBound = false
            if (stopping) return
            updateFriendRow("", "🔄 Recognition engine restarting...")
            engineRestartAttempts++
            val delay = if (engineRestartAttempts <= 3) 800L else 3000L
            restartHandler.postDelayed({ if (!stopping) bindEngine() }, delay)
        }
    }

    private fun bindEngine() {
        overlayView?.findViewById<TextView>(R.id.overlayDragHandle)?.text = "VoxGo · loading Japanese model..."
        bindService(Intent(this, VoskEngineService::class.java), engineConnection, Context.BIND_AUTO_CREATE)
    }

    private fun unbindEngine() {
        if (engineBound) {
            try {
                unbindService(engineConnection)
            } catch (e: IllegalArgumentException) {
                // already unbound
            }
            engineBound = false
        }
        engineMessenger = null
    }

    /** Tells the isolated engine to start listening on whichever audio source was configured. */
    private fun requestEngineListening() {
        val messenger = engineMessenger ?: return
        val msg = if (useDirectCapture) {
            Message.obtain(null, VoskEngineProtocol.MSG_START_CAPTURE).apply {
                data = Bundle().apply {
                    putInt(VoskEngineProtocol.KEY_PROJECTION_RESULT_CODE, projectionResultCode)
                    putParcelable(VoskEngineProtocol.KEY_PROJECTION_DATA, projectionData)
                }
            }
        } else {
            Message.obtain(null, VoskEngineProtocol.MSG_START_MIC)
        }
        try {
            messenger.send(msg)
        } catch (e: RemoteException) {
            Log.e(TAG, "engine start send failed", e)
        }
    }

    private fun stopEngineListening() {
        val messenger = engineMessenger ?: return
        try {
            messenger.send(Message.obtain(null, VoskEngineProtocol.MSG_STOP))
        } catch (e: RemoteException) {
            Log.e(TAG, "engine stop send failed", e)
        }
    }

    /** Starts (or resumes) the continuous Japanese listener on whichever audio source was configured. */
    private fun startContinuousJapanese() {
        if (engineMessenger != null) {
            requestEngineListening()
        } else if (!engineBound) {
            bindEngine()
        }
    }

    private var direction = Direction.LISTENING_FRIEND
    private var listening = false
    private var stopping = false
    private var lastPartialText = ""

    /** Routes a finalized (or best-effort partial-fallback) utterance to the right handler. */
    private fun processUtterance(text: String) {
        when (direction) {
            // Non-Japanese languages route through the built-in SpeechRecognizer, which
            // doesn't expose raw audio - no PC-Whisper audio to send, so this always takes
            // the ML Kit fallback path inside handleFriendUtterance.
            Direction.LISTENING_FRIEND -> handleFriendUtterance(text, ByteArray(0))
            Direction.LISTENING_SELF -> {
                handleSelfUtterance(text)
                // One reply is enough; hand the mic back to listening for the friend.
                direction = Direction.LISTENING_FRIEND
                updateHeaderLabel()
            }
        }
    }

    // Each new recognizer session briefly grabs Android's audio focus, which pauses
    // whatever media/call is playing. Back off harder during silence so we're not
    // re-grabbing focus every second; snap back to fast restarts once real speech
    // is actually being caught.
    private var consecutiveEmptyCount = 0
    private fun nextRestartDelayMs(): Long = when {
        consecutiveEmptyCount <= 1 -> 60L
        consecutiveEmptyCount <= 4 -> 700L
        else -> 2000L
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        serviceScope.launch(Dispatchers.Default) { RomajiConverter.warmUp() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        sourceSpeechTag = intent?.getStringExtra(EXTRA_SPEECH_TAG) ?: sourceSpeechTag
        sourceMlkitCode = intent?.getStringExtra(EXTRA_MLKIT_SOURCE) ?: sourceMlkitCode
        ollamaServerAddress = intent?.getStringExtra(EXTRA_OLLAMA_SERVER)?.trim()?.takeIf { it.isNotBlank() }
        useDirectCapture = intent?.getBooleanExtra(EXTRA_USE_DIRECT_CAPTURE, false) ?: false

        startForeground(NOTIFICATION_ID, buildNotification())

        if (useDirectCapture) {
            // Sentinel for "extra missing" must NOT be -1: Activity.RESULT_OK is itself
            // -1, so using -1 as the missing-value default would (and did) mistake a
            // successful permission grant for a missing one. The MediaProjection token
            // itself is redeemed inside the isolated engine process, not here - this
            // process just holds the raw grant to forward it there.
            projectionResultCode = intent?.getIntExtra(EXTRA_PROJECTION_RESULT_CODE, Int.MIN_VALUE) ?: Int.MIN_VALUE
            projectionData = intent?.getParcelableExtra(EXTRA_PROJECTION_RESULT_DATA)
            if (projectionResultCode == Int.MIN_VALUE || projectionData == null) {
                Log.e(TAG, "Direct capture requested but grant missing, falling back to microphone")
                useDirectCapture = false
            }
        }

        setupTranslators()
        showOverlay()
        setupRecognizer()
        startPcHealthMonitor()
        direction = Direction.LISTENING_FRIEND

        if (useContinuousJapanese) {
            bindEngine()
        } else {
            startListening()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopping = true
        MainActivity.isServiceRunning = false
        restartHandler.removeCallbacksAndMessages(null)
        typingHandler.removeCallbacksAndMessages(null)
        speechRecognizer?.destroy()
        speechRecognizer = null
        stopEngineListening()
        unbindEngine()
        forwardTranslator?.close()
        reverseTranslator?.close()
        forwardTranslator = null
        reverseTranslator = null
        removeOverlay()
        serviceScope.launch { }.cancel()
        super.onDestroy()
    }

    // ---- Translation ----

    private fun setupTranslators() {
        forwardTranslator = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(sourceMlkitCode)
                .setTargetLanguage(TranslateLanguage.ENGLISH)
                .build()
        )
        reverseTranslator = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(sourceMlkitCode)
                .build()
        )
    }

    /**
     * Friend spoke; show what they said + romaji + English translation. Prefers the PC's
     * Whisper transcription + literal LLM translation (both more accurate than the on-device
     * path) whenever it's reachable, falling back to the on-device Vosk text + ML Kit
     * translation whenever it isn't - one single result gets shown/logged per utterance,
     * not a flickering "fast guess then correction" update.
     */
    private fun handleFriendUtterance(onDeviceOriginal: String, audioBytes: ByteArray) {
        val mySeq = ++friendUtteranceSeq
        val pcHost = pcServerHost()
        if (pcHost != null && audioBytes.isNotEmpty()) {
            serviceScope.launch {
                val result = withContext(Dispatchers.IO) {
                    PcTranscriber.transcribeAndTranslate(pcHost, audioBytes)
                }
                updatePcStatus(result != null)
                if (result != null) {
                    displayFriendUtterance(mySeq, result.japanese, result.english)
                } else {
                    handleFriendUtteranceViaMlKit(mySeq, onDeviceOriginal)
                }
            }
        } else {
            handleFriendUtteranceViaMlKit(mySeq, onDeviceOriginal)
        }
    }

    private fun handleFriendUtteranceViaMlKit(mySeq: Int, original: String) {
        val translator = forwardTranslator ?: return
        translator.translate(original)
            .addOnSuccessListener { translated -> displayFriendUtterance(mySeq, original, translated) }
            .addOnFailureListener { displayFriendUtterance(mySeq, original, "(translation unavailable)") }
    }

    private fun displayFriendUtterance(mySeq: Int, original: String, translated: String) {
        if (mySeq == friendUtteranceSeq) {
            lastFriendOriginal = original
            lastFriendTranslated = translated
            updateFriendRow(original, translated)
        }
        if (romajiSupported) {
            serviceScope.launch {
                val romaji = withContext(Dispatchers.Default) { RomajiConverter.toRomaji(original) }
                if (mySeq == friendUtteranceSeq) updateFriendRomaji(romaji)
                appendHistoryEntry("Them", original, romaji, translated, HISTORY_COLOR_THEM)
            }
        } else {
            if (mySeq == friendUtteranceSeq) updateFriendRomaji("")
            appendHistoryEntry("Them", original, "", translated, HISTORY_COLOR_THEM)
        }
    }

    /** Derives the PC's Tailscale/LAN host from the already-configured Ollama address. */
    private fun pcServerHost(): String? {
        val address = ollamaServerAddress ?: return null
        return address.substringBefore(":").trim().takeIf { it.isNotBlank() }
    }

    /** You spoke `original` in English; translate to the friend's language + romaji to read aloud. */
    private fun handleSelfUtterance(original: String) {
        val serverAddress = ollamaServerAddress
        if (serverAddress.isNullOrBlank()) {
            handleSelfUtteranceViaMlKit(original)
            return
        }
        serviceScope.launch {
            val result = callPersonalityTranslator { it.translate(original) }
            if (result != null) {
                val (japanese, romaji) = result
                updateYouRow(original, japanese)
                updateYouRomaji(romaji)
                appendHistoryEntry("You", original, romaji, japanese, HISTORY_COLOR_YOU)
            } else {
                // PC unreachable, Ollama not running, etc. - degrade gracefully instead
                // of leaving the reply blank.
                handleSelfUtteranceViaMlKit(original)
            }
        }
    }

    /**
     * Tries the currently remembered Ollama address; if that fails, the PC's IP may
     * have changed since it was last set, so scan the local subnet to rediscover it
     * before giving up. A successful rediscovery is remembered (in-memory and
     * persisted) so future calls this session - and the next time the app is opened -
     * use the corrected address directly, without needing another QR scan or manual fix.
     */
    private suspend fun callPersonalityTranslator(
        action: suspend (PersonalityTranslator) -> Pair<String, String>?
    ): Pair<String, String>? {
        val serverAddress = ollamaServerAddress ?: return null
        var result = action(PersonalityTranslator(serverAddress))
        if (result == null) {
            val discovered = OllamaDiscovery.findServer(this)
            if (discovered != null && discovered != serverAddress) {
                Log.d(TAG, "Rediscovered Ollama server at $discovered (was $serverAddress)")
                ollamaServerAddress = discovered
                persistOllamaAddress(discovered)
                result = action(PersonalityTranslator(discovered))
            }
        }
        updatePcStatus(result != null)
        return result
    }

    private fun persistOllamaAddress(address: String) {
        getSharedPreferences("voxgo_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("ollama_server", address)
            .apply()
    }

    private fun updatePcStatus(connected: Boolean) {
        overlayView?.findViewById<TextView>(R.id.overlayPcStatusText)?.apply {
            text = if (connected) "✓ PC connected" else "✗ PC offline (using on-device translation)"
            setTextColor(Color.parseColor(if (connected) "#00FF00" else "#FFAA00"))
            visibility = View.VISIBLE
        }
        overlayView?.findViewById<View>(R.id.overlayPcStatusDot)?.background
            ?.setTint(Color.parseColor(if (connected) "#00FF00" else "#FF4444"))
    }

    /**
     * Actively pings the PC every few seconds, independent of whether an utterance has
     * happened recently, so the status dot reflects reality right away instead of only
     * updating after the next thing you or your friend say.
     */
    private fun startPcHealthMonitor() {
        serviceScope.launch {
            while (!stopping) {
                val host = pcServerHost()
                if (host != null) {
                    val reachable = withContext(Dispatchers.IO) { PcTranscriber.isReachable(host) }
                    updatePcStatus(reachable)
                } else {
                    overlayView?.findViewById<View>(R.id.overlayPcStatusDot)?.background
                        ?.setTint(Color.parseColor("#888888"))
                }
                delay(5000)
            }
        }
    }

    /** Fallback (or default, if no PC server is configured): fast on-device translation. */
    private fun handleSelfUtteranceViaMlKit(original: String) {
        val translator = reverseTranslator ?: return
        translator.translate(original)
            .addOnSuccessListener { translated ->
                updateYouRow(original, translated)
                if (romajiSupported) {
                    serviceScope.launch {
                        val romaji = withContext(Dispatchers.Default) { RomajiConverter.toRomaji(translated) }
                        updateYouRomaji(romaji)
                        appendHistoryEntry("You", original, romaji, translated, HISTORY_COLOR_YOU)
                    }
                } else {
                    updateYouRomaji(translated)
                    appendHistoryEntry("You", original, "", translated, HISTORY_COLOR_YOU)
                }
            }
            .addOnFailureListener {
                updateYouRow(original, "(translation unavailable)")
                appendHistoryEntry("You", original, "", "(translation unavailable)", HISTORY_COLOR_YOU)
            }
    }

    /**
     * Suggests a reply to the friend's most recent message, in Ryu's own voice, instead
     * of translating something Ryu already typed or said himself. Needs the PC LLM -
     * there's no on-device equivalent for "come up with what to say", only for
     * translating text that already exists.
     */
    private fun suggestReply() {
        val serverAddress = ollamaServerAddress
        if (serverAddress.isNullOrBlank()) {
            updateYouRow("", "(reply suggestions need the PC server configured)")
            return
        }
        if (lastFriendOriginal.isBlank()) {
            updateYouRow("", "(nothing to reply to yet)")
            return
        }
        val friendOriginal = lastFriendOriginal
        val friendTranslated = lastFriendTranslated
        serviceScope.launch {
            val result = callPersonalityTranslator { it.suggestReply(friendOriginal, friendTranslated) }
            if (result != null) {
                val (japanese, romaji) = result
                updateYouRow("💡 suggested reply", japanese)
                updateYouRomaji(romaji)
                appendHistoryEntry("You (suggested)", "💡 suggested reply", romaji, japanese, HISTORY_COLOR_YOU)
            } else {
                updateYouRow("", "(suggestion unavailable - check PC connection)")
            }
        }
    }

    /** Appends one finalized exchange to the scrollable transcript and scrolls to it. */
    private fun appendHistoryEntry(label: String, subText: String, romaji: String, mainText: String, mainColor: Int) {
        val view = overlayView ?: return
        val container = view.findViewById<LinearLayout>(R.id.overlayHistoryContainer)
        val scroll = view.findViewById<ScrollView>(R.id.overlayHistoryScroll)
        val inflater = getSystemService(Context.LAYOUT_INFLATER_SERVICE) as LayoutInflater
        val item = inflater.inflate(R.layout.overlay_history_item, container, false)
        item.findViewById<TextView>(R.id.itemLabel).text = label
        item.findViewById<TextView>(R.id.itemSubText).text = subText
        item.findViewById<TextView>(R.id.itemRomajiText).apply {
            text = romaji
            visibility = if (romaji.isBlank()) View.GONE else View.VISIBLE
        }
        item.findViewById<TextView>(R.id.itemMainText).apply {
            text = mainText
            setTextColor(mainColor)
        }
        container.addView(item)
        while (container.childCount > MAX_HISTORY_ITEMS) {
            container.removeViewAt(0)
        }
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---- Speech recognition (continuous restart loop, switches direction on demand) ----

    private fun setupRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            updateFriendRow("", "Speech recognition not available on this device")
            return
        }
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    Log.d(TAG, "onReadyForSpeech direction=$direction")
                }
                override fun onBeginningOfSpeech() {
                    Log.d(TAG, "onBeginningOfSpeech - mic is picking up sound")
                }
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    Log.d(TAG, "onEndOfSpeech")
                    listening = false
                }

                override fun onError(error: Int) {
                    Log.d(TAG, "onError code=${errorName(error)} direction=$direction lastPartial=$lastPartialText")
                    listening = false
                    if (stopping) return
                    // The session failed to produce a confident final result, but if we
                    // saw a decent partial hypothesis while it was listening, use that
                    // instead of silently dropping what was actually heard.
                    val fallback = lastPartialText.trim()
                    if (fallback.length >= 2) {
                        consecutiveEmptyCount = 0
                        processUtterance(fallback)
                    } else {
                        consecutiveEmptyCount++
                    }
                    resumeListening(nextRestartDelayMs())
                }

                override fun onResults(results: Bundle?) {
                    listening = false
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    Log.d(TAG, "onResults direction=$direction text=$text")
                    if (!text.isNullOrBlank()) {
                        consecutiveEmptyCount = 0
                        processUtterance(text)
                    } else {
                        consecutiveEmptyCount++
                    }
                    if (!stopping) {
                        resumeListening(nextRestartDelayMs())
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    Log.d(TAG, "onPartialResults direction=$direction text=$text")
                    if (text.isNullOrBlank()) return
                    lastPartialText = text
                    when (direction) {
                        Direction.LISTENING_FRIEND -> updateFriendPartial(text)
                        Direction.LISTENING_SELF -> updateYouPartial(text)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
    }

    private fun errorName(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO"
        SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS"
        SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT"
        SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH (heard something, couldn't match words)"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY"
        SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT (silence, nothing heard)"
        else -> "UNKNOWN($code)"
    }

    private fun startListening() {
        if (stopping || listening) return
        val recognizer = speechRecognizer ?: return
        lastPartialText = ""
        val languageTag = if (direction == Direction.LISTENING_SELF) "en-US" else sourceSpeechTag
        Log.d(TAG, "startListening tag=$languageTag direction=$direction")
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            // Deliberately NOT setting EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS: that
            // forces the recognizer to keep recording regardless of content, which
            // drowns short utterances in noise and made every result fail to match.
            // Only setting ONE silence threshold (not the "possibly complete" variant
            // too) - having both active made the endpoint detector inconsistent.
            //
            // 1000ms is a deliberate middle ground: long enough to not slice a single
            // speaker's sentence on a normal breath pause, short enough to free the mic
            // quickly when a *different* speaker starts talking right after, instead of
            // holding one long session that blurs both people's speech together. It
            // can't separate two people talking at the exact same instant - that needs
            // real audio source separation, not a timing tweak - but it meaningfully
            // helps quick back-and-forth between speakers.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
        }
        listening = true
        recognizer.startListening(intent)
    }

    /**
     * Resumes listening after a session ends. Routes to the continuous Vosk listener
     * when we're back to listening for the (Japanese) friend, or to the old
     * SpeechRecognizer restart loop otherwise (other languages, or your own reply).
     */
    private fun resumeListening(delayMs: Long) {
        restartHandler.postDelayed({
            if (useContinuousJapanese && direction == Direction.LISTENING_FRIEND) {
                startContinuousJapanese()
            } else {
                startListening()
            }
        }, delayMs)
    }

    /** One-tap toggle: switch to listening for your own English reply (or cancel back to friend). */
    private fun toggleReplyMode() {
        consecutiveEmptyCount = 0
        val enteringReply = direction != Direction.LISTENING_SELF
        direction = if (enteringReply) Direction.LISTENING_SELF else Direction.LISTENING_FRIEND
        updateHeaderLabel()

        if (useContinuousJapanese && enteringReply) {
            // Hand the mic over to the built-in recognizer for your English reply;
            // the continuous Japanese listener can't share the microphone with it.
            stopEngineListening()
            restartHandler.postDelayed({ startListening() }, 150)
        } else {
            speechRecognizer?.cancel()
            listening = false
            restartHandler.removeCallbacksAndMessages(null)
            restartHandler.postDelayed({
                if (useContinuousJapanese) {
                    startContinuousJapanese()
                } else {
                    startListening()
                }
            }, 150)
        }
    }

    // ---- Floating overlay window ----

    private fun showOverlay() {
        if (overlayView != null) return
        val inflater = getSystemService(Context.LAYOUT_INFLATER_SERVICE) as LayoutInflater
        val view = inflater.inflate(R.layout.overlay_subtitle, null)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.x = 24
        params.y = 120

        var initialX = 0
        var initialY = 0
        var touchStartX = 0f
        var touchStartY = 0f

        val dragHandle = view.findViewById<View>(R.id.overlayDragHandle)
        dragHandle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - touchStartX).toInt()
                    params.y = initialY + (event.rawY - touchStartY).toInt()
                    windowManager.updateViewLayout(view, params)
                    true
                }
                else -> false
            }
        }

        view.findViewById<View>(R.id.overlayCloseButton).setOnClickListener { stopSelf() }
        view.findViewById<View>(R.id.overlayReplyButton).setOnClickListener { toggleReplyMode() }
        view.findViewById<View>(R.id.overlayTypeButton).setOnClickListener { toggleTypingMode() }
        view.findViewById<View>(R.id.overlaySuggestButton).setOnClickListener { suggestReply() }

        val input = view.findViewById<EditText>(R.id.overlayTypeInput)
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                exitTypingMode()
                true
            } else {
                false
            }
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                scheduleLiveTypingTranslation(s?.toString().orEmpty())
            }
        })
        // Long-press-to-select-all is unreliable inside floating overlay windows, so a
        // dedicated one-tap clear button is faster and more reliable than that gesture.
        view.findViewById<View>(R.id.overlayTypeClearButton).setOnClickListener {
            input.setText("")
        }

        windowManager.addView(view, params)
        overlayView = view
        overlayParams = params
    }

    // ---- Type-to-translate (typing replaces speaking your reply) ----

    private fun toggleTypingMode() {
        if (typingModeActive) exitTypingMode() else enterTypingMode()
    }

    private var savedOverlayYBeforeTyping: Int? = null

    private fun enterTypingMode() {
        val view = overlayView ?: return
        val params = overlayParams ?: return
        typingModeActive = true

        // Typing supersedes an in-progress voice reply; fall back to the normal
        // "listening for friend" state so the two reply modes don't fight.
        direction = Direction.LISTENING_FRIEND
        updateHeaderLabel()
        speechRecognizer?.cancel()
        listening = false
        restartHandler.removeCallbacksAndMessages(null)

        // The type input sits below the Them/History sections, so on a tall overlay
        // it ends up right where the keyboard slides up from - you could type into it
        // but never see it. Collapse those sections and pin the overlay near the top
        // of the screen while typing, so the input box always has clear space above
        // the keyboard; both get restored on exit.
        view.findViewById<View>(R.id.overlayThemSection).visibility = View.GONE
        view.findViewById<View>(R.id.overlayHistorySection).visibility = View.GONE
        savedOverlayYBeforeTyping = params.y
        params.y = 40

        // The overlay is FLAG_NOT_FOCUSABLE so it never steals input from the call
        // behind it. Typing needs real focus, so drop that flag just while typing.
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        windowManager.updateViewLayout(view, params)

        view.findViewById<View>(R.id.overlayTypeRow).visibility = View.VISIBLE
        val input = view.findViewById<EditText>(R.id.overlayTypeInput)
        input.setText("")
        input.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)

        view.findViewById<TextView>(R.id.overlayTypeButton).text = "⌨✓"
    }

    private fun exitTypingMode() {
        val view = overlayView ?: return
        val params = overlayParams ?: return
        typingModeActive = false
        consecutiveEmptyCount = 0

        val input = view.findViewById<EditText>(R.id.overlayTypeInput)
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(input.windowToken, 0)
        view.findViewById<View>(R.id.overlayTypeRow).visibility = View.GONE

        view.findViewById<View>(R.id.overlayThemSection).visibility = View.VISIBLE
        view.findViewById<View>(R.id.overlayHistorySection).visibility = View.VISIBLE
        savedOverlayYBeforeTyping?.let { params.y = it }
        savedOverlayYBeforeTyping = null

        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }

        view.findViewById<TextView>(R.id.overlayTypeButton).text = "⌨"

        // The continuous Japanese listener never stopped while typing (it doesn't need
        // the keyboard focus), so only the old recognizer path needs an explicit resume.
        if (!useContinuousJapanese) {
            restartHandler.postDelayed({ startListening() }, 150)
        }
    }

    private fun scheduleLiveTypingTranslation(text: String) {
        pendingTypingTranslation?.let { typingHandler.removeCallbacks(it) }
        if (text.isBlank()) {
            updateYouRow("", "")
            updateYouRomaji("")
            return
        }
        val runnable = Runnable { handleSelfUtterance(text) }
        pendingTypingTranslation = runnable
        typingHandler.postDelayed(runnable, 350)
    }

    private fun removeOverlay() {
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null
    }

    private fun updateHeaderLabel() {
        val label = if (direction == Direction.LISTENING_SELF) {
            "VoxGo · your turn (English) 🎤"
        } else {
            "VoxGo · listening"
        }
        overlayView?.findViewById<TextView>(R.id.overlayDragHandle)?.text = label
        val replyButton = overlayView?.findViewById<TextView>(R.id.overlayReplyButton)
        replyButton?.text = if (direction == Direction.LISTENING_SELF) "⏹ Cancel" else "🎤 Reply"
    }

    private fun updateFriendPartial(text: String) {
        overlayView?.findViewById<TextView>(R.id.overlayOriginalText)?.text = text
    }

    private fun updateFriendRomaji(romaji: String) {
        overlayView?.findViewById<TextView>(R.id.overlayRomajiText)?.text = romaji
    }

    private fun updateFriendRow(original: String, translated: String) {
        overlayView?.findViewById<TextView>(R.id.overlayOriginalText)?.text = original
        overlayView?.findViewById<TextView>(R.id.overlayTranslatedText)?.text = translated
    }

    private fun updateYouPartial(text: String) {
        val section = overlayView?.findViewById<View>(R.id.overlayYouSection) ?: return
        section.visibility = View.VISIBLE
        overlayView?.findViewById<TextView>(R.id.overlayYouEnglishText)?.text = text
    }

    private fun updateYouRow(original: String, translatedNative: String) {
        val section = overlayView?.findViewById<View>(R.id.overlayYouSection) ?: return
        section.visibility = View.VISIBLE
        overlayView?.findViewById<TextView>(R.id.overlayYouEnglishText)?.text = original
        overlayView?.findViewById<TextView>(R.id.overlayYouTranslatedText)?.text = translatedNative
    }

    private fun updateYouRomaji(romaji: String) {
        overlayView?.findViewById<TextView>(R.id.overlayYouRomajiText)?.text = romaji
    }

    // ---- Foreground notification ----

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Live translation",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): android.app.Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("VoxGo is listening")
            .setContentText("Live-translating nearby speech. Tap the overlay's x to stop.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val EXTRA_SPEECH_TAG = "extra_speech_tag"
        const val EXTRA_MLKIT_SOURCE = "extra_mlkit_source"
        const val EXTRA_OLLAMA_SERVER = "extra_ollama_server"
        const val EXTRA_USE_DIRECT_CAPTURE = "extra_use_direct_capture"
        const val EXTRA_PROJECTION_RESULT_CODE = "extra_projection_result_code"
        const val EXTRA_PROJECTION_RESULT_DATA = "extra_projection_result_data"
        private const val CHANNEL_ID = "voxgo_overlay_translate"
        private const val NOTIFICATION_ID = 1001
        private const val TAG = "VoxGoOverlay"
        private const val MAX_HISTORY_ITEMS = 40
        private val HISTORY_COLOR_THEM = Color.parseColor("#00FF00")
        private val HISTORY_COLOR_YOU = Color.parseColor("#7EC8FF")
    }
}
