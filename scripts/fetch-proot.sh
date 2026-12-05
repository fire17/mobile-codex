#!/usr/bin/env bash
# Fetches the prebuilt Termux proot + its libs and places them as jniLibs. The prebuilt proot is
# shipped as libproot-termux.so: the app's fallback if the USERLAND build (build-proot.sh) fails.
set -euo pipefail
REPO=https://packages.termux.dev/apt/termux-main
OUT="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/jniLibs/arm64-v8a"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
cd "$WORK"

curl -fsSL --retry 3 -o Packages "$REPO/dists/stable/main/binary-aarch64/Packages"

filename_of() {
  awk -v pkg="$1" '
    /^Package: / { cur = $2 }
    /^Filename: / && cur == pkg { print $2; exit }
  ' Packages
}

mkdir -p root
for pkg in proot libtalloc libandroid-shmem; do
  fn="$(filename_of "$pkg")"
  [ -n "$fn" ] || { echo "package $pkg not found" >&2; exit 1; }
  echo "$pkg -> $fn"
  curl -fsSL --retry 3 -o "$pkg.deb" "$REPO/$fn"
  mkdir -p "x-$pkg"
  (cd "x-$pkg" && ar x "../$pkg.deb")
  data="$(ls "x-$pkg"/data.tar.* | head -1)"
  tar -xf "$data" -C root
done

pick() { # pick <pattern> -> first regular file or symlink target matching path
  local f
  f="$(find root -path "$1" \( -type f -o -type l \) | head -1)"
  [ -n "$f" ] || { echo "missing $1" >&2; exit 1; }
  echo "$f"
}

mkdir -p "$OUT"
cp -L "$(pick '*/usr/bin/proot')" "$OUT/libproot-termux.so"
cp -L "$(pick '*/usr/libexec/proot/loader')" "$OUT/libproot-termux-loader.so"
cp -L "$(pick '*/usr/lib/libtalloc.so.2')" "$OUT/libtalloc.so"
cp -L "$(pick '*/usr/lib/libandroid-shmem.so')" "$OUT/libandroid-shmem.so"
chmod 755 "$OUT"/*.so
ls -l "$OUT"
