'use strict';
// Run from the repository root: node scripts/generate-file-fixtures.cjs <chunk-bytes> [seed]
//
// File contents come from AES-256-CTR over zero bytes, keyed by the seed and file name. This avoids the fixed repeating-block pattern, so reordering, duplicating or dropping chunks is
// detectable by the SHA-256 comparison with overwhelming probability. (A repeating pattern such as i % 256 makes every chunk identical whenever the chunk
// size is a multiple of the period, and such ordering bugs would still pass the hash check.)
// The same chunk size and seed always produce the same bytes and hashes.
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');

const chunk = Number(process.argv[2]);
const seed = process.argv[3] === undefined ? 20261115 : Number(process.argv[3]);
if (!Number.isSafeInteger(chunk) || chunk < 2 || chunk > 1048576) {
  throw new Error('Provide an agreed chunk size in bytes (2..1048576).');
}
if (!Number.isSafeInteger(seed) || seed < 0) throw new Error('Seed must be a non-negative integer.');

function contentStream(name) {
  const key = crypto.createHash('sha256').update(`streamcollab-fixture\n${seed}\n${name}`).digest();
  return crypto.createCipheriv('aes-256-ctr', key, Buffer.alloc(16));
}

const root = path.resolve(__dirname, '..', 'runtime', 'file-fixtures');
fs.mkdirSync(root, {recursive: true});
const out = fs.mkdtempSync(path.join(root, 'run-'));
const zeros = Buffer.alloc(65536);
const records = [];
for (const [name, size] of [['empty.bin', 0], ['one-byte.bin', 1], ['binary.bin', 4096],
  ['boundary-minus.bin', chunk - 1], ['boundary.bin', chunk], ['boundary-plus.bin', chunk + 1],
  ['large-100MiB.bin', 100 * 1024 * 1024]]) {
  const fd = fs.openSync(path.join(out, name), 'wx');
  const hash = crypto.createHash('sha256');
  const stream = contentStream(name);
  try {
    for (let remaining = size; remaining > 0;) {
      const data = stream.update(zeros.subarray(0, Math.min(zeros.length, remaining)));
      let offset = 0;
      while (offset < data.length) offset += fs.writeSync(fd, data, offset, data.length - offset);
      hash.update(data);
      remaining -= data.length;
    }
  } finally { fs.closeSync(fd); }
  records.push({name, size, sha256: hash.digest('hex')});
}
const text = Buffer.from('StreamCollab test\r\nXin chào Việt Nam\n', 'utf8');
fs.writeFileSync(path.join(out, 'text-utf8.txt'), text, {flag: 'wx'});
records.push({name: 'text-utf8.txt', size: text.length, sha256: crypto.createHash('sha256').update(text).digest('hex')});
fs.writeFileSync(path.join(out, 'manifest.json'),
  JSON.stringify({chunk_size: chunk, seed, content: 'AES-256-CTR keystream keyed by seed and file name', records}, null, 2));
console.log(out);
