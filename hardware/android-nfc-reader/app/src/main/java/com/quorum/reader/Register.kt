package com.quorum.reader

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** What a tap does. Every start of the app begins in ATTENDANCE. */
enum class Mode { ATTENDANCE, REGISTER }

const val DEFAULT_PIN = "1370"
const val DEFAULT_BASE = "http://localhost:8084"

/** X-User-Id of this app, stored by the server as enrolledBy. */
const val APP_USER = "quorum-reader-app"

/** New cards wait here in the app's private storage until run.sh appends them to cards.csv. */
const val REGISTERED_FILE = "registered.csv"

private fun digits(text: String, count: Int) = text.length == count && text.all { it in '0'..'9' }

fun isPin(text: String): Boolean = digits(text, 4)

fun isStudentId(text: String): Boolean = digits(text, 10)

enum class PinChange { NONE, OK, WRONG_CURRENT, NOT_FOUR_DIGITS }

/** The PIN in Settings: an empty new PIN keeps the old one. */
fun pinChange(stored: String, current: String, new: String): PinChange = when {
    new.isEmpty() -> PinChange.NONE
    current != stored -> PinChange.WRONG_CURRENT
    !isPin(new) -> PinChange.NOT_FOUR_DIGITS
    else -> PinChange.OK
}

private val CHECKIN_ADDRESS = Regex("http://[^/\\s:]+:8084/*")

/** checkin-service always listens on 8084; another port is another service (8082 = attendance-service). */
fun isCheckinAddress(address: String): Boolean = CHECKIN_ADDRESS.matches(address.trim())

/** The saved address, or the default when it is missing or not checkin-service's. */
fun checkinAddress(saved: String?): String = saved?.takeIf(::isCheckinAddress) ?: DEFAULT_BASE

/** The student a card is enrolled to, from GET /cards; null when it is free. */
fun ownerOf(cardsJson: String, uid: String): String? {
    val cards = JSONArray(cardsJson)
    return (0 until cards.length()).map { cards.getJSONObject(it) }
        .firstOrNull { it.getString("cardUid") == uid }?.getString("studentId")
}

/** known: Quorum has the student on a shortlist or marked in a session. name may still be missing. */
data class Student(val known: Boolean, val name: String?)

/** The body of POST /cards. */
fun enrolBody(uid: String, studentId: String): String =
    JSONObject().put("studentId", studentId).put("cardUid", uid).toString()

/** A line of cards.csv. */
fun csvLine(studentId: String, uid: String): String = "$studentId,$uid\n"

fun takenView(owner: String, ownerName: String?): TapView = TapView(Verdict.CARD_TAKEN, "ALREADY REGISTERED",
    ownerName, owner, detail = "This card belongs to student $owner. Nothing was changed.")

/** Maps an answer of POST /cards. 200 = enrolled before: ours when an earlier try's answer was lost. */
fun enrolView(status: Int, body: String, studentId: String, name: String?): TapView {
    val json = try {
        JSONObject(body)
    } catch (e: JSONException) {
        JSONObject()
    }
    val message = json.optString("message").ifEmpty { null }
    val code = json.optString("code")
    val stored = json.optString("studentId") == studentId
    return when {
        stored && (status == 201 || status == 200 && json.optString("enrolledBy") == APP_USER) ->
            TapView(Verdict.REGISTERED, "REGISTERED", name, studentId,
                detail = "Back in Attendance mode: the next tap marks attendance.")
        stored && status == 200 -> takenView(studentId, name)
        code == "CARD_IN_USE" -> TapView(Verdict.CARD_TAKEN, "ALREADY REGISTERED",
            detail = "${message ?: "The card belongs to another student"}. Nothing was changed.")
        code == "INVALID_CARD_UID" -> TapView(Verdict.REFUSED, "UNSUPPORTED CARD",
            detail = "Quorum accepts UIDs of 4, 7 or 10 bytes.")
        else -> TapView(Verdict.REFUSED, "NOT REGISTERED", detail = message ?: "The server answered $status.")
    }
}
