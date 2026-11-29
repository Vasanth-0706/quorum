package com.quorum.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RegisterTest {

    @Test fun pinIsExactlyFourDigits() {
        assertEquals("1370", DEFAULT_PIN)
        assertTrue(isPin("0042"))
        listOf("", "137", "13700", "13a0", " 137", "١٢٣٤").forEach { assertFalse(it, isPin(it)) }
    }

    @Test fun pinChangeNeedsTheCurrentPin() {
        assertEquals(PinChange.NONE, pinChange("1370", "", ""))
        assertEquals(PinChange.OK, pinChange("1370", "1370", "2468"))
        assertEquals(PinChange.WRONG_CURRENT, pinChange("1370", "0000", "2468"))
        assertEquals(PinChange.WRONG_CURRENT, pinChange("1370", "", "2468"))
        assertEquals(PinChange.NOT_FOUR_DIGITS, pinChange("1370", "1370", "24"))
    }

    @Test fun studentIdIsExactlyTenAsciiDigits() {
        assertTrue(isStudentId("9900000001"))
        listOf("", "990000000", "99000000011", "99000O0001", "٩٩٠٠٠٠٠٠٠١").forEach { assertFalse(it, isStudentId(it)) }
    }

    @Test fun onlyPort8084IsACheckinAddress() {
        assertTrue(isCheckinAddress("http://localhost:8084"))
        assertTrue(isCheckinAddress(" http://192.168.1.35:8084/ "))
        listOf("http://localhost:8082", "http://localhost", "localhost:8084", "https://x", "", "ftp://x:8084",
            "http://x:80840", "http://x:8084/checkins/tap").forEach { assertFalse(it, isCheckinAddress(it)) }
    }

    @Test fun wrongSavedAddressFallsBack() {
        assertEquals("http://localhost:8084", checkinAddress("http://localhost:8082"))
        assertEquals("http://localhost:8084", checkinAddress(null))
        assertEquals("http://10.0.0.5:8084", checkinAddress("http://10.0.0.5:8084"))
    }

    @Test fun ownerOfACard() {
        val cards = """[{"cardUid":"AAAAAAAA","studentId":"9900000001"},{"cardUid":"BBBBBBBB","studentId":"9900000002"}]"""
        assertEquals("9900000002", ownerOf(cards, "BBBBBBBB"))
        assertNull(ownerOf(cards, "CCCCCCCC"))
        assertNull(ownerOf("[]", "CCCCCCCC"))
    }

    private val answer = """{"cardUid":"A1B2C3D4","studentId":"9900000001","enrolledBy":"$APP_USER","enrolledAt":"x"}"""

    @Test fun createdIsRegistered() {
        val v = enrolView(201, answer, "9900000001", "Made Up")
        assertEquals(Verdict.REGISTERED, v.verdict)
        assertEquals("Made Up", v.name)
        assertEquals("9900000001", v.studentId)
        assertTrue(v.detail!!.contains("Attendance"))
    }

    @Test fun repeatOfOurOwnLostRequestIsRegistered() {
        assertEquals(Verdict.REGISTERED, enrolView(200, answer, "9900000001", null).verdict)
    }

    @Test fun enrolledBySomeoneElseMeanwhileIsRefused() {
        val v = enrolView(200, answer.replace(APP_USER, "dir-1"), "9900000001", null)
        assertEquals(Verdict.CARD_TAKEN, v.verdict)
        assertEquals("9900000001", v.studentId)
    }

    @Test fun cardInUseIsRefusedWithTheServersOwner() {
        val v = enrolView(409, """{"code":"CARD_IN_USE","message":"Card A1B2C3D4 is already enrolled to student 9900000002"}""",
            "9900000001", null)
        assertEquals(Verdict.CARD_TAKEN, v.verdict)
        assertTrue(v.detail!!.contains("9900000002"))
    }

    @Test fun otherAnswersAreErrors() {
        assertEquals("UNSUPPORTED CARD", enrolView(400, """{"code":"INVALID_CARD_UID","message":"m"}""", "9900000001", null).headline)
        assertEquals("m", enrolView(403, """{"code":"FORBIDDEN","message":"m"}""", "9900000001", null).detail)
        assertEquals(Verdict.REFUSED, enrolView(502, "<html>", "9900000001", null).verdict)
        assertEquals(Verdict.REFUSED, enrolView(201, "<html>", "9900000001", null).verdict)
    }

    @Test fun csvLineIsTheCardsCsvFormat() {
        assertEquals("9900000001,A1B2C3D4\n", csvLine("9900000001", "A1B2C3D4"))
    }
}
