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
