'use strict';

const fs = require('node:fs');
const path = require('node:path');
const {execFileSync, spawnSync} = require('node:child_process');

function parseOptions(args) {
  const options = {clients: 2, basePort: 8766, seed: 20261115, output: null, execute: false};
  for (let i = 0; i < args.length; i += 2) {
    const key = args[i];
    const value = args[i + 1];
    if (!value) throw new Error(`Missing value after ${key}.`);
    if (key === '--execute') {
      if (!['true', 'false'].includes(value)) throw new Error('--execute must be true or false.');
      options.execute = value === 'true';
    }
    else if (key === '--clients') options.clients = Number(value);
    else if (key === '--base-port') options.basePort = Number(value);
    else if (key === '--seed') options.seed = Number(value);
    else if (key === '--output') options.output = value;
    else throw new Error(`Unknown option: ${key}.`);
  }
  if (![2, 20].includes(options.clients)) throw new Error('Choose 2 or 20 clients.');
  if (!Number.isSafeInteger(options.basePort) || options.basePort < 1024 || options.basePort > 65535)
    throw new Error('Base port must be an integer from 1024 to 65535.');
  const highest = options.basePort + options.clients - 1;
  if (highest > 65535) throw new Error(`The highest client port would be ${highest}, above 65535.`);
  if (!Number.isSafeInteger(options.seed) || options.seed < 0)
    throw new Error('Seed must be a non-negative integer.');
  return options;
}

function buildPlan({clients, basePort, seed}) {
  return {
    seed,
    scenario: clients === 2 ? 'Two-client chat check' : 'Twenty-session functional check',
    direct_messages: clients === 2 ? [
      {from: 'user01', to: 'user02'},
      {from: 'user02', to: 'user01'},
    ] : Array.from({length: 10}, (_, index) => ({
      from: 'user' + String(index + 2).padStart(2, '0'),
      to: 'user' + (12 + index % 9),
    })),
    clients: Array.from({length: clients}, (_, index) => {
      const number = String(index + 1).padStart(2, '0');
      return {
        label: `Client ${number}`,
        account: `user${number}`,
        http_port: basePort + index,
        runtime_dir: `clients/client-${number}`,
      };
    }),
  };
}

function writeRunBundle({root, output, commit, platform, javaVersion, options}) {
  const plan = buildPlan(options);
  const gates = {
    server_launcher: fs.existsSync(path.join(root, 'scripts', 'run-server.sh')),
    live_agent_launcher: fs.existsSync(path.join(root, 'scripts', 'run-agent.sh')),
    live_login: fs.existsSync(path.join(root, 'src/main/java/org/streamcollab/client/app/ServerSessionProvider.java')),
    file_service: fs.existsSync(path.join(root, 'src/main/java/org/streamcollab/client/files/AgentFiles.java')),
    network_impairment_hook: fs.existsSync(path.join(root, 'src/test/java/org/streamcollab/fixtures/ImpairedDatagramIo.java')),
  };
  const record = {
    created_at: new Date().toISOString(),
    commit,
    platform,
    java_version: javaVersion,
    status: 'PREPARED_NOT_RUN',
    ...plan,
    gates,
  };
  fs.mkdirSync(path.dirname(output), {recursive: true});
  fs.mkdirSync(output, {mode: 0o700});
  for (const client of plan.clients) fs.mkdirSync(path.join(output, client.runtime_dir), {recursive: true});
  const jsonPath = path.join(output, 'run.json');
  const markdownPath = path.join(output, 'result.md');
  fs.writeFileSync(jsonPath, JSON.stringify(record, null, 2) + '\n', {flag: 'wx'});

  const ready = Object.values(gates).every(Boolean);
  const steps = plan.clients.length === 2 ? [
    '1. Start the server and confirm both clients reach Online.',
    '2. Send one global message and the listed direct messages; check that each appears once in the right conversation.',
    '3. Disconnect and reconnect one client; confirm stale events do not return.',
    '4. Record expected versus actual results below. Do not call a transport ACK a recipient delivery.',
  ] : [
    '1. Start all 20 clients at a bounded rate and count Online, failed and timed-out logins.',
    '2. user01 sends one global message; count unique deliveries and duplicates.',
    '3. user02 through user11 send the agreed direct-message mapping; confirm only the intended recipients receive each message.',
    '4. Disconnect clients 05, 10, 15 and 20; confirm the remaining sessions stay usable.',
    '5. Reconnect those four accounts with fresh sessions and confirm the server does not need a restart.',
  ];
  const lines = [
    `# ${plan.scenario}`,
    '',
    `Prepared on ${platform} with Java ${javaVersion} at commit \`${commit}\`.`,
    '',
    '## Current status',
    '',
    ready
      ? 'Ready to execute. Use --execute true to run the real HTTP/TLS/UDP acceptance tests.'
      : 'Waiting for integration: one or more launchers are not available on this branch yet.',
    '',
    `- Clients planned: ${plan.clients.length}`,
    `- Local HTTP ports: ${plan.clients[0].http_port}–${plan.clients.at(-1).http_port}`,
    `- Reproduction seed: ${plan.seed}`,
    '- Credentials and agent tokens are intentionally not recorded.',
    '',
    '## Manual scenario',
    '',
    ...steps,
    '',
    '## Direct messages',
    '',
    ...plan.direct_messages.map(({from, to}) => `- ${from} → ${to}`),
    '',
    '## Result notes',
    '',
    '- Expected:',
    '- Actual:',
    '- Evidence:',
    '- Follow-up:',
    '',
  ];
  fs.writeFileSync(markdownPath, lines.join('\n'), {flag: 'wx'});
  return {jsonPath, markdownPath};
}

