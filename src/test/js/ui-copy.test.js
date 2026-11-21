'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const copy = require('../../main/resources/ui/js/presentation.js');

test('turns connection states into natural English', () => {
  assert.equal(copy.connectionLabel('DISCONNECTED'), 'Offline');
  assert.equal(copy.connectionLabel('AUTHENTICATING'), 'Signing in…');
  assert.equal(copy.connectionLabel('ONLINE'), 'Online');
});

test('describes file offers using the recipient name', () => {
  assert.equal(
    copy.transferLabel({ direction: 'SEND', state: 'OFFERED', recipientName: 'Binh' }),
    'Waiting for Binh to accept'
  );
  assert.equal(
    copy.transferLabel({ direction: 'RECEIVE', state: 'OFFERED' }),
    'File request received'
  );
});

test('uses readable labels for active and terminal transfers', () => {
  assert.equal(copy.transferLabel({ state: 'TRANSFERRING' }), 'Sending file…');
  assert.equal(copy.transferLabel({ state: 'VERIFYING' }), 'Checking file integrity…');
  assert.equal(copy.transferLabel({ state: 'COMPLETED' }), 'Ready');
  assert.equal(copy.transferLabel({ state: 'FAILED' }), 'Transfer interrupted');
});

test('receiving progress is distinct from server acknowledgement', () => {
  assert.equal(copy.transferLabel({state: 'TRANSFERRING', direction: 'RECEIVE', progress: 50}), '50% received locally (simulated)');
  assert.equal(copy.transferLabel({state: 'TRANSFERRING', direction: 'SEND', progress: 50}), '50% acknowledged by server (simulated)');
});

test('group chat never shows private messages and unknown channels are not guessed private', () => {
  const messages = [{id: 'g', target: ''}, {id: 'b', target: 'b'}, {id: 'c', target: 'c'}, {id: 'in', target: null}];
  assert.deepEqual(copy.visibleMessages(messages, 'b').map(item => item.id), ['b']);
  assert.deepEqual(copy.visibleMessages(messages, 'c').map(item => item.id), ['c']);
  assert.deepEqual(copy.visibleMessages(messages.slice(0, 3), '').map(item => item.id), ['g']);
  assert.deepEqual(copy.visibleMessages(messages, '').map(item => item.id), ['g', 'in']);
});

test('formats file sizes for file bubbles', () => {
  assert.equal(copy.formatBytes(0), '0 B');
  assert.equal(copy.formatBytes(1536), '1.5 KB');
  assert.equal(copy.formatBytes(25 * 1024 * 1024), '25 MB');
  assert.equal(copy.formatBytes(undefined), '');
});
