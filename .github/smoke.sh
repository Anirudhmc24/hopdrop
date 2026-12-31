#!/bin/bash
# Installs the app on an emulator, opens the iPhone flow and loads the page.
say() { echo "::notice title=$1::$(echo "$2" | tr '\n' ' ' | cut -c1-900)"; }
screen() { adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb shell cat /sdcard/u.xml; }
texts() { screen | grep -o 'text="[^"]*"' | sed 's/text="//;s/"$//' | grep . | tr '\n' '|'; }
tap() {
  local b; b=$(screen | tr '>' '\n' | grep -F "text=\"$1" | grep -o 'bounds="[^"]*"' | head -1 | grep -o '[0-9]*' | tr '\n' ' ')
  set -- $b; [ $# -eq 4 ] && adb shell input tap $((($1+$3)/2)) $((($2+$4)/2))
}
adb install -g app/build/outputs/apk/release/app-release.apk
adb shell svc wifi enable; adb logcat -c
adb shell am start -W -n com.hopdrop.app/.ui.MainActivity; sleep 8
say home "$(texts)"
tap "Receive from iPhone"; sleep 2; say after-tap "$(texts)"
sleep 28; say hosting "$(texts)"
tap "It has joined"; sleep 3; T=$(texts); say step2 "$T"
URL=$(echo "$T" | grep -o 'http://[0-9.]*:[0-9]*/[a-z0-9]*' | head -1)
[ -n "$URL" ] && say page "$(adb shell curl -s -m 10 -i "$URL/" | head -c 700)" && sleep 2 && say after-page "$(texts)"
adb shell am force-stop com.hopdrop.app
adb shell am start -W -n com.hopdrop.app/.ui.MainActivity; sleep 5
tap "Receive from Android"; sleep 6; say scanner "$(adb shell dumpsys activity activities | grep -m1 -i resumedActivity) $(texts)"
adb shell input keyevent BACK; sleep 2
tap "Send photos"; sleep 5; say picker "$(texts)"
say p2p-feature "$(adb shell pm list features | grep -i direct)"
say crashes "none-unless-listed: $(adb logcat -d -b crash | tail -12)"
