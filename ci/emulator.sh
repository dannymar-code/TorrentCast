#!/usr/bin/env bash
# Tries the app as a new user would, then runs the on-device tests.
set -uo pipefail
. ci/ui.sh
FILES=/sdcard/Android/data/$APP/files

adb logcat -c
ci/permissions.sh || exit 1

echo "--- videos appear while the app is open"
adb shell mkdir -p /sdcard/Movies
adb push app/src/androidTest/assets/h264_ac3.mkv "/sdcard/Movies/Harbour.Lights.2024.1080p.mkv"
adb push app/src/androidTest/assets/hevc_dts.mkv "/sdcard/Movies/Night Train S01E02.mkv"
adb shell content call --method scan_volume --uri content://media --arg external_primary
wait_for 'Harbour.Lights.2024.1080p' && wait_for 'Night Train S01E02' || exit 1
show_screen

echo "--- a magnet link from another app"
adb shell "am start -a android.intent.action.VIEW -d 'magnet:?xt=urn:btih:tooshort' $APP" > /dev/null
wait_for "isn.t a magnet link" || exit 1
show_screen
adb shell input keyevent BACK
wait_for 'text="Night Train S01E02"' || exit 1

echo "--- opening a video"
tap 'Night Train S01E02'
wait_for 'Choose a TV and play' || exit 1
show_screen

echo "--- choosing a TV"
tap 'Choose a TV and play'
wait_for 'text="Cast to"|permission_allow_button' || exit 1
if grep -q permission_allow_button "$SCREEN.lines"; then
    echo "asked about notifications first"
    tap permission_allow_button
    wait_for 'text="Cast to"' || exit 1
fi
show_screen

echo "--- the version number"
adb shell input keyevent BACK
adb shell input keyevent BACK
wait_for 'content-desc="More"' || exit 1
tap 'content-desc="More"'
wait_for 'text="About TorrentCast"' || exit 1
tap 'text="About TorrentCast"'
wait_for 'text="Version 0' || exit 1
grep -q 'Copy report' "$SCREEN.lines" || { echo "No Copy report button"; exit 1; }
tap 'text="Copy report"'
wait_for 'text="Copied"' || exit 1
show_screen

ci/background.sh | tee "$OUT/background.txt"
background=${PIPESTATUS[0]}

echo "--- on-device tests"
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r "$APP.test/androidx.test.runner.AndroidJUnitRunner" > "$OUT/tests.txt"
grep -vE '^$|STATUS(: (class|current|id|numtests|stream|test)|_CODE)' "$OUT/tests.txt"
adb pull "$FILES" "$OUT/files"

adb logcat -d > "$OUT/logcat.txt"
echo "--- crashes"
grep -E 'AndroidRuntime|RemoteServiceException|ForegroundService|am_crash|Fatal signal|DEBUG   :' "$OUT/logcat.txt" | grep -vE 'VM exiting|Calling main|START com|Using default boot' | tail -45
echo "--- app messages"
grep -E 'FATAL|AndroidRuntime: (FATAL|java|Caused|	at io.github)| [EWI] TorrentCast' "$OUT/logcat.txt" | grep -vE 'TorrentCastTest: [0-9]{2}:' | tail -60
grep -hE 'playing at|magnet link to' "$OUT/logcat.txt" | sed 's/.*TorrentCastTest: //'

echo "--- segments made on the device"
# Android 11 doesn't let adb copy these off, so there may be none.
for file in "$OUT"/files/*.ts; do
    [ -e "$file" ] || continue
    echo "$(basename "$file") $(ffprobe -v error -count_frames -show_entries stream=codec_name,profile,level,width,height,nb_read_frames,channels -of csv=p=0 "$file" 2>/dev/null | sort -u | tr '\n' ' ')"
done

grep -q 'OK (' "$OUT/tests.txt" && [ "$background" = 0 ]
