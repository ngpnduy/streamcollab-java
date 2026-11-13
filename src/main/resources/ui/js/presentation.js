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
    visibleMessages(messages, target, mode) {
      // Incoming bridge deliveries have no channel/target metadata. Show them
      // in aggregate activity only, without guessing their conversation.
      return messages.filter(message => target ? message.target === target : mode === 'agent' || !message.target);
    }
  };
  root.presentation = copy;
  if (typeof module !== 'undefined') module.exports = copy;
})(typeof window === 'undefined' ? globalThis : window);
