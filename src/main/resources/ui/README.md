# Member 5 UI mock preview

Open `index.html` in a modern browser. No Java server or dependencies are required for this mock preview. Use any display name; do not enter real credentials.

Try global/direct chat, repeated Send clicks, outgoing file offers, incoming sample offers, reject/cancel, verification and reconnect during a transfer. Completed incoming mock files download a small generated text fixture, not a remotely received file. Selected outgoing file contents are not read or transmitted.

`state.js` owns UI state; `api.js` is an in-memory asynchronous mock; `app.js` renders text safely and binds controls. The mock adapter is not a finalized HTTP schema. Integrate the actual endpoints, token bootstrap, snapshot and event cursor recovery after Member 3 approves the full contract. No network reliability or encryption lives in the browser.

Limitations: no real authentication, HTTP, UDP, checksums, cross-client delivery, upload staging or event retention. Mock progress/completion does not prove file integrity. Application tests and browser acceptance are not yet recorded as passing.
