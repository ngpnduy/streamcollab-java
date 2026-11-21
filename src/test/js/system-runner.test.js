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
} = require('../../../scripts/run-system-acceptance.cjs');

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
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'system-runner-test-'));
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
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'system-runner-nested-'));
  const output = path.join(root, 'runtime', 'system-acceptance', 'first-run');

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
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'system-runner-twenty-'));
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

test('rejects an existing output directory before writing anything', t => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'system-runner-existing-'));
  t.after(() => fs.rmSync(root, {recursive: true, force: true}));
  fs.writeFileSync(path.join(root, 'result.md'), 'previous');
  assert.throws(() => writeRunBundle({root, output: root, options: parseOptions([])}), {code: 'EEXIST'});
  assert.deepEqual(fs.readdirSync(root), ['result.md']);
  assert.equal(fs.readFileSync(path.join(root, 'result.md'), 'utf8'), 'previous');
});

test('CLI records its own checkout and every planned delivery when invoked elsewhere', t => {
  const {execFileSync} = require('node:child_process');
  const script = require.resolve('../../../scripts/run-system-acceptance.cjs');
  const root = path.resolve(path.dirname(script), '..');
  const cwd = fs.mkdtempSync(path.join(os.tmpdir(), 'system-runner-cli-'));
  t.after(() => fs.rmSync(cwd, {recursive: true, force: true}));
  execFileSync('git', ['init', '-q'], {cwd});
  const expected = execFileSync('git', ['-C', root, 'rev-parse', 'HEAD'], {encoding: 'utf8'}).trim();
  for (const clients of [2, 20]) {
    const output = path.join(cwd, String(clients));
    execFileSync(process.execPath, [script, '--clients', String(clients), '--output', output], {cwd});
    const record = JSON.parse(fs.readFileSync(path.join(output, 'run.json'), 'utf8'));
    const report = fs.readFileSync(path.join(output, 'result.md'), 'utf8');
    assert.equal(record.commit, expected);
    assert.equal(record.status, 'PREPARED_NOT_RUN');
    assert.equal(record.direct_messages.length, clients === 2 ? 2 : 10);
    assert.equal(new Set(record.direct_messages.map(pair => pair.from)).size, record.direct_messages.length);
    for (const {from, to} of record.direct_messages) {
      assert.ok(record.clients.some(c => c.account === from));
      assert.ok(record.clients.some(c => c.account === to));
      assert.notEqual(from, to);
      assert.ok(report.includes(from + ' → ' + to));
    }
  }
});

test('executed runs keep the Windows selector socket out of %TEMP% and accept a longer timeout', () => {
  const {mavenArgs} = require('../../../scripts/run-system-acceptance.cjs');
  const tests = ['SystemAcceptanceTest', 'ServerEncryptedChatTest'];
  const windows = mavenArgs({tests, seed: 5, platform: 'win32'});
  assert.ok(windows.includes('-DargLine=-Djdk.net.unixdomain.tmpdir=target/uds'));
  assert.ok(windows.every(arg => !/\s/.test(arg)), 'arguments must not need shell quoting');
  assert.ok(!mavenArgs({tests, seed: 5, platform: 'darwin'}).some(arg => arg.startsWith('-DargLine')));
  assert.equal(parseOptions([]).timeoutMinutes, 40);
  assert.equal(parseOptions(['--timeout-minutes', '90']).timeoutMinutes, 90);
  assert.throws(() => parseOptions(['--timeout-minutes', '0']), /Timeout must be/);
});


test('Windows selector path rejects shell expansion, command operators and unquoted spaces', () => {
  const {mavenArgs} = require('../../../scripts/run-system-acceptance.cjs');
  const base = {tests: ['SystemAcceptanceTest'], seed: 5, platform: 'win32'};
  for (const directory of ['target/uds & echo injected', '%TEMP%', '!TEMP!', 'target/my uds',
      'target/uds|echo', 'target/uds>file', 'target/uds<file', 'target/uds^&echo',
      'target/uds"', 'target/uds\nnext', 'target/uds(next)']) {
    assert.throws(() => mavenArgs({...base, udsTmpdir: directory}), /STREAMCOLLAB_UDS_TMPDIR/);
  }
  assert.ok(mavenArgs({...base, udsTmpdir: 'C:\\workspace\\uds'})
    .includes('-DargLine=-Djdk.net.unixdomain.tmpdir=C:\\workspace\\uds'));
});
