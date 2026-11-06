'use strict';

(function exposePresentation(root) {
  const connectionLabels = {
    DISCONNECTED: 'Offline', CONNECTING: 'Connecting…', AUTHENTICATING: 'Signing in…',
    ONLINE: 'Online', RECONNECTING: 'Reconnecting…', FAILED: 'Connection failed'
  };
  const transferLabels = {
    TRANSFERRING: 'Sending file…', VERIFYING: 'Checking file integrity…', COMPLETED: 'Ready',
    FAILED: 'Transfer interrupted', CANCELLED: 'Cancelled', REJECTED: 'Declined'
  };
  const copy = {
    connectionLabel(state) { return connectionLabels[state] || state; },
    transferLabel(transfer) {
      if (transfer.state === 'OFFERED') {
        return transfer.direction === 'SEND'
          ? `Waiting for ${transfer.recipientName || 'the recipient'} to accept`
          : 'File request received';
      }
      return transferLabels[transfer.state] || transfer.state;
    }
  };
  root.presentation = copy;
  if (typeof module !== 'undefined') module.exports = copy;
})(typeof window === 'undefined' ? globalThis : window);
