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
| 401 / 403 | red READER REFUSED (wrong key or device switched off) | long alert |
| other status | red SERVER ERROR | long alert |
| no answer after 3 retries | red NOT CONNECTED | long alert |

**NOT SHORTLISTED does not block the mark.** checkin-service marks every enrolled student present; it does
not check the shortlist. After a 200 the app reads `GET /sessions/{id}/attendance-sheet` for the name and
the `onShortlist` flag. The screen says that the tap was recorded. When the round has no shortlist at all,
or the sheet cannot be read, the app shows MARKED. The name is left out when Quorum does not know it.

The header shows the room and whether the server answers (checked every 5 s). The same card is ignored for
3 s. Timeouts: 2 s to connect, 3 s for the response. Settings changes the server address
(default `http://localhost:8084`).

## Setup

Needs JDK 17 and an Android SDK with `platforms;android-36` and `build-tools;36.0.0`; a phone with NFC on
Android 7 or newer, NFC on, USB debugging on and allowed (`adb devices` must say `device`).

```bash
# 1. Register the reader (DIRECTOR only, TEMPORARY headers, see the checkin-service README). The key is shown once.
curl -s -X POST http://localhost:8084/devices \
  -H 'X-User-Id: dir-1' -H 'X-User-Role: DIRECTOR' -H 'Content-Type: application/json' \
  -d '{"deviceId":"PHONE-C301","room":"C-301"}'

# 2. The key and the SDK path: both files are git-ignored
cp reader.properties.example reader.properties      # paste the apiKey
echo "sdk.dir=$HOME/Android/Sdk" > local.properties

# 3. Test, build, install
./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk

# 4. Every time the cable is plugged in: adb reverse + open the app
./run.sh
```

The key is compiled into the APK: do not share the APK. A lost key is replaced with
`POST /devices/PHONE-C301/key`; then rebuild.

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
| "this reader is not registered" | register the device, or the APK was built without its key |
| nothing happens on a tap | NFC off, or a 125 kHz card: phones read 13.56 MHz only |
| the UID changes on every tap | the card uses a random UID and cannot be enrolled |
| no beep | media volume is at zero; the phone still vibrates |
| `adb devices` says `unauthorized` | unlock the phone and allow the prompt; else `adb kill-server` and replug |
