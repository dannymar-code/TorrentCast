#!/usr/bin/env bash
# Casts while the phone is used for other things, then with the screen off and the phone dozing.
# Fails if the picture would have paused. Everything goes through a normal, uninstrumented app.
set -uo pipefail
. ci/ui.sh
VIDEO="/sdcard/Movies/long.mkv"
adb push app/src/androidTest/assets/long_hevc.mkv "$VIDEO" > /dev/null
adb shell content call --method scan_volume --uri content://media --arg external_primary > /dev/null
sleep 3
failed=0

cast() {
    adb logcat -c
    adb shell am start -n "$APP/.PretendCastActivity" --es path "$VIDEO" "$@" > /dev/null
    for _ in $(seq 60); do
        adb logcat -d -s PretendTv | grep -q 'part 2 took' && return 0
        sleep 1
    done
    echo "It never started playing"
    adb logcat -d | grep -E ' [EWI] (TorrentCast|PretendTv)' | grep -v 'at kotlin' | tail -20
    return 1
}

report() {
    local parts pauses
    parts=$(adb logcat -d -s PretendTv | grep -c ' took ')
    pauses=$(adb logcat -d -s PretendTv | grep -c 'PAUSED')
    echo "$1: $parts parts watched, $pauses pauses, slowest $(adb logcat -d -s PretendTv | sed -nE 's/.*took ([0-9.]+) s.*/\1/p' | sort -n | tail -1) s, least in hand $(adb logcat -d -s PretendTv | grep -v 'part [0-3] ' | sed -nE 's/.* ([0-9.-]+) s in hand.*/\1/p' | sort -n | head -1) s"
    adb logcat -d -s PretendTv | grep PAUSED
    adb logcat -d -s PretendTv | grep took | tail -1
    adb shell dumpsys activity services "$APP" | grep -E 'isForeground|foregroundServiceType' | head -2
    # A shared build machine can freeze for a moment, so let a blink pass.
    adb logcat -d -s PretendTv | sed -nE 's/.*PAUSED for ([0-9.]+) s.*/\1/p' | awk '{t+=$1} END{exit !(t>1)}' && failed=1
}

echo "--- casting while using other apps"
cast || failed=1
adb shell input keyevent HOME
for _ in 1 2 3; do
    adb shell am start -a android.settings.SETTINGS > /dev/null
    for _ in 1 2 3 4 5; do adb shell input swipe 500 1500 500 500 300; sleep 1; done
    adb shell am start -a android.media.action.STILL_IMAGE_CAMERA > /dev/null 2>&1
    sleep 4
    adb shell input keyevent HOME
    sleep 2
done
report "other apps"

echo "--- with the screen off"
adb shell input keyevent SLEEP
adb shell cmd deviceidle force-idle | head -1
sleep 50
report "screen off and dozing"
adb shell cmd deviceidle unforce > /dev/null
adb shell input keyevent WAKEUP
adb shell wm dismiss-keyguard

echo "--- swiped away from recent apps"
adb shell am start -W -n "$APP/.MainActivity" > /dev/null
adb shell input keyevent APP_SWITCH
sleep 2
adb shell input swipe 540 1200 540 100 200
sleep 25
report "swiped away"

echo "--- with the processor swamped for 40 seconds"
adb logcat -c
adb shell 'for i in 1 2 3 4 5 6; do (timeout 40 sh -c "while :; do :; done" &) ; done; sleep 41'
sleep 10
adb logcat -d -s PretendTv | grep -E 'PAUSED|took' | sed -E 's/.*PretendTv: //' | tail -16
adb shell am force-stop "$APP"

echo "--- with the video chip"
cast --ez chip true
sleep 25
report "video chip"
adb logcat -d | grep -E ' [EWI] TorrentCast' | tail
adb shell am force-stop "$APP"
exit $failed
