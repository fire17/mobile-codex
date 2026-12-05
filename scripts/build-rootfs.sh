#!/usr/bin/env bash
# Builds debian-rootfs.tar.xz on an arm64 host (or under QEMU) with Docker.
set -euxo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$HERE/out}"
IMAGE="${DEBIAN_IMAGE:-debian:trixie-slim}"
mkdir -p "$OUT"
docker rm -f mc-rootfs >/dev/null 2>&1 || true
docker run --platform linux/arm64 --name mc-rootfs \
  -e DROP_BUILD_ESSENTIAL="${DROP_BUILD_ESSENTIAL:-0}" \
  -v "$HERE/rootfs:/in:ro" -v "$OUT:/out" \
  "$IMAGE" bash /in/setup-inside.sh
docker export mc-rootfs > "$OUT/debian-rootfs.tar"
docker rm -f mc-rootfs
stat -c 'uncompressed=%s bytes' "$OUT/debian-rootfs.tar" | tee "$OUT/sizes.txt"
xz -T0 -9e -f "$OUT/debian-rootfs.tar"
stat -c 'compressed=%s bytes' "$OUT/debian-rootfs.tar.xz" | tee -a "$OUT/sizes.txt"
