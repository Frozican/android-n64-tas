#!/bin/bash
# Download Mupen64Plus-Next GLES3 libretro core (arm64 + x86_64) into jniLibs.
set -eux
cd "$(dirname "$0")"
mkdir -p app/src/main/jniLibs/arm64-v8a app/src/main/jniLibs/x86_64
curl -fL https://buildbot.libretro.com/nightly/android/latest/arm64-v8a/mupen64plus_next_gles3_libretro_android.so.zip -o /tmp/core-arm64.zip
curl -fL https://buildbot.libretro.com/nightly/android/latest/x86_64/mupen64plus_next_gles3_libretro_android.so.zip -o /tmp/core-x86_64.zip
unzip -p /tmp/core-arm64.zip > app/src/main/jniLibs/arm64-v8a/libcore_mupen64plus_next_gles3.so
unzip -p /tmp/core-x86_64.zip > app/src/main/jniLibs/x86_64/libcore_mupen64plus_next_gles3.so
ls -lh app/src/main/jniLibs/arm64-v8a/libcore_mupen64plus_next_gles3.so app/src/main/jniLibs/x86_64/libcore_mupen64plus_next_gles3.so
echo OK
