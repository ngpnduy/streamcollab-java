'use strict';

// Renders the Messenger-style UI from uiState. Plain DOM APIs only: the page is
// served by the local Java agent under a strict CSP (no inline styles/scripts,
// no external resources), so icons live in index.html and styling in styles.css.

const byId = id => document.getElementById(id);
const busyButtons = new WeakSet();
const GROUP = '';                    // conversation key of the group chat
const GROUP_NAME = 'Group chat';
const ME = '@me';                    // sender key for the signed-in user's own items
const view = {
  active: GROUP,                     // '' = group chat, otherwise the peer's user ID
  seen: new Set(),                   // timeline keys already shown in an open chat
  order: new Map(),                  // timeline key -> first-seen position (stable across snapshots)
  nextOrder: 0,
  drafts: new Map(),                 // unsent text per conversation
  manualPeers: new Set(),            // chats opened by user ID while presence is unavailable
  attachment: null,
  chatOpen: false,                   // narrow screens show either the list or the chat
  stickToBottom: true,
  signatures: {}
};
const failedCommands = new Map();   // request ID -> command the agent may not have received
let historyUser, noteTimer;

const storage = {
  get(key) { try { return localStorage.getItem(key); } catch { return null; } },
  set(key, value) { try { localStorage.setItem(key, value); } catch { /* optional convenience */ } }
};
const narrowScreen = () => window.matchMedia('(max-width: 760px)').matches;
const reducedMotion = () => window.matchMedia('(prefers-reduced-motion: reduce)').matches;

function element(tag, text, className) {
  const item = document.createElement(tag);
  item.textContent = text;
  if (className) item.className = className;
  return item;
}

const icon = id => byId(id).content.firstElementChild.cloneNode(true);
const initial = name => (Array.from(String(name || '?').trim())[0] || '?').toUpperCase();

function toneOf(id) {
  let hash = 0;
  for (const char of String(id)) hash = (hash * 31 + char.codePointAt(0)) >>> 0;
  return `tone-${hash % 6}`;
}

function paintAvatar(target, key, name, group) {
  target.className = target.className.split(' ').filter(token => !token.startsWith('tone-') && token !== 'group').join(' ');
  target.replaceChildren();
  if (group) { target.classList.add('group'); target.append(icon('icon-group')); }
  else { target.classList.add(toneOf(key)); target.textContent = initial(name); }
}

async function whileBusy(button, task) {
  if (button.disabled || busyButtons.has(button)) return;
  busyButtons.add(button);
  button.disabled = true;
  byId('error').textContent = '';
  try { await task(); } catch (error) {
    const alert = byId('error');
    placeError();
    alert.textContent = describeError(error);
    alert.tabIndex = -1;
    alert.focus();
  } finally {
    busyButtons.delete(button);
    button.disabled = false;
    updateControls();
  }
}

function placeError() {
  const alert = byId('error');
  const anchor = byId('workspace').hidden ? byId('login') : byId('chat');
  if (alert.previousElementSibling !== anchor) anchor.after(alert);
}

// fetch() rejects with a bare TypeError when the local agent cannot be reached.
const describeError = error => error instanceof TypeError && /fetch|network/i.test(error.message)
  ? 'Could not reach the local Java agent. Check that it is still running, then try again.' : error.message;

function showError(error) {
  placeError();
  byId('error').textContent = describeError(error);
}

// Sends never block the composer, so several messages can go out in a row.
// If the agent cannot confirm admission, the bubble offers Retry with the
// same request ID, which the agent de-duplicates.
async function sendCommand(command) {
  failedCommands.delete(command.request_id);
  try {
    await api.messages(command);
  } catch (error) {
    const shown = uiState.messages.some(message => message.id === command.request_id);
    if (shown) failedCommands.set(command.request_id, command);
    else if (!byId('text').value && view.active === command.target) {
      // Refused before it became a bubble: give the text back instead of losing it.
      byId('text').value = command.text;
      autosize();
    }
    showError(error);
    render();
  }
}

function showNote(text) {
  clearTimeout(noteTimer);
  byId('composer-note').textContent = text;
  if (text) noteTimer = setTimeout(() => { byId('composer-note').textContent = ''; }, 6000);
}

