'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const {
  buildPlan,
  parseOptions,
  writeRunBundle,
} = require('../../../scripts/run-member5-system-check.cjs');

test('rejects a client range that would overflow the local HTTP ports', () => {
  assert.throws(
    () => parseOptions(['--clients', '20', '--base-port', '65530']),
    /highest client port would be 65549/i,
  );
});

test('gives every client a stable account, port, and private runtime directory', () => {
  const plan = buildPlan({clients: 20, basePort: 8800, seed: 240519});

  assert.equal(plan.clients.length, 20);
  assert.deepEqual(plan.clients[0], {
    label: 'Client 01', account: 'user01', http_port: 8800,
    runtime_dir: 'clients/client-01',
  });
  assert.deepEqual(plan.clients[19], {
    label: 'Client 20', account: 'user20', http_port: 8819,
    runtime_dir: 'clients/client-20',
  });
  assert.equal(new Set(plan.clients.map(client => client.runtime_dir)).size, 20);
});

test('writes a reproducible report without copying credentials or agent tokens', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'member5-runner-test-'));
  const output = path.join(root, 'evidence');
  fs.mkdirSync(path.join(root, 'scripts'), {recursive: true});
  fs.writeFileSync(path.join(root, 'scripts', 'run-server.sh'), '');
  fs.writeFileSync(path.join(root, 'scripts', 'run-agent.sh'), '');

  const result = writeRunBundle({
    root,
    output,
    commit: 'abc1234',
    platform: 'Windows 11',
    javaVersion: '21.0.10',
    options: {clients: 2, basePort: 8766, seed: 42},
    environment: {
      STREAMCOLLAB_DEMO_PASSWORD: 'do-not-copy-this',
      AGENT_TOKEN: 'private-token',
    },
  });

  const json = fs.readFileSync(result.jsonPath, 'utf8');
  const markdown = fs.readFileSync(result.markdownPath, 'utf8');
  assert.match(json, /"seed": 42/);
  assert.match(markdown, /Two-client chat check/);
  assert.doesNotMatch(json + markdown, /do-not-copy-this|private-token/);
  assert.match(markdown, /Waiting for integration/);
  assert.equal(fs.existsSync(path.join(output, 'clients', 'client-01')), true);
  assert.equal(fs.existsSync(path.join(output, 'clients', 'client-02')), true);
});

test('creates a nested output folder on a clean checkout', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'member5-runner-nested-'));
  const output = path.join(root, 'runtime', 'member5-system', 'first-run');

  const result = writeRunBundle({
    root,
    output,
    commit: 'abc1234',
    platform: 'Windows 11',
    javaVersion: '21.0.10',
    options: {clients: 2, basePort: 8766, seed: 7},
  });

  assert.equal(fs.existsSync(result.markdownPath), true);
});

test('writes the twenty-session sequence into a twenty-client report', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'member5-runner-twenty-'));
  const output = path.join(root, 'evidence');

  const result = writeRunBundle({
    root,
    output,
    commit: 'abc1234',
    platform: 'Windows 11',
    javaVersion: '21.0.10',
    options: {clients: 20, basePort: 8800, seed: 9},
  });

  const markdown = fs.readFileSync(result.markdownPath, 'utf8');
  assert.match(markdown, /user01 sends one global message/i);
  assert.match(markdown, /Disconnect clients 05, 10, 15 and 20/i);
  assert.doesNotMatch(markdown, /confirm both clients reach Online/i);
});
