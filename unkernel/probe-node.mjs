// Node lane: boots unkernel inline under Node, runs the shared probe at each memoryMiB.
// usage: node probe-node.mjs <alpine.erofs> <codex.erofs> <codex.ext4> <wisp ws url> <mems...>
import * as U from 'unkernel';
import fs from 'node:fs';
import { runProbe, summarize } from './probe-core.mjs';

const [distro, erofs, ext4, plain, wisp, ...mems] = process.argv.slice(2);
fs.mkdirSync('results', { recursive: true });
const all = [];
for (const m of (mems.length ? mems : ['512']).map(Number)) {
  const full = m === 512;
  const R = await runProbe(U, {
    lane: 'node', distro, wisp, memoryMiB: m,
    disks: [{ kind: 'file', path: erofs, readOnly: true }, { kind: 'file', path: ext4, readOnly: true }, { kind: 'file', path: plain, readOnly: true }],
    steps: process.env.STEPS ? process.env.STEPS.split(',') : full ? undefined : ['version', 'exec'],
    diag: process.env.STEPS ? false : full,
  });
  all.push(R);
  fs.writeFileSync('results/node.json', JSON.stringify(all, null, 1));
  console.log('SUMMARY ' + JSON.stringify(summarize(R)));
  console.log('consoleTail:\n' + R.consoleTail);
}
process.exit(0);
