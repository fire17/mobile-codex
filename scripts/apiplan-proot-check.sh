#!/usr/bin/env bash
# Sourced ONLY by bun-smoke.sh after the generic runtime checks, inside disposable CI.
# APIPlan candidate-specific validation; never a final APK release or a real-account test.
APIPLAN_TREE=59caaa9d49e91ef3ccbbb629cd04f352fd47327f
APIPLAN_SHA=b095e45b8e20a6cfb6809e25429bce8ae7b286881f364b118255c224d61becfa
printf '%s  %s\n' "$APIPLAN_SHA" "$APIPLAN_TAR" | sha256sum -c -
echo "AP_SOURCE tree=$APIPLAN_TREE sha256=$APIPLAN_SHA"
# Verify all member paths/types (independent Python check), extracting into a SCRATCH directory as the reference copy.
REF="$WORK/apiplan-ref"
python3 -I - "$APIPLAN_TAR" "$REF" <<'PY'
import sys,tarfile
from pathlib import Path,PurePosixPath
archive,destination=sys.argv[1:]
dest=Path(destination)
dest.mkdir(parents=True,exist_ok=False)
with tarfile.open(archive) as tf:
    for m in tf.getmembers():
        p=PurePosixPath(m.name)
        assert not p.is_absolute() and '..' not in p.parts
        assert not set(p.parts)&{'.git','.deify','.claude'}
        assert m.isfile() or m.isdir(), 'special archive member refused'
    tf.extractall(dest,filter='data')
PY
# The PHONE path: the app copies the APK asset next to migrate.sh and runs `migrate.sh apiplan` as root (step 12).
cp "$APIPLAN_TAR" "$ROOT/usr/local/lib/mobilecodex/apiplan-source.tar"; chmod 644 "$ROOT/usr/local/lib/mobilecodex/apiplan-source.tar"
A1=$(pr root 'sh /usr/local/lib/mobilecodex/migrate.sh apiplan' 2>&1 | tail -2); echo "$A1"
echo "$A1" | grep -q MC_APIPLAN_OK && echo "AP_MIGRATE PASS migrate.sh apiplan unpacked /opt/apiplan" || { echo "AP_MIGRATE FAIL: $A1"; exit 1; }
A2=$(pr root 'sh /usr/local/lib/mobilecodex/migrate.sh apiplan' 2>&1 | tail -2)
echo "$A2" | grep -q 'apiplan present' && echo "AP_MIGRATE_IDEMPOTENT PASS" || { echo "AP_MIGRATE_IDEMPOTENT FAIL: $A2"; exit 1; }
# A tampered copy is refused and never replaces what is installed.
cp "$APIPLAN_TAR" "$WORK/bad.tar"; printf x >> "$WORK/bad.tar"; cp "$WORK/bad.tar" "$ROOT/usr/local/lib/mobilecodex/apiplan-source.tar"
mv "$ROOT/opt/apiplan.sha" "$WORK/apiplan.sha.keep"
A3=$(pr root 'sh /usr/local/lib/mobilecodex/migrate.sh apiplan' 2>&1 | tail -2 || true)  # expected to fail (set -e)
mv "$WORK/apiplan.sha.keep" "$ROOT/opt/apiplan.sha"; cp "$APIPLAN_TAR" "$ROOT/usr/local/lib/mobilecodex/apiplan-source.tar"
echo "$A3" | grep -q 'checksum mismatch, refused' && [ -f "$ROOT/opt/apiplan/install.sh" ] \
  && echo "AP_TAMPER_REFUSED PASS" || { echo "AP_TAMPER_REFUSED FAIL: $A3"; exit 1; }
# Fingerprint original source files, excluding proot's ownership records.
source_fingerprint() { source_fingerprint_of "$ROOT/opt/apiplan"; }
source_fingerprint_of() {
  python3 -I - "$1" <<'PY'
from pathlib import Path
import hashlib,sys
root=Path(sys.argv[1]);h=hashlib.sha256()
for p in sorted(root.rglob('*')):
    if p.is_file() and not p.name.startswith('.proot-meta-file.'):
        h.update(str(p.relative_to(root)).encode());h.update(b'\0');h.update(p.read_bytes())
print(h.hexdigest())
PY
}
SOURCE_BEFORE=$(source_fingerprint)
[ "$SOURCE_BEFORE" = "$(source_fingerprint_of "$REF")" ] && echo 'AP_CONTENT PASS /opt/apiplan == reviewed export' \
  || { echo 'AP_CONTENT FAIL'; exit 1; }
