#!/usr/bin/env bash
# 在 Linux 或 WSL 中编译 libcybervc1.so。用法：build.sh <NDK r26b 目录> <FFmpeg 6.0.1 源码目录> <输出目录>
set -euo pipefail
NDK=$1; FFMPEG=$2; OUT=$3; API=24
HERE=$(cd "$(dirname "$0")" && pwd)
BIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
WORK=${WORK:-$HOME/cyberstream-native/build}

build() {
    local abi=$1 arch=$2 triple=$3; shift 3
    local dir=$WORK/$abi
    rm -rf "$dir"; mkdir -p "$dir" "$OUT/$abi"
    cd "$dir"
    "$FFMPEG/configure" --target-os=android --enable-cross-compile --arch="$arch" \
        --cc="$BIN/$triple$API-clang" --host-cc="$BIN/x86_64-linux-android$API-clang" \
        --ar="$BIN/llvm-ar" --ranlib="$BIN/llvm-ranlib" --nm="$BIN/llvm-nm" --strip="$BIN/llvm-strip" \
        --enable-pic --enable-static --disable-shared --disable-everything --disable-autodetect \
        --disable-programs --disable-doc --disable-network --disable-debug \
        --disable-avdevice --disable-avformat --disable-avfilter --disable-swscale --disable-swresample --disable-postproc \
        --enable-decoder=vc1 --extra-cflags="-O3 -ffunction-sections -fdata-sections" "$@" > configure.log
    grep License configure.log
    make -j"${JOBS:-$(nproc)}" libavcodec/libavcodec.a libavutil/libavutil.a > make.log 2>&1 || { tail -30 make.log; exit 1; }
    "$BIN/$triple$API-clang" -shared -O2 -fPIC -Wall -Wno-unused-parameter -fvisibility=hidden -I"$FFMPEG" -I. \
        "$HERE/vc1_jni.c" libavcodec/libavcodec.a libavutil/libavutil.a \
        -Wl,-Bsymbolic -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384 -Wl,--no-undefined -s \
        -lEGL -lGLESv2 -landroid -llog -lm -o "$OUT/$abi/libcybervc1.so"
    ls -l "$OUT/$abi/libcybervc1.so"
}

build arm64-v8a aarch64 aarch64-linux-android
build armeabi-v7a arm armv7a-linux-androideabi --cpu=armv7-a --enable-neon
build x86 i686 i686-linux-android --disable-asm
build x86_64 x86_64 x86_64-linux-android --disable-asm
