#!/usr/bin/env python3
"""Bounded APIPlan phone-runtime checks. Run only inside disposable CI proot as codex1/codex2.

No real login: this script accepts only the deliberately marked fixture auth file.
Uses the exact candidate's unmodified Codex probe helper. Fetch interception and PATH
traps are scoped test instrumentation, NOT a general-purpose OS network sandbox.
"""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import subprocess
import time


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def snapshot(path):
    s = path.stat()
    return hashlib.sha256(path.read_bytes()).hexdigest(), s.st_ino, s.st_mtime_ns, s.st_size


def token(expired):
    def enc(x):
        return base64.urlsafe_b64encode(json.dumps(x).encode()).decode().rstrip('=')
    return enc({'alg': 'none'}) + '.' + enc({'exp': int(time.time()) + (-3600 if expired else 21600)}) + '.fixture'


def home_files(home):
    return {p.relative_to(home).as_posix() for p in home.rglob('*')
            if p.is_file() and not p.name.startswith('.proot-meta-file.')}


def run(root):
    home = Path(os.environ['HOME'])
    require(str(home) in ('/home/codex1', '/home/codex2'), 'requires disposable CI account HOME')
    require(os.getuid() == 10000 + int(home.name[-1]), 'must run as account, not root')
    auth = home / '.codex/auth.json'
    # Refuse to touch any file not explicitly marked by THIS synthetic CI fixture.
    require(json.loads(auth.read_text()).get('mobilecodex_test_fixture') is True, 'not a synthetic fixture')
    require(not (root / '.git').exists(), 'source must contain no Git history')
    state, commands = home / '.apiplan', home / '.local/bin'
    trap = home / '.tmp/apiplan-traps'
    trap.mkdir(parents=True, exist_ok=True)
    marker = trap / 'forbidden-command'
    network_marker = trap / 'unexpected-fetch'
    for name in ('security', 'codex', 'git', 'curl', 'wget', 'ollama', 'ssh'):
        p = trap / name
        # Record WHICH blocked program ran and its arguments (each cut to 40 chars; synthetic CI data only).
        p.write_text('#!/bin/sh\n{ printf \'%s\' "${0##*/}"; for a in "$@"; do printf \' [%.40s]\' "$a"; done; echo; }'
                     ' >> "$APIPLAN_FIXTURE_COMMAND_MARKER"\nexit 44\n')
        p.chmod(0o700)
    guard = trap / 'guard.ts'
    guard.write_text('''const nativeFetch = globalThis.fetch;
globalThis.fetch = ((input, init) => {
  const u = new URL(input instanceof Request ? input.url : String(input));
  if (u.protocol !== "http:" || u.hostname !== "127.0.0.1") {
    require("node:fs").appendFileSync(process.env.APIPLAN_FIXTURE_NETWORK_MARKER, "rejected\\n");
    return Promise.reject(new Error("fixture denies non-loopback fetch"));
  }
  return nativeFetch(input, init);
});
''')
    wrapper = trap / 'bun'
    wrapper.write_text('#!/bin/sh\nexec /usr/local/bin/bun --preload "$APIPLAN_FIXTURE_PRELOAD" "$@"\n')
    wrapper.chmod(0o700)
    env = {
        'HOME': str(home), 'USER': home.name, 'LOGNAME': home.name,
        'CODEX_HOME': str(auth.parent), 'TMPDIR': str(home / '.tmp'), 'SHELL': '/bin/sh',
        'PATH': str(trap) + ':/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin',
        'APIPLAN_HOME': str(state), 'APIPLAN_BIN': str(commands),
        'APIPLAN_CODEX_AUTH': str(auth), 'APIPLAN_NO_BUN': '1',
        'BUN_RUNTIME_TRANSPILER_CACHE_PATH': '0', 'NO_COLOR': '1',
        'APIPLAN_FIXTURE_PRELOAD': str(guard),
        'APIPLAN_FIXTURE_COMMAND_MARKER': str(marker),
        'APIPLAN_FIXTURE_NETWORK_MARKER': str(network_marker),
    }
    kimi = ('APIPLAN_KIMI_HOME', 'KIMI_CODE_HOME', 'APIPLAN_KIMI_AUTH', 'APIPLAN_KIMI_POOL_DIR')
    require(not any(k in env for k in kimi), 'Kimi must remain unconfigured')
    before = snapshot(auth)
    existing = home_files(home)
    for n in (1, 2):
        installed = subprocess.run(['/bin/sh', str(root / 'install.sh')], cwd='/tmp', env=env,
                                   capture_output=True, text=True, timeout=90)
        require(installed.returncode == 0, 'per-user install failed (output not echoed)')
        require(snapshot(auth) == before, 'installer changed synthetic auth')
        if marker.exists():
            raise AssertionError('blocked program ran during install: ' + marker.read_text().strip())
        if network_marker.exists():
            raise AssertionError('non-loopback fetch attempted during install: ' + network_marker.read_text().strip())
        require(commands.is_dir() and (commands / 'apiplan').is_file(), 'per-user shim missing')
        added = home_files(home) - existing
        require(all(x.startswith(('.apiplan/', '.local/bin/')) for x in added), 'unexpected installer HOME write')
        shims = [p for p in commands.iterdir() if not p.name.startswith('.proot-meta-file.')]
        print(f'AP_INSTALL_{n} PASS account={home.name} shims={len(shims)}', flush=True)
    # Real provider import in the exact candidate, local upstream only. Four independent subprocesses.
    for expired in (False, True):
        for explicit in (False, True):
            auth.write_text(json.dumps({'mobilecodex_test_fixture': True, 'tokens': {
                'access_token': token(expired), 'refresh_token': 'RT-fixture-never-used',
                'account_id': 'synthetic-' + home.name}}))
            auth.chmod(0o600)
            before = snapshot(auth)
            e = dict(env)
            if not explicit:
                e.pop('APIPLAN_CODEX_AUTH')
            probe = subprocess.run([str(wrapper), str(root / 'test/helpers/codex-readonly-probe.ts')],
                                   cwd='/tmp', env=e, capture_output=True, text=True, timeout=40)
            require(probe.returncode == 0, 'Codex probe failed (output not echoed)')
            rows = [json.loads(x.split(' ', 1)[1]) for x in probe.stdout.splitlines()
                    if x.startswith('CODEX_READONLY_RESULT ')]
            require(len(rows) == 1, 'missing bounded probe result')
            row = rows[0]
            require(snapshot(auth) == before, 'probe changed auth fingerprint/inode/mtime/size')
            require(row.get('homeMatches') is True and row.get('rejectedFetches') == 0, 'HOME/network fixture failed')
            if expired:
                require(row.get('status') == 401 and row.get('expiredRefusal') is True
                        and row.get('upstream') == [], 'expired token not refused locally')
            else:
                require(row.get('status') == 200 and row.get('content') == 'fixture-ok'
                        and row.get('upstream') == [{'path': '/responses', 'bearerMatches': True}],
                        'fresh fixture failed')
            if marker.exists():
                raise AssertionError('blocked program ran during probe: ' + marker.read_text().strip())
            if network_marker.exists():
                raise AssertionError('non-loopback fetch attempted during probe: ' + network_marker.read_text().strip())
            require(not (home / '.kimi-code').exists() and not (home / '.kimi').exists(), 'Kimi state appeared')
            auth_files = {x.name for x in auth.parent.iterdir() if not x.name.startswith('.proot-meta-file.')}
            require(auth_files == {'auth.json'}, 'unexpected Codex state')
            added = home_files(home) - existing
            # proot metadata files are expected only beside account-owned state files.
            require(all(x.startswith(('.apiplan/', '.local/')) or x.startswith('.codex/.proot-meta-file.')
                        for x in added), 'unexpected probe HOME write')
            print(f'AP_AUTH PASS account={home.name} expired={expired} explicit={explicit}', flush=True)
    print(f'AP_ACCOUNT PASS {home.name}; synthetic auth only; Kimi absent; no observed forbidden command/fetch', flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, required=True)
    args = parser.parse_args()
    run(args.root.resolve())
