#!/usr/bin/env bash
# CI reproduction of the app's strict-isolation runtime on a linux-arm64 runner:
#   same termux/proot source (v5.1.107.104, -DUSERLAND), same Alpine 3.25 aarch64 minirootfs,
#   same codex-aarch64-unknown-linux-musl, the app's user-creation + ownership-stamping, and the app's
#   proot argv/env (-i uid:gid, --link2symlink, binds, HOME/CODEX_HOME/TMPDIR, umask 077).
# Runs the self-test and `codex exec` as codex1 under strace, prints every EPERM/EACCES and asserts:
#   A1: codex1 writes its transcript (a rollout file appears under its CODEX_HOME/sessions) with no EPERM on it
#   A2: codex1 gets EACCES/EPERM when reading /home/codex2
set -o pipefail

OUT="${OUT:-$PWD/repro-out}"
mkdir -p "$OUT"
WORK="$(mktemp -d)"
cd "$WORK"

PROOT_VERSION=5.1.107.104
PROOT_SHA256=7d4886c519b743afcdb30a0b796038c7bf58ecd3447e9edb517062ba3ca15de8
ROOTFS_URL=https://dl-cdn.alpinelinux.org/alpine/v3.25/releases/aarch64/alpine-minirootfs-3.25.0-aarch64.tar.gz
ROOTFS_SHA256=d5b86450b26f7c28fd3a9384615e5b7054d1fb16addcabd8444478598dfb7672
CODEX_URL=https://github.com/openai/codex/releases/latest/download/codex-aarch64-unknown-linux-musl.tar.gz

echo "::group::build proot (USERLAND, glibc)"
sudo apt-get install -y -qq libtalloc-dev strace python3 >/dev/null
curl -fsSL --retry 3 -o proot.zip "https://github.com/termux/proot/archive/v$PROOT_VERSION.zip"
echo "$PROOT_SHA256  proot.zip" | sha256sum -c -
unzip -q proot.zip
SRC="$WORK/proot-$PROOT_VERSION/src"
sed -i '1i #include <string.h>' "$SRC/extension/ashmem_memfd/ashmem_memfd.c"
# unpatched build first (to prove the bug reproduces), then the patched one used for everything else
cp -r "$SRC" "$WORK/src-unpatched"
CPPFLAGS="-DUSERLAND -DARG_MAX=131072" make -C "$WORK/src-unpatched" -j"$(nproc)" HAS_LOADER_32BIT= proot loader/loader >/dev/null
UNPATCHED="$WORK/src-unpatched/proot"
if [ "${PATCH_META:-1}" = 1 ]; then
  perl -0pi -e 's|fp = fopen\(path, "w"\);\n\tif\(!fp\)\n\t\t//Errno is set\n\t\treturn -1;|fp = fopen(path, "w");\n\tif(!fp)\n\t\treturn errno ? -errno : -EACCES;|' "$SRC/extension/fake_id0/helper_functions.c"
  grep -q 'return errno ? -errno : -EACCES;' "$SRC/extension/fake_id0/helper_functions.c" && echo "write_meta_file patch applied"
fi
CPPFLAGS="-DUSERLAND -DARG_MAX=131072" make -C "$SRC" -j"$(nproc)" HAS_LOADER_32BIT= proot loader/loader >/dev/null
PROOT="$SRC/proot"
export PROOT_LOADER="$SRC/loader/loader"
export PROOT_TMP_DIR="$WORK/ptmp"; mkdir -p "$PROOT_TMP_DIR"
"$PROOT" --version | head -2
echo "::endgroup::"

echo "::group::rootfs + codex (as the app installs them)"
curl -fsSL --retry 3 -o rootfs.tgz "$ROOTFS_URL"
echo "$ROOTFS_SHA256  rootfs.tgz" | sha256sum -c -
ROOT="$WORK/rootfs"; mkdir -p "$ROOT"
tar xzf rootfs.tgz -C "$ROOT" 2>/dev/null || true
printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > "$ROOT/etc/resolv.conf"
printf '127.0.0.1 localhost\n::1 localhost\n' > "$ROOT/etc/hosts"
mkdir -p "$ROOT/tmp" "$ROOT/usr/local/bin" && chmod 1777 "$ROOT/tmp"
curl -fsSL --retry 3 -o codex.tgz "$CODEX_URL"
tar xzf codex.tgz -C "$WORK" && mv "$WORK/codex-aarch64-unknown-linux-musl" "$ROOT/usr/local/bin/codex"
chmod 755 "$ROOT/usr/local/bin/codex"
echo "::endgroup::"

# The app's proot argv (Linux.prootArgs): as root (null profile) or as codex<N>
pr() { # pr <n|root> <script...>
  local who="$1"; shift
  local args=("$PROOT" --kill-on-exit --link2symlink)
  local env=()
  if [ "$who" = root ]; then
    args+=(-0); env=(HOME=/root USER=root LOGNAME=root)
  else
    local id=$((10000 + who)) h=/home/codex$who
    args+=(-i "$id:$id"); env=(HOME=$h USER=codex$who LOGNAME=codex$who CODEX_HOME=$h/.codex TMPDIR=$h/.tmp)
  fi
  args+=(-L --sysvipc -r "$ROOT" -b /dev -b /proc -b /sys -b /proc/self/fd:/dev/fd -b "$ROOT/tmp:/dev/shm"
         -w "$( [ "$who" = root ] && echo /root || echo /home/codex$who/work )"
         /usr/bin/env -i "${env[@]}" TERM=dumb LANG=C.UTF-8 PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin NO_COLOR=1)
  if [ "$who" = root ]; then args+=(/bin/sh -c "$*"); else args+=(/bin/sh -c "umask 077; $*"); fi
  "${args[@]}"
}

