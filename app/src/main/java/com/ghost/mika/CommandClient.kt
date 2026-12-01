package com.ghost.mika

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Tiny HTTP client for the Ghost bridge (Cloudflare Worker).
 * No third-party deps — plain HttpURLConnection so the build stays light.
 *
 * Worker protocol (all JSON):
 *   GET  /next?deviceId=..&key=..        -> {"command": {...} | null}
 *   POST /result                          -> {"commandId","ok","message","screen","package"}
 *   POST /screen                          -> {"screen","package"}  (heartbeat)
 */
object CommandClient {

    private const val TIMEOUT_MS = 12_000

    private fun readAll(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        if (stream == null) return ""
        return BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
    }

    fun getNext(workerUrl: String, deviceId: String, key: String): JSONObject? {
        val url = URL(
            workerUrl.trimEnd('/') + "/next?deviceId=" +
                URLEncoder.encode(deviceId, "UTF-8") + "&key=" +
                URLEncoder.encode(key, "UTF-8")
        )
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val body = readAll(conn)
            if (conn.responseCode != 200 || body.isBlank()) null
            else JSONObject(body)
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    fun postJson(workerUrl: String, path: String, payload: JSONObject): Boolean {
        val url = URL(workerUrl.trimEnd('/') + path)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(payload.toString())
                it.flush()
            }
            conn.responseCode in 200..299
        } catch (e: Exception) {
            false
        } finally {
            conn.disconnect()
        }
    }
}
