'use strict';

(function exposePresentation(root) {
  const connectionLabels = {
    DISCONNECTED: 'Offline', CONNECTING: 'Connecting…', AUTHENTICATING: 'Signing in…',
    ONLINE: 'Online', RECONNECTING: 'Reconnecting…', FAILED: 'Connection failed'
  };
  const transferLabels = {
    ACCEPTED: 'Accepted', TRANSFERRING: 'Sending file…', VERIFYING: 'Checking file integrity…', COMPLETED: 'Ready',
    FAILED: 'Transfer interrupted', CANCELLED: 'Cancelled', REJECTED: 'Declined'
  };
  const copy = {
    connectionLabel(state) { return connectionLabels[state] || state; },
    transferLabel(transfer) {
      if (transfer.state === 'TRANSFERRING' && transfer.progress !== undefined)
        return `${transfer.progress}% ${transfer.direction === 'RECEIVE' ? 'received locally' : 'acknowledged by server'}${transfer.live ? '' : ' (simulated)'}`;
      if (transfer.state === 'TRANSFERRING' && transfer.direction === 'RECEIVE') return 'Receiving file…';
      if (transfer.live && transfer.errorCode && transfer.state === 'FAILED')
        return `Transfer interrupted · ${transfer.errorCode}`;
      if (transfer.state === 'OFFERED') {
        return transfer.direction === 'SEND'
          ? `Waiting for ${transfer.recipientName || 'the recipient'} to accept`
          : 'File request received';
      }
      return transferLabels[transfer.state] || transfer.state;
    },
    // target '' is the group chat, any other value is the peer of a private chat.
    // The group chat never shows private messages. Legacy deliveries without
    // channel metadata (target null) stay in the group chat with their
    // "channel unavailable" status instead of being guessed into a private chat.
    visibleMessages(messages, target) {
      return messages.filter(message => target ? message.target === target : !message.target);
    },
    formatBytes(bytes) {
      if (!Number.isFinite(bytes) || bytes < 0) return '';
      if (bytes < 1024) return `${bytes} B`;
      const units = ['KB', 'MB', 'GB'];
      let value = bytes / 1024, unit = 0;
      while (value >= 1024 && unit < units.length - 1) { value /= 1024; unit++; }
      return `${value >= 10 ? Math.round(value) : value.toFixed(1)} ${units[unit]}`;
    }
  };
  root.presentation = copy;
  if (typeof module !== 'undefined') module.exports = copy;
})(typeof window === 'undefined' ? globalThis : window);
