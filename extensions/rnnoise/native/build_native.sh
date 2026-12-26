#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
SRC_DIR="$ROOT/extensions/rnnoise/native"
RNN_DIR="${RNNOISE_SRC:-$SRC_DIR/rnnoise}"
OUT_DIR="$ROOT/patches/src/main/resources/venus/rnnoise"
NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:-/opt/android-sdk}/ndk/28.2.13676358}"
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"

if [ ! -d "$RNN_DIR/src" ]; then
  echo "Missing RNNoise source at $RNN_DIR (set RNNOISE_SRC or vendor Xiph RNNoise v0.1.1)" >&2
  exit 1
fi
if [ ! -d "$TC" ]; then
  echo "Missing Android NDK toolchain at $TC (set ANDROID_NDK_HOME)" >&2
  exit 1
fi

SOURCES=(
  "$SRC_DIR/venus_rnnoise_jni.c"
  "$RNN_DIR/src/denoise.c"
  "$RNN_DIR/src/rnn.c"
  "$RNN_DIR/src/rnn_data.c"
  "$RNN_DIR/src/pitch.c"
  "$RNN_DIR/src/kiss_fft.c"
  "$RNN_DIR/src/celt_lpc.c"
)

build_abi() {
  local abi="$1"
  local triple="$2"
  local extra="$3"
  local out="$OUT_DIR/$abi/libvenus_rnnoise.so"
  mkdir -p "$(dirname "$out")"
  echo "Building $abi -> $out"
  "$TC/${triple}26-clang" \
    -O3 -DNDEBUG -fPIC -shared -fvisibility=hidden -ffunction-sections -fdata-sections \
    -DRNNOISE_BUILD -I"$RNN_DIR/include" -I"$RNN_DIR/src" $extra \
    "${SOURCES[@]}" \
    -Wl,-soname,libvenus_rnnoise.so \
    -Wl,-z,max-page-size=16384 \
    -Wl,--gc-sections \
    -lm -o "$out"
  "$TC/llvm-strip" --strip-unneeded "$out"
  ls -lh "$out"
}

build_abi "arm64-v8a"   "aarch64-linux-android" ""
build_abi "armeabi-v7a" "armv7a-linux-androideabi" "-mfpu=neon -mfloat-abi=softfp"
build_abi "x86_64"      "x86_64-linux-android" ""
build_abi "x86"         "i686-linux-android" ""
