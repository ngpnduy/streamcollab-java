# Member 5 UI and Java integration

Run from the repository root with JDK 21:

```sh
bash scripts/run-mock-agent.sh
```

Open the private URL printed by the launcher. The UI reads the token fragment,
removes it from history, and calls the same-origin Java bridge for login, state,
messages and event polling. Refresh requires reopening that private URL. Use
fictional credentials with the development mock; it performs no real TLS/UDP
or remote authentication. The mock generates simulated chat receipts.

For the separate in-memory preview open `http://127.0.0.1:<port>/#preview=1`,
or follow the preview link on the login screen. Preview mode uses fictional
people and timer-driven file states; no selected file bytes are transmitted.
Completed incoming preview files download a generated sample, not a received
remote file. No fallback to preview occurs when agent authentication fails.

`state.js` holds UI state; `preview-api.js` contains the original preview;
`api.js` bootstraps the token and adapts HTTP snapshots/events;
`presentation.js` supplies labels/filtering; `app.js` renders text and controls.

Stage-6 real agent: `bash scripts/run-agent.sh` (Maven required). Login needs
Member 2's ClientSessionProvider, otherwise HTTP 503 is returned. Trusted
presence populates the people list; exact user ID entry remains available.
Incoming DIRECT messages use explicit target metadata and route to the sender
conversation; GLOBAL messages use the global channel. Legacy test fixtures
without target remain in aggregate activity. File controls remain disabled
because the file service is absent. See the Stage-6 handoff in docs/.

Tests (Node.js required):

```sh
node --test src/test/js/member5-agent-api.test.js src/test/js/member5-ui-copy.test.js
bash scripts/test-member3-stage5.sh
```

See [API contract](../../../../docs/local-http-api.md) and
[review/evidence](../../../../docs/member5-ui-api-review.md). Passing mock tests
is not evidence of real server authentication, peer delivery or file integrity.
