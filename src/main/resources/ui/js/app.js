'use strict';

const byId = id => document.getElementById(id);

function element(tag, text, className) {
  const item = document.createElement(tag);
  item.textContent = text;
  if (className) item.className = className;
  return item;
}

async function whileBusy(button, task) {
  if (button.disabled) return;
  button.disabled = true;
  byId('error').textContent = '';
  try { await task(); } catch (error) { byId('error').textContent = error.message; } finally { button.disabled = false; }
}

function userName(userId) {
  return uiState.users.find(user => user.id === userId)?.name || 'Everyone';
}

function renderPeople() {
  byId('online-count').textContent = uiState.users.length;
  const people = uiState.users.map(user => {
    const person = element('div', '', 'person');
    const details = element('span', user.name);
    details.append(element('small', 'Online'));
    person.append(element('span', user.name.charAt(0).toUpperCase(), 'avatar'), details);
    return person;
  });
  byId('users').replaceChildren(...people);
}

function renderRecipientPicker() {
  const picker = byId('target');
  const selected = picker.value;
  picker.replaceChildren(new Option('Everyone', ''), ...uiState.users.map(user => new Option(user.name, user.id)));
  picker.value = selected;
  byId('chat-title').textContent = selected ? `Chat with ${userName(selected)}` : 'Everyone';
}

function renderMessages() {
  if (!uiState.messages.length) {
    const empty = element('div', '', 'empty');
    const text = element('p', 'Start a conversation when you are ready.');
    text.prepend(element('strong', 'No messages yet'));
    empty.append(text);
    byId('messages').replaceChildren(empty);
    return;
  }
  const messages = uiState.messages.map(message => {
    const card = element('article', '', 'message');
    const recipient = message.target ? `To ${userName(message.target)} · ` : '';
    card.append(element('p', message.text), element('small', `${recipient}${message.status}`));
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

function downloadSample(transfer) {
  const url = URL.createObjectURL(new Blob(['StreamCollab preview file\n'], { type: 'text/plain' }));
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
    const detail = transfer.state === 'TRANSFERRING' ? `${transfer.progress}% sent` : presentation.transferLabel(transfer);
    card.append(element('strong', transfer.name), element('small', detail), progress);

    const actions = element('div', '', 'transfer-actions');
    if (transfer.state === 'OFFERED') {
      actions.append(
        transferButton(transfer.direction === 'SEND' ? 'Preview acceptance' : 'Accept', () => api.accept(transfer)),
        transferButton('Decline', () => api.reject(transfer))
      );
    }
    if (['OFFERED', 'TRANSFERRING', 'VERIFYING'].includes(transfer.state)) {
      actions.append(transferButton('Cancel', () => api.cancel(transfer)));
    }
    if (transfer.state === 'COMPLETED' && transfer.direction === 'RECEIVE') {
      actions.append(transferButton('Download sample', () => downloadSample(transfer)));
    }
    card.append(actions);
    return card;
  });
  byId('transfers').replaceChildren(...cards);
}

function render() {
  byId('connection').classList.toggle('online', uiState.connection === 'ONLINE');
  byId('connection').lastChild.textContent = ` ${presentation.connectionLabel(uiState.connection)}`;
  byId('login-panel').hidden = Boolean(uiState.user);
  byId('workspace').hidden = !uiState.user;
  renderPeople();
  renderRecipientPicker();
  renderMessages();
  renderTransfers();
}

document.addEventListener('state-change', render);
byId('target').onchange = renderRecipientPicker;
byId('file').onchange = event => { byId('file-name').textContent = event.target.files[0]?.name || 'Nothing selected'; };
byId('login').onsubmit = event => {
  event.preventDefault();
  whileBusy(event.submitter, () => api.login(byId('username').value.trim() || 'Guest'));
};
byId('chat').onsubmit = event => {
  event.preventDefault();
  const text = byId('text').value.trim();
  if (!text) return;
  whileBusy(event.submitter, async () => {
    await api.messages({ request_id: crypto.randomUUID(), target: byId('target').value, text });
    byId('text').value = '';
  });
};
byId('file-form').onsubmit = event => {
  event.preventDefault();
  whileBusy(event.submitter, () => api.transfers(byId('file').files[0], byId('target').value));
};
byId('incoming').onclick = event => whileBusy(event.target, () => api.incoming());
byId('reconnect').onclick = event => whileBusy(event.target, () => api.reconnect());
byId('logout').onclick = () => api.logout();
render();
