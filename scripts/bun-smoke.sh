#!/usr/bin/env bash
# Generic Bun smoke test inside the app's runtime: Alpine 3.25 aarch64 musl + USERLAND proot, run as codex1
# (uid 10001, HOME=/home/codex1, umask 077). No APIPlan code, no real login: auth.json is a synthetic fixture.
# Checks: B1 bun --version · B2 os.homedir() == $HOME · B3 Bun.serve on port 0 + fetch · B4 bun:sqlite in HOME
# B5 unix-socket server in HOME (APIPlan's daemon style) · B6 Bun.spawn · B7 fixture auth.json sha256+mtime unchanged
set -o pipefail
OUT="${OUT:-$PWD/bun-out}"; mkdir -p "$OUT"; WORK="$(mktemp -d)"; cd "$WORK"
PROOT_VERSION=5.1.107.104
PROOT_SHA256=7d4886c519b743afcdb30a0b796038c7bf58ecd3447e9edb517062ba3ca15de8
ROOTFS_URL=https://dl-cdn.alpinelinux.org/alpine/v3.25/releases/aarch64/alpine-minirootfs-3.25.0-aarch64.tar.gz
ROOTFS_SHA256=d5b86450b26f7c28fd3a9384615e5b7054d1fb16addcabd8444478598dfb7672
BUN_VERSION="${BUN_VERSION:-1.3.4}"
BUN_URL="https://github.com/oven-sh/bun/releases/download/bun-v$BUN_VERSION/bun-linux-aarch64-musl.zip"

sudo apt-get install -y -qq libtalloc-dev unzip >/dev/null
curl -fsSL --retry 3 -o proot.zip "https://github.com/termux/proot/archive/v$PROOT_VERSION.zip"
echo "$PROOT_SHA256  proot.zip" | sha256sum -c - || exit 1
unzip -q proot.zip; SRC="$WORK/proot-$PROOT_VERSION/src"
sed -i '1i #include <string.h>' "$SRC/extension/ashmem_memfd/ashmem_memfd.c"
perl -0pi -e 's|fp = fopen\(path, "w"\);\n\tif\(!fp\)\n\t\t//Errno is set\n\t\treturn -1;|fp = fopen(path, "w");\n\tif(!fp)\n\t\treturn errno ? -errno : -EACCES;|' "$SRC/extension/fake_id0/helper_functions.c"
CPPFLAGS="-DUSERLAND -DARG_MAX=131072" make -C "$SRC" -j"$(nproc)" HAS_LOADER_32BIT= proot loader/loader >/dev/null || exit 1
PROOT="$SRC/proot"; export PROOT_LOADER="$SRC/loader/loader"; export PROOT_TMP_DIR="$WORK/ptmp"; mkdir -p "$PROOT_TMP_DIR"

curl -fsSL --retry 3 -o rootfs.tgz "$ROOTFS_URL"; echo "$ROOTFS_SHA256  rootfs.tgz" | sha256sum -c - || exit 1
ROOT="$WORK/rootfs"; mkdir -p "$ROOT"; tar xzf rootfs.tgz -C "$ROOT" 2>/dev/null || true
printf 'nameserver 1.1.1.1\n' > "$ROOT/etc/resolv.conf"; printf '127.0.0.1 localhost\n' > "$ROOT/etc/hosts"
mkdir -p "$ROOT/tmp" "$ROOT/usr/local/bin" && chmod 1777 "$ROOT/tmp"
curl -fsSL --retry 3 -o bun.zip "$BUN_URL" || { echo "BUN download failed: $BUN_URL"; exit 1; }
unzip -q bun.zip && mv bun-linux-aarch64-musl/bun "$ROOT/usr/local/bin/bun" && chmod 755 "$ROOT/usr/local/bin/bun"

pr() { local who="$1"; shift; local args=("$PROOT" --kill-on-exit --link2symlink) env=()
  if [ "$who" = root ]; then args+=(-0); env=(HOME=/root); else local id=$((10000+who)) h=/home/codex$who
    args+=(-i "$id:$id"); env=(HOME=$h USER=codex$who CODEX_HOME=$h/.codex TMPDIR=$h/.tmp); fi
  args+=(-L --sysvipc -r "$ROOT" -b /dev -b /proc -b /sys -b /proc/self/fd:/dev/fd -b "$ROOT/tmp:/dev/shm"
    -w "$( [ "$who" = root ] && echo /root || echo /home/codex$who )" /usr/bin/env -i "${env[@]}" TERM=dumb LANG=C.UTF-8
    PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin)
  if [ "$who" = root ]; then args+=(/bin/sh -c "$*"); else args+=(/bin/sh -c "umask 077; $*"); fi; "${args[@]}"; }

