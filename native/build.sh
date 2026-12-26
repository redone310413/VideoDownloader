#!/bin/bash
# Builds libmp3.so for both phone types: LAME 3.100 (LGPL) encodes, FAAD2 (GPL) decodes.
# Usage: native/build.sh <ndk folder> <lame source folder> <faad2 source folder>
set -e
cd "$(dirname "$0")"; BIN="$1/toolchains/llvm/prebuilt/windows-x86_64/bin"; L="$2/libmp3lame"; A="$3"
FLAGS="-fPIC -O3 -fvisibility=hidden -ffunction-sections -fdata-sections -w -DNDEBUG"
one() { # abi, clang target
  O="$(mktemp -d)"; W="$(cygpath -m "$O")"; CC="$BIN/clang.exe --target=$2 $FLAGS"
  ( cd "$O"; $CC -ffast-math -DHAVE_CONFIG_H -I"$N" -I"$L" -I"$L/../include" -c "$N/mp3.c" "$L"/*.c "$L/vector/xmm_quantize_sub.c" ) &
  P=$!
  mkdir -p "$O/a"
  ( cd "$O/a"; $CC -DPACKAGE_VERSION='"2"' -DHAVE_INTTYPES_H=1 -DHAVE_STDINT_H=1 -DHAVE_MEMCPY=1 -DHAVE_STRING_H=1 -DHAVE_STRINGS_H=1 -DHAVE_SYS_STAT_H=1 -DHAVE_SYS_TYPES_H=1 -DSTDC_HEADERS=1 -DHAVE_LRINTF=1 \
      -I"$A/include" -I"$A/libfaad" -c "$N/aac.c" "$A"/libfaad/*.c )
  wait $P
  mkdir -p "../app/src/main/jniLibs/$1"
  "$BIN/clang.exe" --target=$2 -shared -s "$W"/*.o "$W"/a/*.o -lm -Wl,--gc-sections -Wl,-z,max-page-size=16384 -o "../app/src/main/jniLibs/$1/libmp3.so"
  rm -r "$O"
}
N="$(cygpath -m "$PWD")"
one arm64-v8a aarch64-linux-android24 & X=$!
one armeabi-v7a armv7a-linux-androideabi24 & Y=$!
wait $X; wait $Y
ls -l ../app/src/main/jniLibs/*/libmp3.so
