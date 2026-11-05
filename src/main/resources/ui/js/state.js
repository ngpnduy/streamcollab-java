'use strict';
window.uiState = {connection:'DISCONNECTED', user:null, users:[], messages:[], transfers:[]};
window.updateState = function(patch) { Object.assign(uiState, patch); document.dispatchEvent(new Event('state-change')); };
