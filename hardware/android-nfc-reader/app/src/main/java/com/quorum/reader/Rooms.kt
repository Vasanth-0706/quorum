package com.quorum.reader

import org.json.JSONArray

const val DEFAULT_ROOM = "C-301"

private val COMMON_ROOMS = (301..310).map { "C-$it" }

/** One phone reader per room: "C-302" → PHONE-C302. The server allows letters, digits, '-' and '_', at most 40. */
fun deviceIdFor(room: String): String =
    ("PHONE-" + room.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }).take(40)

/** Rooms are the same to the server whatever their case. */
fun sameRoom(a: String, b: String): Boolean = a.trim().equals(b.trim(), ignoreCase = true)

/** deviceId → room, from GET /devices. */
fun deviceRooms(devicesJson: String): Map<String, String> {
    val devices = JSONArray(devicesJson)
    return (0 until devices.length()).map { devices.getJSONObject(it) }
        .associate { it.getString("deviceId") to it.getString("room") }
}

/** The dropdown: the usual C-block rooms, then every other room that has a reader or a session. */
fun roomChoices(known: Collection<String>, current: String): List<String> {
    val choices = COMMON_ROOMS.toMutableList()
    (listOf(current) + known.map { it.trim() }.sorted()).forEach { room ->
        if (deviceIdFor(room) != "PHONE-" && choices.none { sameRoom(it, room) }) choices += room
    }
    return choices
}

/** What choosing a room needs. */
enum class RoomStep { USE_STORED_KEY, REGISTER, NEW_KEY_NEEDED, NAME_TAKEN }

/** @param registeredRoom the room the server has for this room's device, or null when it is not registered */
fun roomStep(room: String, registeredRoom: String?, hasKey: Boolean): RoomStep = when {
    registeredRoom == null -> RoomStep.REGISTER
    !sameRoom(registeredRoom, room) -> RoomStep.NAME_TAKEN
    hasKey -> RoomStep.USE_STORED_KEY
    else -> RoomStep.NEW_KEY_NEEDED
}
