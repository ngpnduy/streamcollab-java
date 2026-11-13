'use strict';

const byId = id => document.getElementById(id);
const busyButtons = new WeakSet();
let retryCommand, historyUser;

function element(tag, text, className) {
  const item = document.createElement(tag);
  item.textContent = text;
  if (className) item.className = className;
  return item;
}

async function whileBusy(button, task) {
  if (button.disabled || busyButtons.has(button)) return;
  busyButtons.add(button);
  button.disabled = true;
  byId('error').textContent = '';
  try { await task(); } catch (error) {
    const alert = byId('error');
    (button.closest('form') || button.parentElement).after(alert);
    alert.textContent = error.message;
    alert.tabIndex = -1;
    alert.focus();
  } finally {
    busyButtons.delete(button);
    button.disabled = button === byId('chat').querySelector('button') && uiState.connection !== 'ONLINE'
      || api.mode === 'agent' && button.closest('#file-form') && !uiState.fileServiceReady;
  }
}

function userName(userId) {
  return uiState.users.find(user => user.id === userId)?.name || userId || 'Everyone';
}

const selectedTarget = () => byId('target').value === '__direct__' ? byId('direct-user').value.trim() : byId('target').value;

function renderPeople() {
  byId('online-count').textContent = api.mode === 'agent' && !uiState.presenceAvailable ? 'Unavailable' : uiState.users.length;
  const people = uiState.users.map(user => {
    const person = element('div', '', 'person');
    const details = element('span', user.name);
    details.append(element('small', user.status || 'Online'));
    person.append(element('span', user.name.charAt(0).toUpperCase(), 'avatar'), details);
    return person;
  });
  byId('users').replaceChildren(...people);
  if (api.mode === 'agent' && !uiState.presenceAvailable) byId('users').append(element('p', 'The people list is not available yet. You can still send a direct message using a user ID.', 'helper'));
}

function renderRecipientPicker() {
  const picker = byId('target');
  const selected = picker.value;
  picker.replaceChildren(new Option('Everyone', ''), ...uiState.users.map(user => new Option(user.name, user.id)));
  if (api.mode === 'agent') picker.append(new Option('Direct user ID', '__direct__'));
  picker.value = selected;
  if (picker.selectedIndex < 0) picker.value = '';
  byId('direct-label').hidden = picker.value !== '__direct__';
  byId('chat-title').textContent = picker.value === '__direct__' && !selectedTarget() ? 'Enter a recipient user ID' : picker.value ? `Chat with ${userName(selectedTarget())}` : api.mode === 'agent' ? 'Recent activity' : 'Everyone';
}

function renderMessages() {
  const visible = byId('target').value === '__direct__' && !selectedTarget() ? [] : presentation.visibleMessages(uiState.messages, selectedTarget(), api.mode);
  if (!visible.length) {
    const empty = element('div', '', 'empty');
    const text = element('p', 'Start a conversation when you are ready.');
    text.prepend(element('strong', 'No messages yet'));
    empty.append(text);
    byId('messages').replaceChildren(empty);
    return;
  }
  const messages = visible.map(message => {
    const card = element('article', '', 'message');
    const recipient = message.target && !message.sender ? `To ${userName(message.target)} · ` : '';
    card.append(element('p', message.text), element('small', `${message.sender ? message.sender + ' · ' : ''}${recipient}${message.status}${message.errorCode ? ' · ' + message.errorCode : ''}`));
    return card;
  });
  byId('messages').replaceChildren(...messages);
  byId('messages').scrollTop = byId('messages').scrollHeight;
}

