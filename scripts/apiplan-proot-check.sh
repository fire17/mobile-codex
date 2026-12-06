#!/usr/bin/env bash
# Sourced ONLY by bun-smoke.sh after the generic runtime checks, inside disposable CI.
# APIPlan candidate-specific validation; never a final APK release or a real-account test.
APIPLAN_TREE=4ba734f3e56c90a98fbe7f1cf07fcdefcb48f744
APIPLAN_SHA=20988ca69403d0135e532ce25781e1a62b86720c1a25b57dadec1fd9beef78c4
printf '%s  %s\n' "$APIPLAN_SHA" "$APIPLAN_TAR" | sha256sum -c -
echo "AP_SOURCE tree=$APIPLAN_TREE sha256=$APIPLAN_SHA"
# Verify all member paths/types before extracting the exact source-only tree into a NEW directory.
python3 -I - "$APIPLAN_TAR" "$ROOT/opt/apiplan" <<'PY'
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
# Root-owned, non-writable source in both the USERLAND ownership model and the kernel.
# Ownership records first: they live inside the source directories, which are made read-only after.
python3 -I - "$ROOT" <<'PY'
from pathlib import Path
import sys
root=Path(sys.argv[1])
for p in [root/'opt',*list((root/'opt').rglob('*'))]:
    if p.name.startswith('.proot-meta-file.'):continue
    mode='555' if p.is_dir() else '444'
    (p.parent/('.proot-meta-file.'+p.name)).write_text(mode+'\n0\n0\n')
PY
find "$ROOT/opt/apiplan" -type f -exec chmod 444 {} +
find "$ROOT/opt/apiplan" -type d -exec chmod 555 {} +
# Fingerprint original source files, excluding proot's ownership records.
source_fingerprint() {
  python3 -I - "$ROOT/opt/apiplan" <<'PY'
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
echo 'AP_COMPLETE PASS: exact candidate, two synthetic accounts, no real inference, no final APK'
