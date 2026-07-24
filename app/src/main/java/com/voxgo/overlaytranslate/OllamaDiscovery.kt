package com.voxgo.overlaytranslate

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Finds the PC's Ollama server on the local WiFi network by scanning the subnet,
 * instead of relying on a manually-typed IP that goes stale whenever the PC's DHCP
 * lease renews with a different address. This is what makes the connection
 * self-healing: no QR re-scan or manual re-typing needed when the IP changes.
 */
object OllamaDiscovery {
    private const val TAG = "VoxGoDiscovery"
    private const val PORT = 11434
    private const val PROBE_TIMEOUT_MS = 300

    /** Scans the phone's own /24 subnet for a host answering as an Ollama server. Returns "ip:port" or null. */
    suspend fun findServer(context: Context): String? = withContext(Dispatchers.IO) {
        val subnetPrefix = subnetPrefix(context) ?: run {
            Log.e(TAG, "Could not determine WiFi subnet - not connected to WiFi?")
            return@withContext null
        }
        Log.d(TAG, "Scanning $subnetPrefix.1-254 for an Ollama server...")

        val jobs = (1..254).map { host ->
            async {
                val ip = "$subnetPrefix.$host"
                if (respondsAsOllama(ip)) ip else null
            }
        }
        val found = jobs.awaitAll().firstOrNull { it != null }
        if (found != null) {
            Log.d(TAG, "Found Ollama server at $found")
            "$found:$PORT"
        } else {
            Log.d(TAG, "No Ollama server found on the local subnet")
            null
        }
    }

    private fun subnetPrefix(context: Context): String? {
        return try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val ipInt = wifiManager?.connectionInfo?.ipAddress ?: 0
            if (ipInt == 0) return null
            val ip = String.format(
                "%d.%d.%d.%d",
                ipInt and 0xff,
                ipInt shr 8 and 0xff,
                ipInt shr 16 and 0xff,
                ipInt shr 24 and 0xff
            )
            ip.substringBeforeLast(".")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read WiFi IP", e)
            null
        }
    }

    private fun respondsAsOllama(ip: String): Boolean {
        return try {
            val connection = URL("http://$ip:$PORT/api/tags").openConnection() as HttpURLConnection
            connection.connectTimeout = PROBE_TIMEOUT_MS
            connection.readTimeout = PROBE_TIMEOUT_MS
            connection.requestMethod = "GET"
            val ok = connection.responseCode in 200..299
            connection.disconnect()
            ok
        } catch (e: Exception) {
            false
        }
    }
}
