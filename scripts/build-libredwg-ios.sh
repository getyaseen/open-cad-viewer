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
# Our small fixes to LibreDWG (binary DXF block names); safe to run more than once.
python3 "$ROOT/scripts/patch-libredwg.py" "$SRC"
# _DARWIN_C_SOURCE: LibreDWG asks for strict POSIX, which makes Apple hide memmem() and friends.
COMMON=(-DCMAKE_BUILD_TYPE=Release -DCMAKE_C_FLAGS_RELEASE="-O1" -DCMAKE_C_FLAGS="-D_DARWIN_C_SOURCE"
        -DBUILD_SHARED_LIBS=OFF -DLIBREDWG_LIBONLY=ON -DLIBREDWG_DISABLE_JSON=ON
        -DLIBREDWG_DISABLE_PLUGINS=ON -DCMAKE_DISABLE_FIND_PACKAGE_Iconv=ON
        -DDISABLE_WERROR=ON -DENABLE_LTO=OFF -DBUILD_TESTING=OFF)

# 1) Feature checks for the Mac itself: they run reliably there, and iPhone uses the same
#    Apple C library. (When cross-compiling, CMake's small test programs can fail and wrongly
#    report standard functions or type sizes as missing.)
M="$WORK/mac"
rm -rf "$M"
cmake -S "$SRC" -B "$M" "${COMMON[@]}" > "$WORK/mac-config.log" 2>&1 || { tail -40 "$WORK/mac-config.log"; exit 1; }

# 2) The iPhone build, using the Mac's feature results.
B="$WORK/build"
rm -rf "$B"
cmake -S "$SRC" -B "$B" \
  -DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_ARCHITECTURES=arm64 -DCMAKE_OSX_DEPLOYMENT_TARGET=15.0 \
  -DCMAKE_OSX_SYSROOT=iphoneos "${COMMON[@]}" > "$WORK/ios-config.log" 2>&1 || { tail -40 "$WORK/ios-config.log"; exit 1; }
echo "Feature checks that differ between the Mac and the iPhone cross-check:"
diff "$M/src/config.h" "$B/src/config.h" | grep '^[<>] *#' | head -40 || true
cp "$M/src/config.h" "$B/src/config.h"

if ! cmake --build "$B" --target redwg -j3 > "$WORK/build.log" 2>&1; then
  echo "=================== THE ERRORS ==================="
  grep -E " error:" -A3 "$WORK/build.log" | head -80
  echo "=================================================="
  exit 1
fi
mkdir -p "$OUT/lib" "$OUT/include"
cp "$B/libredwg.a" "$OUT/lib/"
cp "$SRC"/include/*.h "$OUT/include/"
cp "$SRC"/src/*.h "$OUT/include/"
cp "$B/src/config.h" "$OUT/include/"
echo "LibreDWG for iPhone ready in $OUT"
