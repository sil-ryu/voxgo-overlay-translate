package com.voxgo.overlaytranslate

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * PC-side Japanese transcription (faster-whisper, GPU) + literal English translation
 * (Ollama), reached over Tailscale so it works from anywhere, not just the home LAN.
 * This is the high-accuracy tier for understanding your friend - on-device Vosk + ML
 * Kit is the fallback whenever this isn't reachable, not the other way around.
 */
object PcTranscriber {
    private const val TAG = "VoxGoPcTranscriber"
    const val PORT = 8765

    data class Result(val japanese: String, val english: String)

    /** Lightweight reachability check for the always-visible connection indicator. */
    fun isReachable(host: String): Boolean {
        return try {
            val connection = URL("http://$host:$PORT/health").openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            // Generous enough to not false-negative on a Tailscale DERP-relayed round trip
            // (seen up to ~300-400ms) plus normal jitter, rather than flickering the dot red
            // on a momentary blip that wouldn't actually fail a real request.
            connection.connectTimeout = 4000
            connection.readTimeout = 4000
            val ok = connection.responseCode in 200..299
            connection.disconnect()
            ok
        } catch (e: Exception) {
            Log.d(TAG, "Health check failed: ${e.message}")
            false
        }
    }

    /** [pcmBytes] is raw 16kHz mono 16-bit PCM - the same audio already captured for Vosk. */
    fun transcribeAndTranslate(host: String, pcmBytes: ByteArray): Result? {
        return try {
            val connection = URL("http://$host:$PORT/transcribe-translate").openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.connectTimeout = 5000
            connection.readTimeout = 20000
            connection.outputStream.use { it.write(pcmBytes) }

            if (connection.responseCode !in 200..299) {
                Log.e(TAG, "PC transcription failed: HTTP ${connection.responseCode}")
                return null
            }
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val japanese = json.optString("japanese", "")
            val english = json.optString("english", "")
            if (japanese.isBlank()) {
                null
            } else {
                Log.d(TAG, "PC transcription succeeded: $japanese -> $english")
                Result(japanese, english)
            }
        } catch (e: Exception) {
            Log.e(TAG, "PC transcription request failed", e)
            null
        }
    }
}