function userName(userId) {
  if (userId === ME || userId === uiState.user) return uiState.user || 'You';
  return uiState.users.find(user => user.id === userId)?.name || userId || GROUP_NAME;
}

const presenceKnown = () => api.mode === 'preview' || uiState.presenceAvailable === true;
const isOnline = userId => uiState.users.some(user => user.id === userId);
const isOwn = message => !message.sender || message.sender === uiState.user;
const transferChat = transfer => transfer.peer || GROUP;
const fileSharingNote = () => view.active === GROUP
  ? 'Files are shared one-to-one. Open a private chat to send a file.'
  : api.mode === 'agent' && !uiState.fileServiceReady
    ? 'File sharing is available when you sign in through the live agent.' : '';

function statusText(status) {
  if (!status) return 'Online';
  const text = String(status).toLowerCase();
  return text.charAt(0).toUpperCase() + text.slice(1);
}

function orderOf(key, alias) {
  if (!view.order.has(key)) view.order.set(key, alias && view.order.has(alias) ? view.order.get(alias) : view.nextOrder++);
  return view.order.get(key);
}

function assignOrder() {
  for (const message of uiState.messages) orderOf('m:' + message.id, message.requestId && 'm:' + message.requestId);
  for (const transfer of uiState.transfers) orderOf('t:' + transfer.id);
}

// One conversation's messages and files, in the order the UI first saw them.
function timeline(chat) {
  const messages = presentation.visibleMessages(uiState.messages, chat).map(message => ({
    kind: 'message', key: 'm:' + message.id, value: message, own: isOwn(message), sender: isOwn(message) ? ME : message.sender
  }));
  const transfers = uiState.transfers.filter(transfer => transferChat(transfer) === chat).map(transfer => ({
    kind: 'transfer', key: 't:' + transfer.id, value: transfer, own: transfer.direction === 'SEND',
    sender: transfer.direction === 'SEND' ? ME : transfer.peer
  }));
  return [...messages, ...transfers].sort((a, b) => view.order.get(a.key) - view.order.get(b.key));
}

const isUnread = item => !item.own && !view.seen.has(item.key)
  && (item.kind === 'message' || item.value.state === 'OFFERED');

function previewText(chat, items) {
  const last = items[items.length - 1];
  if (!last) return '';
  if (last.kind === 'transfer') return last.own ? `You sent ${last.value.name}` : `Sent you ${last.value.name}`;
  const who = last.own ? 'You: ' : chat === GROUP ? `${userName(last.sender)}: ` : '';
  return (who + last.value.text).replace(/\s+/g, ' ');
}

function peerList() {
  const peers = new Map();
  for (const user of uiState.users) peers.set(user.id, {id: user.id, name: user.name || user.id, status: statusText(user.status)});
  const add = id => {
    if (id && id !== uiState.user && !peers.has(id)) peers.set(id, {id, name: id, status: presenceKnown() ? 'Offline' : ''});
  };
  uiState.messages.forEach(message => add(message.target));
  uiState.transfers.forEach(transfer => add(transfer.peer));
  view.manualPeers.forEach(add);
  add(view.active);
  return [...peers.values()];
}

function conversationButton(chat, name, subtitle, {online = false, group = false} = {}) {
  const items = timeline(chat);
  const button = element('button', '', 'conversation');
  button.type = 'button';
  if (chat === view.active) button.setAttribute('aria-current', 'true');
  const face = element('span', '', 'avatar');
  face.setAttribute('aria-hidden', 'true');
  paintAvatar(face, chat, name, group);
  if (online) face.append(element('i', '', 'presence-dot'));
  const body = element('span', '', 'conversation-body');
  body.append(element('span', name, 'conversation-name'),
    element('span', previewText(chat, items) || subtitle, 'conversation-preview'));
  button.append(face, body);
  const unread = items.filter(isUnread).length;
  if (unread) {
    const badge = element('span', unread > 9 ? '9+' : String(unread), 'badge');
    badge.append(element('span', ' unread', 'sr-only'));
    button.append(badge);
    button.classList.add('unread');
  }
  button.onclick = () => openConversation(chat);
  return button;
}