for x in install.sh bin src; do
  m=$(sed -n 1p "$ROOT/opt/apiplan/.proot-meta-file.$x"); [ "$m" = 444 ] || [ "$m" = 555 ] || { echo "AP_META FAIL $x $m"; exit 1; }
done; echo 'AP_META PASS root-owned read-only records'
# Python is a CI-only fixture dependency, not a production APIPlan dependency.
pr root 'apk add -q python3' > "$OUT/apiplan-python-install.txt" 2>&1
pr root 'U=codex2; H=/home/codex2; addgroup -g 10002 $U; adduser -D -h $H -s /bin/sh -u 10002 -G $U $U; mkdir -p $H/.codex $H/.tmp; chown -R 10002:10002 $H; chmod 700 $H'
printf '700\n10002\n10002\n' > "$ROOT/home/.proot-meta-file.codex2"
for d in .codex .tmp; do printf '700\n10002\n10002\n' > "$ROOT/home/codex2/.proot-meta-file.$d"; done
cp "$REPO_ROOT/scripts/apiplan-phone-fixture.py" "$ROOT/tmp/apiplan-phone-fixture.py"
chmod 644 "$ROOT/tmp/apiplan-phone-fixture.py"
for n in 1 2; do
  # Only synthetic credentials are ever created, and the runner refuses an unmarked file.
  printf '{"mobilecodex_test_fixture":true,"tokens":{"access_token":"fixture-not-a-token","account_id":"synthetic"}}\n' > "$ROOT/home/codex$n/.codex/auth.json"
  printf '600\n%s\n%s\n' "$((10000+n))" "$((10000+n))" > "$ROOT/home/codex$n/.codex/.proot-meta-file.auth.json"
  pr "$n" 'python3 -I /tmp/apiplan-phone-fixture.py --root /opt/apiplan' | tee "$OUT/apiplan-codex$n.txt"
  grep -q "^AP_ACCOUNT PASS codex$n" "$OUT/apiplan-codex$n.txt"
  [ "$(grep -c '^AP_AUTH PASS ' "$OUT/apiplan-codex$n.txt")" = 4 ]
  if pr "$n" 'test -w /opt/apiplan'; then echo 'AP_SOURCE_READONLY FAIL'; exit 1; fi
  echo "AP_SOURCE_READONLY PASS account=codex$n"
done
# Reconcile content, not just process exit status: fixture source must not mutate on install or inference.
[ "$(source_fingerprint)" = "$SOURCE_BEFORE" ] && echo 'AP_SOURCE_UNCHANGED PASS' || { echo 'AP_SOURCE_UNCHANGED FAIL'; exit 1; }
if pr 2 'cat /home/codex1/.codex/auth.json >/dev/null 2>&1'; then echo 'AP_CROSS_AUTH FAIL'; exit 1; fi
echo 'AP_CROSS_AUTH PASS codex2 cannot read codex1 auth'
if pr 2 'ls /home/codex1/.apiplan >/dev/null 2>&1'; then echo 'AP_CROSS_STATE FAIL'; exit 1; fi
echo 'AP_CROSS_STATE PASS codex2 cannot list codex1 state'
if pr 2 'printf x >> /home/codex1/.local/bin/apiplan 2>/dev/null'; then echo 'AP_CROSS_SHIM FAIL'; exit 1; fi
echo 'AP_CROSS_SHIM PASS codex2 cannot modify codex1 shim'
# The PHONE path per account: `migrate.sh user 12` as the account itself (what Migrations.java runs).
for n in 1 2; do
  # start from no APIPlan state at all, so step 12 alone must produce the commands (disposable CI accounts only)
  pr "$n" 'rm -rf "$HOME/.apiplan" "$HOME/.local/bin"'
  [ ! -e "$ROOT/home/codex$n/.local/bin/apiplan" ] || { echo "AP_USER12 FAIL could not reset codex$n"; exit 1; }
  b=$(sha256sum "$ROOT/home/codex$n/.codex/auth.json" | cut -d' ' -f1)
  U=$(pr "$n" 'sh /usr/local/lib/mobilecodex/migrate.sh user 12' 2>&1 | tail -2); echo "$U"
  echo "$U" | grep -q "apiplan installed for codex$n" && echo "$U" | grep -q MC_STEP_OK \
    && [ -f "$ROOT/home/codex$n/.apiplan/.mc-source-sha" ] && [ -f "$ROOT/home/codex$n/.local/bin/apiplan" ] \
    || { echo "AP_USER12 FAIL codex$n"; exit 1; }
  [ "$(sha256sum "$ROOT/home/codex$n/.codex/auth.json" | cut -d' ' -f1)" = "$b" ] || { echo "AP_USER12 FAIL auth changed codex$n"; exit 1; }
  [ ! -e "$ROOT/home/codex$n/.kimi" ] && [ ! -e "$ROOT/home/codex$n/.kimi-code" ] || { echo "AP_USER12 FAIL kimi codex$n"; exit 1; }
  [ "$(pr "$n" 'command -v apiplan' 2>&1 | tail -1)" = "/home/codex$n/.local/bin/apiplan" ] || [ "$(pr "$n" 'PATH="$PATH:$HOME/.local/bin" command -v apiplan' 2>&1 | tail -1)" = "/home/codex$n/.local/bin/apiplan" ] \
    || { echo "AP_USER12 FAIL apiplan not resolvable codex$n"; exit 1; }
  echo "AP_USER12 PASS codex$n (migrate.sh user 12; auth unchanged; no Kimi)"