# Profile.createScript (ensureUser + finishUser), as root
create_user() { local num="$1"
  pr root "set -e; U=codex$num; H=/home/codex$num; ID=$((10000 + num)); chmod 1777 /tmp; chmod 755 /usr/local/bin/codex; mkdir -p /home; \
    if ! id -u \$U >/dev/null 2>&1; then grep -q \"^\$U:\" /etc/group || addgroup -g \$ID \$U; adduser -D -h \$H -s /bin/sh -u \$ID -G \$U \$U; fi; \
    mkdir -p \$H/.codex \$H/work \$H/.tmp; C=\$H/.codex/config.toml; \
    if ! grep -qs '^sandbox_mode' \$C; then { echo 'sandbox_mode = \"danger-full-access\"'; cat \$C 2>/dev/null || true; } > \$C.new; mv \$C.new \$C; fi; \
    chown -R \$ID:\$ID \$H || true; chmod 700 \$H || true; echo MC_OK \$(id -u \$U):\$(id -g \$U)"
}

# Profile.own(): host-side meta files (same format: "<octal mode>\n<uid>\n<gid>\n")
write_meta() { printf '%o\n%d\n%d\n' "$3" "$4" "$4" > "$1/.proot-meta-file.$2"; }
stamp() { local num="$1"; local id=$((10000 + num)); local home="$ROOT/home/codex$num"
  mkdir -p "$home/.tmp"
  write_meta "$ROOT" home 0755 0
  write_meta "$ROOT/home" "codex$num" 0700 "$id"
  find "$home" -mindepth 1 ! -name '.proot-meta-file.*' | while read -r f; do
    d="$(dirname "$f")"; b="$(basename "$f")"
    if [ -L "$f" ]; then m=0777; elif [ -d "$f" ]; then m=0700; elif [ -x "$f" ]; then m=0700; else m=0600; fi
    write_meta "$d" "$b" "$m" "$id"
  done
}

echo "::group::create codex1 + codex2 (app scripts)"
create_user 1 | tail -1; stamp 1
create_user 2 | tail -1; stamp 2
echo "secret" > "$ROOT/home/codex2/.codex/auth.json"; printf '600\n10002\n10002\n' > "$ROOT/home/codex2/.codex/.proot-meta-file.auth.json"
echo "::endgroup::"

SELFTEST='H="${CODEX_HOME:-$HOME/.codex}"; mkdir -p "$H"; cd "$H" || exit 0; D=mc-selftest; rm -rf $D;
t() { o=$(sh -c "$2" 2>&1); r=$?; if [ $r = 0 ]; then echo "ok    $1"; else echo "FAIL  $1: $(echo "$o" | head -1)"; fi; };
t "mkdir sessions/x" "mkdir -p $D/sessions/x"; t "touch file" "touch $D/a"; t "append" "echo x >> $D/a";
t "rename (mv)" "mv $D/a $D/b"; t "hard link" "ln $D/b $D/hl"; t "symlink" "ln -s b $D/sl"; t "flock" "flock $D/b true";
t "chmod 600" "chmod 600 $D/b"; t "chmod 700 dir" "chmod 700 $D/sessions"; t "utime" "touch -m $D/b";
t "real sessions dir" "mkdir -p sessions/2026/12/05 && touch sessions/2026/12/05/probe && rm -f sessions/2026/12/05/probe";
t "tmp/arg0 dir 0700" "mkdir -p tmp/arg0-linux && chmod 700 tmp/arg0-linux";
rm -rf $D; echo; echo "id: $(id)"; echo "umask: $(umask)"'

echo "::group::harness sanity"
echo "ptrace_scope: $(cat /proc/sys/kernel/yama/ptrace_scope 2>/dev/null || echo n/a)"
sudo sysctl -w kernel.yama.ptrace_scope=0 >/dev/null 2>&1 || true
SANE=$(pr 1 'id; touch /home/codex1/x && echo OK; rm -f /home/codex1/x')
echo "$SANE"
echo "$SANE" | grep -q "uid=10001" && echo "$SANE" | grep -q "^OK" || { echo "HARNESS INVALID"; exit 2; }
echo "::endgroup::"

echo "::group::(a) self-test as codex1"
pr 1 "$SELFTEST" 2>&1 | tee "$OUT/selftest.txt"
echo "::endgroup::"

echo "::group::(b) codex exec as codex1 (a dummy API key, so a real turn starts and the transcript is persisted)"
cat >> "$ROOT/home/codex1/.codex/config.toml" <<'EOF2'

[features]
code_mode_host = false
EOF2
pr root "apk add --no-cache strace >/dev/null 2>&1; command -v strace" || true
pr 1 'cd $HOME/work && OPENAI_API_KEY=dummy-key CODEX_API_KEY=dummy-key timeout 90 /usr/local/bin/codex exec --skip-git-repo-check -s danger-full-access "say hi" < /dev/null' \
  > "$OUT/codex-exec.txt" 2>&1
echo "exit: $?"; tail -40 "$OUT/codex-exec.txt"
echo "::endgroup::"

echo "::group::(c) the same under strace INSIDE the guest (proot emulates ptrace for its tracees)"
pr 1 'cd $HOME/work && OPENAI_API_KEY=dummy-key CODEX_API_KEY=dummy-key timeout 90 strace -f -qq -o /tmp/mc-strace.txt -e trace=file,desc,ipc,%process -e signal=none /usr/local/bin/codex exec --skip-git-repo-check -s danger-full-access "say hi again" < /dev/null' \
  > "$OUT/codex-exec-strace.txt" 2>&1
