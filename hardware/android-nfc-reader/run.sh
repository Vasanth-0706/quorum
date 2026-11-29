#!/bin/sh
# One command for the demo: start Quorum, make the PHONE-C301 reader and its cards work, open the app.
# Safe to run again at any time; it does all of it again after `docker compose down -v`.
# Needs the phone on USB with debugging allowed. Does not load drives, timetables or shortlists.
set -eu
cd "$(dirname "$0")"
API=http://localhost:8084
DEVICE=PHONE-C301
ROOM=C-301
APP=com.quorum.reader
APK=app/build/outputs/apk/debug/app-debug.apk

fail() { echo "run.sh: $*" >&2; exit 1; }
# TEMPORARY auth headers, until Quorum has a real login
director() { curl -sS -H 'X-User-Id: run-sh' -H 'X-User-Role: DIRECTOR' "$@"; }
# 400 = the key is right (the UID is not): a check that records no tap. 401 = wrong key.
key_status() {
  curl -s -o /dev/null -w '%{http_code}' -X POST "$API/checkins/tap" \
    -H "X-Device-Key: $1" -H 'Content-Type: application/json' -d '{"cardUid":"key-check"}'
}

echo "1. Quorum"
docker compose --project-directory ../.. up -d >/dev/null 2>&1 || fail "docker compose up failed: run it in the repo root to see why"
tries=0
until curl -fs "$API/devices" >/dev/null 2>&1; do
  tries=$((tries + 1)); [ $tries -le 90 ] || fail "checkin-service did not answer on $API within 3 minutes"
  sleep 2
done

echo "2. Reader $DEVICE"
key=$(sed -n 's/^deviceKey=//p' reader.properties 2>/dev/null || true)
status=$(key_status "${key:-none.none}")
if [ "$status" = 401 ]; then
  if curl -fsS "$API/devices" | grep -q "\"deviceId\":\"$DEVICE\""; then
    answer=$(director -X POST "$API/devices/$DEVICE/key")
  else
    answer=$(director -X POST "$API/devices" -H 'Content-Type: application/json' \
      -d "{\"deviceId\":\"$DEVICE\",\"room\":\"$ROOM\"}")
  fi
  key=$(printf '%s' "$answer" | sed -n 's/.*"apiKey":"\([^"]*\)".*/\1/p')
  [ -n "$key" ] || fail "no key from the server: $answer"
  (umask 077; echo "deviceKey=$key" > reader.properties)
  status=$(key_status "$key")
  echo "   new key, kept in reader.properties"
fi
[ "$status" = 400 ] || fail "the reader's key is not accepted (HTTP $status; 403 = device switched off)"

echo "3. Cards"
# Cards registered in the app wait in its private storage. Append the new ones to cards.csv, then clear the phone's list.
if [ "$(adb get-state 2>/dev/null || true)" = device ]; then
  pending=$(adb shell "run-as $APP cat files/registered.csv 2>/dev/null" | tr -d '\r' || true)
  if [ -n "$pending" ]; then
    [ -f cards.csv ] || (umask 077; echo "studentId,cardUid" > cards.csv)
    if [ -n "$(tail -c 1 cards.csv)" ]; then echo >> cards.csv; fi
    new=$(printf '%s\n' "$pending" | awk -F, '
      function uid(s) { s = toupper(s); gsub(/[^0-9A-Z]/, "", s); return s }
      FILENAME == "cards.csv" { owner[uid($2)] = uid($1); next }
      $1 !~ /^[0-9]+$/ || length($1) != 10 || $2 !~ /^[0-9A-F]+$/ { print "   skipped a bad line: " $0 > "/dev/stderr"; next }
      uid($2) in owner {
        if (owner[uid($2)] != $1) print "   NOT added, cards.csv has this card for another student: " $0 > "/dev/stderr"
        next
      }
      { owner[uid($2)] = $1; print }' cards.csv -)
    if [ -n "$new" ]; then
      printf '%s\n' "$new" >> cards.csv
      echo "   from the phone, added to cards.csv: $(printf '%s\n' "$new" | wc -l)"
    fi
    adb shell "run-as $APP rm files/registered.csv"
  fi
else
  echo "   no phone: cards registered in the app are not picked up yet"
fi
if [ -f cards.csv ]; then
  answer=$(director -X POST "$API/cards/import" -F file=@cards.csv)
  case "$answer" in *'"imported"'*) echo "   $answer" ;; *) fail "cards.csv: $answer" ;; esac
else
  echo "   no cards.csv (copy cards.example.csv): skipped"
fi

echo "4. Phone"
timeout 20 adb wait-for-device || fail "no phone: plug it in, unlock it and allow USB debugging"
if ! adb shell pm path $APP | grep -q package:; then
  [ -f $APK ] || fail "the app is not installed and not built: ./gradlew assembleDebug"
  adb install -r $APK
fi
adb reverse tcp:8084 tcp:8084 >/dev/null
# The app (debug build) reads its key from its private storage. Rewritten only when the phone's key differs.
old=$(adb shell "run-as $APP cat shared_prefs/reader.xml 2>/dev/null" || true)
new=$(printf '%s' "$old" | KEY=$key python3 -c '
import os, sys, xml.etree.ElementTree as E
text = sys.stdin.read()
root = E.fromstring(text) if text.strip() else E.Element("map")
device = os.environ["KEY"].split(".")[0]
strings = {s.get("name"): s for s in root.findall("string")}
if "key." + device in strings and strings["key." + device].text == os.environ["KEY"]:
    sys.exit()
for name, value in (("key." + device, os.environ["KEY"]), ("room", sys.argv[1]), ("base", sys.argv[2])):
    node = strings.get(name)
    if node is None:
        node = E.SubElement(root, "string", name=name)
    node.text = value
print(E.tostring(root, encoding="unicode"))' "$ROOM" "$API")
if [ -n "$new" ]; then
  adb shell am force-stop $APP
  printf '%s\n' "$new" | adb shell "run-as $APP sh -c 'mkdir -p shared_prefs && cat > shared_prefs/reader.xml'"
  echo "   key sent to the phone, room $ROOM"
fi
adb shell am start -n $APP/.MainActivity >/dev/null
echo "Ready: the phone must show a green \"Connected as $DEVICE\"."