# bun (musl) links libstdc++/libgcc: the app's rootfs installs them the same way (apk, as root)
pr root 'apk update -q && apk add -q libstdc++ libgcc' 2>&1 | tail -3
[ -e "$ROOT/usr/lib/libstdc++.so.6" ] || { echo "B0 FAIL libstdc++ not installed"; exit 1; }; echo "B0 PASS libstdc++ + libgcc installed"
pr root 'U=codex1; H=/home/codex1; addgroup -g 10001 $U; adduser -D -h $H -s /bin/sh -u 10001 -G $U $U; mkdir -p $H/.codex $H/.tmp; chown -R 10001:10001 $H; chmod 700 $H; echo user-ok'
printf '755\n0\n0\n' > "$ROOT/.proot-meta-file.home"; printf '700\n10001\n10001\n' > "$ROOT/home/.proot-meta-file.codex1"
for d in .codex .tmp; do printf '700\n10001\n10001\n' > "$ROOT/home/codex1/.proot-meta-file.$d"; done
# synthetic fixture only (not a real token)
printf '{"tokens":{"access_token":"fixture-not-a-token","account_id":"fixture"}}\n' > "$ROOT/home/codex1/.codex/auth.json"
printf '600\n10001\n10001\n' > "$ROOT/home/codex1/.codex/.proot-meta-file.auth.json"
BEFORE=$(sha256sum "$ROOT/home/codex1/.codex/auth.json" | cut -d' ' -f1)$(stat -c %Y "$ROOT/home/codex1/.codex/auth.json")

cat > "$ROOT/tmp/smoke.ts" <<'TS'
import { homedir } from "os"; import { Database } from "bun:sqlite";
const r: Record<string, string> = {};
r.B2 = homedir() === process.env.HOME ? "PASS" : `FAIL homedir=${homedir()} HOME=${process.env.HOME}`;
try { const s = Bun.serve({ port: 0, hostname: "127.0.0.1", fetch() { return new Response("ok"); } });
  const t = await (await fetch(`http://127.0.0.1:${s.port}/`)).text(); s.stop(true); r.B3 = t === "ok" ? "PASS" : "FAIL " + t; } catch (e) { r.B3 = "FAIL " + e; }
try { const db = new Database(`${homedir()}/.smoke.db`); db.run("create table t(x)"); db.run("insert into t values (42)");
  const v = (db.query("select x from t").get() as any).x; db.close(); r.B4 = v === 42 ? "PASS" : "FAIL " + v; } catch (e) { r.B4 = "FAIL " + e; }
try { const p = `${homedir()}/.smoke.sock`; const s = Bun.serve({ unix: p, fetch() { return new Response("sock"); } });
  const t = await (await fetch("http://x/", { unix: p } as any)).text(); s.stop(true); r.B5 = t === "sock" ? "PASS" : "FAIL " + t; } catch (e) { r.B5 = "FAIL " + e; }
try { const p = Bun.spawn(["/bin/echo", "spawned"]); const t = await new Response(p.stdout).text(); r.B6 = t.trim() === "spawned" ? "PASS" : "FAIL " + t; } catch (e) { r.B6 = "FAIL " + e; }
for (const k of Object.keys(r).sort()) console.log(`${k} ${r[k]}`);
TS
chmod 644 "$ROOT/tmp/smoke.ts"
V=$(pr 1 'bun --version' 2>&1 | tail -1); echo "B1 bun --version: $V" | tee "$OUT/result.txt"
pr 1 'bun /tmp/smoke.ts' 2>&1 | tee -a "$OUT/result.txt"
AFTER=$(sha256sum "$ROOT/home/codex1/.codex/auth.json" | cut -d' ' -f1)$(stat -c %Y "$ROOT/home/codex1/.codex/auth.json")
[ "$BEFORE" = "$AFTER" ] && echo "B7 PASS fixture auth.json unchanged" | tee -a "$OUT/result.txt" || echo "B7 FAIL fixture auth.json changed" | tee -a "$OUT/result.txt"
echo "--- summary"; cat "$OUT/result.txt"
! grep -q FAIL "$OUT/result.txt" && grep -q '^B1 bun --version: [0-9]' "$OUT/result.txt"