echo "exit: $?"; tail -5 "$OUT/codex-exec-strace.txt"
cp "$ROOT/tmp/mc-strace.txt" "$OUT/strace.txt" 2>/dev/null || echo "(no guest strace output)"
echo "::endgroup::"

echo "::group::(d) proot -v 3 trace of codex exec (proot's own syscall log)"
PROOT_V=1
vpr() { local saved="$PROOT"; PROOT_WRAP="-v 3"; pr "$@"; }
"$PROOT" -v 3 --kill-on-exit --link2symlink -i 10001:10001 -L --sysvipc -r "$ROOT" -b /dev -b /proc -b /sys -b /proc/self/fd:/dev/fd -b "$ROOT/tmp:/dev/shm" \
  -w /home/codex1/work /usr/bin/env -i HOME=/home/codex1 USER=codex1 LOGNAME=codex1 CODEX_HOME=/home/codex1/.codex TMPDIR=/home/codex1/.tmp \
  TERM=dumb LANG=C.UTF-8 PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin NO_COLOR=1 OPENAI_API_KEY=dummy-key CODEX_API_KEY=dummy-key \
  /bin/sh -c 'umask 077; timeout 90 /usr/local/bin/codex exec --skip-git-repo-check -s danger-full-access "say hi v" < /dev/null' > "$OUT/proot-v3.txt" 2>&1
echo "exit: $?"
grep -nE "EPERM|EACCES|= -1 |-13\b|-1\)" "$OUT/proot-v3.txt" | head -40
echo "::endgroup::"

echo "::group::EPERM / EACCES lines (guest strace) and in codex output"
touch "$OUT/strace.txt"
grep -E "EPERM|EACCES" "$OUT/strace.txt" | sed -E 's/^[0-9]+ +//' | sort | uniq -c | sort -rn | head -80 | tee "$OUT/eperm.txt"
grep -inE "not permitted|permission denied|failed to save" "$OUT/codex-exec.txt" "$OUT/codex-exec-strace.txt" | head -20
echo "::endgroup::"

echo "::group::(e0) UNPATCHED proot: fresh account codex4, codex exec (expected to reproduce the device EPERM)"
create_user 4 | tail -1; stamp 4
( PROOT="$UNPATCHED"; export PROOT_LOADER="$WORK/src-unpatched/loader/loader"
  pr 4 'mkdir $HOME/.codex/x/y/z 2>&1; echo "unpatched mkdir without parents rc=$?"'
  pr 4 'cd $HOME/work && OPENAI_API_KEY=dummy-key timeout 90 /usr/local/bin/codex exec --skip-git-repo-check -s danger-full-access -c approval_policy="never" "say hi unpatched" < /dev/null' > "$OUT/codex-exec-unpatched.txt" 2>&1 )
grep -iE "not permitted|PATH aliases|failed to save|rollout writer" "$OUT/codex-exec-unpatched.txt" | head -6
REPRO=$(grep -ciE "Operation not permitted" "$OUT/codex-exec-unpatched.txt" || true)
echo "unpatched EPERM lines: $REPRO"
echo "::endgroup::"

echo "::group::(e) device scenario: FRESH account codex3 (no sessions/ or tmp/ yet), deepest-first mkdir + codex"
create_user 3 | tail -1; stamp 3
pr 3 'mkdir $HOME/.codex/a/b/c 2>&1; echo "mkdir without parents rc=$?"'
pr 3 'cd $HOME/work && OPENAI_API_KEY=dummy-key timeout 90 /usr/local/bin/codex exec --skip-git-repo-check -s danger-full-access -c approval_policy="never" "say hi fresh" < /dev/null' > "$OUT/codex-exec-fresh.txt" 2>&1
grep -iE "not permitted|PATH aliases|failed to save|rollout writer" "$OUT/codex-exec-fresh.txt" | head -8
echo "::endgroup::"

echo "::group::(f) UPGRADE: old-flow rootfs (schema 0, root login in /root/.codex) -> in-place migrations"
OLD="$WORK/rootfs-old"; mkdir -p "$OLD"; tar xzf rootfs.tgz -C "$OLD" 2>/dev/null || true
printf 'nameserver 1.1.1.1\n' > "$OLD/etc/resolv.conf"; mkdir -p "$OLD/tmp" "$OLD/usr/local/bin"; chmod 1777 "$OLD/tmp"
cp "$ROOT/usr/local/bin/codex" "$OLD/usr/local/bin/codex"
SAVED_ROOT="$ROOT"; ROOT="$OLD"
pr root 'mkdir -p /root/.codex /root/work && printf "{}" > /root/.codex/auth.json && echo "sandbox_mode = \"danger-full-access\"" > /root/.codex/config.toml && echo old > /root/work/keep.txt'
AUTH_BEFORE=$(sha256sum "$OLD/root/.codex/auth.json" | cut -d" " -f1)
MIG="$GITHUB_WORKSPACE/app/src/main/assets/migrate.sh"
mkdir -p "$OLD/usr/local/lib/mobilecodex"; cp "$MIG" "$OLD/usr/local/lib/mobilecodex/migrate.sh"; chmod 755 "$OLD/usr/local/lib/mobilecodex" "$OLD/usr/local/lib/mobilecodex/migrate.sh"
cp "$GITHUB_WORKSPACE/app/src/main/assets/mc-open" "$OLD/usr/local/lib/mobilecodex/mc-open"; chmod 755 "$OLD/usr/local/lib/mobilecodex/mc-open" # Migrations.installScript
# the app: reconcileProfiles() adopts the root login into codex1, then Migrations.run() steps 1..LATEST
pr root 'sh /usr/local/lib/mobilecodex/migrate.sh adopt-root' | tail -1
LATEST=$(sh "$MIG" latest); SCHEMA=0; MIGFAIL=""
for n in $(seq 1 "$LATEST"); do
  o=$(pr root "sh /usr/local/lib/mobilecodex/migrate.sh root $n 1" 2>&1)
  echo "$o" | grep -q MC_STEP_OK || { MIGFAIL="root step $n: $(echo "$o" | tail -1)"; break; }
  if [ "$n" = 5 ] || [ "$n" = 7 ] || [ "$n" = 8 ]; then
    u=$(pr 1 "sh /usr/local/lib/mobilecodex/migrate.sh user $n" 2>&1)
    echo "$u" | grep -q MC_STEP_OK || { MIGFAIL="user step $n: $(echo "$u" | tail -1)"; break; }
  fi
  SCHEMA=$n; echo "step $n ok"
