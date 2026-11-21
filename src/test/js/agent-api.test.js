'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const source = fs.readFileSync(require('node:path').join(__dirname, '../../main/resources/ui/js/api.js'), 'utf8');
const tick = () => new Promise(resolve => setImmediate(resolve));

function fixture({hash = '#agent_token=private-fixture', route} = {}) {
  const calls = [], controllers = [], history = [], errors = {textContent: ''};
  const state = {messages: [], connection: 'DISCONNECTED'};
  const snapshot = {connection_state: 'ONLINE', current_user_id: 'demo', recent_received: [], recent_outbound: [], transfers: [], cursor: 'instance:0'};
  const reply = (status, body) => ({ok: status < 400, status, json: async () => body});
  const ctx = {window: {previewApi: {preview: true}, addEventListener() {}}, crypto: {randomUUID: () => 'file-request-1'}, location: {hash, pathname: '/'},
    history: {replaceState: (...args) => history.push(args)}, URLSearchParams,
    document: {getElementById: () => errors}, uiState: state,
    updateState: patch => Object.assign(state, patch), setTimeout, clearTimeout,
    AbortController: class extends AbortController {constructor() {super(); controllers.push(this);}},
    fetch: async (path, options) => {
      calls.push({path, options});
      const custom = await route?.(path, options, reply, snapshot);
      if (custom) return custom;
      if (path === '/api/state') return reply(200, {data: snapshot});
      if (path.startsWith('/api/events')) return new Promise((resolve, reject) => {
        const abort = () => reject(new Error('aborted'));
        if (options.signal.aborted) abort();
        else options.signal.addEventListener('abort', abort, {once: true});
      });
      return reply(200, {data: {}});
    }};
  vm.runInNewContext(source, ctx);
  return {api: ctx.window.api, state, calls, history, errors, snapshot,
    close: () => controllers.forEach(controller => controller.abort())};
}

test('bootstrap erases fragment and authenticates snapshot and literal cursor polling', async () => {
  const f = fixture();
  try {
    await f.api.start(); await tick();
    assert.equal(f.history[0][2], '/');
    assert.equal(f.state.user, 'demo');
    assert.equal(f.calls[0].options.headers['X-Agent-Token'], 'private-fixture');
    assert.equal(f.calls[1].path, '/api/events?after=instance:0');
    assert.equal(f.calls[1].options.credentials, 'omit');
  } finally { f.close(); }
});

test('missing token fails without API access or silent preview fallback', async () => {
  const f = fixture({hash: ''});
  await assert.rejects(f.api.start(), /private launch URL/);
  assert.equal(f.api.mode, 'agent');
  assert.equal(f.calls.length, 0);
  f.close();
});

test('preview is explicit and never calls Java', async () => {
  const f = fixture({hash: '#preview=1'});
  await f.api.start();
  assert.equal(f.api.mode, 'preview');
  assert.equal(f.api.preview, true);
  assert.equal(f.calls.length, 0);
});

test('RESYNC_REQUIRED replaces snapshot and resumes exactly one cursor chain', async () => {
  let resync = true, reads = 0;
  const f = fixture({route: (path, options, reply, snapshot) => {
    if (path === '/api/state') {
      reads++;
      return reply(200, {data: {...snapshot, cursor: 'instance:' + (reads - 1),
        recent_received: reads > 1 ? [{message_id:'received', sender_id:'peer', text:'fresh'}] : []}});
    }
    if (path.startsWith('/api/events') && resync) {
      resync = false;
      return reply(409, {error: {code:'RESYNC_REQUIRED', message:'resync required'}});
    }
  }});
  try {
    await f.api.start(); await tick(); await tick();
    assert.equal(reads, 2);
    assert.equal(f.state.messages.length, 1);
    assert.equal(f.state.messages[0].id, 'received');
    assert.equal(f.calls.at(-1).path, '/api/events?after=instance:1');
    assert.equal(f.calls.filter(call => call.path.startsWith('/api/events')).length, 2);
  } finally { f.close(); }
});

test('uncertain send retries keep ID, map direct target, and reconcile an early receipt', async () => {
  let attempts = 0;
  const f = fixture({route: (path, options, reply, snapshot) => {
    if (path === '/api/messages') {
      attempts++;
      if (attempts === 1) throw new TypeError('network failure');
      snapshot.recent_outbound = [{message_id:'msg-1', target:{kind:'DIRECT', user_id:'peer'}, text:'hello', status:'DELIVERED_TO_RECIPIENT'}];
      return reply(202, {data:{message_id:'msg-1'}});
    }
  }});
  try {
    await f.api.start();
    const command = {request_id:'request-1', target:'peer', text:'hello'};
    await assert.rejects(f.api.messages(command), /network failure/);
    await f.api.messages(command);
    const sends = f.calls.filter(call => call.path === '/api/messages').map(call => JSON.parse(call.options.body));
    assert.equal(sends[0].request_id, sends[1].request_id);
    assert.deepEqual(sends[1].target, {kind:'DIRECT', user_id:'peer'});
    assert.equal(f.state.messages.length, 1);
    assert.equal(f.state.messages[0].id, 'msg-1');
    assert.equal(f.state.messages[0].status, 'Delivered');
  } finally { f.close(); }
});

