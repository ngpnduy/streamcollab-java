'use strict';
// Run from the repository root. Pass the agreed chunk size as the first argument.
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const chunk = Number(process.argv[2]);
if (!Number.isSafeInteger(chunk) || chunk < 2 || chunk > 1048576) {
  throw new Error('Provide an agreed chunk size in bytes (2..1048576).');
}
const root = path.resolve(__dirname, '..', 'runtime', 'member5-fixtures');
fs.mkdirSync(root, {recursive: true});
const out = fs.mkdtempSync(path.join(root, 'run-'));
const block = Buffer.from(Array.from({length: 65536}, (_, i) => i % 256));
const records = [];
for (const [name, size] of [['empty.bin',0], ['one-byte.bin',1], ['binary.bin',4096],
  ['boundary-minus.bin',chunk-1], ['boundary.bin',chunk], ['boundary-plus.bin',chunk+1],
  ['large-100MiB.bin',100*1024*1024]]) {
  const fd = fs.openSync(path.join(out,name),'wx');
  const hash = crypto.createHash('sha256');
  try {
    for (let remaining=size; remaining>0;) {
      const data=block.subarray(0,Math.min(block.length,remaining));
      let offset=0;
      while(offset<data.length) offset+=fs.writeSync(fd,data,offset,data.length-offset);
      hash.update(data); remaining-=data.length;
    }
  } finally { fs.closeSync(fd); }
  records.push({name,size,sha256:hash.digest('hex')});
}
const text=Buffer.from('StreamCollab test\r\nXin chào Việt Nam\n','utf8');
fs.writeFileSync(path.join(out,'text-utf8.txt'),text,{flag:'wx'});
records.push({name:'text-utf8.txt',size:text.length,sha256:crypto.createHash('sha256').update(text).digest('hex')});
fs.writeFileSync(path.join(out,'manifest.json'),JSON.stringify({chunk_size:chunk,records},null,2));
console.log(out);
