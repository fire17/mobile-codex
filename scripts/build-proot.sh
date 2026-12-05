#!/usr/bin/env bash
# Builds proot + its loader from source for aarch64 Android (API 24) WITH -DUSERLAND, the
# fake_id0 permission emulation (per-file owner/mode kept in ".proot-meta-file.<name>" files),
# so a 0700 home of one account's Linux user is really private from the others.
# libtalloc + libandroid-shmem (and their headers) come from the Termux apt repo, as before.
# Outputs libproot.so, libproot-loader.so, libtalloc.so, libandroid-shmem.so into jniLibs.
# A finished build is kept in $PROOT_CACHE (actions/cache) and reused as is.
set -euo pipefail

PROOT_VERSION=5.1.107.104   # = termux-packages packages/proot/build.sh TERMUX_PKG_VERSION
PROOT_SHA256=7d4886c519b743afcdb30a0b796038c7bf58ecd3447e9edb517062ba3ca15de8   # same file Termux verifies
NDK_VERSION=27.2.12479018   # NDK r27c
API=24
EXTRA_CPPFLAGS="-DUSERLAND -DARG_MAX=131072"

REPO=https://packages.termux.dev/apt/termux-main
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT_DIR/app/src/main/jniLibs/arm64-v8a"
CACHE="${PROOT_CACHE:-$HOME/.cache/mc-proot}"
LIBS="libproot.so libproot-loader.so libtalloc.so libandroid-shmem.so"

install_out() {
  mkdir -p "$OUT"
  for f in $LIBS; do cp "$CACHE/$f" "$OUT/$f"; done
  chmod 755 "$OUT"/*.so
  ls -l "$OUT"
}

if [ -f "$CACHE/.done" ]; then
  echo "proot $PROOT_VERSION (USERLAND) from cache"
  install_out
  exit 0
fi

# --- NDK (pinned)
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
NDK="$SDK/ndk/$NDK_VERSION"
if [ ! -x "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/clang" ]; then
  echo "installing NDK $NDK_VERSION"
  # yes gets SIGPIPE once sdkmanager exits; with pipefail that alone would fail the step
  { yes 2>/dev/null || true; } | "$SDK/cmdline-tools/latest/bin/sdkmanager" --install "ndk;$NDK_VERSION" >/dev/null
fi
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
cd "$WORK"

# --- talloc + android-shmem (libs + headers) from Termux
curl -fsSL --retry 3 -o Packages "$REPO/dists/stable/main/binary-aarch64/Packages"
filename_of() {
  awk -v pkg="$1" '/^Package: / { cur = $2 } /^Filename: / && cur == pkg { print $2; exit }' Packages
}
mkdir -p deps
for pkg in libtalloc libandroid-shmem; do
  fn="$(filename_of "$pkg")"
  [ -n "$fn" ] || { echo "package $pkg not found" >&2; exit 1; }
  echo "$pkg -> $fn"
  curl -fsSL --retry 3 -o "$pkg.deb" "$REPO/$fn"
  mkdir -p "x-$pkg"
  (cd "x-$pkg" && ar x "../$pkg.deb")
  tar -xf "$(ls "x-$pkg"/data.tar.* | head -1)" -C deps
done
PFX="$WORK/deps/data/data/com.termux/files/usr"
test -f "$PFX/include/talloc.h" && test -f "$PFX/include/sys/shm.h"

# --- proot source (Termux fork, pinned tag, checksum-verified)
curl -fsSL --retry 3 -o proot.zip "https://github.com/termux/proot/archive/v$PROOT_VERSION.zip"
echo "$PROOT_SHA256  proot.zip" | sha256sum -c -
unzip -q proot.zip
SRC="$WORK/proot-$PROOT_VERSION/src"
# extension/ashmem_memfd/ashmem_memfd.c uses strcmp/memset without <string.h>: an implicit declaration,
# which NDK r27's clang rejects. Add the include to that file only (the loader is freestanding, so no -include).
sed -i '1i #include <string.h>' "$SRC/extension/ashmem_memfd/ashmem_memfd.c"
# USERLAND bug: write_meta_file() returns -1 when proot cannot create the meta file, which the guest sees as EPERM.
# That happens whenever the parent directory does not exist yet (mkdir/open of a/b/c with a/b missing), so
# Rust's create_dir_all (deepest first, recurse only on ENOENT) fails with EPERM. Return the real errno instead.
perl -0pi -e 's|fp = fopen\(path, "w"\);\n\tif\(!fp\)\n\t\t//Errno is set\n\t\treturn -1;|fp = fopen(path, "w");\n\tif(!fp)\n\t\treturn errno ? -errno : -EACCES;|' "$SRC/extension/fake_id0/helper_functions.c"
grep -q 'return errno ? -errno : -EACCES;' "$SRC/extension/fake_id0/helper_functions.c"

# Makefile appends to CPPFLAGS/CFLAGS/LDFLAGS, so they go in through the environment.
# HAS_LOADER_32BIT is overridden on the command line: the Alpine rootfs is 64-bit only.
env \
  CC="$TC/aarch64-linux-android$API-clang" \
  STRIP="$TC/llvm-strip" OBJCOPY="$TC/llvm-objcopy" OBJDUMP="$TC/llvm-objdump" \
  CPPFLAGS="-I$PFX/include $EXTRA_CPPFLAGS" \
  LDFLAGS="-L$PFX/lib" \
  PROOT_WITH_LIBANDROID_SHMEM=true \
  PROOT_UNBUNDLE_LOADER=/nonexistent/proot \
  make -C "$SRC" -j"$(nproc)" V=1 HAS_LOADER_32BIT= proot loader/loader

grep -q USERLAND "$SRC/extension/fake_id0/fake_id0.c"
"$TC/llvm-readelf" -h "$SRC/proot" | grep -q AArch64
"$TC/llvm-readelf" -d "$SRC/proot" | grep NEEDED

mkdir -p "$CACHE"
"$TC/llvm-strip" -o "$CACHE/libproot.so" "$SRC/proot"
"$TC/llvm-strip" -o "$CACHE/libproot-loader.so" "$SRC/loader/loader"
cp -L "$PFX/lib/libtalloc.so.2" "$CACHE/libtalloc.so"
cp -L "$PFX/lib/libandroid-shmem.so" "$CACHE/libandroid-shmem.so"
# proves the USERLAND handlers are compiled in (string from the meta-file code)
grep -c "proot-meta-file" "$CACHE/libproot.so"
touch "$CACHE/.done"
echo "built proot $PROOT_VERSION with $EXTRA_CPPFLAGS"
install_out