function transferButton(label, task) {
  const subtle = label === 'Cancel' || label === 'Decline';
  const button = element('button', label, subtle ? 'text-button' : 'quiet');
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

function renderTransfers() {
  const cards = uiState.transfers.map(transfer => {
    const card = element('article', '', 'transfer');
    const progress = document.createElement('progress');
    progress.max = 100;
    progress.value = transfer.progress;
    const detail = presentation.transferLabel(transfer);
    card.append(element('strong', transfer.name), element('small', detail), progress);

    const actions = element('div', '', 'transfer-actions');
    if (transfer.state === 'OFFERED' && (transfer.direction === 'RECEIVE' || api.mode === 'preview')) {
      actions.append(
        transferButton(transfer.direction === 'SEND' ? 'Preview acceptance' : 'Accept', () => api.accept(transfer))
      );
      if (transfer.direction === 'RECEIVE') actions.append(transferButton('Decline', () => api.reject(transfer)));
    }
    if (['OFFERED', 'ACCEPTED', 'TRANSFERRING', 'VERIFYING'].includes(transfer.state)) {
      actions.append(transferButton('Cancel', () => api.cancel(transfer)));
    }
    if (transfer.state === 'COMPLETED' && transfer.direction === 'RECEIVE'
        && (api.mode === 'preview' || transfer.downloadAvailable)) {
      actions.append(transferButton(api.mode === 'preview' ? 'Download sample' : 'Download',
        () => downloadTransfer(transfer)));
    }
    card.append(actions);
    return card;
  });
  byId('transfers').replaceChildren(...cards);
}

function render() {
  if (uiState.user && historyUser && uiState.user !== historyUser) {
    byId('text').value = ''; byId('direct-user').value = ''; byId('target').value = '';
    retryCommand = undefined;
  }
  if (uiState.user) historyUser = uiState.user;
  if (api.mode === 'agent') byId('mode-note').textContent = uiState.simulated
    ? 'Development mock: login and chat receipts are simulated.'
    : uiState.sessionProviderReady === false ? 'Server login is not configured for this agent yet.'
    : 'Chat and file sharing use the configured Java session.';
  byId('connection').classList.toggle('online', uiState.connection === 'ONLINE');
  byId('connection').lastChild.textContent = ` ${presentation.connectionLabel(uiState.connection)}`;
  byId('login-panel').hidden = Boolean(uiState.user);
  const showInterrupted = api.mode === 'agent' && uiState.connection === 'RECONNECTING'
    && uiState.transfers.length > 0;
  byId('workspace').hidden = !uiState.user && !showInterrupted;
  const sendButton = byId('chat').querySelector('button');
  sendButton.disabled = uiState.connection !== 'ONLINE' || busyButtons.has(sendButton);
  if (api.mode === 'agent') {
    for (const input of byId('file-form').querySelectorAll('input, button'))
      input.disabled = !uiState.fileServiceReady || busyButtons.has(input);
    document.querySelector('.files-panel .helper').textContent = uiState.fileServiceReady
      ? 'Select a direct recipient before sharing a file.'
      : 'File sharing is available when connected through the live agent.';
  }
  renderPeople();
  renderRecipientPicker();
  renderMessages();
  renderTransfers();
}

document.addEventListener('state-change', render);
byId('target').onchange = () => { renderRecipientPicker(); renderMessages(); };
byId('direct-user').oninput = () => { renderRecipientPicker(); renderMessages(); };
byId('file').onchange = event => { byId('file-name').textContent = event.target.files[0]?.name || 'Nothing selected'; };
byId('login').onsubmit = event => {
  event.preventDefault();
  whileBusy(event.submitter, async () => {
    try {
      await api.login(api.mode === 'preview' ? byId('username').value.trim() : {
        server_host: byId('server-host').value.trim(), server_tcp_port: Number(byId('server-port').value),
        username: byId('username').value.trim(), password: byId('password').value
      });
    } finally { byId('password').value = ''; }
  });
};
byId('chat').onsubmit = event => {
  event.preventDefault();
  const text = byId('text').value.trim();
  if (!text) return;
  whileBusy(event.submitter, async () => {
    const target = selectedTarget();
    if (byId('target').value === '__direct__' && !target) throw new Error('Enter a recipient user ID.');
    if (!retryCommand || retryCommand.target !== target || retryCommand.text !== text)
      retryCommand = {request_id: crypto.randomUUID(), target, text};
    await api.messages(retryCommand);
    retryCommand = undefined;
    byId('text').value = '';
  });
};
byId('file-form').onsubmit = event => {
  event.preventDefault();
  whileBusy(event.submitter, () => api.transfers(byId('file').files[0], selectedTarget()));
};
byId('incoming').onclick = event => whileBusy(event.target, () => api.incoming());
byId('reconnect').onclick = event => whileBusy(event.target, () => api.reconnect());
byId('logout').onclick = event => whileBusy(event.target, async () => {
  await api.logout(); retryCommand = undefined; byId('text').value = ''; byId('direct-user').value = '';
});
if (api.mode === 'preview') {
  byId('mode-title').textContent = 'Preview mode';
  byId('mode-note').textContent = 'Try the screens with sample data. Messages and files stay in this preview.';
  byId('login-panel').querySelector('h1').textContent = 'Try StreamCollab';
  byId('login-description').textContent = 'Use any display name to explore the interface.';
  byId('server-fields').hidden = true;
  for (const input of byId('server-fields').querySelectorAll('input')) input.disabled = true;
  byId('login-help').textContent = 'Preview only — use a fictional display name.';
} else {
  byId('incoming').hidden = true;
  byId('reconnect').textContent = 'Refresh agent state';
}
render();
api.start().catch(error => { byId('error').textContent = error.message; });
