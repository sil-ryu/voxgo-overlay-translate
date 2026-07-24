package com.voxgo.overlaytranslate

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import androidx.core.app.NotificationCompat
import com.voxgo.overlaytranslate.VoskEngineProtocol.KEY_AUDIO_PATH
import com.voxgo.overlaytranslate.VoskEngineProtocol.KEY_ERROR
import com.voxgo.overlaytranslate.VoskEngineProtocol.KEY_PROJECTION_DATA
import com.voxgo.overlaytranslate.VoskEngineProtocol.KEY_PROJECTION_RESULT_CODE
import com.voxgo.overlaytranslate.VoskEngineProtocol.KEY_TEXT
import com.voxgo.overlaytranslate.VoskEngineProtocol.MSG_FINAL
import com.voxgo.overlaytranslate.VoskEngineProtocol.MSG_INIT
import com.voxgo.overlaytranslate.VoskEngineProtocol.MSG_MODEL_ERROR
import com.voxgo.overlaytranslate.VoskEngineProtocol.MSG_MODEL_READY
import com.voxgo.overlaytranslate.VoskEngineProtocol.MSG_PARTIAL
import com.voxgo.overlaytranslate.VoskEngineProtocol.MSG_START_CAPTURE
import com.voxgo.overlaytranslate.VoskEngineProtocol.MSG_START_MIC
import com.voxgo.overlaytranslate.VoskEngineProtocol.MSG_STOP
import java.io.File

/**
 * Runs the full (1.6GB) Vosk Japanese model in its own process - see the `android:process`
 * declaration on this service in AndroidManifest.xml. The full model gives meaningfully better
 * accuracy than the small one, but its memory footprint occasionally exceeds what Android's Low
 * Memory Killer will tolerate under real device memory pressure (this is what crashed the app
 * before it was reverted to the small model). Isolating it in its own process means that when
 * the LMK does kill it, only this process dies - the main overlay process (UI, ML Kit, Ollama)
 * keeps running, notices the disconnect, and rebinds here, which restarts this process and
 * reloads the model, instead of the whole app going down.
 */
class VoskEngineService : Service() {

    private var listener: ContinuousJapaneseListener? = null
    private var clientMessenger: Messenger? = null

    private val incomingMessenger = Messenger(Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            MSG_INIT -> {
                clientMessenger = msg.replyTo
                initModel()
            }
            MSG_START_MIC -> startMic()
            MSG_START_CAPTURE -> {
                val data = msg.data
                startCapture(
                    data?.getInt(KEY_PROJECTION_RESULT_CODE, Int.MIN_VALUE) ?: Int.MIN_VALUE,
                    data?.getParcelable(KEY_PROJECTION_DATA)
                )
            }
            MSG_STOP -> listener?.stop()
        }
        true
    })

    override fun onBind(intent: Intent?): IBinder = incomingMessenger.binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    private fun initModel() {
        val existing = listener
        if (existing != null) {
            send(MSG_MODEL_READY)
            return
        }
        val newListener = ContinuousJapaneseListener(this, modelFolder = "model-ja-full")
        listener = newListener
        newListener.initialize(
            onReady = { send(MSG_MODEL_READY) },
            onError = { e -> send(MSG_MODEL_ERROR) { putString(KEY_ERROR, e.message ?: "unknown error") } }
        )
    }

    private fun startMic() {
        startForegroundForCapture(isMediaProjection = false)
        try {
            listener?.start(
                onPartial = { text -> send(MSG_PARTIAL) { putString(KEY_TEXT, text) } },
                onFinal = { text, audio -> send(MSG_FINAL) { putString(KEY_TEXT, text); putString(KEY_AUDIO_PATH, writeAudioToCache(audio)) } }
            )
        } catch (e: Exception) {
            Log.e(TAG, "mic start failed", e)
            send(MSG_MODEL_ERROR) { putString(KEY_ERROR, e.message ?: "mic start failed") }
        }
    }

    private fun startCapture(resultCode: Int, data: Intent?) {
        if (resultCode == Int.MIN_VALUE || data == null) {
            send(MSG_MODEL_ERROR) { putString(KEY_ERROR, "Missing MediaProjection grant") }
            return
        }
        startForegroundForCapture(isMediaProjection = true)
        val projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            projectionManager.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            null
        }
        if (projection == null) {
            // The MediaProjection grant is single-use and dies with the process that held
            // it - if this engine process was killed and is restarting, the original grant
            // can't be redeemed again. There's no way to silently re-prompt the system
            // permission dialog from here, so surface this as needing a manual app restart
            // rather than retrying forever with a token that will never succeed.
            send(MSG_MODEL_ERROR) { putString(KEY_ERROR, "Direct capture permission was lost - restart the app to reconnect") }
            return
        }
        try {
            listener?.startWithCapture(
                projection,
                onPartial = { text -> send(MSG_PARTIAL) { putString(KEY_TEXT, text) } },
                onFinal = { text, audio -> send(MSG_FINAL) { putString(KEY_TEXT, text); putString(KEY_AUDIO_PATH, writeAudioToCache(audio)) } }
            )
        } catch (e: Exception) {
            Log.e(TAG, "capture start failed", e)
            send(MSG_MODEL_ERROR) { putString(KEY_ERROR, e.message ?: "capture start failed") }
        }
    }

    /** Returns null (rather than throwing) on failure - callers already treat a missing path as "no audio". */
    private fun writeAudioToCache(audio: ByteArray): String? {
        return try {
            val file = File(cacheDir, "utterance_${System.currentTimeMillis()}.pcm")
            file.writeBytes(audio)
            file.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "failed to write utterance audio to cache", e)
            null
        }
    }

    private fun send(what: Int, fill: (Bundle.() -> Unit)? = null) {
        val msg = Message.obtain(null, what)
        if (fill != null) {
            val bundle = Bundle()
            bundle.fill()
            msg.data = bundle
        }
        try {
            clientMessenger?.send(msg)
        } catch (e: RemoteException) {
            Log.e(TAG, "failed to reply to client", e)
        }
    }

    private fun startForegroundForCapture(isMediaProjection: Boolean) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("VoxGo recognition engine")
            .setContentText("Running full-accuracy Japanese speech recognition")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (isMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "VoxGo Recognition Engine", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        listener?.shutdown()
        listener = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "VoxGoEngine"
        private const val CHANNEL_ID = "voxgo_engine_channel"
        private const val NOTIFICATION_ID = 42
    }
}
