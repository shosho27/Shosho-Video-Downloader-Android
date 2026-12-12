#!/bin/bash
# Builds the Whisper speech engine (libvbwhisper.so, arm64-v8a) into app/build/native/jniLibs.
# Uses Google's NDK r28c, downloaded once into .toolchain/ (gitignored) and checked by SHA-1 (Google publishes SHA-1),
# and whisper.cpp v1.9.2 source checked by SHA-256 (native/CMakeLists.txt). Needs CMake at build time.
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=app/build/native/jniLibs/arm64-v8a/libvbwhisper.so
SRC_STAMP=$(cat native/CMakeLists.txt native/speech.cpp | shasum | cut -c1-12)
if [ -f "$OUT" ] && [ "$(cat app/build/native/stamp 2>/dev/null)" = "$SRC_STAMP" ]; then exit 0; fi
NDK=.toolchain/android-ndk-r28c
ZIP=.toolchain/android-ndk-r28c-darwin.zip
SHA1=fc20a6bf15a30fb3428c9b60a7308793a362dc6d
if [ ! -f "$NDK/build/cmake/android.toolchain.cmake" ]; then
  mkdir -p .toolchain
  [ -f "$ZIP" ] && [ "$(shasum -a 1 "$ZIP" | cut -d' ' -f1)" = "$SHA1" ] || \
    curl -fLsS --retry 2 -o "$ZIP" https://dl.google.com/android/repository/android-ndk-r28c-darwin.zip
  [ "$(shasum -a 1 "$ZIP" | cut -d' ' -f1)" = "$SHA1" ] || { echo "Android NDK checksum mismatch" >&2; exit 1; }
  unzip -q -n "$ZIP" -d .toolchain
fi
command -v cmake >/dev/null || { echo "CMake is needed to build the speech engine (https://cmake.org/download/)." >&2; exit 1; }
cmake -S native -B app/build/native/cmake \
  -DCMAKE_TOOLCHAIN_FILE="$PWD/$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_static \
  -DCMAKE_BUILD_TYPE=Release -DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16 >/dev/null
cmake --build app/build/native/cmake --target vbwhisper -j "$(sysctl -n hw.ncpu)" >/dev/null
mkdir -p "$(dirname "$OUT")"
cp app/build/native/cmake/libvbwhisper.so "$OUT"
"$PWD/$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-strip" --strip-unneeded "$OUT"
echo "$SRC_STAMP" > app/build/native/stamp
echo "Built $OUT"