function renderPeople() {
  const peers = peerList();
  const signature = JSON.stringify([view.active, presenceKnown(), uiState.users, peers,
    [...peers.map(peer => peer.id), GROUP].map(chat => { const items = timeline(chat); return [previewText(chat, items), items.filter(isUnread).length]; })]);
  if (signature === view.signatures.people) return;
  view.signatures.people = signature;

  const count = byId('online-count');
  count.hidden = !presenceKnown();
  count.textContent = String(uiState.users.length);
  count.title = `${uiState.users.length} online`;
  const list = peers.map(peer => conversationButton(peer.id, peer.name, peer.status, {online: isOnline(peer.id)}));
  if (!list.length) list.push(element('p', presenceKnown()
    ? 'No one else is online yet. Use the group chat below to reach everyone who signs in.'
    : 'The online list is not available from this agent yet. You can still open a private chat by user ID.', 'sidebar-note'));
  byId('users').replaceChildren(...list);
  byId('direct-form').hidden = presenceKnown();
  byId('global-slot').replaceChildren(conversationButton(GROUP, GROUP_NAME, 'Messages go to everyone online', {group: true}));
}

function renderMe() {
  byId('me-name').textContent = uiState.user || 'Signed out';
  paintAvatar(byId('me-avatar'), uiState.user || '?', uiState.user || '?');
  byId('connection').classList.toggle('online', uiState.connection === 'ONLINE');
  byId('connection').lastChild.textContent = ` ${presentation.connectionLabel(uiState.connection)}`;
}

function renderChat(chatVisible) {
  const chat = view.active;
  const group = chat === GROUP;
  const name = group ? GROUP_NAME : userName(chat);
  byId('chat-title').textContent = name;
  paintAvatar(byId('chat-avatar'), chat, name, group);
  const others = uiState.users.length;
  byId('chat-subtitle').textContent = group
    ? presenceKnown() ? `You and ${others} ${others === 1 ? 'other person' : 'others'} online` : 'Messages go to everyone online'
    : isOnline(chat) ? 'Online' : presenceKnown() ? 'Offline' : 'Private chat';
  byId('text').placeholder = group ? 'Message everyone' : `Message ${name}`;
  byId('incoming').hidden = api.mode !== 'preview' || group;
  renderTimeline(chat, group, name, chatVisible);
}

function renderTimeline(chat, group, name, chatVisible) {
  const log = byId('messages');
  const items = timeline(chat);
  if (chatVisible) items.forEach(item => view.seen.add(item.key));
  const signature = JSON.stringify([chat, name, api.mode, uiState.user, uiState.users, items.map(item => [item.key,
    item.value.text, item.value.status, item.value.errorCode, item.value.state, item.value.progress, item.value.downloadAvailable,
    failedCommands.has(item.value.id)])]);
  if (signature === view.signatures.timeline) return;
  view.signatures.timeline = signature;

  const stick = view.stickToBottom || log.scrollHeight - log.scrollTop - log.clientHeight < 96;
  view.stickToBottom = false;
  if (!items.length) {
    log.replaceChildren(emptyState(chat, group, name));
    return;
  }
  let lastOwnMessage = -1;
  items.forEach((item, index) => { if (item.own && item.kind === 'message') lastOwnMessage = index; });
  const rows = items.map((item, index) => {
    const previous = items[index - 1], next = items[index + 1];
    const joinedPrevious = previous && previous.sender === item.sender;
    const joinedNext = next && next.sender === item.sender;
    const row = element('div', '', `row ${item.own ? 'out' : 'in'}`);
    if (joinedPrevious) row.classList.add('joined-prev');
    if (joinedNext) row.classList.add('joined-next');
    if (!item.own) {
      const face = element('span', initial(userName(item.sender)), `avatar small ${toneOf(item.sender)}`);
      face.setAttribute('aria-hidden', 'true');
      row.append(face);
    }
    const stack = element('div', '', 'stack');
    if (!item.own && group && !joinedPrevious) stack.append(element('span', userName(item.sender), 'sender'));
    stack.append(...(item.kind === 'message' ? messageParts(item, index === lastOwnMessage) : transferParts(item.value)));
    row.append(stack);
    return row;
  });
  log.replaceChildren(...rows);
  if (stick) log.scrollTop = log.scrollHeight;
}