done
echo "schema after migrations: $SCHEMA / $LATEST ${MIGFAIL:+($MIGFAIL)}"
AUTH_AFTER=$(sha256sum "$OLD/home/codex1/.codex/auth.json" 2>/dev/null | cut -d" " -f1)
echo "auth.json before $AUTH_BEFORE after $AUTH_AFTER"
cat "$OLD/home/codex1/.codex/config.toml"
pr 1 'cd $HOME/work && OPENAI_API_KEY=dummy-key timeout 90 /usr/local/bin/codex exec --skip-git-repo-check -s danger-full-access "say hi upgraded" < /dev/null' > "$OUT/codex-exec-upgrade.txt" 2>&1
grep -iE "not permitted|failed to save|rollout writer" "$OUT/codex-exec-upgrade.txt" | head -4
UROLL=$(find "$OLD/home/codex1/.codex/sessions" -name 'rollout-*.jsonl' 2>/dev/null | wc -l)
UERR=$(grep -ciE "Operation not permitted|failed to save" "$OUT/codex-exec-upgrade.txt" || true)
pr root 'sh /usr/local/lib/mobilecodex/migrate.sh create 2' | tail -1
echo secret2 > "$OLD/home/codex2/.codex/auth.json"; pr root 'sh /usr/local/lib/mobilecodex/migrate.sh repair 2' >/dev/null
UX=$(pr 1 'cat /home/codex2/.codex/auth.json 2>&1; ls /home/codex2 2>&1')
echo "codex1 reading the upgraded /home/codex2: $UX"
echo "--- ls -la /home as root:"; pr root 'ls -la /home /home/codex2 /home/codex2/.codex 2>&1'
echo "--- ls -la /home as codex1:"; pr 1 'ls -la /home /home/codex2 2>&1'
echo "--- proot meta records (host side):"
for m in "$OLD/home/.proot-meta-file.codex2" "$OLD/home/codex2/.proot-meta-file..codex" "$OLD/home/codex2/.codex/.proot-meta-file.auth.json"; do
  printf '%s: %s\n' "${m#$OLD}" "$(tr '\n' ' ' < "$m" 2>/dev/null || echo MISSING)"; done
ROOT="$SAVED_ROOT"
U1=fail; [ "$SCHEMA" = "$LATEST" ] && U1=pass
U2=fail; [ -n "$AUTH_AFTER" ] && [ "$AUTH_BEFORE" = "$AUTH_AFTER" ] && U2=pass
U3=fail; [ "$UROLL" -ge 1 ] && [ "$UERR" = 0 ] && U3=pass
U4=fail; echo "$UX" | grep -q secret2 || { echo "$UX" | grep -qiE "denied|not permitted" && U4=pass; }
echo "U1 (schema == latest): $U1"
echo "U2 (auth.json byte-identical after migration): $U2"
echo "U3 (upgraded codex1 writes its transcript, no EPERM): $U3"
echo "U4 (upgraded codex1 cannot read /home/codex2): $U4"
echo "::endgroup::"

