package com.quorum.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomsTest {

    @Test fun deviceIdPerRoom() {
        assertEquals("PHONE-C301", deviceIdFor(DEFAULT_ROOM))
        assertEquals("PHONE-C302", deviceIdFor(" c-302 "))
        assertEquals("PHONE-C621BIRPPANELS", deviceIdFor("C-621B \u2013 IRP Panels"))
        assertEquals(40, deviceIdFor("A".repeat(60)).length)
    }

    @Test fun choicesAddKnownRoomsOnce() {
        val choices = roomChoices(listOf("c-301", "Main Block", "Main Block", "\u2013"), "C-301")
        assertEquals("C-301", choices.first())
        assertEquals(1, choices.count { sameRoom(it, "C-301") })
        assertEquals(1, choices.count { it == "Main Block" })
        assertFalse("\u2013" in choices)
    }

    @Test fun choicesKeepTheCurrentRoomWhenOffline() {
        assertTrue("Hall A" in roomChoices(emptyList(), "Hall A"))
    }

    @Test fun steps() {
        assertEquals(RoomStep.REGISTER, roomStep("C-302", null, false))
        assertEquals(RoomStep.REGISTER, roomStep("C-302", null, true))
        assertEquals(RoomStep.USE_STORED_KEY, roomStep("C-302", "c-302", true))
        assertEquals(RoomStep.NEW_KEY_NEEDED, roomStep("C-302", "C-302", false))
        assertEquals(RoomStep.NAME_TAKEN, roomStep("C-302", "C302", true))
    }

    @Test fun readsDevices() {
        assertEquals(mapOf("PHONE-C301" to "C-301"),
            deviceRooms("""[{"deviceId":"PHONE-C301","room":"C-301","active":true}]"""))
    }
}