function commandOutput(command, args) {
  try { return execFileSync(command, args, {encoding: 'utf8'}).trim().split(/\r?\n/)[0]; }
  catch { return 'unavailable'; }
}

function main() {
  const root = path.resolve(__dirname, '..');
  const options = parseOptions(process.argv.slice(2));
  const stamp = new Date().toISOString().replace(/[:.]/g, '-');
  const output = path.resolve(root, options.output || `runtime/member5-system/run-${stamp}`);
  const result = writeRunBundle({
    root,
    output,
    commit: commandOutput('git', ['-C', root, 'rev-parse', 'HEAD']),
    platform: `${process.platform} ${process.arch}`,
    javaVersion: commandOutput('java', ['--version']).replace(/^java\s+/, ''),
    options,
  });
  if (options.execute) {
    executeRun({root, output, result, options});
    return;
  }
  console.log('Member 5 system check is prepared.');
  console.log(`Plan: ${result.markdownPath}`);
  console.log('Use --execute true to run acceptance with real local sockets and test accounts.');
}

function executeRun({root, output, result, options}) {
  const record = JSON.parse(fs.readFileSync(result.jsonPath, 'utf8'));
  record.status = 'RUNNING';
  record.topology = 'One JVM, real loopback HTTP/TLS/encrypted UDP; OS-assigned ports';
  record.tests = ['SystemAcceptanceTest', 'ServerEncryptedChatTest'];
  if (options.clients === 20) record.tests.push('ServerTwentyUdpSessionsTest');
  record.dirty = commandOutput('git', ['-C', root, 'status', '--porcelain']) !== '';
  fs.writeFileSync(result.jsonPath, JSON.stringify(record, null, 2) + '\n');
  const log = fs.openSync(path.join(output, 'test.log'), 'wx', 0o600);
  let run;
  try {
    run = spawnSync(process.platform === 'win32' ? 'mvn.cmd' : 'mvn',
      ['-B', 'test', '-Dtest=' + record.tests.join(','), '-Dstreamcollab.seed=' + options.seed],
      {cwd: root, stdio: ['ignore', log, log], timeout: 20 * 60 * 1000});
  } finally { fs.closeSync(log); }
  record.status = run.status === 0 && !run.error ? 'PASS' : 'FAIL';
  record.completed_at = new Date().toISOString();
  record.exit_code = run.status;
  fs.writeFileSync(result.jsonPath, JSON.stringify(record, null, 2) + '\n');
  fs.appendFileSync(result.markdownPath, '\n## Executed result\n\n' + record.status
    + '\n\n' + record.topology + '\n\nTests: ' + record.tests.join(', ') + '\n');
  if (record.status === 'PASS') {
    const evidence = ['system-acceptance.md'];
    if (options.clients === 20) evidence.push('member2-twenty-udp-sessions.md');
    for (const file of evidence) fs.copyFileSync(path.join(root, 'target', file), path.join(output, file));
  }
  console.log(record.status + ': ' + result.markdownPath);
  if (record.status !== 'PASS') process.exitCode = 1;
}

module.exports = {buildPlan, parseOptions, writeRunBundle};
if (require.main === module) {
  try { main(); }
  catch (error) { console.error(`Could not prepare the check: ${error.message}`); process.exitCode = 1; }
}
