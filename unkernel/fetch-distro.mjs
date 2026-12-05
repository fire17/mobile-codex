// Downloads the Alpine image of this unkernel version (SDK checks size + SHA-256
// against the release's distros.json) and copies it to the given path.
import { fetchDistro } from 'unkernel';
import fs from 'node:fs';
const p = await fetchDistro('alpine', { onProgress: (e) => e.stage !== 'download' && console.log(JSON.stringify(e)) });
fs.copyFileSync(p, process.argv[2]);
console.log('alpine image', p, fs.statSync(p).size);