done
if pr 2 'cat /home/codex1/.apiplan/.mc-install.log >/dev/null 2>&1'; then echo 'AP_CROSS_LOG FAIL'; exit 1; fi
echo 'AP_CROSS_LOG PASS codex2 cannot read codex1 install log'
[ "$(source_fingerprint)" = "$SOURCE_BEFORE" ] || { echo 'AP_SOURCE_UNCHANGED FAIL after user 12'; exit 1; }
# The app's Start button: serve with the account's own --key-file key (as codex1, loopback). Then the APIPlan owner's
# check: after `keys new`, the owner key still works and a keyless caller is refused. No inference: /health + /v1/models.
# One guest session for all of it: proot runs with --kill-on-exit, so a server started in one `pr` call dies when it returns.
cat > "$ROOT/tmp/ap-serve-check.sh" <<'SH'
set -u
export APIPLAN_HOME="$HOME/.apiplan" APIPLAN_BIN="$HOME/.local/bin" APIPLAN_CODEX_AUTH="$CODEX_HOME/auth.json" NO_COLOR=1
# same PATH as the app gives an account (Linux.java: PATH + ":" + home + "/.local/bin")
export PATH="$PATH:$HOME/.local/bin"
unset APIPLAN_OLLAMA APIPLAN_KIMI_HOME KIMI_CODE_HOME APIPLAN_KIMI_AUTH APIPLAN_KIMI_POOL_DIR
K="$HOME/.apiplan/serve.key"; head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n' > "$K"; chmod 600 "$K"
apiplan serve --port 8787 --key-file "$K" > "$HOME/.tmp/serve.log" 2>&1 &
SP=$!
code() { python3 -I -c 'import sys,urllib.request as u
r=u.Request("http://127.0.0.1:8787"+sys.argv[1])
k=sys.argv[2] if len(sys.argv)>2 else ""
k and r.add_header("Authorization","Bearer "+k)
try: print(u.urlopen(r,timeout=5).status)
except Exception as e: print(getattr(e,"code",0))' "$@"; }
KEY=$(cat "$K"); i=0
while [ $i -lt 90 ]; do [ "$(code /health)" = 200 ] && break; i=$((i+1)); sleep 1; done
if [ "$(code /health)" = 200 ]; then echo "AP_SERVE PASS /health 200 (after ${i}s)"; else echo "AP_SERVE FAIL"; tail -8 "$HOME/.tmp/serve.log"; kill $SP; exit 1; fi
c=$(code /v1/models "$KEY"); [ "$c" = 200 ] && echo 'AP_SERVE_KEY PASS owner key /v1/models 200' || { echo "AP_SERVE_KEY FAIL got $c"; kill $SP; exit 1; }
apiplan keys new ci-subkey > /dev/null 2>&1
c=$(code /v1/models "$KEY"); [ "$c" = 200 ] && echo 'AP_KEYS_OWNER PASS owner key still 200 after keys new' || { echo "AP_KEYS_OWNER FAIL got $c"; kill $SP; exit 1; }
c=$(code /v1/models); [ "$c" = 401 ] && echo 'AP_KEYS_KEYLESS PASS keyless refused 401 after keys new' || { echo "AP_KEYS_KEYLESS FAIL got $c"; kill $SP; exit 1; }
kill $SP 2>/dev/null; echo AP_SERVE_DONE
SH
chmod 644 "$ROOT/tmp/ap-serve-check.sh"
# capture without letting set -e/pipefail end the script before the evidence is printed
SV=$(pr 1 'sh /tmp/ap-serve-check.sh' 2>&1) || true
printf '%s\n' "$SV" | tail -25
case "$SV" in *AP_SERVE_DONE*) ;; *) echo 'AP_SERVE_CHECK FAIL (output above)'; exit 1 ;; esac
echo 'AP_COMPLETE PASS: exact candidate, two synthetic accounts, no real inference, no final APK'
