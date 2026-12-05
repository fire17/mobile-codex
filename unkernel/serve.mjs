// Static server with COOP/COEP + Range, and a bytes-sent counter (/__bytes, /__reset).
import http from 'node:http'; import fs from 'node:fs'; import path from 'node:path';
const root = path.resolve(process.argv[2] || '.');
const types = { '.html': 'text/html', '.js': 'text/javascript', '.mjs': 'text/javascript', '.wasm': 'application/wasm', '.json': 'application/json' };
let sent = {};
http.createServer((req, res) => {
  const u = new URL(req.url, 'http://x');
  const h = { 'Cross-Origin-Opener-Policy': 'same-origin', 'Cross-Origin-Embedder-Policy': 'require-corp', 'Cross-Origin-Resource-Policy': 'cross-origin', 'Cache-Control': 'no-store' };
  if (u.pathname === '/__bytes') { const total = Object.values(sent).reduce((a, b) => a + b, 0); res.writeHead(200, { ...h, 'Content-Type': 'application/json' }); return res.end(JSON.stringify({ total, files: sent })); }
  if (u.pathname === '/__reset') { sent = {}; res.writeHead(200, h); return res.end('ok'); }
  const p = path.join(root, decodeURIComponent(u.pathname));
  if (!p.startsWith(root) || !fs.existsSync(p) || fs.statSync(p).isDirectory()) { res.writeHead(404, h); return res.end(); }
  const size = fs.statSync(p).size;
  Object.assign(h, { 'Content-Type': types[path.extname(p)] || 'application/octet-stream', 'Accept-Ranges': 'bytes' });
  const key = path.relative(root, p);
  const count = (n) => { sent[key] = (sent[key] || 0) + n; };
  if (req.method === 'HEAD') { res.writeHead(200, { ...h, 'Content-Length': size }); return res.end(); }
  const m = /bytes=(\d+)-(\d*)/.exec(req.headers.range || '');
  if (m) {
    const s = +m[1], e = Math.min(m[2] ? +m[2] : size - 1, size - 1);
    if (s >= size) { res.writeHead(416, { ...h, 'Content-Range': `bytes */${size}` }); return res.end(); }
    res.writeHead(206, { ...h, 'Content-Range': `bytes ${s}-${e}/${size}`, 'Content-Length': e - s + 1 }); count(e - s + 1);
    return fs.createReadStream(p, { start: s, end: e }).pipe(res);
  }
  res.writeHead(200, { ...h, 'Content-Length': size }); count(size); fs.createReadStream(p).pipe(res);
}).listen(8080, '127.0.0.1', () => console.log('serving', root));
