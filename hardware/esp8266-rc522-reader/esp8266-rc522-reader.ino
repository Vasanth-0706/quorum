/*
 * Quorum RFID reader: ESP8266 (NodeMCU) + MFRC522 (RC522) over SPI.
 * Same behaviour and HTTP contract as ../esp32-rc522-reader, other pins and libraries.
 *
 * Reads a card UID (4 or 7 bytes) as upper-case hex and sends it to checkin-service:
 *   POST SERVER_URL/checkins/tap   X-Device-Key: DEVICE_KEY   {"cardUid":"04A31B2C"}
 *
 *   200 (MARKED / ALREADY_MARKED)          -> on-board LED blinks
 *   404 (UNKNOWN_CARD) / 409 (no session)  -> Serial only
 *   other HTTP status (401, 403, 400, 5xx) -> Serial only
 *   network error                          -> retried up to 3 times, then Serial only
 *
 * The same card is ignored for 3 s after a read. Every step is printed to Serial at 115200 baud.
 * Wiring and setup: README.md next to this file. Settings: secrets.h (copy secrets.example.h).
 */

#include <SPI.h>
#include <MFRC522.h>
#include <ESP8266WiFi.h>
#include <ESP8266HTTPClient.h>

#if __has_include("secrets.h")
#include "secrets.h"
#else
#error "secrets.h is missing: copy secrets.example.h to secrets.h and fill in Wi-Fi, SERVER_URL and DEVICE_KEY"
#endif

// ---- pins (see README wiring table); SCK=D5, MISO=D6, MOSI=D7 are the fixed hardware SPI pins ----
static const uint8_t PIN_SS = 4;    // D2, RC522 SDA/SS
static const uint8_t PIN_RST = 5;   // D1
static const uint8_t PIN_LED = 2;   // on-board LED (D4), LOW = on

// ---- behaviour ----
static const unsigned long SAME_CARD_IGNORE_MS = 3000;
static const int NETWORK_RETRIES = 3;           // after the first attempt
static const unsigned long RETRY_DELAY_MS = 400;
static const uint16_t HTTP_CONNECT_TIMEOUT_MS = 2000;
static const uint16_t HTTP_TIMEOUT_MS = 3000;
static const unsigned long WIFI_CONNECT_TIMEOUT_MS = 15000;

MFRC522 rfid(PIN_SS, PIN_RST);

String lastUid = "";
unsigned long lastReadAt = 0;

/**
 * ESP8266HTTPClient has one timeout for connecting and reading. This client connects with its own.
 * HTTPClient works on a clone() of the client it is given, so clone() must keep this type.
 */
class ReaderClient : public WiFiClient {
public:
  using WiFiClient::connect;

  std::unique_ptr<WiFiClient> clone() const override {
    return std::unique_ptr<WiFiClient>(new ReaderClient(*this));
  }

  int connect(IPAddress ip, uint16_t port) override {
    setTimeout(HTTP_CONNECT_TIMEOUT_MS);
    int connected = WiFiClient::connect(ip, port);
    setTimeout(HTTP_TIMEOUT_MS);
    return connected;
  }

  int connect(const char *host, uint16_t port) override {
    IPAddress ip;
    return WiFi.hostByName(host, ip, HTTP_CONNECT_TIMEOUT_MS) ? connect(ip, port) : 0;
  }
};

// ---------- LED ----------

void signalOk() {
  digitalWrite(PIN_LED, LOW);
  delay(500);
  digitalWrite(PIN_LED, HIGH);
}

// ---------- Wi-Fi ----------

bool connectWifi() {
  if (WiFi.status() == WL_CONNECTED) {
    return true;
  }
  Serial.printf("[wifi] connecting to \"%s\" ...\n", WIFI_SSID);
  WiFi.persistent(false);  // do not write the credentials to flash on every connect
  WiFi.mode(WIFI_STA);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  unsigned long started = millis();
  while (WiFi.status() != WL_CONNECTED && millis() - started < WIFI_CONNECT_TIMEOUT_MS) {
    delay(250);
    Serial.print('.');
  }
  Serial.println();
  if (WiFi.status() != WL_CONNECTED) {
    Serial.printf("[wifi] NOT connected (status %d). Check SSID/password; the ESP8266 needs 2.4 GHz.\n", (int)WiFi.status());
    return false;
  }
  Serial.printf("[wifi] connected, IP %s, signal %d dBm\n", WiFi.localIP().toString().c_str(), (int)WiFi.RSSI());
  return true;
}

