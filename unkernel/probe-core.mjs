// Shared probe: boots Alpine aarch64 in unkernel (Node or browser), mounts a
// read-only image holding the official codex-aarch64-unknown-linux-musl binary,
// and runs: --version, --help, exec (dummy key, through Wisp), login (auth URL
// + guest port 1455 reached from the host via vm.fetch()).
// `U` is the unkernel module (node or web entry). No real credentials anywhere.

const now = () => performance.now();
const DUMMY_KEY = 'dummy-not-a-real-key-0000';

// Runs CMD in the background, samples /proc/PID/status VmHWM until it exits.
const RSS_SH = `
rss() {
  p=$1; shift
  s=$(cut -d' ' -f1 /proc/uptime)
  "$@" >/tmp/$p.out 2>/tmp/$p.err </dev/null & pid=$!
  ( sleep \${RSS_KILL:-900}; kill -9 $pid ) >/dev/null 2>&1 </dev/null & killer=$!
  hwm=0; rssmax=0
  while [ -e /proc/$pid ] && ! grep -q '^State:[[:space:]]*Z' /proc/$pid/status 2>/dev/null; do
    v=$(sed -n 's/^VmHWM:[^0-9]*\\([0-9]*\\).*/\\1/p' /proc/$pid/status 2>/dev/null); [ -n "$v" ] && hwm=$v
    sleep 0.1
  done
  wait $pid; rc=$?
  kill $killer 2>/dev/null
  e=$(cut -d' ' -f1 /proc/uptime)
  echo "RC=$rc"; echo "HWM_KB=$hwm"; echo "GUEST_WALL_S=$(awk "BEGIN{print $e-$s}")"
  echo "--- stdout"; tail -c 2500 /tmp/$p.out; echo; echo "--- stderr"; tail -c 2500 /tmp/$p.err
}
`;

