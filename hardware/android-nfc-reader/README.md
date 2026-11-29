# Quorum Reader (Android)

An Android phone as the card reader of one room. It reads a card with the phone's NFC and posts the UID
to checkin-service exactly as the [ESP8266](../esp8266-rc522-reader/README.md) and
[ESP32](../esp32-rc522-reader/README.md) readers do:

    POST <server>/checkins/tap    X-Device-Key: <key>    {"cardUid":"04A31B2C"}

The UID is upper-case hex without separators. The device ID (`PHONE-C301`) is the part of the key before
the `.`; the body carries only the UID. The phone reaches the laptop through USB (`adb reverse`), so no
Wi-Fi is needed.

## Screens

| Answer | Screen | Feedback |
|---|---|---|
| 200 `MARKED` | green MARKED: name, student ID, time | one beep |
| 200 `ALREADY_MARKED` | blue ALREADY MARKED: time of the earlier mark | one beep |
| 200, but the student is not on the round's shortlist | amber NOT SHORTLISTED | two beeps |
| 409 `NO_ACTIVE_SESSION` / `SESSION_CANCELLED` | amber NO ACTIVE SESSION / SESSION CANCELLED | two beeps |
| 404 `UNKNOWN_CARD` | red UNKNOWN CARD; enrol the UID shown at the bottom | two beeps |
| 400 `INVALID_CARD_UID` | red UNSUPPORTED CARD (UID is not 4, 7 or 10 bytes) | long alert |
| 401 `INVALID_DEVICE_KEY` / 403 `DEVICE_INACTIVE` | red READER REFUSED (wrong key or device switched off) | long alert |
| other status | red SERVER ERROR | long alert |
| no answer after 3 retries | red NOT CONNECTED | long alert |

**NOT SHORTLISTED does not block the mark.** checkin-service marks every enrolled student present; it does
not check the shortlist. After a 200 the app reads `GET /sessions/{id}/attendance-sheet` for the name and
the `onShortlist` flag. The screen says that the tap was recorded. When the round has no shortlist at all,
or the sheet cannot be read, the app shows MARKED. The name is left out when Quorum does not know it.

The screen shows the room, and the header whether the server answers (checked every 5 s). The same card is
ignored for 3 s. Timeouts: 2 s to connect, 3 s for the response.

## Settings: room and server

- **Room** (default C-301): C-301 to C-310 plus every room that has a reader or a session. Save uses one
  device per room (`PHONE-C301`, `PHONE-C302`, ...). A room without one is registered with `POST /devices`,
  and its key is kept in the app's private storage. If that fails, the room does not change.
- **New key** gets a new key for the chosen room (`POST /devices/{id}/key`): when the device is registered but
  this phone has no key for it (app reinstalled), or READER REFUSED. The old key stops working at once.
- **Server address** (default `http://localhost:8084`).

TEMPORARY: registering sends `X-User-Role: DIRECTOR`, so whoever holds the phone can register readers. This
goes away with proper login, like the other temporary headers (see the checkin-service README).

## Setup

Needs JDK 17 and an Android SDK with `platforms;android-36` and `build-tools;36.0.0`, Docker, `curl` and `python3`; a phone with NFC on
Android 7 or newer, NFC on, USB debugging on and allowed (`adb devices` must say `device`).

```bash
# 1. The SDK path and your cards: both files are git-ignored
echo "sdk.dir=$HOME/Android/Sdk" > local.properties
cp cards.example.csv cards.csv                       # one studentId,cardUid line per card

# 2. Test and build
./gradlew testDebugUnitTest assembleDebug

# 3. Everything else
./run.sh
```

## run.sh: one command, also after `docker compose down -v`

1. `docker compose up -d`, and waits for checkin-service.
2. Makes the `PHONE-C301` key work: keeps the one in `reader.properties` if the server accepts it, else
   registers the device (or gets a new key when it is registered) and saves the key there.
3. Enrols every card of `cards.csv` (`POST /cards/import`; already enrolled cards stay as they are).
4. Installs the app if it is missing, sets `adb reverse`, sends a changed key to the phone and opens the app.

Safe to repeat. It stops with a message at the first problem. It does not load drives, timetables or
shortlists. A new key also sets the app back to room C-301; other rooms are registered again by choosing
them in Settings. The key reaches the phone with `adb shell run-as`, which works for the debug build only.
It registers with the TEMPORARY `X-User-Role: DIRECTOR` header.

The key in `reader.properties` at build time is compiled into the APK: do not share the APK.

## Manual test

```bash
H='Content-Type: application/json'; U='X-User-Id: coord-1'; R='X-User-Role: COORDINATOR'
# tap a new card -> UNKNOWN CARD. Enrol it (made-up 10-digit ID):
curl -s -X POST localhost:8084/cards -H "$H" -H "$U" -H "$R" -d '{"studentId":"9900000001","cardUid":"A1B2C3D4"}'
# tap -> NO ACTIVE SESSION. Create a session that is running now (round 1 as an example):
curl -s -X POST localhost:8081/rounds/1/sessions -H "$H" -H "$U" -H "$R" \
  -d "{\"date\":\"$(date +%F)\",\"startTime\":\"$(date -d '-5 min' +%H:%M:00)\",\"endTime\":\"23:00:00\",\"room\":\"C-301\"}"
# tap -> MARKED. Wait 4 s, tap -> ALREADY MARKED.
```

If two sessions run in one room at the same time, the one that started first takes the tap.

## Troubleshooting

| Symptom | Fix |
|---|---|
| "Server not reachable" / NOT CONNECTED | cable unplugged or phone restarted: `./run.sh`; is checkin-service up on 8084? |
| "... is not registered" / No device key | Settings, choose the room, Save (or New key) |
| nothing happens on a tap | NFC off, or a 125 kHz card: phones read 13.56 MHz only |
| the UID changes on every tap | the card uses a random UID and cannot be enrolled |
| no beep | media volume is at zero; the phone still vibrates |
| `adb devices` says `unauthorized` | unlock the phone and allow the prompt; else `adb kill-server` and replug |
