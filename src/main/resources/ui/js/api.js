'use strict';

// Preview is explicit; never silently fall back after an authentication failure.
window.api = (() => {
  window.addEventListener('hashchange', () => {
    const params = new URLSearchParams(location.hash.slice(1));
    if (params.has('agent_token') || params.has('preview')) location.reload();
  });
  if (new URLSearchParams(location.hash.slice(1)).get('preview') === '1') {
    history.replaceState(null, '', location.pathname + '#preview=1');
    return { ...window.previewApi, mode: 'preview', start: async () => {} };
  }
  const token = new URLSearchParams(location.hash.slice(1)).get('agent_token');
  history.replaceState(null, '', location.pathname);
  let generation = 0;
  let controller;
  let cursor;
  let historyUser;
  const pending = new Map();
  const labels = {PENDING: 'Sending…', ACCEPTED_BY_SERVER: 'Accepted by server',
    DELIVERED_TO_RECIPIENT: 'Delivered', FAILED: 'Failed'};

  async function request(path, body, signal, binary = false, download = false) {
    if (!token) throw new Error('Open the private launch URL printed by the Java agent.');
    const response = await fetch(path, {
      method: body === undefined ? 'GET' : 'POST', credentials: 'omit', signal,
      headers: {'X-Agent-Token': token, ...(body === undefined ? {} : {'Content-Type': binary ? 'application/octet-stream' : 'application/json'})},
      ...(body === undefined ? {} : {body: binary ? body : JSON.stringify(body)})
    });
    if (download && response.ok) return response.blob();
    const result = await response.json();
    if (!response.ok) {
      const error = new Error(`${result.error?.code || response.status}: ${result.error?.message || 'Agent request failed'}`);
      error.code = result.error?.code;
      error.status = response.status;
      throw error;
    }
    return result.data;
  }
  const outbound = message => ({id: message.message_id, text: message.text,
    target: message.target.kind === 'DIRECT' ? message.target.user_id : '',
    status: labels[message.status] || message.status, errorCode: message.error_code});
  const incoming = message => ({id: message.message_id, text: message.text,
    target: message.target?.kind === 'DIRECT' ? message.sender_id : message.target?.kind === 'GLOBAL' ? '' : null,
    sender: message.sender_id, time: message.server_time,
    status: message.target ? 'Received' : 'Received · channel unavailable'});
  const people = (users, currentUser) => (users || []).filter(user => user.user_id !== currentUser)
    .map(user => ({id: user.user_id, name: user.display_name, status: user.status}));
  const transferView = t => ({
    id: t.transfer_id, name: t.filename, direction: t.direction, state: t.state,
    progress: t.total_bytes ? Math.floor(100 * t.transferred_bytes / t.total_bytes) : t.state === 'COMPLETED' ? 100 : 0,
    downloadAvailable: t.download_available === true, errorCode: t.error_code, live: true,
    // The other side of a transfer decides which private chat shows it.
    peer: t.direction === 'SEND' ? t.recipient_id : t.sender_id, size: t.total_bytes
  });
  function connectionProblem(state, reason) {
    if (state === 'FAILED') document.getElementById('error').textContent = `Connection failed: ${reason || 'login failed'}. Check settings and sign in again.`;
    if (state === 'RECONNECTING') document.getElementById('error').textContent = 'Connection lost. Sign in again to create a new session.';
  }
  function stop() { generation++; controller?.abort(); }
  async function snapshot(signal) {
    const state = await request('/api/state', undefined, signal);
    if (signal.aborted) return;
    cursor = state.cursor;
    connectionProblem(state.connection_state, state.connection_reason);
    if (state.current_user_id && historyUser && state.current_user_id !== historyUser) pending.clear();
    if (state.current_user_id) historyUser = state.current_user_id;
    const messages = [...state.recent_received.map(incoming), ...state.recent_outbound.map(outbound)];
    // Include commands whose HTTP admission is still being resolved across a resync.
    for (const message of pending.values()) {
      if (!messages.some(item => item.id === message.id)) messages.push(message);
    }
    updateState({connection: state.connection_state, user: state.current_user_id,
      users: people(state.online_users, state.current_user_id), messages, transfers: (state.transfers || []).map(transferView),
      fileServiceReady: state.file_service_ready === true,
      presenceAvailable: state.presence_available === true, simulated: state.agent_mode === 'mock',
      sessionProviderReady: state.session_provider_ready !== false});
  }
  function apply(event) {
    if (['FILE_OFFERED', 'TRANSFER_PROGRESS', 'TRANSFER_STATE_CHANGED'].includes(event.type)) {
      const transfer = transferView(event.data);
      const index = uiState.transfers.findIndex(item => item.id === transfer.id);
      if (index === -1) uiState.transfers.push(transfer);
      else uiState.transfers[index] = transfer;
    }
    if (event.type === 'PRESENCE_CHANGED') updateState({users: people(event.data.users, uiState.user),
      presenceAvailable: event.data.available === true});
    if (event.type === 'CONNECTION_CHANGED') {
      connectionProblem(event.data.connection_state, event.data.reason);
      updateState({connection: event.data.connection_state});
    }
    if (event.type === 'MESSAGE_RECEIVED') {
      if (!uiState.messages.some(message => message.id === event.data.message_id))
        uiState.messages.push(incoming(event.data));
    }
    if (event.type === 'MESSAGE_STATUS_CHANGED') {
      const message = uiState.messages.find(item => item.id === event.data.message_id);
      if (message) { message.status = labels[event.data.status] || event.data.status; message.errorCode = event.data.error_code; }
    }
  }
  async function poll(version, signal) {
    let needsSnapshot = false;
    while (version === generation) {
      try {
        if (needsSnapshot) { await snapshot(signal); needsSnapshot = false; }
        if (version !== generation) return;
        const page = await request('/api/events?after=' + cursor, undefined, signal);
        if (version !== generation) return;
        for (const event of page.events) apply(event);
        cursor = page.next_cursor;
        // Connection events do not carry current_user_id. Refresh it at session boundaries.
        if (page.events.some(event => event.type === 'CONNECTION_CHANGED')) await snapshot(signal);
        updateState({});
      } catch (error) {
        if (signal.aborted || version !== generation) return;
        if (error.code === 'RESYNC_REQUIRED') { needsSnapshot = true; continue; }
        document.getElementById('error').textContent = error.message;
        if (error.status === 401 || error.status === 403) return;
        // Abort-aware backoff; a new generation never leaves a stale poll running.
        await new Promise(resolve => {
          const done = () => { clearTimeout(timer); signal.removeEventListener('abort', done); resolve(); };
          const timer = setTimeout(done, 1000);
          signal.addEventListener('abort', done, {once: true});
        });
      }
    }
  }
  async function start() {
    stop();
    controller = new AbortController();
    const version = generation;
    await snapshot(controller.signal);
    if (version === generation) poll(version, controller.signal).catch(error => {
      if (version === generation) document.getElementById('error').textContent = error.message;
    });
  }
  const unavailable = () => { throw new Error('FILE_SERVICE_NOT_READY: file transfer is not available in this Java agent.'); };
  return {
    mode: 'agent', start,
    async login(credentials) { await request('/api/login', credentials); await start(); },
    async logout() { stop(); await request('/api/logout', {}); pending.clear(); await start(); },
    async messages(command) {
      if (uiState.connection !== 'ONLINE') throw new Error('Wait until the agent is online.');
      let message = pending.get(command.request_id);
      if (!message) {
        message = {id: command.request_id, requestId: command.request_id, target: command.target,
          text: command.text, status: 'Submitting…'};
        pending.set(command.request_id, message);
        uiState.messages.push(message);
      }
      updateState({});
      try {
        const result = await request('/api/messages', {...command,
          target: command.target ? {kind: 'DIRECT', user_id: command.target} : {kind: 'GLOBAL'}});
        message.id = result.message_id;
        pending.delete(command.request_id);
        // Let the UI link the server ID to the request ID so the bubble keeps its place.
        updateState({});
        // The poll may have consumed status events before the admission response arrived.
        await start();
      } catch (error) {
        message.status = 'Submission uncertain — retry with the same request ID';
        if (error.status) { pending.delete(command.request_id); message.status = 'Rejected'; }
        updateState({});
        throw error;
      }
    },
    async transfers(file, recipient) {
      if (!uiState.fileServiceReady) return unavailable();
      if (!file || !recipient) throw new Error('Choose a file and a direct recipient.');
      const uploaded = await request('/api/uploads', file, undefined, true);
      await request('/api/transfers', {request_id: crypto.randomUUID(), upload_id: uploaded.upload_id,
        recipient_id: recipient, filename: file.name});
    },
    incoming: unavailable,
    accept: transfer => request('/api/transfers/' + transfer.id + '/accept', {}),
    reject: transfer => request('/api/transfers/' + transfer.id + '/reject', {}),
    cancel: transfer => request('/api/transfers/' + transfer.id + '/cancel', {}),
    download: transfer => request('/api/transfers/' + transfer.id + '/download', undefined, controller?.signal, false, true),
    reconnect() { return start(); }
  };
})();
