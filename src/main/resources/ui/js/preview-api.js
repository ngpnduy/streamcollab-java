'use strict';

// In-memory adapter for UI development. Member 3's Java client will replace it.
window.previewApi = (() => {
  let session = 0;
  let transferId = 0;
  const wait = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));
  const refresh = () => updateState({});

  function requireConnection() {
    if (uiState.connection !== 'ONLINE') throw new Error('Please wait until you are back online.');
  }

  async function runTransfer(transfer) {
    const currentSession = session;
    for (const progress of [25, 50, 75, 100]) {
      await wait(450);
      if (currentSession !== session || transfer.state !== 'TRANSFERRING') return;
      transfer.progress = progress;
      refresh();
    }
    transfer.state = 'VERIFYING';
    refresh();
    await wait(700);
    if (currentSession === session && transfer.state === 'VERIFYING') {
      transfer.state = 'COMPLETED';
      refresh();
    }
  }

  return {
    async login(name) {
      const currentSession = ++session;
      updateState({ connection: 'CONNECTING' });
      await wait(300);
      if (currentSession !== session) return;
      updateState({ connection: 'AUTHENTICATING' });
      await wait(300);
      if (currentSession !== session) return;
      updateState({ connection: 'ONLINE', user: name, users: [{ id: 'b', name: 'Binh' }, { id: 'c', name: 'Chi' }] });
    },
    logout() {
      session++;
      updateState({ connection: 'DISCONNECTED', user: null, users: [], messages: [], transfers: [] });
    },
    async reconnect() {
      session++;
      const terminal = ['COMPLETED', 'REJECTED', 'CANCELLED', 'FAILED'];
      uiState.transfers.filter(item => !terminal.includes(item.state)).forEach(item => { item.state = 'FAILED'; });
      updateState({ connection: 'RECONNECTING' });
      const currentSession = session;
      await wait(900);
      if (currentSession === session) updateState({ connection: 'ONLINE' });
    },
    async messages({ request_id, target, text }) {
      requireConnection();
      if (uiState.messages.some(message => message.id === request_id)) return;
      const message = { id: request_id, text, target, status: 'Sending…', sender: uiState.user };
      uiState.messages.push(message);
      refresh();
      const currentSession = session;
      await wait(350);
      if (currentSession !== session) return;
      message.status = 'Accepted by server';
      refresh();
      if (target) {
        await wait(400);
        if (currentSession !== session) return;
        message.status = 'Delivered';
        refresh();
      }
    },
    transfers(file, target) {
      requireConnection();
      if (!target) throw new Error('Choose a person before sharing a file.');
      const recipient = uiState.users.find(user => user.id === target);
      uiState.transfers.push({ id: ++transferId, name: file.name, state: 'OFFERED', progress: 0, direction: 'SEND', recipientName: recipient?.name });
      refresh();
    },
    incoming() {
      requireConnection();
      uiState.transfers.push({ id: ++transferId, name: 'project-notes.txt', state: 'OFFERED', progress: 0, direction: 'RECEIVE' });
      refresh();
    },
    accept(transfer) {
      requireConnection();
      if (transfer.state !== 'OFFERED') return;
      transfer.state = 'TRANSFERRING';
      refresh();
      runTransfer(transfer);
    },
    cancel(transfer) {
      if (!['COMPLETED', 'CANCELLED', 'REJECTED', 'FAILED'].includes(transfer.state)) {
        transfer.state = 'CANCELLED';
        refresh();
      }
    },
    reject(transfer) {
      if (transfer.direction === 'RECEIVE' && transfer.state === 'OFFERED') {
        transfer.state = 'REJECTED';
        refresh();
      }
    }
  };
})();
