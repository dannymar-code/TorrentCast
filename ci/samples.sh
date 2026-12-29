#!/usr/bin/env bash
# Makes the short videos the emulator tests play.
set -euo pipefail
OUT=app/src/androidTest/assets
mkdir -p "$OUT"
make() {
    local name=$1 size=$2 seconds=$3
    shift 3
    ffmpeg -y -loglevel error -f lavfi -i "testsrc2=s=$size:r=24:d=$seconds" \
        -f lavfi -i "sine=frequency=440:duration=$seconds" "$@" "$OUT/$name"
}
make h264_ac3.mkv 1920x1080 20 -c:v libx264 -preset veryfast -g 72 -c:a ac3 -ac 6
make hevc_dts.mkv 1920x1080 12 -c:v libx265 -preset ultrafast -x265-params log-level=none -pix_fmt yuv420p10le -c:a dca -strict -2 -ac 6
make av1_opus.mkv 1280x720 12 -c:v libsvtav1 -preset 12 -c:a libopus
make plain.mp4 1280x720 12 -c:v libx264 -preset veryfast -g 48 -c:a aac -ac 2
printf '1\n00:00:02,000 --> 00:00:04,000\nHello there\n' > /tmp/hello.srt
ffmpeg -y -loglevel error -i "$OUT/plain.mp4" -i /tmp/hello.srt -c copy -c:s srt "$OUT/subtitled.mkv"
ffmpeg -y -loglevel error -f lavfi -i testsrc2=s=640x480 -frames:v 1 "$OUT/picture.jpg"
# Half an hour, by repeating a minute without encoding it again.
make minute.mkv 1280x720 60 -c:v libx265 -preset ultrafast -x265-params log-level=none:keyint=240 -pix_fmt yuv420p10le -c:a ac3 -b:a 128k
ffmpeg -y -loglevel error -stream_loop 29 -i "$OUT/minute.mkv" -c copy "$OUT/long_hevc.mkv"
rm "$OUT/minute.mkv"
# About 300 KB and 700 KB, like short songs.
ffmpeg -y -loglevel error -f lavfi -i "anoisesrc=d=20:c=pink:a=0.3" -ac 2 -c:a libmp3lame -b:a 128k -metadata title=Song "$OUT/song.mp3"
ffmpeg -y -loglevel error -f lavfi -i "anoisesrc=d=8:c=pink:a=0.3" -ac 1 -c:a flac "$OUT/song.flac"
