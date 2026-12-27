#!/usr/bin/env bash
# Cross-compiles GNU LibreDWG as a static library for each Android ABI.
# Uses a pinned development commit: release 0.13.3 can't read model space from many
# AutoCAD 2007-2009 (AC1021) drawings, and the newer code reads them correctly.
# Output: app/src/main/cpp/libredwg/<abi>/{lib/libredwg.a,include/*.h}
set -euo pipefail

COMMIT="${LIBREDWG_COMMIT:-7fff21581f56c3314af44c77eecf0fd7efeeded9}"
API=26
NDK="${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must point to the NDK}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/app/src/main/cpp/libredwg"
WORK="$ROOT/build-libredwg"
SRC="$WORK/src"
mkdir -p "$WORK"

if [ ! -d "$SRC/.git" ]; then
  rm -rf "$SRC"
  git init -q "$SRC"
  git -C "$SRC" remote add origin https://github.com/LibreDWG/libredwg.git
  git -C "$SRC" fetch -q --depth 1 origin "$COMMIT"
  git -C "$SRC" checkout -q FETCH_HEAD
fi
# Our small fixes to LibreDWG (binary DXF block names); safe to run more than once.
python3 "$ROOT/scripts/patch-libredwg.py" "$SRC"

for ABI in arm64-v8a armeabi-v7a; do
  OUT="$DEST/$ABI"
  if [ -f "$OUT/lib/libredwg.a" ]; then
    echo "LibreDWG for $ABI already built (cache)"
    continue
  fi
  B="$WORK/build-$ABI"
  rm -rf "$B"
  cmake -S "$SRC" -B "$B" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" -DANDROID_PLATFORM="android-$API" \
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_FLAGS_RELEASE="-O1" \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DBUILD_SHARED_LIBS=OFF -DLIBREDWG_LIBONLY=ON -DLIBREDWG_DISABLE_JSON=ON \
    -DLIBREDWG_DISABLE_PLUGINS=ON -DCMAKE_DISABLE_FIND_PACKAGE_Iconv=ON \
    -DDISABLE_WERROR=ON -DENABLE_LTO=OFF -DBUILD_TESTING=OFF
  # Some LibreDWG sources are huge; two jobs keeps memory use safe.
  cmake --build "$B" --target redwg -j2
  mkdir -p "$OUT/lib" "$OUT/include"
  cp "$B/libredwg.a" "$OUT/lib/"
  cp "$SRC"/include/*.h "$OUT/include/"
  cp "$SRC"/src/*.h "$OUT/include/"
  cp "$B/src/config.h" "$OUT/include/"
done
echo "LibreDWG ready in $DEST"
