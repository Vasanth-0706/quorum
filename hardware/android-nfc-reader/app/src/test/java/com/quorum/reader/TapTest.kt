package com.quorum.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TapTest {

    private val marked = """{"result":"MARKED","cardUid":"04A31B2C","studentId":"9900000001","sessionId":41,
        "roundId":3,"room":"C-301","deviceId":"PHONE-C301","markId":"m","markedAt":"2026-11-29T09:12:03.1Z"}"""
    private val noSheet = { _: Long, _: String -> null }

    private fun error(status: Int, code: String) =
        tapView(status, """{"status":$status,"error":"x","code":"$code","message":"why","errors":[]}""", noSheet)

    private fun sheet(vararg rows: String) = """{"sessionId":41,"students":[${rows.joinToString(",")}]}"""
    private fun row(id: String, listed: Boolean, status: String = "PRESENT", name: String? = "Made Up") =
        """{"studentId":"$id","name":${name?.let { "\"$it\"" }},"onShortlist":$listed,"status":"$status"}"""

    @Test fun uidIsUpperCaseHexLikeTheSketch() {
        assertEquals("04A31B2C", uidHex(byteArrayOf(0x04, 0xA3.toByte(), 0x1B, 0x2C)))
        assertEquals("00FF800A017F10", uidHex(byteArrayOf(0, -1, -128, 10, 1, 127, 16)))
    }

    @Test fun bodyAndUrlAreTheSketchs() {
        assertEquals("""{"cardUid":"04A31B2C"}""", tapBody("04A31B2C"))
        assertEquals("http://localhost:8084/checkins/tap", tapUrl(" http://localhost:8084// "))
    }

    @Test fun markedShowsNameAndTime() {
        val v = tapView(200, marked) { session, id ->
            assertEquals(41L, session)
            sheetRow(sheet(row("9900000001", true)), id)
        }
        assertEquals(TapView(Verdict.MARKED, "MARKED", "Made Up", "9900000001", "2026-11-29T09:12:03.1Z",
            "Present in room C-301"), v)
    }

    @Test fun markedStandsWithoutTheSheet() {
        val v = tapView(200, marked, noSheet)
        assertEquals(Verdict.MARKED, v.verdict)
        assertNull(v.name)
    }

    @Test fun alreadyMarked() {
        val v = tapView(200, marked.replace("\"MARKED\"", "\"ALREADY_MARKED\""), noSheet)
        assertEquals(Verdict.ALREADY_MARKED, v.verdict)
    }

    @Test fun tapAfterACoordinatorsAbsentIsNotShownAsPresent() {
        val v = tapView(200, marked.replace("\"MARKED\"", "\"ALREADY_MARKED\"")) { _, id ->
            sheetRow(sheet(row("9900000001", true, "ABSENT")), id)
        }
        assertTrue(v.detail!!.contains("absent"))
    }

    @Test fun notShortlistedOnlyWhenAShortlistExists() {
        val other = row("9900000002", true, "NOT_MARKED")
        val mine = row("9900000001", false)
        assertEquals("NOT SHORTLISTED",
            tapView(200, marked) { _, id -> sheetRow(sheet(other, mine), id) }.headline)
        assertEquals("MARKED", tapView(200, marked) { _, id -> sheetRow(sheet(mine), id) }.headline)
    }

    @Test fun sheetRowToleratesMissingNameStudentAndBadJson() {
        assertNull(sheetRow(sheet(row("9900000001", true, name = null)), "9900000001")!!.name)
        assertNull(sheetRow(sheet(), "9900000001"))
        assertNull(sheetRow("<html>", "9900000001"))
    }

    @Test fun errors() {
        assertEquals("UNKNOWN CARD", error(404, "UNKNOWN_CARD").headline)
        assertEquals("NO ACTIVE SESSION", error(409, "NO_ACTIVE_SESSION").headline)
        assertEquals("SESSION CANCELLED", error(409, "SESSION_CANCELLED").headline)
        assertEquals("UNSUPPORTED CARD", error(400, "INVALID_CARD_UID").headline)
        assertEquals("READER REFUSED", error(401, "INVALID_DEVICE_KEY").headline)
        assertEquals("READER REFUSED", error(403, "DEVICE_INACTIVE").headline)
        assertEquals("SERVER ERROR", tapView(502, "<html>", noSheet).headline)
    }
}
