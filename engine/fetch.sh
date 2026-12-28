#!/bin/bash
# Gets the engine and the C library it was built for, readies them for Android and puts them
# where android/app/build.gradle looks: out/jniLibs and out/assets.
#   engine/fetch.sh [CACHE_DIR]
# Needs curl, dpkg-deb, python3, clang and lld.
set -euo pipefail
cd "$(dirname "$0")/.."
cache=${1:-out/cache}
mkdir -p "$cache"

VERSION=0.1.12
GLIBC=2.39-0ubuntu8.14
NPM=https://registry.npmjs.org/@context-dot-dev/blood-browser-linux
UBUNTU=https://launchpad.net/ubuntu/+archive/primary/+files

get() { # URL FILE SHA256
  [ -f "$2" ] || curl -fsSL --retry 5 --retry-delay 3 -o "$2" "$1"
  echo "$3  $2" | sha256sum -c --quiet
}

one() { # ANDROID_ABI NPM_CPU DEB_CPU TRIPLE NPM_SHA DEB_SHA LOADER
  local abi=$1 cpu=$2 deb=$3 triple=$4 loader=$7
  get "$NPM-$cpu/-/blood-browser-linux-$cpu-$VERSION.tgz" "$cache/$cpu.tgz" "$5"
  get "$UBUNTU/libc6_${GLIBC}_$deb.deb" "$cache/libc6_${GLIBC}_$deb.deb" "$6"
  local work=out/work/$abi lib=out/jniLibs/$abi
  rm -rf "$work" "$lib"
  mkdir -p "$work/engine" "$work/libc" "$lib"
  tar -xzf "$cache/$cpu.tgz" -C "$work/engine"
  dpkg-deb -x "$cache/libc6_${GLIBC}_$deb.deb" "$work/libc"
  local from=$work/libc/usr/lib/$triple
  # Android installs only files named lib*.so; the app links them back to their own names.
  python3 -I engine/port.py interp "$work/engine/package/bin/blood-browser" "$lib/libblood.so" ld.so
  python3 -I engine/port.py loader "$from/$loader" "$lib/libld.so"
  python3 -I engine/port.py quiet "$from/libc.so.6" "$lib/libc6.so"
  cp -L "$from/libm.so.6" "$lib/libm6.so"
  cp -L "$from/libpthread.so.0" "$lib/libpthread0.so"
  cp -L "$from/libdl.so.2" "$lib/libdl2.so"
  clang --target="$triple" -fuse-ld=lld -O2 -shared -fPIC -ffreestanding -fno-builtin -nostdlib -Wall -Wextra -Werror \
    -Wl,-z,max-page-size=16384,--hash-style=gnu -o "$lib/libshim.so" engine/shim.c
  chmod 755 "$lib"/*
}

one x86_64 x64 amd64 x86_64-linux-gnu b76e4b5da23b403b74a3a136e06e3176807b5d4831d4e7bfdf13dd14611872f1 \
  d8a19cfaa7f524f8027ba84763c984c2ca1667cc73f22c8bf9b9f8160e1019b6 ld-linux-x86-64.so.2
one arm64-v8a arm64 arm64 aarch64-linux-gnu 48fb0c20b17100129dea68b82b2d8386b2489e265f3cf96464283a2903ea6984 \
  c19b04f568eb86e020b2f5e6726e4c6a28409855fbc0eacd9bdaa9e43be92c2c ld-linux-aarch64.so.1

mkdir -p out/assets
{
  echo "Blood Browser for Android"
  echo
  cat LICENSE
  echo
  echo "==== Blood Browser $VERSION, https://github.com/context-dot-dev/blood-browser ===="
  echo "Changed for this app: the name of its loader (engine/port.py)."
  echo
  cat out/work/x86_64/engine/package/LICENSE out/work/x86_64/engine/package/NOTICES.txt
  echo
  echo "==== GNU C Library $GLIBC ===="
  echo "Changed for this app: calls that Android refuses are answered inside (engine/port.py)."
  echo "Its source: https://launchpad.net/ubuntu/+source/glibc/$GLIBC"
  echo "You may replace it with your own build: put your files into out/jniLibs and build again."
  echo
  cat out/work/x86_64/libc/usr/share/doc/libc6/copyright
  echo
  cat engine/LGPL-2.1.txt
} > out/assets/licenses.txt
ls -l out/jniLibs/*
