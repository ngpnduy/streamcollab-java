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

## Layout

- **Sign in**: username, password (with a show/hide button that always stays
  available), then server address and TCP port. The last username, address and
  port are remembered in this browser; the password never is.
- **Conversations** (left): online people, then **Group chat** below the list.
  Clicking a person opens a private chat with them; the group chat shows only
  GLOBAL messages. When the agent has no presence list, a private chat can be
  opened by exact user ID. Unread messages show a badge.
- **Chat** (right): your messages on the right, others on the left, grouped
  like common messaging apps. Delivery status is shown under your latest
  message; failures stay visible. A message the agent could not confirm offers
  **Retry**, which reuses the same request ID.
- **Files**: the paperclip in the message bar (or drag and drop) attaches a
  file in a private chat; Send offers it to that person. Offers, progress,
  Accept/Decline, Cancel and Download appear as file bubbles in the chat.

Only plain HTML, CSS and JavaScript are used, with no libraries, CDN, web
fonts or WebSockets: the page must work on an offline LAN, and the agent's
Content-Security-Policy allows only same-origin scripts, styles and images
(no inline styles or scripts).

`state.js` holds UI state; `preview-api.js` contains the original preview;
`api.js` bootstraps the token and adapts HTTP snapshots/events;
`presentation.js` supplies labels/filtering; `app.js` renders text and controls.

Stage-6 real agent: `bash scripts/run-agent.sh` (Maven required). Login needs
Member 2's ClientSessionProvider, otherwise HTTP 503 is returned. Trusted
presence populates the people list; exact user ID entry remains available
while presence is unavailable.
Incoming DIRECT messages use explicit target metadata and route to the sender
conversation; GLOBAL messages use the group chat. Legacy test fixtures
without target appear in the group chat with a "channel unavailable" label.
The paperclip explains when file sharing is unavailable (group chat, or no
file service). See the Stage-6 handoff in docs/.

Tests (Node.js required):

```sh
node --test src/test/js/*.test.js
bash scripts/test-member3-stage5.sh
```

See [API contract](../../../../docs/local-http-api.md) and
[review/evidence](../../../../docs/member5-ui-api-review.md). Passing mock tests
is not evidence of real server authentication, peer delivery or file integrity.
