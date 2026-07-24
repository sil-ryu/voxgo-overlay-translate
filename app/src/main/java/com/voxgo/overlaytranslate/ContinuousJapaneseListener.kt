package com.voxgo.overlaytranslate

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.konovalov.vad.silero.Vad
import com.konovalov.vad.silero.VadSilero
import com.konovalov.vad.silero.config.FrameSize
import com.konovalov.vad.silero.config.Mode
import com.konovalov.vad.silero.config.SampleRate as VadSampleRate
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * True continuous, gapless speech recognition for Japanese, using a bundled offline
 * Vosk model. Unlike Android's built-in SpeechRecognizer (which only handles one
 * discrete utterance per session and must be manually restarted - leaving a gap
 * between sessions where audio isn't being processed at all), Vosk keeps one audio
 * stream open continuously and reports finalized phrases as they naturally occur.
 *
 * Both supported audio sources - microphone and direct app-audio capture (MediaProjection,
 * for headphone use) - run through the same capture loop below, so a Silero VAD gate can be
 * applied uniformly: Vosk's acoustic model will confidently map background noise, music, or
 * silence into real-looking (but fake) Japanese words, since unlike attention-based models it
 * can't recognize "there was no speech here" on its own. The VAD doesn't touch the audio Vosk
 * receives (that stays continuous, so its own endpoint timing is undisturbed) - it just tracks
 * whether real speech was actually detected during the segment, and any result/partial that
 * arrives without VAD-confirmed speech is a noise artifact and gets dropped before display.
 */