function emptyState(chat, group, name) {
  const box = element('div', '', 'empty');
  const face = element('span', '', 'avatar large');
  face.setAttribute('aria-hidden', 'true');
  paintAvatar(face, chat, name, group);
  box.append(face,
    element('strong', group ? 'No messages in the group chat yet' : `This is the start of your chat with ${name}`),
    element('p', group ? 'Everything sent here goes to everyone who is online.'
      : `Messages and files here go only to ${name}. Use the paperclip to share a file.`));
  return box;
}

function formatTime(value) {
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? '' : date.toLocaleString([], {dateStyle: 'medium', timeStyle: 'short'});
}

function messageParts(item, latestOwn) {
  const message = item.value;
  const bubble = element('div', '', 'bubble');
  bubble.append(element('span', item.own ? 'You: ' : `${userName(item.sender)}: `, 'sr-only'),
    document.createTextNode(message.text));
  if (message.time) bubble.title = formatTime(message.time);
  const parts = [bubble];
  const uncertain = /uncertain/i.test(message.status || '');
  const problem = Boolean(message.errorCode) || uncertain || /fail|reject/i.test(message.status || '');
  const showStatus = item.own ? latestOwn || problem : Boolean(message.status) && message.status !== 'Received';
  if (showStatus) {
    const label = uncertain ? 'Not confirmed by the agent' : message.status;
    const meta = element('span', message.errorCode ? `${label} (${message.errorCode})` : label, 'meta');
    if (problem) { meta.classList.add('problem'); bubble.classList.add('problem'); }
    const command = failedCommands.get(message.id);
    if (uncertain && command) meta.append(transferButton('Retry', () => sendCommand(command)));
    parts.push(meta);
  }
  return parts;
}

function transferButton(label, task, primary) {
  const button = element('button', label, primary ? 'chip primary-chip' : 'chip');
  button.type = 'button';
  button.onclick = () => whileBusy(button, task);
  return button;
}

