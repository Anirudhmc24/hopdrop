#!/bin/bash
# Sends a 30 MB file between two emulators, over Wi-Fi Direct and then over a hotspot.
say() { echo "::notice title=$1::$(echo "$2" | tr '\n' '~' | cut -c1-1500)"; }
A="adb -s emulator-5554"; B="adb -s emulator-5556"; APK=app/build/outputs/apk/debug/app-debug.apk
$ANDROID_HOME/emulator/emulator -avd test -port 5556 -no-window -gpu swiftshader_indirect -no-snapshot -noaudio -no-boot-anim -read-only >/tmp/second.log 2>&1 &
timeout 300 $B wait-for-device
for i in $(seq 1 100); do [ "$($B shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break; sleep 3; done
sleep 20; say devices "$(adb devices)"
for d in "$A" "$B"; do $d install -g $APK; $d shell svc wifi enable; $d shell cmd location set-location-enabled true; done
sleep 8
log() { $1 logcat -d -s HopdropTest:I | grep HopdropTest | sed 's/.*HopdropTest: //' | tail -${2:-8}; }
round() {
  $A shell am force-stop com.hopdrop.app; $B shell am force-stop com.hopdrop.app; sleep 2
  $A logcat -c; $B logcat -c
  $A shell am start -n com.hopdrop.app/.TestActivity --ez hotspot $2 >/dev/null
  local q=""; for i in $(seq 1 40); do q=$(log "$A" 3 | grep -o 'QR\[hopdrop[^]]*' | tail -1 | cut -c4-); [ -n "$q" ] && break; sleep 1; done
  say "$1-host" "$(log "$A")"
  if [ -z "$q" ]; then say "$1-host-system" "$($A logcat -d | grep -iE 'hopdrop|LocalOnly|SoftAp|WifiP2p|AndroidRuntime' | tail -14)"; return; fi
  $B shell "am start -n com.hopdrop.app/.TestActivity --es invite '$q'" >/dev/null
  for i in $(seq 1 60); do
    # Approve Android's own "Connect" prompt when it shows up.
    if [ $2 = true ] || [ $i -gt 22 ]; then
      $B shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; X=$($B shell cat /sdcard/u.xml | tr '>' '\n')
      b=$(echo "$X" | grep -iE 'text="(connect)"' | grep -o 'bounds="[^"]*"' | head -1 | grep -o '[0-9]*' | tr '\n' ' ')
      set -- "$1" "$2" $b; [ $# -eq 6 ] && $B shell input tap $((($3+$5)/2)) $((($4+$6)/2))
      set -- "$1" "$2"
    fi
    log "$B" 1 | grep -qE '^(Finished|Failed)' && break; sleep 1
  done
  say "$1-guest" "$(log "$B" 12)"
  say "$1-guest-screen" "$(echo "$X" | grep -o 'text="[^"]*"' | grep -v '""')"
  say "$1-guest-system" "$($B logcat -d | grep -iE 'WifiP2p|WifiNetworkFactory|p2p_supp' | tail -12 | cut -c20-170)"
  for d in "$A" "$B"; do say "$1-crash" "$($d logcat -d -b crash | tail -8)"; $d shell am force-stop com.hopdrop.app; done
  sleep 5
}
round direct false
round hotspot true
