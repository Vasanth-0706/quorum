package com.quorum.reader

import org.json.JSONException
import org.json.JSONObject

/** Upper-case hex without separators, e.g. 04A31B2C: exactly what uidHex() of the ESP sketches sends. */
fun uidHex(id: ByteArray): String = id.joinToString("") { "%02X".format(it.toInt() and 0xFF) }

/** The body the ESP sketches post to /checkins/tap. */
fun tapBody(uid: String): String = "{\"cardUid\":\"$uid\"}"

fun tapUrl(base: String): String = base.trim().trimEnd('/') + "/checkins/tap"

enum class Verdict {
    MARKED, ALREADY_MARKED, NOT_SHORTLISTED, UNKNOWN_CARD, NO_ACTIVE_SESSION, REFUSED, OFFLINE,
    REGISTERED, CARD_TAKEN,
}

/** What the screen shows after a tap or a registration. at is an ISO instant, or null. */
data class TapView(
    val verdict: Verdict,
    val headline: String,
    val name: String? = null,
    val studentId: String? = null,
    val at: String? = null,
    val detail: String? = null,
)

/** A student's row of GET /sessions/{id}/attendance-sheet. */
data class SheetRow(val name: String?, val onShortlist: Boolean, val absent: Boolean, val rosterKnown: Boolean)

/** null when the sheet cannot be read or does not list the student: the mark itself stands without it. */
fun sheetRow(sheetJson: String, studentId: String): SheetRow? = try {
    val students = JSONObject(sheetJson).getJSONArray("students")
    val rows = (0 until students.length()).map { students.getJSONObject(it) }
    rows.firstOrNull { it.getString("studentId") == studentId }?.let { row ->
        SheetRow(
            name = if (row.isNull("name")) null else row.getString("name"),
            onShortlist = row.getBoolean("onShortlist"),
            absent = row.optString("status") == "ABSENT",
            rosterKnown = rows.any { it.getBoolean("onShortlist") },
        )
    }
} catch (e: JSONException) {
    null
}

/**
 * Maps an answer of POST /checkins/tap to the screen. checkin-service does not check the shortlist:
 * it marks every enrolled student. So a student missing from an uploaded shortlist is shown as
 * NOT SHORTLISTED, with the truth that the tap itself was recorded.
 *
 * @param sheet looks the student up in the session's attendance sheet; called only after a 200
 */
fun tapView(status: Int, body: String, sheet: (sessionId: Long, studentId: String) -> SheetRow?): TapView {
    val json = try {
        JSONObject(body)
    } catch (e: JSONException) {
        JSONObject()
    }
    if (status == 200) {
        return marked(json, sheet)
    }
    val message = json.optString("message").ifEmpty { null }
    return when (json.optString("code")) {
        "UNKNOWN_CARD" -> TapView(Verdict.UNKNOWN_CARD, "UNKNOWN CARD",
            detail = "This card is not enrolled. Enrol the UID below, then tap again.")
        "NO_ACTIVE_SESSION" -> TapView(Verdict.NO_ACTIVE_SESSION, "NO ACTIVE SESSION", detail = message)
        "SESSION_CANCELLED" -> TapView(Verdict.NO_ACTIVE_SESSION, "SESSION CANCELLED", detail = message)
        "INVALID_CARD_UID" -> TapView(Verdict.REFUSED, "UNSUPPORTED CARD",
            detail = "Quorum accepts UIDs of 4, 7 or 10 bytes.")
        "INVALID_DEVICE_KEY" -> TapView(Verdict.REFUSED, "READER REFUSED",
            detail = "The device key is wrong. Open Settings and press New key.")
        "DEVICE_INACTIVE" -> TapView(Verdict.REFUSED, "READER REFUSED", detail = message)
        else -> TapView(Verdict.REFUSED, "SERVER ERROR", detail = message ?: "The server answered $status.")
    }
}

private fun marked(json: JSONObject, sheet: (Long, String) -> SheetRow?): TapView {
    val studentId = json.optString("studentId")
    val row = sheet(json.optLong("sessionId"), studentId)
    val already = json.optString("result") == "ALREADY_MARKED"
    val at = json.optString("markedAt").ifEmpty { null }
    val view = TapView(Verdict.MARKED, "MARKED", row?.name, studentId, at)
    return when {
        row != null && row.absent -> view.copy(verdict = Verdict.ALREADY_MARKED, headline = "ALREADY MARKED",
            detail = "Marked absent by a coordinator. A tap does not change that.")
        row != null && row.rosterKnown && !row.onShortlist -> view.copy(verdict = Verdict.NOT_SHORTLISTED,
            headline = "NOT SHORTLISTED",
            detail = "Not on this round's shortlist. The tap was recorded; tell the coordinator.")
        already -> view.copy(verdict = Verdict.ALREADY_MARKED, headline = "ALREADY MARKED",
            detail = "Present since this time. This tap changed nothing.")
        else -> view.copy(detail = "Present in room " + json.optString("room"))
    }
}