export async function runProbe(U, o) {
  const log = o.log || ((m) => console.log(m));
  const R = { lane: o.lane, memoryMiB: o.memoryMiB, steps: {}, bytes: {} };
  let tail = '';
  const dec = new TextDecoder();
  const t0 = now();
  let vm;
  const mark = async (name) => { if (o.mark) { try { R.bytes[name] = await o.mark(name); } catch (e) { R.bytes[name] = String(e); } } };
  try {
    vm = await U.createKernel({
      distro: o.distro,
      memoryMiB: o.memoryMiB,
      memoryFallbackMiB: [],
      disks: o.disks,
      net: o.wisp ? U.wispBackend(o.wisp) : undefined,
      cpus: 1,
      onOutput: (b) => { tail = (tail + dec.decode(b, { stream: true })).slice(-6000); },
      log: (m) => { tail = (tail + '\n[host] ' + m).slice(-6000); },
    });
  } catch (e) {
    R.bootError = String(e && e.stack || e);
    R.consoleTail = tail;
    return R;
  }
  R.createKernelMs = Math.round(now() - t0);
  R.allocatedMiB = vm.memoryMiB;
  log(`[${o.lane}] createKernel ${R.createKernelMs} ms (memoryMiB ${vm.memoryMiB})`);

  const sh = async (name, script, timeoutMs = 120000) => {
    const t = now();
    const ac = new AbortController();
    const timer = setTimeout(() => ac.abort(), timeoutMs);
    let s;
    try {
      const r = await vm.exec('sh', ['-c', RSS_SH + script], { user: 'root', signal: ac.signal, timeout: 60000 });
      s = { ms: Math.round(now() - t), exitCode: r.exitCode, signal: r.signal, stdout: r.stdout.slice(-6000), stderr: r.stderr.slice(-3000) };
    } catch (e) {
      s = { ms: Math.round(now() - t), error: String(e && e.message || e) };
    } finally { clearTimeout(timer); }
    R.steps[name] = s;
    log(`[${o.lane}] == ${name} (${s.ms} ms) exit=${s.exitCode ?? '-'} ${s.error ? 'ERROR ' + s.error : ''}\n${(s.stdout || '').slice(-2500)}${s.stderr ? '\n-- stderr\n' + s.stderr.slice(-1200) : ''}`);
    await mark(name);
    return s;
  };

  const steps = new Set(o.steps || ['ready', 'mount', 'version', 'help', 'exec', 'login']);
  await mark('boot');
  await sh('ready', `uname -a; cat /etc/alpine-release; grep -E 'MemTotal|MemAvailable' /proc/meminfo; ls -l /dev/wd* 2>&1`);
  R.shellReadyMs = Math.round(now() - t0);
  log(`[${o.lane}] shell ready ${R.shellReadyMs} ms after createKernel() start`);

  await sh('mount', `mkdir -p /mnt/c
if mount -t erofs -o ro /dev/wdb /mnt/c 2>/tmp/m1; then echo MOUNTED=erofs
elif mount -o ro /dev/wdc /mnt/c 2>/tmp/m2; then echo MOUNTED=ext4; cat /tmp/m1
else echo MOUNTED=none; cat /tmp/m1 /tmp/m2; fi
ls -la /mnt/c; grep -E 'MemAvailable' /proc/meminfo`);

  if (o.diag !== false) await sh('diag', `
echo 1 > /proc/sys/kernel/print-fatal-signals 2>/dev/null; echo 1 > /proc/sys/debug/exception-trace 2>/dev/null
cat /proc/cpuinfo | head -12; ulimit -a 2>&1 | head -20; cat /proc/sys/vm/overcommit_memory
od -A d -t x1 /mnt/c/codex | head -4
dmesg -c >/dev/null 2>&1
try() { echo "### $1"; shift; "$@" > /tmp/d.out 2>&1; echo "rc=$?"; head -c 600 /tmp/d.out; echo; dmesg -c 2>/dev/null | tail -25; }
try erofs-plain /mnt/c/codex --version
mkdir -p /mnt/x /mnt/u
mount -o ro /dev/wdc /mnt/x 2>&1 && try ext4 /mnt/x/codex --version
mount -t erofs -o ro /dev/wdd /mnt/u 2>&1 && try erofs-zstd /mnt/u/codex --version
try busybox-control /bin/busybox true
`, 600000);

  if (steps.has('version')) await sh('version', `cd /tmp; rss ver /mnt/c/codex --version`, 600000);
  if (steps.has('help')) await sh('help', `cd /tmp; rss help /mnt/c/codex --help`, 600000);

  if (steps.has('exec') && o.wisp) {
    await sh('exec', `mkdir -p /tmp/ch /tmp/work; cd /tmp/work
export CODEX_HOME=/tmp/ch OPENAI_API_KEY=${DUMMY_KEY} CODEX_API_KEY=${DUMMY_KEY} RUST_LOG=error
grep MemAvailable /proc/meminfo
rss exec /mnt/c/codex exec --skip-git-repo-check -s read-only "Say hi"
grep MemAvailable /proc/meminfo
if grep -qiE '401|unauthorized|invalid_api_key|incorrect api key' /tmp/exec.out /tmp/exec.err; then echo "SMOKE=AUTH_401"; else echo "SMOKE=NO_401_MARKER"; fi
dmesg 2>/dev/null | grep -iE 'oom|killed process|out of memory' | tail -5`, 1200000);
  }

  if (steps.has('login')) {
    const L = {};
    const t = now();
    try {
      await vm.exec('mkdir', ['-p', '/tmp/chl'], { user: 'root' }).catch(() => {});
      const pty = await vm.spawn('/mnt/c/codex', ['login'], { user: 'root', cols: 400, rows: 50, env: { CODEX_HOME: '/tmp/chl' } });
      const reader = pty.output.getReader();
      let text = '';
      const deadline = now() + 240000;
      let url;
      while (now() < deadline) {
        const r = await Promise.race([reader.read(), new Promise((res) => setTimeout(() => res({ timeout: true }), 5000))]);
        if (r.timeout) continue;
        if (r.done) break;
        text += dec.decode(r.value, { stream: true });
        const m = /https:\/\/auth\.openai\.com\/oauth\/authorize\?[^\s\x1b"']+/.exec(text);
        if (m) { url = m[0]; break; }
      }
      L.msToUrl = Math.round(now() - t);
      if (url) {
        const u = new URL(url);
        const q = u.searchParams;
        // Public PKCE parameters only; state/challenge values are reported as lengths.
        L.url = {
          origin: u.origin, path: u.pathname,
          response_type: q.get('response_type'), client_id: q.get('client_id'),
          redirect_uri: q.get('redirect_uri'), scope: q.get('scope'),
          code_challenge_method: q.get('code_challenge_method'),
          code_challenge_len: (q.get('code_challenge') || '').length,
          state_len: (q.get('state') || '').length,
          other_keys: [...q.keys()].filter((k) => !['response_type', 'client_id', 'redirect_uri', 'scope', 'code_challenge_method', 'code_challenge', 'state'].includes(k)),
        };
        // Can the host reach the guest's loopback listener on 1455?
        for (const p of ['/', '/auth/callback?code=fake-code&state=wrong-state']) {
          try {
            const res = await Promise.race([vm.fetch('http://localhost:1455' + p), new Promise((_, rej) => setTimeout(() => rej(new Error('fetch timeout 30s')), 30000))]);
            const body = await res.text();
            L['fetch ' + p.split('?')[0]] = { status: res.status, body: body.slice(0, 300) };
          } catch (e) { L['fetch ' + p.split('?')[0]] = { error: String(e && e.message || e) }; }
        }
      } else {
        L.noUrl = true;
      }
      L.ptyTail = text.replace(/(state|code_challenge)=[^&\s]+/g, '$1=<redacted>').slice(-1500);
      try { pty.kill('KILL'); } catch {}
      await Promise.race([pty.close(), new Promise((res) => setTimeout(res, 3000))]).catch(() => {});
    } catch (e) { L.error = String(e && e.message || e); }
    L.ms = Math.round(now() - t);
    R.steps.login = L;
    log(`[${o.lane}] == login ${JSON.stringify(L, null, 1)}`);
    await mark('login');
  }

  if (steps.has('deviceauth') && o.wisp) {
    // What `codex login --device-auth` prints (0.174.0). Codes are redacted; nothing is ever entered.
    const t = now(); const D = {};
    try {
      await vm.exec('mkdir', ['-p', '/tmp/chd'], { user: 'root' });
      const pty = await vm.spawn('/mnt/c/codex', ['login', '--device-auth'], { user: 'root', cols: 200, rows: 50, env: { CODEX_HOME: '/tmp/chd' } });
      const rd = pty.output.getReader(); let text = '';
      const deadline = now() + 90000;
      while (now() < deadline) {
        const r = await Promise.race([rd.read(), new Promise((res) => setTimeout(() => res({ timeout: true }), 5000))]);
        if (r.timeout) { if (/[A-Z0-9]{4}-[A-Z0-9]{4,5}/.test(text)) break; continue; }
        if (r.done) break;
        text += dec.decode(r.value, { stream: true });
      }
      const clean = text.replace(/\x1b\[[0-9;?]*[A-Za-z]/g, '');
      D.urls = [...new Set(clean.match(/https?:\/\/[^\s"')\x1b]+/g) || [])];
      D.codeShape = (clean.match(/\b[A-Z0-9]{4}-[A-Z0-9]{4,5}\b/g) || []).map((c) => c.replace(/[A-Z0-9]/g, 'X'));
      D.output = clean.replace(/\b[A-Z0-9]{4}-[A-Z0-9]{4,5}\b/g, '<CODE>').replace(/(user_code|device_code|code)=[^&\s]+/g, '$1=<redacted>').slice(-1500);
      D.alive = true;
      try { pty.kill('KILL'); } catch {}
      await Promise.race([pty.close(), new Promise((res) => setTimeout(res, 3000))]).catch(() => {});
    } catch (e) { D.error = String(e && e.message || e); }
    D.ms = Math.round(now() - t);
    R.steps.deviceauth = D;
    log(`[${o.lane}] == deviceauth ${JSON.stringify(D, null, 1)}`);
  }

  R.stats = safeStats(vm);
  R.consoleTail = tail.slice(-2500);
  try { await Promise.race([vm.stop(), new Promise((res) => setTimeout(res, 5000))]); } catch {}
  R.totalMs = Math.round(now() - t0);
  return R;
}

function safeStats(vm) {
  try { return JSON.parse(JSON.stringify(vm.stats(), (k, v) => (typeof v === 'bigint' ? Number(v) : v))); } catch (e) { return String(e); }
}

// Pulls the interesting numbers out of a probe result for a one-line summary.
export function summarize(R) {
  const g = (s, re) => { const m = s && s.stdout && re.exec(s.stdout); return m ? m[1] : null; };
  const st = R.steps;
  return {
    lane: R.lane, memoryMiB: R.memoryMiB, bootError: R.bootError ? R.bootError.slice(0, 200) : undefined,
    createKernelMs: R.createKernelMs, shellReadyMs: R.shellReadyMs,
    alpine: g(st.ready, /^(3\.\d+\.\d+)$/m), mounted: g(st.mount, /MOUNTED=(\w+)/),
    version: g(st.version, /--- stdout\n(.*)/), versionRc: g(st.version, /RC=(\d+)/), versionHwmKB: g(st.version, /HWM_KB=(\d+)/), versionMs: st.version && st.version.ms,
    helpRc: g(st.help, /RC=(\d+)/), helpHwmKB: g(st.help, /HWM_KB=(\d+)/), helpMs: st.help && st.help.ms,
    execSmoke: g(st.exec, /SMOKE=(\w+)/), execRc: g(st.exec, /RC=(\d+)/), execHwmKB: g(st.exec, /HWM_KB=(\d+)/),
    execGuestWallS: g(st.exec, /GUEST_WALL_S=([\d.]+)/), execMs: st.exec && st.exec.ms, execError: st.exec && st.exec.error,
    loginRedirect: st.login && st.login.url && st.login.url.redirect_uri,
    login1455: st.login && st.login['fetch /'] && (st.login['fetch /'].status || st.login['fetch /'].error),
    loginCallback: st.login && st.login['fetch /auth/callback'] && (st.login['fetch /auth/callback'].status || st.login['fetch /auth/callback'].error),
    bytes: R.bytes && Object.keys(R.bytes).length ? R.bytes : undefined,
    totalMs: R.totalMs,
  };
}
