#!/usr/bin/env bash
# Cross-compiles GNU LibreDWG as a static library for each Android ABI.
# Output: app/src/main/cpp/libredwg/<abi>/{lib/libredwg.a,include/*.h}
set -euo pipefail

VER="${LIBREDWG_VERSION:-0.13.3}"
API=26
NDK="${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must point to the NDK}"
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/app/src/main/cpp/libredwg"
WORK="$ROOT/build-libredwg"
mkdir -p "$WORK"

TARBALL="$WORK/libredwg-$VER.tar.xz"
if [ ! -f "$TARBALL" ]; then
  curl -fL --retry 3 -o "$TARBALL" "https://ftp.gnu.org/gnu/libredwg/libredwg-$VER.tar.xz" \
  || curl -fL --retry 3 -o "$TARBALL" "https://github.com/LibreDWG/libredwg/releases/download/$VER/libredwg-$VER.tar.xz"
fi

for ABI in arm64-v8a armeabi-v7a; do
  case "$ABI" in
    arm64-v8a)   HOST=aarch64-linux-android;   CCP=aarch64-linux-android$API ;;
    armeabi-v7a) HOST=arm-linux-androideabi;   CCP=armv7a-linux-androideabi$API ;;
  esac
  OUT="$DEST/$ABI"
  if [ -f "$OUT/lib/libredwg.a" ]; then
    echo "LibreDWG for $ABI already built (cache)"
    continue
  fi
  SRC="$WORK/$ABI"
  rm -rf "$SRC"; mkdir -p "$SRC"
  tar -xJf "$TARBALL" -C "$SRC" --strip-components=1
  pushd "$SRC" > /dev/null
  export CC="$TC/bin/$CCP-clang"
  export AR="$TC/bin/llvm-ar"
  export RANLIB="$TC/bin/llvm-ranlib"
  export STRIP="$TC/bin/llvm-strip"
  export CFLAGS="-O2 -fPIC -Wno-error"
  ./configure --host="$HOST" --disable-shared --enable-static --enable-release \
              --disable-bindings --disable-python --disable-docs --disable-werror
  make -C src -j"$(nproc)"
  mkdir -p "$OUT/lib" "$OUT/include"
  cp src/.libs/libredwg.a "$OUT/lib/"
  cp include/*.h "$OUT/include/"
  cp src/*.h "$OUT/include/"
  if [ -f config.h ]; then cp config.h "$OUT/include/"; fi
  popd > /dev/null
done
echo "LibreDWG ready in $DEST"
