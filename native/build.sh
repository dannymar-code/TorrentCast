#!/usr/bin/env bash
# Builds the native programs TorrentCast ships, from official sources, for one Android ABI.
# The torrent client comes ready-made from libtorrent4j instead.
#   ANDROID_NDK_HOME=... native/build.sh arm64-v8a
# Results go to app/src/main/jniLibs/<abi>. They are programs, not libraries, but
# Android only installs executables that are named lib*.so.
set -euo pipefail

FFMPEG_TAG=n7.1.2
DAV1D_TAG=1.5.1
X264_BRANCH=stable
API=28

ABI=$1
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=${WORK:-$ROOT/build/native}/$ABI
PREFIX=$WORK/prefix
TOOLS=$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin
JOBS=$(nproc)

case $ABI in
    arm64-v8a)   TRIPLE=aarch64-linux-android;    FF_ARCH=aarch64; FF_CPU=armv8-a; FAMILY=aarch64; CPU=armv8-a ;;
    armeabi-v7a) TRIPLE=armv7a-linux-androideabi; FF_ARCH=arm;     FF_CPU=armv7-a; FAMILY=arm;     CPU=armv7-a ;;
    x86_64)      TRIPLE=x86_64-linux-android;     FF_ARCH=x86_64;  FF_CPU=x86-64;  FAMILY=x86_64;  CPU=x86-64 ;;
    *) echo "unknown ABI: $ABI" >&2; exit 2 ;;
esac

CC=$TOOLS/$TRIPLE$API-clang
CXX=$CC++
# 16 KB alignment is required by newer phones and harmless on older ones.
LDFLAGS="-Wl,-z,max-page-size=16384"

mkdir -p "$WORK"
cd "$WORK"
export PKG_CONFIG_LIBDIR=$PREFIX/lib/pkgconfig

[ -d x264 ] || git clone --quiet --depth 1 --branch $X264_BRANCH https://code.videolan.org/videolan/x264.git
[ -d dav1d ] || git clone --quiet --depth 1 --branch $DAV1D_TAG https://code.videolan.org/videolan/dav1d.git
[ -d ffmpeg ] || git clone --quiet --depth 1 --branch $FFMPEG_TAG https://github.com/FFmpeg/FFmpeg.git ffmpeg
git -C ffmpeg checkout --quiet .
for patch in "$ROOT"/native/patches/*.patch; do git -C ffmpeg apply "$patch"; done
for source in x264 dav1d ffmpeg; do echo "$source $(git -C $source rev-parse HEAD)"; done

echo "== x264"
(
    cd x264
    if [ "$ABI" = x86_64 ]; then export AS=nasm; else export AS=$CC; fi
    CC=$CC ./configure --prefix="$PREFIX" --host=${TRIPLE/armv7a/arm} --cross-prefix="$TOOLS/llvm-" \
        --enable-static --enable-pic --disable-cli --disable-opencl --bit-depth=8 --chroma-format=420 \
        --extra-ldflags="$LDFLAGS"
    make -j"$JOBS"
    make install
)

echo "== dav1d"
(
    cat > cross.ini <<INI
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$TOOLS/llvm-ar'
strip = '$TOOLS/llvm-strip'
nasm = 'nasm'
[host_machine]
system = 'android'
cpu_family = '$FAMILY'
cpu = '$CPU'
endian = 'little'
INI
    rm -rf dav1d/out
    meson setup dav1d/out dav1d --cross-file cross.ini --prefix "$PREFIX" --libdir lib --buildtype release \
        -Ddefault_library=static -Denable_tools=false -Denable_tests=false -Dbitdepths=8,16
    ninja -C dav1d/out install
)

echo "== ffmpeg"
(
    cd ffmpeg
    ./configure --prefix="$PREFIX" --target-os=android --arch=$FF_ARCH --cpu=$FF_CPU --enable-cross-compile \
        --cc="$CC" --cxx="$CXX" --ar="$TOOLS/llvm-ar" --ranlib="$TOOLS/llvm-ranlib" --nm="$TOOLS/llvm-nm" \
        --strip="$TOOLS/llvm-strip" --pkg-config=pkg-config --pkg-config-flags=--static \
        --extra-cflags="-I$PREFIX/include" --extra-ldflags="-L$PREFIX/lib $LDFLAGS" \
        --enable-pic --enable-static --disable-shared --disable-doc --disable-debug \
        --disable-ffplay --disable-ffprobe --disable-avdevice --disable-vulkan --disable-hwaccels \
        --enable-gpl --enable-zlib --enable-jni --enable-mediacodec --disable-decoder='*_mediacodec' --enable-libx264 --enable-libdav1d \
        --disable-encoders --enable-encoder=aac,h264_mediacodec,libx264,pcm_s16le,webvtt,wrapped_avframe \
        --disable-muxers --enable-muxer=mp4,mpegts,null,segment,webvtt \
        --disable-protocols --enable-protocol=file,http,pipe,tcp ||
        { tail -40 ffbuild/config.log; exit 1; }
    make -j"$JOBS"
    make install
)

echo "== mediaprobe"
$CC -O2 -Wall "$ROOT/native/mediaprobe.c" -o mediaprobe \
    $(pkg-config --static --cflags --libs libavformat libavcodec libavutil) $LDFLAGS

echo "== piecememory"
$CC -O2 -Wall -fPIC -shared "$ROOT/native/piecememory.c" -o libpiecememory.so $LDFLAGS

OUT=$ROOT/app/src/main/jniLibs/$ABI
mkdir -p "$OUT"
"$TOOLS/llvm-strip" -o "$OUT/libffmpeg.so" "$PREFIX/bin/ffmpeg"
"$TOOLS/llvm-strip" -o "$OUT/libmediaprobe.so" mediaprobe
"$TOOLS/llvm-strip" -o "$OUT/libpiecememory.so" libpiecememory.so
ls -l "$OUT"