test('incoming direct routes to sender, global routes globally, legacy remains unknown', async () => {
  const f = fixture();
  f.snapshot.recent_received = [
    {message_id:'direct', sender_id:'peer', text:'direct', target:{kind:'DIRECT', user_id:'demo'}},
    {message_id:'global', sender_id:'peer', text:'global', target:{kind:'GLOBAL'}},
    {message_id:'legacy', sender_id:'peer', text:'legacy'}
  ];
  f.snapshot.online_users = [{user_id:'demo', display_name:'Me', status:'ONLINE'}, {user_id:'peer', display_name:'Peer', status:'ONLINE'}];
  f.snapshot.presence_available = true;
  try {
    await f.api.start();
    assert.equal(f.state.messages[0].target, 'peer');
    assert.equal(f.state.messages[1].target, '');
    assert.equal(f.state.messages[2].target, null);
    assert.equal(f.state.messages[0].status, 'Received');
    assert.equal(f.state.users.length, 1);
    assert.equal(f.state.users[0].id, 'peer');
    assert.equal(f.state.presenceAvailable, true);
  } finally { f.close(); }
});

test('presence event replaces users and invalidation removes stale people', async () => {
  let page = 0;
  const f = fixture({route: (path, options, reply) => {
    if (!path.startsWith('/api/events') || page++ > 0) return;
    return reply(200, {data:{events:[{type:'PRESENCE_CHANGED', data:{available:false, revision:0, users:[]}}], next_cursor:'instance:1'}});
  }});
  f.snapshot.presence_available = true;
  f.snapshot.online_users = [{user_id:'peer', display_name:'Peer', status:'ONLINE'}];
  try {
    await f.api.start(); await tick();
    assert.equal(f.state.users.length, 0);
    assert.equal(f.state.presenceAvailable, false);
  } finally { f.close(); }
});

test('direct event metadata and duplicate delivery preserve one conversation message', async () => {
  let sent = false;
  const f = fixture({route: (path, options, reply) => {
    if (!path.startsWith('/api/events') || sent) return;
    sent = true;
    const event = {type:'MESSAGE_RECEIVED', data:{message_id:'remote-1', sender_id:'peer', text:'hello', target:{kind:'DIRECT', user_id:'demo'}}};
    return reply(200, {data:{events:[event,event], next_cursor:'instance:2'}});
  }});
  try {
    await f.api.start(); await tick();
    assert.equal(f.state.messages.length, 1);
    assert.equal(f.state.messages[0].target, 'peer');
  } finally { f.close(); }
});

test('switching authenticated user discards unresolved commands from previous account', async () => {
  const f = fixture({route: path => { if (path === '/api/messages') throw new TypeError('network failure'); }});
  try {
    await f.api.start();
    await assert.rejects(f.api.messages({request_id:'old-command', target:'peer', text:'private old draft'}), /network failure/);
    assert.equal(f.state.messages.length, 1);
    f.snapshot.current_user_id = 'another-user';
    await f.api.start();
    assert.equal(f.state.messages.length, 0);
  } finally { f.close(); }
});

test('live file commands send raw bytes and use authenticated download after completion', async () => {
  const file = {name: 'notes.bin'};
  const completed = {transfer_id: 'file-1', filename: file.name, direction: 'RECEIVE',
    state: 'COMPLETED', total_bytes: 10, transferred_bytes: 10, download_available: true};
  const blob = {size: 10};
  const f = fixture({route: (path, options, reply, snapshot) => {
    if (path === '/api/state') {
      snapshot.file_service_ready = true;
      snapshot.transfers = [{...completed, state: 'OFFERED', transferred_bytes: 0, download_available: false}];
    }
    if (path === '/api/events?after=instance:0') return reply(200, {data: {
      events: [{type: 'TRANSFER_STATE_CHANGED', data: completed}], next_cursor: 'instance:1'
    }});
    if (path === '/api/uploads') {
      assert.equal(options.body, file);
      assert.equal(options.headers['Content-Type'], 'application/octet-stream');
      return reply(200, {data: {upload_id: 'upload-1'}});
    }
    if (path === '/api/transfers') {
      assert.deepEqual(JSON.parse(options.body), {request_id: 'file-request-1',
        upload_id: 'upload-1', recipient_id: 'peer', filename: file.name});
      return reply(202, {data: {transfer_id: 'file-1'}});
    }
    if (path === '/api/transfers/file-1/download') {
      assert.equal(options.headers['X-Agent-Token'], 'private-fixture');
      return {ok: true, blob: async () => blob};
    }
  }});
  try {
    await f.api.start(); await tick();
    await f.api.transfers(file, 'peer');
    assert.equal(f.state.transfers.length, 1);
    assert.equal(f.state.transfers[0].progress, 100);
    assert.equal(f.state.transfers[0].downloadAvailable, true);
    assert.equal(await f.api.download(f.state.transfers[0]), blob);
  } finally { f.close(); }
});
