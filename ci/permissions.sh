#!/usr/bin/env bash
# Opens a freshly installed app and answers "Allow" by tapping the real button,
# to prove the question appears only when asked for, and then goes away.
set -uo pipefail
. ci/ui.sh
ALLOW='permission_allow_all_button|permission_allow_button'

adb uninstall "$APP" > /dev/null 2>&1
adb install app/build/outputs/apk/debug/app-debug.apk
adb shell am start -W -n "$APP/.MainActivity" > /dev/null

wait_for 'text="Paste"' || exit 1
show_screen
tap 'text="Downloads"'
wait_for 'Nothing here yet' || exit 1
show_screen
tap 'text="On this phone"'
wait_for 'text="Allow access"' || exit 1
tap 'text="Allow access"'
wait_for "$ALLOW" || exit 1
echo "--- the question"
show_screen
tap "$ALLOW"
wait_for 'text="(Search videos|No videos found[^"]*)"' 10 || { echo "The question never went away"; exit 1; }
echo "It went away"
adb shell dumpsys package "$APP" | grep -E 'READ_MEDIA|READ_EXTERNAL|POST_NOTIF' | grep granted
