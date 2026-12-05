// Browser lane: headless Chromium or WebKit (Playwright) on page.html (COOP/COEP),
// unkernel inline on the page, codex image read lazily over HTTP ranges.
// usage: node probe-browser.mjs <chromium|webkit> <wisp ws url> <mems...>
import { chromium, webkit } from 'playwright';
import fs from 'node:fs';

const [bname, wisp, ...mems] = process.argv.slice(2);
const bt = { chromium, webkit }[bname];
fs.mkdirSync('results', { recursive: true });
const all = [];
for (const m of (mems.length ? mems : ['512']).map(Number)) {
  const browser = await bt.launch();
  const page = await browser.newPage();
  const con = [];
  page.on('console', (msg) => { const t = msg.text(); con.push(t); if (t.startsWith('[')) console.log(t.slice(0, 4000)); });
  page.on('pageerror', (e) => { con.push('pageerror ' + e); console.log('pageerror ' + e); });
  page.on('crash', () => { con.push('PAGE CRASH'); console.log('PAGE CRASH'); });
  const r = { browser: bname, version: browser.version(), memoryMiB: m };
  try {
    await fetch('http://127.0.0.1:8080/__reset');
    const t0 = Date.now();
    await page.goto('http://127.0.0.1:8080/page.html', { timeout: 120000 });
    await page.waitForFunction(() => window.probeReady === true, null, { timeout: 120000 });
    r.env = await page.evaluate(() => window.probeEnv());
    console.log(`[${bname}] env ${JSON.stringify(r.env)}`);
    r.pageReadyMs = Date.now() - t0;
    const full = m === 512;
    const res = await page.evaluate((o) => window.runProbe(o), { lane: bname, wisp, memoryMiB: m, steps: full ? undefined : ['version', 'exec'], diag: full });
    r.R = res.R; r.S = res.S;
    console.log('SUMMARY ' + JSON.stringify({ browser: bname, version: r.version, coi: r.env.coi, ...res.S }));
    if (res.R.bootError) console.log('consoleTail:\n' + res.R.consoleTail);
  } catch (e) {
    r.error = String(e && e.message || e).split('\n')[0];
    console.log(`[${bname}] ERROR ${r.error}`);
    try { r.bytesAtError = await (await fetch('http://127.0.0.1:8080/__bytes')).json(); } catch {}
  }
  r.console = con.slice(-60);
  all.push(r);
  fs.writeFileSync(`results/${bname}.json`, JSON.stringify(all, null, 1));
  await browser.close().catch(() => {});
}
process.exit(0);
