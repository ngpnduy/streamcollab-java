'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
test('only recipients can decline an offered file; terminal states stay terminal', () => {
  const context = {window: {}, updateState() {}};
  vm.runInNewContext(fs.readFileSync(path.join(__dirname, '../../main/resources/ui/js/preview-api.js'), 'utf8'), context);
  const sender = {direction: 'SEND', state: 'OFFERED'};
  const recipient = {direction: 'RECEIVE', state: 'OFFERED'};
  const completed = {direction: 'RECEIVE', state: 'COMPLETED'};
  for (const transfer of [sender, recipient, completed]) context.window.previewApi.reject(transfer);
  assert.equal(sender.state, 'OFFERED');
  assert.equal(recipient.state, 'REJECTED');
  assert.equal(completed.state, 'COMPLETED');
});
