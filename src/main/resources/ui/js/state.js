'use strict';

window.uiState = { connection: 'DISCONNECTED', user: null, users: [], messages: [], transfers: [] };

window.updateState = function updateState(patch) {
  Object.assign(uiState, patch);
  document.dispatchEvent(new Event('state-change'));
};
