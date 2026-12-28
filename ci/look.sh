. ci/ui.sh
adb install -g app/build/outputs/apk/debug/app-debug.apk; adb install app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell mkdir -p /sdcard/Movies; adb push app/src/androidTest/assets/plain.mp4 "/sdcard/Movies/Harbour Lights.mp4"; adb shell content call --method scan_volume --uri content://media --arg external_primary; sleep 4
for t in castsFromAMagnetLinkWhileItDownloads playsAndJumpsWithMostOfTheFilmStillToCome; do adb shell am instrument -w -e class "$APP.CastingTest#$t" "$APP.test/androidx.test.runner.AndroidJUnitRunner" | tail -15; done
adb logcat -d | grep -E 'TorrentCastTest|TorrentCast *:' | cut -c1-300 | tail -60
shot(){ adb exec-out screencap -p > /tmp/s-$1.png; }
adb shell am force-stop $APP; adb shell am start -W -n $APP/.MainActivity >/dev/null; sleep 5; shot empty
wait_for 'text="On this phone"'; tap 'text="On this phone"'; sleep 2; shot phone
adb pull /sdcard/Android/data/$APP/files shots
cp /tmp/s-*.png shots/; for f in shots/torrent-saved.png shots/s-*.png; do convert "$f" -resize 400x -quality 60 /tmp/x.jpg; echo "IMG $(basename $f) $(base64 -w0 /tmp/x.jpg)"; done