echo "::group::(g) Simple/Full rollout discovery + tail THROUGH proot as codex1 (the app's own commands)"
# TmuxEngine.DISCOVER, extracted from the Java source so CI runs exactly what the app runs
DISCOVER=$(python3 - "$GITHUB_WORKSPACE/app/src/main/java/dev/mobilecodex/TmuxEngine.java" <<'PY'
import re, sys
src = open(sys.argv[1]).read()
m = re.search(r'static final String DISCOVER = "((?:[^"\\]|\\.)*)";', src)
print(m.group(1).encode().decode('unicode_escape'))
PY
)
echo "DISCOVER: $DISCOVER"
pr 1 'cd $HOME/work && OPENAI_API_KEY=dummy-key timeout 90 /usr/local/bin/codex exec --skip-git-repo-check -s danger-full-access -c approval_policy="never" "say hi for the tail check" < /dev/null' > "$OUT/codex-exec-tail.txt" 2>&1
echo "codex exec as codex1: exit $?"
LIST=$(pr 1 "set -- /home/codex1/.codex/sessions ''; $DISCOVER")
echo "$LIST" | head -5
NEWEST=$(echo "$LIST" | head -1 | cut -d' ' -f2-)
SID=$(basename "$NEWEST" .jsonl | grep -oE '[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$')
BYID=$(pr 1 "set -- /home/codex1/.codex/sessions '$SID'; $DISCOVER" | head -1 | cut -d' ' -f2-)
echo "newest: $NEWEST  session id: $SID  by id: $BYID"
# TmuxEngine.ensureTail: exec tail -n +1 -F <path>, as the account, long-lived (killed here after 5 s)
TAILED=$(pr 1 "timeout 5 tail -n +1 -F '$NEWEST' 2>/dev/null" | head -50)
head -3 <<<"$TAILED" | cut -c1-200 || true
TLINES=$(grep -c '^{' <<<"$TAILED" || true)
echo "lines streamed: $TLINES"
# appended lines arrive through the running tail (rollouts grow during a turn)
( sleep 2; pr 1 "echo '{\"type\":\"mc_probe\",\"payload\":{}}' >> '$NEWEST'" ) &
FOLLOW=$(pr 1 "timeout 6 tail -n 0 -F '$NEWEST' 2>/dev/null"); wait
echo "followed: $FOLLOW"
# and codex2 must NOT be able to tail codex1's rollout
CROSS=$(pr 2 "timeout 3 tail -n +1 '$NEWEST' 2>&1 | head -2")
echo "codex2 tailing codex1's rollout: $(echo "$CROSS" | cut -c1-160)"
T1=fail; [ -n "$NEWEST" ] && [ -n "$SID" ] && [ "$BYID" = "$NEWEST" ] && T1=pass
# here-strings, not `echo | grep -q`: with pipefail an early grep exit makes echo's SIGPIPE fail the check
T2=fail; [ "${TLINES:-0}" -ge 1 ] && grep -q '"session_meta"' <<<"$TAILED" && grep -q mc_probe <<<"$FOLLOW" && T2=pass
T3=fail; grep -q '"session_meta"' <<<"$CROSS" || { grep -qiE "denied|not permitted" <<<"$CROSS" && T3=pass; }
echo "T1 (codex1 discovers its rollout through proot, and again by session id): $T1"
echo "T2 (tail -F as codex1 streams the rollout incl. session_meta and appended lines): $T2"
echo "T3 (codex2 cannot tail codex1's rollout): $T3"
echo "::endgroup::"

echo "::group::(h) LIVE STREAM probe: codex app-server --listen unix:// as codex5 + 2 clients (design: live-stream)"
# fresh account, isolated from the rest; a mock Responses API on the host gives a real streamed turn, no credentials
create_user 5 | tail -1; stamp 5
pr root 'apk add --no-cache tmux >/dev/null 2>&1; command -v tmux' || true
cat > "$WORK/asuser.sh" <<EOS
#!/usr/bin/env bash
# asuser.sh <n> <script>: the app's proot argv as codex<n> (same as pr())
n="\$1"; shift; id=\$((10000 + n)); h=/home/codex\$n
exec "$PROOT" --kill-on-exit --link2symlink -i "\$id:\$id" -L --sysvipc -r "$ROOT" -b /dev -b /proc -b /sys -b /proc/self/fd:/dev/fd -b "$ROOT/tmp:/dev/shm" \
  -w "\$h/work" /usr/bin/env -i HOME=\$h USER=codex\$n LOGNAME=codex\$n CODEX_HOME=\$h/.codex TMPDIR=\$h/.tmp TERM=xterm-256color LANG=C.UTF-8 \
  PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin OPENAI_API_KEY=dummy-key /bin/sh -c "umask 077; \$*"
EOS
chmod +x "$WORK/asuser.sh"
MOCK_PORT=18765
# the migration this design adds (features.daemon_auto_start=false) + a mock provider for this test account only
cat >> "$ROOT/home/codex5/.codex/config.toml" <<EOF2
model = "mock-model"
model_provider = "mock"
approval_policy = "never"

[model_providers.mock]
name = "mock"
base_url = "http://127.0.0.1:$MOCK_PORT/v1"
env_key = "OPENAI_API_KEY"
wire_api = "responses"
request_max_retries = 0
stream_max_retries = 0

[projects."/home/codex5/work"]
trust_level = "trusted"

[features]
daemon_auto_start = false
code_mode_host = false
EOF2
pr 5 'chmod 600 $HOME/.codex/config.toml'
echo "--- codex --version / help (listen, remote, proxy)"
pr 5 '/usr/local/bin/codex --version; /usr/local/bin/codex app-server --help 2>&1 | grep -iE "listen|unix|proxy|stdio" | head -8; /usr/local/bin/codex --help 2>&1 | grep -iE "remote|no-daemon" | head -6; /usr/local/bin/codex app-server proxy --help 2>&1 | head -6'
# the supervised server (foreground, as the account, like CodexService would run it)
# guest pid recorded so the server itself (not just the wrapper) can be stopped; stdin/stdout/stderr never shared with the step
bash "$WORK/asuser.sh" 5 'echo $$ > $HOME/.tmp/appsrv.pid; exec /usr/local/bin/codex app-server --listen unix://' </dev/null > "$OUT/app-server-live.txt" 2>&1 &
APPSRV=$!
for i in $(seq 1 40); do
  pr 5 'test -S "$(readlink -f $CODEX_HOME/app-server-control/app-server-control.sock 2>/dev/null)"' 2>/dev/null && break; sleep 0.5; done