async function downloadTransfer(transfer) {
  const blob = api.mode === 'preview'
    ? new Blob(['StreamCollab preview file\n'], { type: 'text/plain' })
    : await api.download(transfer);
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = transfer.name;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

function transferParts(transfer) {
  const card = element('div', '', `bubble file state-${String(transfer.state).toLowerCase()}`);
  const tile = element('span', '', 'file-icon');
  tile.append(icon('icon-file'));
  const info = element('div', '', 'file-info');
  info.append(element('strong', transfer.name, 'file-name'));
  const size = presentation.formatBytes(transfer.size);
  if (size) info.append(element('small', size, 'file-size'));
  info.append(element('small', presentation.transferLabel({...transfer, recipientName: userName(transfer.peer)}), 'file-state'));
  if (['ACCEPTED', 'TRANSFERRING', 'VERIFYING'].includes(transfer.state)) {
    const progress = document.createElement('progress');
    progress.max = 100;
    progress.value = transfer.progress || 0;
    progress.setAttribute('aria-label', `${transfer.name} progress`);
    info.append(progress);
  }
  const head = element('div', '', 'file-head');
  head.append(tile, info);
  card.append(head);

  const actions = element('div', '', 'file-actions');
  if (transfer.state === 'OFFERED' && transfer.direction === 'RECEIVE') {
    actions.append(transferButton('Accept', () => api.accept(transfer), true), transferButton('Decline', () => api.reject(transfer)));
  } else if (['OFFERED', 'ACCEPTED', 'TRANSFERRING', 'VERIFYING'].includes(transfer.state)) {
    actions.append(transferButton('Cancel', () => api.cancel(transfer)));
  }
  if (transfer.state === 'COMPLETED' && transfer.direction === 'RECEIVE'
      && (api.mode === 'preview' || transfer.downloadAvailable)) {
    actions.append(transferButton(api.mode === 'preview' ? 'Download sample' : 'Download', () => downloadTransfer(transfer), true));
  }
  if (actions.childElementCount) card.append(actions);
  return [card];
}

function renderBanner() {
  let title = '', note = '';
  if (api.mode === 'preview') { title = 'Preview mode'; note = 'Sample people and files. Nothing leaves this browser.'; }
  else if (uiState.simulated) { title = 'Development mock'; note = 'Login and chat receipts are simulated. No real server is contacted.'; }
  else if (uiState.sessionProviderReady === false) { title = 'Server login not configured'; note = 'This agent cannot sign in to a server yet.'; }
  byId('mode-title').textContent = title;
  byId('mode-note').textContent = note;
  byId('mode-banner').hidden = !title;
}

function updateControls() {
  const send = byId('send');
  send.disabled = uiState.connection !== 'ONLINE' || busyButtons.has(send);
  byId('attach').disabled = uiState.connection !== 'ONLINE';
  byId('attach').classList.toggle('unavailable', Boolean(fileSharingNote()));
}

function setPasswordVisible(visible) {
  const input = byId('password'), button = byId('toggle-password');
  input.type = visible ? 'text' : 'password';
  button.setAttribute('aria-pressed', String(visible));
  button.setAttribute('aria-label', visible ? 'Hide password' : 'Show password');
}

function setAttachment(file) {
  if (!file) return;
  const blocked = fileSharingNote();
  if (blocked) { showNote(blocked); byId('file').value = ''; return; }
  view.attachment = file;
  byId('file-name').textContent = file.name;
  byId('file-size').textContent = presentation.formatBytes(file.size);
  byId('attachment').hidden = false;
  showNote('');
}

function clearAttachment() {
  view.attachment = null;
  byId('file').value = '';
  byId('attachment').hidden = true;
}

function autosize() {
  const text = byId('text');
  text.style.height = 'auto';
  text.style.height = `${Math.min(text.scrollHeight, 160)}px`;
}

function resetConversation() {
  byId('text').value = '';
  failedCommands.clear();
  view.active = GROUP;
  view.drafts.clear();
  view.manualPeers.clear();
  view.seen.clear();
  view.chatOpen = false;
  view.stickToBottom = true;
  view.signatures = {};
  clearAttachment();
  showNote('');
  autosize();
}

function openConversation(chat) {
  if (chat !== view.active) {
    view.drafts.set(view.active, byId('text').value);
    byId('text').value = view.drafts.get(chat) || '';
    clearAttachment();
    showNote('');
    view.active = chat;
    view.stickToBottom = true;
  }
  view.chatOpen = true;
  render();
  autosize();
  if (!narrowScreen()) byId('text').focus({preventScroll: true});
}

function render() {
  if (uiState.user && historyUser && uiState.user !== historyUser) resetConversation();
  if (uiState.user) historyUser = uiState.user;
  renderBanner();
  const login = byId('login-panel'), workspace = byId('workspace');
  login.hidden = Boolean(uiState.user);
  const showInterrupted = api.mode === 'agent' && uiState.connection === 'RECONNECTING'
    && uiState.transfers.length > 0;
  workspace.hidden = !uiState.user && !showInterrupted;
  workspace.classList.toggle('chat-open', view.chatOpen);
  document.body.classList.toggle('signed-in', !workspace.hidden);
  const network = document.querySelector('.network');
  if (network?.pauseAnimations) {
    if (login.hidden || reducedMotion()) network.pauseAnimations(); else network.unpauseAnimations();
  }
  placeError();
  assignOrder();
  renderMe();
  // Render the open chat first so its messages count as read in the list.
  renderChat(!workspace.hidden && (view.chatOpen || !narrowScreen()));
  renderPeople();
  updateControls();
}

document.addEventListener('state-change', render);

byId('toggle-password').addEventListener('mousedown', event => event.preventDefault()); // keep typing focus
byId('toggle-password').onclick = () => setPasswordVisible(byId('password').type === 'password');

byId('login').onsubmit = event => {
  event.preventDefault();
  whileBusy(event.submitter || byId('login-submit'), async () => {
    const username = byId('username').value.trim();
    const submit = byId('login-submit'), label = submit.textContent;
    submit.textContent = api.mode === 'preview' ? 'Opening…' : 'Signing in…';
    try {
      if (api.mode === 'preview') {
        await api.login(username);
      } else {
        const host = byId('server-host').value.trim(), port = Number(byId('server-port').value);
        await api.login({server_host: host, server_tcp_port: port, username, password: byId('password').value});
        // Convenience only: the password is never stored.
        storage.set('streamcollab.username', username);
        storage.set('streamcollab.host', host);
        storage.set('streamcollab.port', String(port));
      }
    } finally {
      submit.textContent = label;
      byId('password').value = '';
      setPasswordVisible(false);
    }
  });
};

byId('chat').onsubmit = event => {
  event.preventDefault();
  const text = byId('text').value.trim();
  const file = view.attachment;
  if (!text && !file) return;
  if (uiState.connection !== 'ONLINE') {
    showNote('You are offline. Your message stays here until you are back online.');
    return;
  }
  const target = view.active;
  byId('error').textContent = '';
  if (file) {
    const blocked = fileSharingNote();
    if (blocked) { showNote(blocked); return; }
    clearAttachment();
    view.stickToBottom = true;
    Promise.resolve().then(() => api.transfers(file, target)).catch(showError);
  }
  if (text) {
    byId('text').value = '';
    view.drafts.delete(target);
    autosize();
    view.stickToBottom = true;
    sendCommand({request_id: crypto.randomUUID(), target, text});
  }
};

byId('text').addEventListener('input', autosize);
byId('text').addEventListener('keydown', event => {
  // Enter sends, Shift+Enter adds a line. Never interrupt IME composition (Vietnamese input).
  if (event.key !== 'Enter' || event.shiftKey || event.isComposing || event.keyCode === 229) return;
  event.preventDefault();
  byId('chat').requestSubmit(byId('send'));
});

byId('attach').onclick = () => {
  const blocked = fileSharingNote();
  if (blocked) showNote(blocked); else byId('file').click();
};
byId('file').onchange = event => setAttachment(event.target.files[0]);
byId('clear-file').onclick = () => { clearAttachment(); byId('text').focus(); };

// Drag a file onto the chat to attach it, like the paperclip.
const chatSection = document.querySelector('.chat');
const hasFiles = event => Array.from(event.dataTransfer?.types || []).includes('Files');
let dragDepth = 0;
chatSection.addEventListener('dragenter', event => {
  if (!hasFiles(event)) return;
  event.preventDefault();
  dragDepth++;
  byId('drop-zone').hidden = false;
});
chatSection.addEventListener('dragleave', () => {
  dragDepth = Math.max(0, dragDepth - 1);
  if (!dragDepth) byId('drop-zone').hidden = true;
});
chatSection.addEventListener('drop', event => {
  if (!hasFiles(event)) return;
  event.preventDefault();
  dragDepth = 0;
  byId('drop-zone').hidden = true;
  setAttachment(event.dataTransfer.files[0]);
});
// A file dropped anywhere else must not navigate away from the app.
window.addEventListener('dragover', event => { if (hasFiles(event)) event.preventDefault(); });
window.addEventListener('drop', event => { if (hasFiles(event)) event.preventDefault(); });

byId('direct-form').onsubmit = event => {
  event.preventDefault();
  const id = byId('direct-user').value.trim();
  if (!id) return;
  view.manualPeers.add(id);
  byId('direct-user').value = '';
  openConversation(id);
};
byId('back').onclick = () => { view.chatOpen = false; render(); };
byId('incoming').onclick = event => whileBusy(event.currentTarget, () => api.incoming(view.active));
byId('reconnect').onclick = event => whileBusy(event.currentTarget, () => api.reconnect());
byId('logout').onclick = event => whileBusy(event.currentTarget, async () => {
  await api.logout();
  resetConversation();
  render();
});

byId('attachment').querySelector('.attachment-icon').append(icon('icon-file'));
if (api.mode === 'preview') {
  byId('login-title').textContent = 'Try StreamCollab';
  byId('login-description').textContent = 'Pick any display name to explore the screens with sample people.';
  byId('password-field').hidden = true;
  byId('password').disabled = true;
  byId('server-fields').hidden = true;
  byId('server-fields').disabled = true;
  byId('username').placeholder = 'e.g. An';
  byId('login-submit').textContent = 'Open preview';
  byId('login-help').textContent = 'Preview only. To use the real server, open the private link printed by the Java agent.';
  byId('reconnect').textContent = 'Simulate reconnect';
} else {
  const saved = {username: storage.get('streamcollab.username'), host: storage.get('streamcollab.host'),
    port: storage.get('streamcollab.port')};
  if (saved.host) byId('server-host').value = saved.host;
  if (saved.port) byId('server-port').value = saved.port;
  if (saved.username) byId('username').value = saved.username;
}
render();
(byId('username').value ? byId(api.mode === 'preview' ? 'username' : 'password') : byId('username')).focus({preventScroll: true});
api.start().catch(error => { byId('error').textContent = error.message; });
