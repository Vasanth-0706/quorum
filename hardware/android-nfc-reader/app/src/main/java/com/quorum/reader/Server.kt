package com.quorum.reader

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Same timeouts and retries as the ESP sketches: only network errors are retried. */
class Server(private val base: String, private val deviceKey: String) {

    fun tap(uid: String): TapView {
        var last: IOException? = null
        repeat(1 + NETWORK_RETRIES) { attempt ->
            if (attempt > 0) Thread.sleep(RETRY_DELAY_MS)
            try {
                val (status, body) = request(tapUrl(base), tapBody(uid))
                return tapView(status, body, ::sheet)
            } catch (e: IOException) {
                last = e
            }
        }
        return TapView(Verdict.OFFLINE, "NOT CONNECTED",
            detail = "No answer from $base. The tap was not confirmed: check the USB cable, " +
                "run run.sh, then tap again. (${last?.message})")
    }

    /** The room of this reader, or null when the server does not know the device. Throws when offline. */
    fun room(): String? {
        val (status, body) = request(base.trim().trimEnd('/') + "/devices", null)
        if (status != 200) throw IOException("HTTP $status")
        val devices = org.json.JSONArray(body)
        return (0 until devices.length()).map { devices.getJSONObject(it) }
            .firstOrNull { it.getString("deviceId") == deviceKey.substringBefore('.') }?.getString("room")
    }

    private fun sheet(sessionId: Long, studentId: String): SheetRow? = try {
        val (status, body) = request(base.trim().trimEnd('/') + "/sessions/$sessionId/attendance-sheet", null)
        if (status == 200) sheetRow(body, studentId) else null
    } catch (e: IOException) {
        null
    }

    private fun request(url: String, body: String?): Pair<Int, String> {
        // a mistyped address gives MalformedURLException (an IOException) or ClassCastException (not http)
        val http = URL(url).openConnection() as? HttpURLConnection ?: throw IOException("not an http address")
        try {
            http.connectTimeout = CONNECT_TIMEOUT_MS
            http.readTimeout = READ_TIMEOUT_MS
            if (body != null) {
                http.requestMethod = "POST"
                http.doOutput = true
                http.setRequestProperty("Content-Type", "application/json")
                http.setRequestProperty("X-Device-Key", deviceKey)
                http.outputStream.use { it.write(body.toByteArray()) }
            }
            val status = http.responseCode
            val stream = if (status < 400) http.inputStream else http.errorStream
            return status to (stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: "")
        } finally {
            http.disconnect()
        }
    }

    private companion object {
        const val NETWORK_RETRIES = 3
        const val RETRY_DELAY_MS = 400L
        const val CONNECT_TIMEOUT_MS = 2000
        const val READ_TIMEOUT_MS = 3000
    }
}
