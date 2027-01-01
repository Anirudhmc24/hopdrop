#!/bin/bash
# Sends a 30 MB file between two emulators, over Wi-Fi Direct and then over a hotspot.
say() { case $1 in *crash) [ -z "$2" ] && return;; esac; printf '## %s
%s
' "$1" "$2" | cut -c1-400 >> /tmp/report; }
flush() { echo "::notice title=$1::$(head -c 14000 /tmp/report | tr '
' '~')"; : > /tmp/report; }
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
  $A shell am start -n com.hopdrop.app/.TestActivity --ez hotspot $2 --ez browse ${3:-false} >/dev/null
  local q=""; for i in $(seq 1 75); do q=$(log "$A" 3 | grep -o 'QR\[hopdrop[^]]*' | { [ $2 = true ] && grep '&hb*$' || cat; } | tail -1 | cut -c4-); [ -n "$q" ] && break; sleep 1; done
  say "$1-host" "$(log "$A")"
  if [ -z "$q" ]; then say "$1-host-system" "$($A logcat -d | grep -iE 'Tethering|IpServer|HopdropTest|AndroidRuntime' | cut -c20-220 | tail -30)"; return; fi
  $B shell "am start -n com.hopdrop.app/.TestActivity --ez browse ${3:-false} --es invite '$q'" >/dev/null
  for i in $(seq 1 60); do
    # Approve Android's own "Connect" prompt when it shows up.
    if [ $2 = true ] || [ $i -gt 22 ]; then
      $B shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; X=$($B shell cat /sdcard/u.xml | tr '>' '\n')
      b=$(echo "$X" | grep -iE 'text="(connect)"' | grep -o 'bounds="[^"]*"' | head -1 | grep -o '[0-9]*' | tr '\n' ' ')
      tapbox $b
    fi
    log "$B" 1 | grep -qE '^(Finished|Failed|Connected got=3/3)' && [ $i -gt 3 ] && break; sleep 1
  done
  say "$1-guest" "$(log "$B" 12)"
  say "$1-guest-screen" "$(echo "$X" | grep -o 'text="[^"]*"' | grep -v '""')"
  if [ -n "$AFTER" ]; then
    sleep 4; say "$1-host-after" "$(log "$A" 6)"
    $B shell am start -n com.hopdrop.app/.ui.MainActivity >/dev/null; sleep 6; say "$1-guest-browse-screen" "$(ui "$B")"
    $B shell input tap 160 560; sleep 2; say "$1-guest-selected" "$(ui "$B" | head -12)"
    $A shell am start -n com.hopdrop.app/.ui.MainActivity >/dev/null; sleep 5; say "$1-host-browse-screen" "$(ui "$A")"
    $B shell am force-stop com.hopdrop.app; sleep 14; say "$1-host-after-guest-killed" "$(log "$A" 2)"
  fi
  say "$1-guest-system" "$($B logcat -d | grep -iE 'WifiP2p|WifiNetworkFactory|p2p_supp' | tail -12 | cut -c20-170)"
  for d in "$A" "$B"; do say "$1-crash" "$($d logcat -d -b crash | tail -8)"; $d shell am force-stop com.hopdrop.app; done
  sleep 5
}
tapbox() { [ $# -eq 4 ] && $B shell input tap $((($1+$3)/2)) $((($2+$4)/2)); }
ui() { $1 shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; $1 shell cat /sdcard/u.xml | grep -oE '(text|content-desc)="[^"]+"' | cut -d'"' -f2; }
AFTER=""
round direct false; flush one-way
nearby() {
  for d in "$A" "$B"; do $d shell am force-stop com.hopdrop.app; $d shell svc bluetooth enable; done; sleep 8
  $A logcat -c; $B logcat -c
  $A shell am start -n com.hopdrop.app/.TestActivity --ez nearby true >/dev/null; sleep 4
  $B shell am start -n com.hopdrop.app/.TestActivity --ez nearby true --ez pick true >/dev/null
  for i in $(seq 1 60); do log "$B" 1 | grep -qE '^(Failed|Connected got=3/3)' && break; sleep 2; done; sleep 4
  say nearby-host "$(log "$A" 22)"; say nearby-guest "$(log "$B" 22)"
  say nearby-bt "$($B logcat -d | grep -iE 'BtGatt|BluetoothGatt|BluetoothLe|AndroidRuntime' | cut -c20-200 | tail -12)"
  for d in "$A" "$B"; do say nearby-crash "$($d logcat -d -b crash | tail -12)"; $d shell am force-stop com.hopdrop.app; done; sleep 4
  $A shell am start -n com.hopdrop.app/.ui.MainActivity >/dev/null; sleep 6; say home-screen "$(ui "$A")"
  b=$($A shell cat /sdcard/u.xml | tr '>' '\n' | grep 'Connect a nearby' | grep -o 'bounds="[^"]*"' | grep -o '[0-9]*' | tr '\n' ' '); set -- $b
  $A shell input tap $((($1+$3)/2)) $((($2+$4)/2)); sleep 5; say nearby-screen "$(ui "$A")"
  say nearby-screen-crash "$($A logcat -d -b crash | tail -12)"
}
nearby; flush nearby
for m in false true; do
  AFTER=yes; round browse-$([ $m = true ] && echo hotspot || echo direct) $m true; flush browse-$m
done
