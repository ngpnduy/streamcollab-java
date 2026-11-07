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

Java bridge limitations are visible: presence is unavailable, direct chat uses
an exact user ID entered by the user, and file controls are disabled because
file endpoints return 501. Incoming deliveries lack channel/target metadata,
so they appear only in aggregate Recent activity, without guessing a direct
conversation. Real incoming conversation routing requires an API extension.

Tests (Node.js required):

```sh
node --test src/test/js/member5-agent-api.test.js src/test/js/member5-ui-copy.test.js
bash scripts/test-member3-stage5.sh
```

See [API contract](../../../../docs/local-http-api.md) and
[review/evidence](../../../../docs/member5-ui-api-review.md). Passing mock tests
is not evidence of real server authentication, peer delivery or file integrity.