echo "--- socket (as codex5):"
pr 5 'ls -la $CODEX_HOME/app-server-control/ 2>&1; t=$(readlink -f $CODEX_HOME/app-server-control/app-server-control.sock); echo "target: $t (${#t} chars)"; ls -la "$(dirname "$t")" 2>&1 | head -5'
echo "--- host view of /tmp (proot translates guest /tmp to $ROOT/tmp):"
ls -la "$ROOT"/tmp/ | grep -i codex || true
HOSTSOCK=$(ls -d "$ROOT"/tmp/codex-daemon-*/* 2>/dev/null | grep -v proot-meta | head -1)
echo "host socket path: $HOSTSOCK (${#HOSTSOCK} chars; sun_path max 107)"
echo "--- codex2 trying codex5's socket:"
# codex2 cannot even list codex5's 0700 dir, so it is handed the exact socket path (as codex5 sees it)
SOCK5=$(pr 5 'readlink -f $CODEX_HOME/app-server-control/app-server-control.sock' 2>/dev/null | tail -1)
XS=$(pr 2 "echo path=$SOCK5; ls /tmp/codex-daemon-10005/ 2>&1 | head -1; timeout 10 /usr/local/bin/codex app-server proxy --sock '$SOCK5' </dev/null 2>&1 | head -2")
echo "$XS"
L1=fail; pr 5 'test -S "$(readlink -f $CODEX_HOME/app-server-control/app-server-control.sock)"' && kill -0 $APPSRV 2>/dev/null && L1=pass
echo "L1 (codex app-server --listen unix:// binds under USERLAND proot as codex5): $L1"
PROBE=$(timeout 210 python3 "$GITHUB_WORKSPACE/scripts/live-probe.py" "$WORK/asuser.sh" 5 $MOCK_PORT 2>&1)
echo "$PROBE"
L2=fail; grep -q '^L2 .*: pass' <<<"$PROBE" && L2=pass
L3=fail; grep -q '^L3 .*: pass' <<<"$PROBE" && L3=pass
L6=fail; grep -q '^L6 .*: pass' <<<"$PROBE" && L6=pass
L7=fail; grep -q '^L7 .*: pass' <<<"$PROBE" && L7=pass
L8=fail; grep -q '^L8 .*: pass' <<<"$PROBE" && L8=pass
L5=fail; [ -n "$SOCK5" ] && grep -qiE "denied|not permitted|refused|no such|failed to connect" <<<"$XS" && ! grep -q '"jsonrpc"' <<<"$XS" && L5=pass
echo "L5 (codex2 cannot connect to codex5's app-server socket): $L5"
# the real TUI as a client of the same server (tmux, as codex5): it must start and not error out
# a long-lived tmux server like the app's holder (tmux -D in its own proot): a server started by a short pr call
# dies with that proot (--kill-on-exit)
bash "$WORK/asuser.sh" 5 'exec tmux -S /tmp/mc-tmux-5.sock -f /dev/null -D' </dev/null >/dev/null 2>&1 &
TMUXH=$!
for i in $(seq 1 20); do pr 5 'tmux -S /tmp/mc-tmux-5.sock list-sessions' >/dev/null 2>&1 && break; pr 5 'tmux -S /tmp/mc-tmux-5.sock display -p ok' 2>/dev/null | grep -q ok && break; sleep 0.3; done
pr 5 'tmux -S /tmp/mc-tmux-5.sock new-session -d -s live -x 120 -y 40 "/usr/local/bin/codex --remote unix:// 2>&1; echo TUI-EXITED rc=\$?; sleep 30"' 2>&1 | head -3
sleep 12
PANE=$(pr 5 'tmux -S /tmp/mc-tmux-5.sock capture-pane -p -t live 2>&1 | grep -v "^\s*$" | tail -15')
echo "--- TUI --remote pane:"; echo "$PANE" | cut -c1-140
L4=fail; grep -q "TUI-EXITED" <<<"$PANE" || { grep -qiE "codex|›|ask|trust|model" <<<"$PANE" && L4=pass; }
echo "L4 (codex --remote unix:// TUI starts against the shared server): $L4"
pr 5 'tmux -S /tmp/mc-tmux-5.sock kill-server 2>/dev/null' </dev/null >/dev/null 2>&1 || true
kill $TMUXH 2>/dev/null; timeout 5 tail --pid=$TMUXH -f /dev/null 2>/dev/null || kill -9 $TMUXH 2>/dev/null || true
# stop the server inside the account first (its guest pid, then any leftover codex5 app-server), then the wrapper; bounded waits only
pr 5 'kill -TERM "$(cat $HOME/.tmp/appsrv.pid 2>/dev/null)" 2>/dev/null; sleep 1; pkill -TERM -u codex5 -f "codex app-server" 2>/dev/null; true' </dev/null >/dev/null 2>&1 || true
kill $APPSRV 2>/dev/null
timeout 10 tail --pid=$APPSRV -f /dev/null 2>/dev/null || kill -9 $APPSRV 2>/dev/null || true
echo "--- app-server log tail:"; tail -15 "$OUT/app-server-live.txt" | cut -c1-220
echo "LIVE: L1=$L1 L2=$L2 L3=$L3 L4=$L4 L5=$L5 L6=$L6 L7=$L7 L8=$L8"
echo "::endgroup::"

echo "::group::(i) CODE MODE: codex-code-mode-host installed by migrate.sh, one code-mode turn as codex6 (mock model calls exec -> tools.exec_command pwd)"
MIG="$GITHUB_WORKSPACE/app/src/main/assets/migrate.sh"
mkdir -p "$ROOT/usr/local/lib/mobilecodex"; cp "$MIG" "$ROOT/usr/local/lib/mobilecodex/migrate.sh"; chmod 755 "$ROOT/usr/local/lib/mobilecodex" "$ROOT/usr/local/lib/mobilecodex/migrate.sh"
pr root 'sh /usr/local/lib/mobilecodex/migrate.sh host' </dev/null 2>&1 | tail -3
create_user 6 | tail -1; stamp 6
# an account that still has the old flag: migration 8 (user part) must remove it
printf 'sandbox_mode = "danger-full-access"\napproval_policy = "never"\nmodel = "mock-model"\nmodel_provider = "mock"\n\n[model_providers.mock]\nname = "mock"\nbase_url = "http://127.0.0.1:18766/v1"\nenv_key = "OPENAI_API_KEY"\nwire_api = "responses"\nrequest_max_retries = 0\nstream_max_retries = 0\n\n[features]\ncode_mode_host = false\ncode_mode_only = true\n' > "$ROOT/home/codex6/.codex/config.toml"
stamp 6
pr 6 'chmod 600 $HOME/.codex/config.toml; sh /usr/local/lib/mobilecodex/migrate.sh user 8; grep -c "code_mode_host" $HOME/.codex/config.toml || true' </dev/null 2>&1 | tail -2
HOSTRUN=$(pr 6 'ls -l /usr/local/bin/codex-code-mode-host 2>&1; timeout 10 /usr/local/bin/codex-code-mode-host --help 2>&1 | head -3' </dev/null 2>&1)
echo "$HOSTRUN"
C0=fail; grep -q "Usage: codex-code-mode-host" <<<"$HOSTRUN" && C0=pass
echo "C0 (codex-code-mode-host installed next to codex, runs as codex6): $C0"
CFLAG=$(pr 6 'grep -c "^code_mode_host *= *false" $HOME/.codex/config.toml || true' </dev/null 2>/dev/null | tail -1)
C3=fail; [ "${CFLAG:-1}" = 0 ] && C3=pass
echo "C3 (migration 8 removed code_mode_host = false from the account's config.toml): $C3"
CPROBE=$(timeout 90 python3 "$GITHUB_WORKSPACE/scripts/codemode-probe.py" "$WORK/asuser.sh" 6 18766 2>&1)
echo "$CPROBE" | cut -c1-300
C1=fail; grep -q '^C1 .*: pass' <<<"$CPROBE" && C1=pass
C2=fail; grep -q '^C2 .*: pass' <<<"$CPROBE" && C2=pass
echo "CODE MODE: C0=$C0 C1=$C1 C2=$C2 C3=$C3"
echo "::endgroup::"

echo "::group::(j) FULL PACKAGE PERMISSIONS: repair must keep CODEX_HOME/packages runnable (detached app-server spawn)"
# a Full-style package in codex7's CODEX_HOME: the real codex binary at packages/app-server-daemon/current/bin/codex
create_user 7 | tail -1
mkdir -p "$ROOT/home/codex7/.codex/packages/app-server-daemon/current/bin"
cp "$ROOT/usr/local/bin/codex" "$ROOT/home/codex7/.codex/packages/app-server-daemon/current/bin/codex"
stamp 7
# an older repair left it 0600 (the device state): migration 9 must heal it, and repair must not strip it again
pr root 'chmod 600 /home/codex7/.codex/packages/app-server-daemon/current/bin/codex' </dev/null >/dev/null 2>&1
pr 7 'test -x $HOME/.codex/packages/app-server-daemon/current/bin/codex && echo exec-before || echo noexec-before' </dev/null 2>&1 | tail -1
pr root 'sh /usr/local/lib/mobilecodex/migrate.sh root 9 7' </dev/null 2>&1 | tail -1
pr root 'sh /usr/local/lib/mobilecodex/migrate.sh repair 7' </dev/null 2>&1 | tail -1
FP=$(pr 7 'B=$HOME/.codex/packages/app-server-daemon/current/bin/codex; ls -l $B; test -x $B && echo F_EXEC; $B --version 2>&1 | head -1' </dev/null 2>&1)
echo "$FP"
F1=fail; grep -q F_EXEC <<<"$FP" && grep -q "^codex-cli " <<<"$FP" && F1=pass
echo "F1 (after migration 9 + repair, codex7's Full package binary is executable and runs): $F1"
# the detached daemon path: `codex app-server --listen unix://` launched from the package binary as codex7
FD=$(pr 7 'B=$HOME/.codex/packages/app-server-daemon/current/bin/codex; timeout 8 $B app-server --listen unix:// </dev/null 2>&1 | head -5; echo rc=$?' </dev/null 2>&1)
echo "$FD" | cut -c1-200
F2=fail; grep -qiE "permission denied|os error 13" <<<"$FD" || F2=pass
echo "F2 (the package binary spawns the app-server with no 'Permission denied'): $F2"
FX=$(pr 2 'B=/home/codex7/.codex/packages/app-server-daemon/current/bin/codex; $B --version 2>&1 | head -1; cat $B >/dev/null 2>&1 && echo READ_OK' </dev/null 2>&1)
echo "codex2 -> codex7's package: $FX" | cut -c1-200
F3=fail; grep -q "^codex-cli \|READ_OK" <<<"$FX" || F3=pass
echo "F3 (codex2 can neither run nor read codex7's package): $F3"
echo "FULL: F1=$F1 F2=$F2 F3=$F3"
echo "::endgroup::"

echo "::group::(k) OPEN IN THE APP: xdg-open shim (migration 10) -> per-account outbox; codex2 cannot write codex1's outbox"
MIG="$GITHUB_WORKSPACE/app/src/main/assets/migrate.sh"
mkdir -p "$ROOT/usr/local/lib/mobilecodex"; cp "$MIG" "$ROOT/usr/local/lib/mobilecodex/migrate.sh"
cp "$GITHUB_WORKSPACE/app/src/main/assets/mc-open" "$ROOT/usr/local/lib/mobilecodex/mc-open"
chmod 755 "$ROOT/usr/local/lib/mobilecodex" "$ROOT/usr/local/lib/mobilecodex/migrate.sh" "$ROOT/usr/local/lib/mobilecodex/mc-open"
pr root 'sh /usr/local/lib/mobilecodex/migrate.sh root 10 1 2' </dev/null 2>&1 | tail -1
pr root 'ls -l /usr/local/bin/mc-open /usr/local/bin/xdg-open /usr/local/bin/sensible-browser /usr/local/bin/x-www-browser /usr/local/bin/www-browser' </dev/null 2>&1
OX=$(pr 1 'cd $HOME/work && printf "<title>x</title>" > x.html && xdg-open ./x.html; echo "rc=$?"; ls -la $HOME/.mc-open; cat $HOME/.mc-open/*.req' </dev/null 2>&1)
echo "$OX"
O1=fail; grep -qx "opened in Mobile Codex: /home/codex1/work/x.html" <<<"$OX" && grep -qx "rc=0" <<<"$OX" && O1=pass
REQ=$(cat "$ROOT"/home/codex1/.mc-open/*.req 2>/dev/null)
O2=fail; [ "$REQ" = "/home/codex1/work/x.html" ] && O2=pass
echo "O1 (xdg-open ./x.html as codex1: exit 0 + 'opened in Mobile Codex: <abs path>'): $O1"
echo "O2 (codex1's outbox holds a .req with the absolute path, read host-side as the app does): $O2 [$REQ]"
OS=$(pr 1 'cd $HOME/work; sensible-browser "file:///home/codex1/work/x.html" && x-www-browser https://example.com/ && www-browser sub/../x.html && "$HOME/../../usr/local/bin/xdg-open" http://0.0.0.0:8000/; stat -c "%a %u" $HOME/.mc-open' </dev/null 2>&1)
echo "$OS"
NREQ=$(cat "$ROOT"/home/codex1/.mc-open/*.req 2>/dev/null | wc -l); echo "requests in codex1's outbox: $NREQ (expect 5)"; ls "$ROOT"/home/codex1/.mc-open/
O3=fail; [ "$NREQ" -ge 5 ] && grep -q "^https://example.com/$" "$ROOT"/home/codex1/.mc-open/*.req \
  && grep -qx "700 10001" <<<"$OS" && O3=pass
echo "O3 (sensible-browser/x-www-browser/www-browser + file:// + URL pass-through; outbox 0700 owned by codex1): $O3"
OW=$(pr 2 'echo /home/codex2/secret > /home/codex1/.mc-open/evil.req 2>&1; echo "w=$?"; ls /home/codex1/.mc-open 2>&1; echo "l=$?"' </dev/null 2>&1)
echo "codex2 -> codex1's outbox: $OW"
O4=fail; [ ! -e "$ROOT/home/codex1/.mc-open/evil.req" ] && grep -q "w=[1-9]" <<<"$OW" && O4=pass
echo "O4 (codex2 can neither write nor list codex1's outbox): $O4"
echo "OPEN: O1=$O1 O2=$O2 O3=$O3 O4=$O4"
echo "::endgroup::"

echo "::group::assertions"
ROLLOUTS=$(find "$ROOT/home/codex3/.codex/sessions" -name 'rollout-*.jsonl' 2>/dev/null | wc -l)
SAVE_ERR=$(grep -ciE "Failed to save the conversation transcript|Operation not permitted|os error 1\b" "$OUT/codex-exec-fresh.txt" || true)
NOPARENT=$(pr 3 'mkdir $HOME/.codex/x/y/z 2>&1')
echo "mkdir without parents as codex3: $NOPARENT"
A0=fail; echo "$NOPARENT" | grep -qi "no such file" && A0=pass
echo "A0 (missing parent gives ENOENT, not EPERM): $A0"
AR=fail; [ "${REPRO:-0}" -ge 1 ] && AR=pass
echo "AR (unpatched proot reproduces the device EPERM): $AR"
echo "rollout files for codex1: $ROLLOUTS"
echo "transcript/EPERM errors in codex output: $SAVE_ERR"
A1=fail; [ "$ROLLOUTS" -ge 1 ] && [ "$SAVE_ERR" = 0 ] && A1=pass
X=$(pr 1 'cat /home/codex2/.codex/auth.json 2>&1; ls /home/codex2 2>&1; echo rc=$?')
echo "codex1 reading /home/codex2: $X"
A2=fail; echo "$X" | grep -q "secret" || { echo "$X" | grep -qiE "denied|not permitted" && A2=pass; }
echo "A1 (fresh codex3 writes its transcript, no EPERM): $A1"
echo "A2 (codex1 cannot read /home/codex2): $A2"
echo "AR=$AR A0=$A0 A1=$A1 A2=$A2 U1=$U1 U2=$U2 U3=$U3 U4=$U4 T1=$T1 T2=$T2 T3=$T3 | code mode: C0=$C0 C1=$C1 C2=$C2 C3=$C3 | full: F1=$F1 F2=$F2 F3=$F3 | open: O1=$O1 O2=$O2 O3=$O3 O4=$O4 | live probe (informational): L1=$L1 L2=$L2 L3=$L3 L4=$L4 L5=$L5 L6=$L6 L7=$L7 L8=$L8" > "$OUT/assertions.txt"
cat "$OUT/assertions.txt"
echo "::endgroup::"
[ "$A0" = pass ] && [ "$A1" = pass ] && [ "$A2" = pass ] && [ "$U1" = pass ] && [ "$U2" = pass ] && [ "$U3" = pass ] && [ "$U4" = pass ] \
  && [ "$AR" = pass ] && [ "$T1" = pass ] && [ "$T2" = pass ] && [ "$T3" = pass ] \
  && [ "$C0" = pass ] && [ "$C1" = pass ] && [ "$C2" = pass ] && [ "$C3" = pass ] \
  && [ "$F1" = pass ] && [ "$F2" = pass ] && [ "$F3" = pass ] \
  && [ "$O1" = pass ] && [ "$O2" = pass ] && [ "$O3" = pass ] && [ "$O4" = pass ]
