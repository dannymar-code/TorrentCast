# Helpers for finding and tapping things on the emulator's screen. Meant to be sourced.
APP=io.github.dannymarcode.torrentcast
OUT=build/emulator
SCREEN=$OUT/screen.xml
mkdir -p "$OUT"

read_screen() {
    rm -f "$SCREEN"
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1
    adb pull /sdcard/ui.xml "$SCREEN" > /dev/null 2>&1
    # One element per line.
    [ -f "$SCREEN" ] && tr '>' '\n' < "$SCREEN" > "$SCREEN.lines" || : > "$SCREEN.lines"
}

show_screen() {
    sed -nE 's/.*(text|content-desc)="([^"]+)".*bounds="([^"]*)".*/  \3 \2/p' "$SCREEN.lines" | sort -u
}

# Waits until something matching the pattern is on screen, for slow emulators.
wait_for() {
    local pattern=$1 tries=${2:-30}
    for _ in $(seq "$tries"); do
        read_screen
        # The emulator's own apps sometimes freeze while it starts up. TorrentCast freezing is another matter.
        if grep -q "isn.*t responding" "$SCREEN.lines"; then
            if grep -q "TorrentCast isn.*t responding" "$SCREEN.lines"; then
                echo "TORRENTCAST FROZE"
                return 1
            fi
            tap 'text="Wait"'
            sleep 2
            continue
        fi
        grep -qE "$pattern" "$SCREEN.lines" && return 0
        sleep 2
    done
    echo "GAVE UP WAITING FOR: $pattern. On screen:"
    show_screen
    echo "Running: $(adb shell pidof "$APP" || echo "no, the app has stopped")"
    adb logcat -d | grep -E 'FATAL|ANR in|AndroidRuntime: ' | tail -30
    return 1
}

# Taps the first match on the screen last read.
tap() {
    local a b c d
    read -r a b c d < <(grep -E "$1" "$SCREEN.lines" | head -1 |
        sed -E 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\1 \2 \3 \4/')
    adb shell input tap $(((a + c) / 2)) $(((b + d) / 2))
}
