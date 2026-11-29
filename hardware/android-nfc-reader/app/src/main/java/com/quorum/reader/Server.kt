package com.quorum.reader

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Same timeouts and retries as the ESP sketches: only network errors are retried. */
class Server(private val base: String, private val deviceKey: String) {

    fun tap(uid: String): TapView = retrying("The tap was not confirmed: check the USB cable, " +
            "run run.sh, then tap again.") {
        val (status, body) = request(tapUrl(base), tapBody(uid), mapOf("X-Device-Key" to deviceKey))
        tapView(status, body, ::sheet)
    }

    /** POST /cards, the same enrolment the web app and cards.csv use. Safe to retry: it never changes an owner. */
    fun enrol(uid: String, studentId: String, name: String?): TapView =
        retrying("The card may not be registered: check the USB cable, run run.sh, then tap it again.") {
            val (status, body) = request(root() + "/cards", enrolBody(uid, studentId), DIRECTOR)
            enrolView(status, body, studentId, name)
        }

    /** The student who has this card, or null. Throws IOException when that cannot be read. */
    fun cardOwner(uid: String): String? = parsed { ownerOf(ok(request(root() + "/cards", null)), uid) }

    /**
     * Looks the student up in the attendance sheets (shortlisted or marked in any session).
     * Throws IOException unless every sheet was read or the name was found: "unknown" must be certain.
     */
    fun student(studentId: String): Student = parsed {
        val sessions = JSONArray(ok(request(root() + "/sessions", null)))
        var known = false
        for (i in 0 until sessions.length()) {
            val id = sessions.getJSONObject(i).getLong("sessionId")
            val sheet = ok(request(root() + "/sessions/$id/attendance-sheet", null))
            JSONObject(sheet).getJSONArray("students") // sheetRow takes a broken sheet for an absent student
            val row = sheetRow(sheet, studentId) ?: continue
            if (row.name != null) return@parsed Student(true, row.name)
            known = true
        }
        Student(known, null)
    }

    private fun <T> parsed(read: () -> T): T = try {
        read()
    } catch (e: JSONException) {
        throw IOException("$base is not checkin-service", e)
    }

    private fun retrying(advice: String, send: () -> TapView): TapView {
        var last: IOException? = null
        repeat(1 + NETWORK_RETRIES) { attempt ->
            if (attempt > 0) Thread.sleep(RETRY_DELAY_MS)
            try {
                return send()
            } catch (e: IOException) {
                last = e
            }
        }
        return TapView(Verdict.OFFLINE, "NOT CONNECTED",
            detail = "No answer from $base. $advice (${last?.message})")
    }

    /** deviceId → room of every registered reader. Throws when offline. */
    fun devices(): Map<String, String> = deviceRooms(ok(request(root() + "/devices", null)))

    /** Rooms that have a session; empty when they cannot be read. */
    fun sessionRooms(): Set<String> = try {
        val sessions = JSONArray(ok(request(root() + "/sessions", null)))
        (0 until sessions.length()).map { sessions.getJSONObject(it).optString("room") }.toSet()
    } catch (e: IOException) {
        emptySet()
    } catch (e: JSONException) {
        emptySet()
    }

    /** Registers the reader of a room. Returns its key, which the server shows only this once. */
    fun register(deviceId: String, room: String): String =
        key(director(root() + "/devices", JSONObject().put("deviceId", deviceId).put("room", room).toString()))

    /** Replaces the key of a registered reader: the old key stops working. */
    fun newKey(deviceId: String): String = key(director(root() + "/devices/$deviceId/key", ""))

    /** TEMPORARY auth, as everywhere in Quorum until proper login exists: device writes are DIRECTOR only. */
    private fun director(url: String, body: String) = ok(request(url, body, DIRECTOR))

    private fun key(answer: String): String = JSONObject(answer).getString("apiKey")

    private fun ok(answer: Pair<Int, String>): String {
        if (answer.first in 200..299) return answer.second
        val message = try {
            JSONObject(answer.second).optString("message")
        } catch (e: JSONException) {
            ""
        }
        throw IOException(message.ifEmpty { "HTTP ${answer.first}" })
    }

    private fun root() = base.trim().trimEnd('/')

    private fun sheet(sessionId: Long, studentId: String): SheetRow? = try {
        val (status, body) = request(root() + "/sessions/$sessionId/attendance-sheet", null)
        if (status == 200) sheetRow(body, studentId) else null
    } catch (e: IOException) {
        null
    }

    private fun request(url: String, body: String?, headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        // a mistyped address gives MalformedURLException (an IOException) or ClassCastException (not http)
        val http = URL(url).openConnection() as? HttpURLConnection ?: throw IOException("not an http address")
        try {
            http.connectTimeout = CONNECT_TIMEOUT_MS
            http.readTimeout = READ_TIMEOUT_MS
            if (body != null) {
                http.requestMethod = "POST"
                http.doOutput = true
                http.setRequestProperty("Content-Type", "application/json")
                headers.forEach { (name, value) -> http.setRequestProperty(name, value) }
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
        val DIRECTOR = mapOf("X-User-Id" to APP_USER, "X-User-Role" to "DIRECTOR")
        const val NETWORK_RETRIES = 3
        const val RETRY_DELAY_MS = 400L
        const val CONNECT_TIMEOUT_MS = 2000
        const val READ_TIMEOUT_MS = 3000
    }
}
