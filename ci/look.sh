. ci/ui.sh; adb shell settings put global hide_error_dialogs 1
adb install -g app/build/outputs/apk/debug/app-debug.apk; adb install app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell mkdir -p /sdcard/Movies; adb push app/src/androidTest/assets/plain.mp4 "/sdcard/Movies/Harbour Lights.mp4"; adb shell content call --method scan_volume --uri content://media --arg external_primary; sleep 4
for i in $(seq 60); do adb shell dumpsys connectivity | grep -q "WIFI CONNECTED" && break; sleep 2; done; sleep 5
for t in downloadsAnyKindOfFile downloadsOtherFilesBesideAVideoAndWarnsAboutPrograms pausesAndCancelsSeveralFilesTogether understandsDownloadsFromOlderVersions downloadsAVideoToKeep usesMobileDataOnlyWhenAllowed; do adb shell am instrument -w -e class "$APP.CastingTest#$t" "$APP.test/androidx.test.runner.AndroidJUnitRunner" | tail -25; done
adb logcat -d -s TorrentCastTest TorrentCast AndroidRuntime | cut -c1-300 | tail -120
adb pull /sdcard/Android/data/$APP/files shots
rm -f /tmp/x.jpg; for f in shots/series-{files,filesticked,filessaving,downloads,album,menu,delete,otherfiles,mixed,warning,paused}.png; do [ -e "$f" ] || continue; convert "$f" -resize 400x -quality 60 /tmp/x.jpg; echo "IMG $(basename $f) $(base64 -w0 /tmp/x.jpg)"; done
