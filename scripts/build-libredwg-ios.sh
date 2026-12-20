#!/usr/bin/env bash
# Builds GNU LibreDWG as a static library for iPhone (arm64), same commit as Android.
# Output: ios/libredwg/{lib/libredwg.a,include/*.h}
set -euo pipefail

COMMIT="$(grep -m1 'LIBREDWG_COMMIT:-' "$(dirname "$0")/build-libredwg.sh" | sed -E 's/.*:-([0-9a-f]+).*/\1/')"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/ios/libredwg"
WORK="$ROOT/build-libredwg-ios"
SRC="$WORK/src"

if [ -f "$OUT/lib/libredwg.a" ]; then
  echo "LibreDWG for iPhone already built (cache)"
  exit 0
fi
mkdir -p "$WORK"
if [ ! -d "$SRC/.git" ]; then
  rm -rf "$SRC"
  git init -q "$SRC"
  git -C "$SRC" remote add origin https://github.com/LibreDWG/libredwg.git
  git -C "$SRC" fetch -q --depth 1 origin "$COMMIT"
  git -C "$SRC" checkout -q FETCH_HEAD
fi
B="$WORK/build"
rm -rf "$B"
cmake -S "$SRC" -B "$B" \
  -DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_ARCHITECTURES=arm64 -DCMAKE_OSX_DEPLOYMENT_TARGET=15.0 \
  -DCMAKE_OSX_SYSROOT=iphoneos \
  -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_FLAGS_RELEASE="-O1" \
  -DBUILD_SHARED_LIBS=OFF -DLIBREDWG_LIBONLY=ON -DLIBREDWG_DISABLE_JSON=ON \
  -DLIBREDWG_DISABLE_PLUGINS=ON -DCMAKE_DISABLE_FIND_PACKAGE_Iconv=ON \
  -DDISABLE_WERROR=ON -DENABLE_LTO=OFF -DBUILD_TESTING=OFF
cmake --build "$B" --target redwg -j3
mkdir -p "$OUT/lib" "$OUT/include"
cp "$B/libredwg.a" "$OUT/lib/"
cp "$SRC"/include/*.h "$OUT/include/"
cp "$SRC"/src/*.h "$OUT/include/"
cp "$B/src/config.h" "$OUT/include/"
echo "LibreDWG for iPhone ready in $OUT"
