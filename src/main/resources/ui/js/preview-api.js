'use strict';

// In-memory adapter for UI development. Member 3's Java client will replace it.
// Fictional people reply on timers so both sides of a conversation can be seen.
window.previewApi = (() => {
  let session = 0;
  let transferId = 0;
  let messageId = 0;
  let replyIndex = 0;
  const people = [{ id: 'b', name: 'Binh' }, { id: 'c', name: 'Chi' }];
  const replies = ['Got it, thanks!', 'Sounds good to me.', 'Let me check and get back to you.', 'Nice, see you at the demo.'];
  const wait = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));
  const refresh = () => updateState({});

  function requireConnection() {
    if (uiState.connection !== 'ONLINE') throw new Error('Please wait until you are back online.');
  }

  function receive(sender, target, text) {
    uiState.messages.push({ id: `preview-in-${++messageId}`, text, target, sender, status: 'Received' });
    refresh();
  }

  async function reply(currentSession, target) {
    await wait(1100);
    if (currentSession !== session || uiState.connection !== 'ONLINE') return;
    const sender = target || people[replyIndex % people.length].id;
    receive(sender, target, replies[replyIndex++ % replies.length]);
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

  const api = {
    async login(name) {
      const currentSession = ++session;
      updateState({ connection: 'CONNECTING' });
      await wait(300);
      if (currentSession !== session) return;
      updateState({ connection: 'AUTHENTICATING' });
      await wait(300);
      if (currentSession !== session) return;
      updateState({
        connection: 'ONLINE', user: name, users: people.map(person => ({ ...person })),
        messages: [
          { id: `preview-in-${++messageId}`, text: 'Hi everyone, the group chat is open.', target: '', sender: 'c', status: 'Received' },
          { id: `preview-in-${++messageId}`, text: 'Can you send me the slides for Friday?', target: 'b', sender: 'b', status: 'Received' }
        ]
      });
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
      reply(currentSession, target);
    },
    transfers(file, target) {
      requireConnection();
      if (!target) throw new Error('Choose a person before sharing a file.');
      const recipient = uiState.users.find(user => user.id === target);
      const transfer = { id: ++transferId, name: file.name, size: file.size, state: 'OFFERED', progress: 0,
        direction: 'SEND', recipientName: recipient?.name, peer: target };
      uiState.transfers.push(transfer);
      refresh();
      // The fictional recipient accepts after a moment.
      const currentSession = session;
      wait(1200).then(() => {
        if (currentSession === session && uiState.connection === 'ONLINE' && transfer.state === 'OFFERED') api.accept(transfer);
      });
    },
    incoming(peer) {
      requireConnection();
      uiState.transfers.push({ id: ++transferId, name: 'project-notes.txt', size: 18432, state: 'OFFERED', progress: 0,
        direction: 'RECEIVE', peer: peer || people[0].id });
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
  return api;
})();