class ContinuousJapaneseListener(
    private val context: Context,
    private val modelFolder: String = "model-ja-full"
) {

    private var model: Model? = null
    private var vad: VadSilero? = null

    private var activeRecognizer: Recognizer? = null
    private var activeAudioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    @Volatile private var capturing = false
    private val mainHandler = Handler(Looper.getMainLooper())

    // Rolling buffer that accumulates raw PCM bytes until a full VAD_FRAME_BYTES frame is
    // available - AudioRecord read sizes don't line up with the VAD's required exact frame size.
    private val vadFrameBuffer = ByteArray(VAD_FRAME_BYTES)
    private var vadFrameFill = 0
    @Volatile private var speechSeenInCurrentUtterance = false

    // Vosk's own endpoint detection finalizes very eagerly - on real content (not the
    // clean single-utterance test clips) this produces a stream of tiny one-or-two-word
    // fragments instead of full phrases. Coalesce fragments that arrive close together
    // into one utterance before handing them to the caller, instead of translating each
    // fragment in isolation.
    private val coalesceBuffer = StringBuilder()
    private var pendingFlush: Runnable? = null
    private var activeOnFinal: ((String, ByteArray) -> Unit)? = null

    // Raw PCM accumulated alongside the coalesced text above, so the exact audio behind one
    // combined utterance can also be handed off (e.g. to a PC-side Whisper server for a more
    // accurate re-transcription) - not just Vosk's own text.
    private val utteranceAudioBuffer = ByteArrayOutputStream()

    private fun routeFinal(text: String) {
        if (text.isBlank()) return
        pendingFlush?.let { mainHandler.removeCallbacks(it) }
        if (coalesceBuffer.isNotEmpty()) coalesceBuffer.append(" ")
        coalesceBuffer.append(text)
        val flush = Runnable { flushCoalesceBuffer() }
        pendingFlush = flush
        mainHandler.postDelayed(flush, COALESCE_WINDOW_MS)
    }

    private fun flushCoalesceBuffer() {
        pendingFlush = null
        if (coalesceBuffer.isEmpty()) return
        val combined = coalesceBuffer.toString().trim()
        coalesceBuffer.setLength(0)
        val audioSnapshot = utteranceAudioBuffer.toByteArray()
        utteranceAudioBuffer.reset()
        if (combined.isNotBlank()) activeOnFinal?.invoke(combined, audioSnapshot)
    }

    fun initialize(onReady: () -> Unit, onError: (Exception) -> Unit) {
        StorageService.unpack(
            context,
            modelFolder,
            "model",
            { unpackedModel ->
                model = unpackedModel
                Log.d(TAG, "Vosk Japanese model ready")
                onReady()
            },
            { exception ->
                Log.e(TAG, "Vosk model unpack failed", exception)
                onError(exception as? Exception ?: IOException(exception))
            }
        )
    }

    private fun ensureVad(): VadSilero {
        return vad ?: Vad.builder()
            .setContext(context)
            .setSampleRate(VadSampleRate.SAMPLE_RATE_16K)
            .setFrameSize(FrameSize.FRAME_SIZE_512)
            .setMode(Mode.NORMAL)
            // 0, not a "quick but safe" small number: any positive value requires multiple
            // consecutive confident frames before the gate opens, which was silently dropping
            // real short/quiet speech (e.g. a filler word like "えーと") that never sustained
            // long enough to satisfy it. Completeness matters more here than gate strictness.
            .setSpeechDurationMs(0)
            .setSilenceDurationMs(300)
            .build()
            .also { vad = it }
    }

    /** Feeds raw PCM bytes through the VAD frame-by-frame, flagging real speech as it's seen. */
    private fun feedVadFrames(chunk: ByteArray, len: Int) {
        val vadInstance = try {
            ensureVad()
        } catch (e: Exception) {
            Log.e(TAG, "VAD unavailable, treating all audio as speech", e)
            speechSeenInCurrentUtterance = true
            return
        }
        var offset = 0
        while (offset < len) {
            val need = VAD_FRAME_BYTES - vadFrameFill
            val take = minOf(need, len - offset)
            System.arraycopy(chunk, offset, vadFrameBuffer, vadFrameFill, take)
            vadFrameFill += take
            offset += take
            if (vadFrameFill == VAD_FRAME_BYTES) {
                val shorts = ShortArray(VAD_FRAME_SAMPLES)
                ByteBuffer.wrap(vadFrameBuffer).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
                val isSpeech = try {
                    vadInstance.isSpeech(shorts)
                } catch (e: Exception) {
                    Log.e(TAG, "VAD inference failed, treating frame as speech", e)
                    true
                }
                if (isSpeech) speechSeenInCurrentUtterance = true
                vadFrameFill = 0
            }
        }
    }

    /** Shared by both the microphone and direct-capture audio sources. */
    private fun beginCapture(record: AudioRecord, recognizer: Recognizer, onPartial: (String) -> Unit) {
        ensureVad()
        activeRecognizer = recognizer
        activeAudioRecord = record
        capturing = true
        vadFrameFill = 0
        speechSeenInCurrentUtterance = false
        utteranceAudioBuffer.reset()
        record.startRecording()

        val readBufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE.toInt(), AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(VAD_FRAME_BYTES)

        captureThread = Thread {
            val buffer = ByteArray(readBufferSize)
            while (capturing) {
                val read = record.read(buffer, 0, buffer.size)
                if (read > 0) {
                    feedVadFrames(buffer, read)
                    // Only start recording once real speech has actually begun - otherwise
                    // dead air accumulated since the last utterance (which can be several
                    // seconds during a lull in conversation) gets sent to the PC alongside
                    // the real speech, which confuses Whisper's own silence handling and
                    // degrades the transcription. Short pauses *within* an utterance are
                    // still kept, since the VAD's hangover keeps speechSeenInCurrentUtterance
                    // true through them.
                    if (speechSeenInCurrentUtterance) {
                        utteranceAudioBuffer.write(buffer, 0, read)
                    }
                    if (recognizer.acceptWaveForm(buffer, read)) {
                        val hadSpeech = speechSeenInCurrentUtterance
                        speechSeenInCurrentUtterance = false
                        val text = extractConfidentText(recognizer.result)
                        if (text.isNotBlank()) {
                            if (!hadSpeech) {
                                Log.d(TAG, "VAD rejected result (no speech detected in segment): $text")
                            } else if (isRepeatedPhraseHallucination(text)) {
                                Log.d(TAG, "Dropping repeated-phrase hallucination: $text")
                            } else {
                                mainHandler.post { routeFinal(text) }
                            }
                        }
                    } else if (speechSeenInCurrentUtterance) {
                        val text = extractField(recognizer.partialResult, "partial")
                        if (text.isNotBlank()) mainHandler.post { onPartial(text) }
                    }
                }
            }
        }.also { it.start() }
    }

    /** Starts (or resumes after [stop]) continuous listening through the microphone. */
    fun start(onPartial: (String) -> Unit, onFinal: (String, ByteArray) -> Unit) {
        val loadedModel = model ?: return
        if (capturing) return
        activeOnFinal = onFinal

        val recognizer = Recognizer(loadedModel, SAMPLE_RATE)
        recognizer.setWords(true)

        val minBufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE.toInt(), AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(VAD_FRAME_BYTES)

        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE.toInt(),
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBufferSize * 2
        )

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("Microphone unavailable")
        }

        beginCapture(record, recognizer, onPartial)
        Log.d(TAG, "continuous Japanese listening started (microphone)")
    }

    /**
     * Starts continuous listening by capturing HelloTalk's own audio output directly,
     * bypassing the microphone entirely - this is what makes headphone use possible.
     * Throws if the capture can't be set up (see class doc for why that might happen).
     */
    fun startWithCapture(projection: MediaProjection, onPartial: (String) -> Unit, onFinal: (String, ByteArray) -> Unit) {
        val loadedModel = model ?: return
        if (capturing) return
        activeOnFinal = onFinal

        val recognizer = Recognizer(loadedModel, SAMPLE_RATE)
        recognizer.setWords(true)
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE.toInt())
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE.toInt(), AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(VAD_FRAME_BYTES)

        val record = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBufferSize * 2)
            .setAudioPlaybackCaptureConfig(config)
            .build()

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("Direct audio capture unavailable on this device")
        }

        beginCapture(record, recognizer, onPartial)
        Log.d(TAG, "continuous Japanese listening started (direct capture)")
    }

    /** Fully releases the audio source so another component (e.g. the English reply recognizer) can use it. */
    fun stop() {
        pendingFlush?.let { mainHandler.removeCallbacks(it) }
        flushCoalesceBuffer()

        capturing = false
        captureThread?.join(500)
        captureThread = null

        activeAudioRecord?.let {
            try {
                it.stop()
            } catch (_: Exception) {
            }
            it.release()
        }
        activeAudioRecord = null
        activeRecognizer?.close()
        activeRecognizer = null
        vadFrameFill = 0
        speechSeenInCurrentUtterance = false
        utteranceAudioBuffer.reset()

        Log.d(TAG, "continuous Japanese listening stopped")
    }

    /** Releases everything, including the loaded model. Call once, in onDestroy. */
    fun shutdown() {
        stop()
        model?.close()
        model = null
        vad?.close()
        vad = null
    }

    /**
     * Vosk occasionally loops on a single short token during ambiguous/quiet audio (e.g.
     * "さあ さあ さあ さあ さあ") instead of recognizing silence or a distinct phrase - a
     * fabricated repetition artifact, not real uncertain-but-genuine speech, so unlike the
     * confidence-based filtering removed elsewhere, dropping this doesn't risk losing content
     * that was actually said. Ported from the same check in the desktop app's ASR pipeline.
     */
    private fun isRepeatedPhraseHallucination(text: String, minRepeats: Int = 3): Boolean {
        val units = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (units.size < minRepeats) return false
        val counts = units.groupingBy { it }.eachCount()
        val topCount = counts.values.maxOrNull() ?: 0
        if (topCount >= minRepeats && topCount.toDouble() / units.size >= 0.55) return true
        return units.size >= 5 && counts.size <= 2 && topCount >= 3
    }

    private fun extractField(json: String?, field: String): String {
        if (json.isNullOrBlank()) return ""
        return try {
            JSONObject(json).optString(field, "")
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * Extracts the final "text". Confidence-based filtering was tried (dropping results
     * below a threshold) but consistently discarded real content - short/whispered/filler
     * words score low confidence even when correctly recognized, and the priority here is
     * not missing anything Vosk actually produced, over occasionally showing a wrong
     * guess. Confidence is still logged for diagnostics, just never used to drop text.
     */
    private fun extractConfidentText(json: String?): String {
        if (json.isNullOrBlank()) return ""
        return try {
            val obj = JSONObject(json)
            val text = obj.optString("text", "")
            if (text.isBlank()) return ""
            val words = obj.optJSONArray("result")
            if (words != null && words.length() > 0) {
                var sum = 0.0
                for (i in 0 until words.length()) {
                    sum += words.getJSONObject(i).optDouble("conf", 1.0)
                }
                Log.d(TAG, "result confidence=${"%.2f".format(sum / words.length())}: $text")
            }
            text
        } catch (e: Exception) {
            ""
        }
    }

    companion object {
        private const val TAG = "VoxGoVosk"
        private const val SAMPLE_RATE = 16000.0f
        // Reversed course from a speed-focused 600ms: accurate, complete phrases matter
        // more than shaving latency - fragmented output actively hurts understanding.
        // Longer than the original 1300ms too, to give real conversational pauses more
        // room before a phrase gets cut and finalized early.
        private const val COALESCE_WINDOW_MS = 1800L
        // Silero VAD's ONNX model requires exactly this many samples per inference call
        // at 16kHz - not a tunable knob, one of the few sizes the model itself supports.
        private const val VAD_FRAME_SAMPLES = 512
        private const val VAD_FRAME_BYTES = VAD_FRAME_SAMPLES * 2
    }
}