// ---------- card ----------

String uidHex(const MFRC522::Uid &uid) {
  String hex = "";
  char part[3];
  for (byte i = 0; i < uid.size; i++) {
    snprintf(part, sizeof(part), "%02X", uid.uidByte[i]);
    hex += part;
  }
  return hex;
}

// ---------- server ----------

String tapUrl() {
  String base = SERVER_URL;
  while (base.endsWith("/")) {
    base.remove(base.length() - 1);
  }
  return base + "/checkins/tap";
}

/** One POST. Returns the HTTP status, or a negative HTTPClient error code on a network error. */
int postTap(const String &uid, String &responseBody) {
  ReaderClient client;
  HTTPClient http;
  http.setReuse(false);
  http.setTimeout(HTTP_TIMEOUT_MS);
  if (!http.begin(client, tapUrl())) {
    responseBody = "bad SERVER_URL";
    return HTTPC_ERROR_CONNECTION_FAILED;
  }
  http.addHeader("Content-Type", "application/json");
  http.addHeader("X-Device-Key", DEVICE_KEY);
  String body = "{\"cardUid\":\"" + uid + "\"}";
  unsigned long started = millis();
  int status = http.POST(body);
  unsigned long took = millis() - started;
  if (status > 0) {
    responseBody = http.getString();
    Serial.printf("[http] %d in %lu ms: %s\n", status, took, responseBody.c_str());
  } else {
    responseBody = HTTPClient::errorToString(status);
    Serial.printf("[http] network error %d (%s) after %lu ms\n", status, responseBody.c_str(), took);
  }
  http.end();
  return status;
}

void sendTap(const String &uid) {
  String response;
  int status = -1;
  for (int attempt = 0; attempt <= NETWORK_RETRIES; attempt++) {
    if (attempt > 0) {
      Serial.printf("[http] retry %d of %d\n", attempt, NETWORK_RETRIES);
      delay(RETRY_DELAY_MS);
    }
    if (!connectWifi()) {
      status = -1;
      continue;
    }
    Serial.printf("[http] POST %s {\"cardUid\":\"%s\"}\n", tapUrl().c_str(), uid.c_str());
    status = postTap(uid, response);
    if (status > 0) {
      break;  // the server answered; only network errors are retried
    }
  }

  if (status == 200) {
    Serial.println(response.indexOf("ALREADY_MARKED") >= 0 ? "[tap] already marked" : "[tap] marked present");
    signalOk();
  } else if (status == 404 || status == 409) {
    Serial.println(status == 404 ? "[tap] unknown card: enrol it from GET /cards/unknown-taps"
                                 : "[tap] rejected: no running session in this room (or it is cancelled)");
  } else if (status > 0) {
    Serial.printf("[tap] server refused with %d (401/403 = check DEVICE_KEY or device inactive)\n", status);
  } else {
    Serial.println("[tap] FAILED: server not reachable after retries. Check SERVER_URL, laptop IP and firewall.");
  }
}

// ---------- Arduino ----------

void setup() {
  Serial.begin(115200);
  delay(200);
  Serial.println();
  Serial.println("=== Quorum RFID reader (ESP8266 + RC522) ===");

  pinMode(PIN_LED, OUTPUT);
  digitalWrite(PIN_LED, HIGH);

  SPI.begin();
  rfid.PCD_Init();
  delay(50);
  byte version = rfid.PCD_ReadRegister(MFRC522::VersionReg);
  Serial.printf("[rc522] firmware version 0x%02X%s\n", version,
                (version == 0x00 || version == 0xFF) ? "  <-- no answer: check wiring and 3.3 V" : "");

  connectWifi();
  Serial.printf("[ready] server %s\n", tapUrl().c_str());
  Serial.println("[ready] hold a card to the reader");
}

void loop() {
  if (!rfid.PICC_IsNewCardPresent() || !rfid.PICC_ReadCardSerial()) {
    delay(50);
    return;
  }

  String uid = uidHex(rfid.uid);
  rfid.PICC_HaltA();
  rfid.PCD_StopCrypto1();

  unsigned long now = millis();
  if (uid == lastUid && now - lastReadAt < SAME_CARD_IGNORE_MS) {
    Serial.printf("[card] %s again within 3 s, ignored\n", uid.c_str());
    return;
  }
  lastUid = uid;
  lastReadAt = now;

  Serial.printf("[card] UID %s (%d bytes)\n", uid.c_str(), rfid.uid.size);
  sendTap(uid);
}
