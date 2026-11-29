#!/bin/sh
# Phone on USB: make its localhost:8084 reach checkin-service on this laptop, then open the reader.
set -e
adb wait-for-device
adb reverse tcp:8084 tcp:8084
adb shell am start -n com.quorum.reader/.MainActivity
