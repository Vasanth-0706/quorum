# ESP8266 + RC522 RFID reader

The same reader as [`../esp32-rc522-reader`](../esp32-rc522-reader/README.md) for an ESP8266 NodeMCU:
it posts a card UID to checkin-service (`POST /checkins/tap` with `X-Device-Key`) and shows the answer.
Behaviour, HTTP contract and Serial output are the same; pins, libraries and feedback differ.

| Answer | Meaning | Reader |
|---|---|---|
| 200 `MARKED` / `ALREADY_MARKED` | present (now or earlier) | on-board LED lights for 0.5 s |
| 404 `UNKNOWN_CARD` | card not enrolled; listed in `GET /cards/unknown-taps` | Serial only |
| 409 `NO_ACTIVE_SESSION` / `SESSION_CANCELLED` | nothing to check in to in this room now | Serial only |
| 401 / 403 / 400 / 5xx | wrong or inactive key, bad request, server error | Serial only |
| no answer | network error, retried up to 3 times | Serial only |

The same card is ignored for 3 s after a read. Timeouts: 2 s to connect, 3 s for the response.

## Wiring (NodeMCU)

| RC522 pin | NodeMCU pin | GPIO |
|---|---|---|
| SDA / SS | D2 | 4 |
| SCK | D5 | 14 |
| MISO | D6 | 12 |
| MOSI | D7 | 13 |
| RST | D1 | 5 |
| 3.3V | 3V3 | **never VIN (5 V)**: the RC522 is a 3.3 V part |
| GND | GND | |
| IRQ | not connected | |

Feedback is the on-board LED on GPIO 2 (D4, active LOW). No external LEDs or buzzer.
Do not use the ESP32 wiring: GPIO 18, 19, 22 and 23 do not exist on the ESP8266.

## Libraries

- Board core **esp8266 by ESP8266 Community** (built with 3.1.2), index
  `https://arduino.esp8266.com/stable/package_esp8266com_index.json`
- **MFRC522 by GithubCommunity** (the `miguelbalboa/rfid` library, built with 1.4.12)
- `ESP8266WiFi`, `ESP8266HTTPClient` and `SPI` come with the core

## Upload

On Linux you must be in the `dialout` group (`sudo usermod -aG dialout $USER`, then log in again).
Use a data cable; with a charge-only one no port appears.

```bash
arduino-cli config add board_manager.additional_urls https://arduino.esp8266.com/stable/package_esp8266com_index.json
arduino-cli core update-index
arduino-cli core install esp8266:esp8266
arduino-cli lib install MFRC522

cp secrets.example.h secrets.h     # git-ignored: Wi-Fi (2.4 GHz), SERVER_URL, DEVICE_KEY

arduino-cli board list             # usually /dev/ttyUSB0
arduino-cli compile --fqbn esp8266:esp8266:nodemcuv2 .
arduino-cli upload  --fqbn esp8266:esp8266:nodemcuv2 -p /dev/ttyUSB0 .
arduino-cli monitor -p /dev/ttyUSB0 -c baudrate=115200
```

If the upload hangs on `Connecting....`, hold **FLASH**, press and release **RST**, then release FLASH.

Expected after a reset (the ESP8266 first prints a line of garbage at another baud rate):

```
=== Quorum RFID reader (ESP8266 + RC522) ===
[rc522] firmware version 0x92
[wifi] connecting to "my-hotspot" ...
....
[wifi] connected, IP 192.168.43.88, signal -48 dBm
[ready] server http://192.168.43.17:8084/checkins/tap
[ready] hold a card to the reader
```

`0x00` or `0xFF` means the RC522 does not answer: check MISO (D6) and MOSI (D7) first, then SDA, SCK,
RST, 3V3 and GND.

## Device key, cards, sessions

Registering the reader, finding the laptop IP, enrolling a card, testing with curl and the status codes
are the same as for the ESP32: see
[Register the device and enrol a card](../esp32-rc522-reader/README.md#register-the-device-and-enrol-a-card)
and [Troubleshooting](../esp32-rc522-reader/README.md#troubleshooting). Those endpoints use the
TEMPORARY `X-User-Id` / `X-User-Role` headers (see the checkin-service README). The reader's room must
be the session's room.
