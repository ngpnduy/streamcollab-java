# Local HTTP API

Owners: Members 3/5; file adapter: Member 4. Implemented contract verified against
Stage-5 bridge plus the Stage-6 agent integration. Examples describe current
code; file proposals remain separate and require Member 4 agreement. See
[real agent/provider handoff](member3-stage6-client-agent.md).

## Java mock available now

Requires JDK 21; no Maven or external dependencies:

```sh
bash scripts/run-mock-agent.sh
# Optional fixed port:
bash scripts/run-mock-agent.sh 8765
```

Open the private fragment URL printed by the trusted local launcher. Do not
share it or capture it in reports. Stop with Ctrl-C. Package UI files under
`src/main/resources/ui/` (index.html plus external JS/CSS); the launch script
includes that directory. Without assets, `/` returns 404 but APIs still work.
A separate frontend dev origin is not supported.

The supplied Member 5 UI is now packaged in that directory. The default mode
uses this Java bridge for login/chat/state/events; `/#preview=1` explicitly
selects the separate original in-memory preview. File controls are disabled in
agent mode. A real provider can supply authenticated presence; the development
mock has no presence. Direct sends also accept an entered user ID.
See [UI review and verification](member5-ui-api-review.md).

`org.streamcollab.dev.MockAgent` accepts any schema-valid credentials, ignores
the remote host, emits CONNECTING → AUTHENTICATING → ONLINE synchronously, and
returns ONLINE in login's 202 response. After 250 ms chat gets simulated server
acceptance; direct chat also gets simulated recipient delivery. No actual TLS,
UDP, accounts, incoming messages, presence or file service is exercised. Do not
use this fixture as the real Client Agent or claim its results as E2E evidence.

## Common rules

Base: `http://127.0.0.1:<port>`. All APIs, including login and future download,
require `X-Agent-Token`. This local token is separate from account credentials.
Success is `{"data":...}`; errors are
`{"error":{"code":"...","message":"...","retryable":false}}`.
Command POSTs use exactly `Content-Type: application/json`, UTF-8, and object
bodies with only documented keys. Currently `application/json; charset=utf-8`
is rejected (415). IDs and cursors are opaque strings.

| Method | Endpoint | Current response |
|---|---|---|
| POST | `/api/login` | 202 admission |
| POST | `/api/logout` | 200 |
| GET | `/api/state` | 200 snapshot + cursor |
| POST | `/api/messages` | 202 admission + message ID |
| GET | `/api/events?after=<cursor>` | 200 bounded long poll |
| POST | `/api/uploads`, `/api/transfers` | 501 FILE_SERVICE_NOT_READY |
| POST | `/api/transfers/{id}/accept`, `/reject`, `/cancel` | 501 FILE_SERVICE_NOT_READY |
| GET | `/api/transfers/{id}/download` | 501 FILE_SERVICE_NOT_READY |

File route IDs match `[A-Za-z0-9_-]{1,128}`. Unknown route/method combinations
return 404; methods other than GET/POST fail parsing with 400. HTTP 202 never
means remote delivery or verified completion.

## Browser receives X-Agent-Token

The trusted launcher calls `LoopbackHttpBridge.launchUri()` to obtain
`http://127.0.0.1:<port>/#agent_token=<token>`. Fragment is not sent in HTTP.
Token is random (256 bits), instance-scoped, unchanged across logout/login,
and replaced on agent restart. No API reveals it. External same-origin JS:

```js
const agentToken = new URLSearchParams(location.hash.slice(1)).get('agent_token');
history.replaceState(null, '', location.pathname); // remove secret immediately
if (!agentToken) throw new Error('Open the private URL from the local launcher.');
async function agentFetch(path, {method = 'GET', body} = {}) {
  const response = await fetch(path, {
    method, credentials: 'omit',
    headers: {
      'X-Agent-Token': agentToken,
      ...(body === undefined ? {} : {'Content-Type': 'application/json'})
    },
    ...(body === undefined ? {} : {body: JSON.stringify(body)})
  });
  return {status: response.status, body: await response.json()};
}
```

Keep token in memory only, never localStorage/sessionStorage/cookies, query
strings, logs or remote requests. Refresh after fragment removal needs the
private launch URL again. Browser supplies Host/Origin/Content-Length; do not
set them in fetch. Host must equal `127.0.0.1:<port>`; any Origin must equal
`http://127.0.0.1:<port>`. No localhost alias, file://, permissive CORS or foreign
frontend port. Static requests enforce Host/Origin but need no token. CSP
requires external same-origin JS/CSS and same-origin connections; no inline JS.
Render messages and filenames via textContent.

## Exact login/logout examples

`POST /api/login`:

```json
{"server_host":"localhost","server_tcp_port":9000,"username":"user-a","password":"example-only"}
```

Host: nonblank ≤253 Java characters; port: integer 1–65535; username: nonblank
≤128 characters; password: nonempty ≤1024 characters. Only these keys allowed.
Requires DISCONNECTED, RECONNECTING or FAILED, otherwise 409 INVALID_STATE.
A reconnect is a fresh explicit login with new credentials/session/key context;
the agent never stores a password to retry automatically. Example 202 in a real agent:

```json
{"data":{"accepted":true,"connection_state":"CONNECTING"}}
```

The returned state is the actual gateway state at response time, so it may
already be ONLINE in the mock. Real login is asynchronous: wait for connection
events/state; TLS authentication and UDP binding must succeed before ONLINE.
Asynchronous failures require gateway failure transitions with a reason, not
an assumed second HTTP response. The mock does not test invalid accounts.

`POST /api/logout`, body `{}`, 200:

```json
{"data":{"connection_state":"DISCONNECTED"}}
```

Pending chat becomes FAILED/SESSION_EXPIRED; dedup is cleared; no auto-replay.
Recent chat remains in snapshots. Local token remains valid. File cleanup is
not implemented because the file adapter is absent. No passwords or UDP keys
appear in responses or events.

Logout/session loss retain bounded failed/history records for the same account.
When a different authenticated user logs in, history is cleared and the browser
journal/cursor is reset before ONLINE. A resync is required for an old cursor.

## Exact state example

`GET /api/state`, 200:

```json
{
  "data": {
    "connection_state": "ONLINE",
    "connection_reason": "SESSION_READY",
    "agent_mode": "live",
    "session_provider_ready": true,
    "current_user_id": "user-a",
    "presence_available": true,
    "presence_revision": 1,
    "online_users": [{"user_id":"user-b","display_name":"User B","status":"ONLINE"}],
    "recent_received": [
      {"message_id":"msg-remote","sender_id":"user-b","target":{"kind":"DIRECT","user_id":"user-a"},"conversation_kind":"DIRECT","conversation_peer_id":"user-b","text":"Hello","server_time":"2026-11-06T10:00:00Z"}
    ],
    "recent_outbound": [
      {"message_id":"msg-local","target":{"kind":"DIRECT","user_id":"user-b"},"text":"Hi","status":"FAILED","error_code":"SESSION_EXPIRED"}
    ],
    "transfers": [],
    "cursor": "a7a6a7ca-ccec-4ec7-84a1-c745ae4fa190:12"
  }
}
```

Initial state is DISCONNECTED, current_user_id null, empty arrays and cursor
ending `:0`. States: DISCONNECTED, CONNECTING, AUTHENTICATING, ONLINE,
RECONNECTING, FAILED. `agent_mode` is live or mock; `session_provider_ready`
is false when the real session provider is absent. Presence starts unavailable
with null revision and an empty online_users array. Only trusted presence
updates set it available. There is no nested session or messages field.
`transfers: []` is an unimplemented placeholder.
Outbound error_code is omitted if absent. At most 100 incoming and 256 outgoing
records are retained. Replace the UI model on snapshot refresh.

## Exact message examples and dedup window

`POST /api/messages`:

```json
{"request_id":"req-001","target":{"kind":"DIRECT","user_id":"user-b"},"text":"Hello"}
```

Global target is exactly `{"kind":"GLOBAL"}`. Request ID/direct user ID must be
nonblank, ≤128 characters, no ISO controls. Text: nonblank, ≤4096 UTF-8 bytes
(and ≤4096 Java characters). 202:

```json
{"data":{"message_id":"msg-001"}}
```

Same retained request_id + same payload returns original ID; different payload
returns 400 INVALID_REQUEST. Dedup is capacity-based, not a time guarantee:
≤256 outgoing records, terminal records evicted when new work needs capacity;
≤64 in flight. Session end/restart/eviction loses dedup. A retained duplicate
may return its old ID even while offline; new offline sends get SESSION_EXPIRED.
Keep the request ID for a retry of one command; use a new ID for a new send.
Do not automatically replay ambiguous work after losing the dedup window.

Statuses: PENDING, ACCEPTED_BY_SERVER, DELIVERED_TO_RECIPIENT, FAILED. Transport
completion does not imply application acceptance. Global chat ends at server
acceptance; direct chat may reach recipient delivery. Neither means read.
Failures after 202 arrive as status events (e.g. error_code REMOTE_FAILED).

## Exact events and RESYNC_REQUIRED

Fetch state first, then poll after its cursor. The current parser rejects `%`
in request targets: pass the returned UUID/colon cursor literally using
`'/api/events?after=' + cursor`, not encodeURIComponent or URLSearchParams.
No extra query parameters. One poll per UI; waits up to about one second,
≤128 ordered events per page, 200 empty events on normal timeout. Use an HTTP
client timeout comfortably above one second (e.g. six seconds).

```json
{
  "data": {
    "events": [
      {"cursor":"a7a6a7ca-ccec-4ec7-84a1-c745ae4fa190:13","type":"CONNECTION_CHANGED","timestamp":"2026-11-06T10:00:01Z","data":{"previous":"AUTHENTICATING","connection_state":"ONLINE","reason":"SESSION_READY"}},
      {"cursor":"a7a6a7ca-ccec-4ec7-84a1-c745ae4fa190:14","type":"MESSAGE_RECEIVED","timestamp":"2026-11-06T10:00:02Z","data":{"message_id":"msg-002","sender_id":"user-b","target":{"kind":"GLOBAL"},"conversation_kind":"GLOBAL","text":"Hello","server_time":"2026-11-06T10:00:02Z"}},
      {"cursor":"a7a6a7ca-ccec-4ec7-84a1-c745ae4fa190:15","type":"MESSAGE_STATUS_CHANGED","timestamp":"2026-11-06T10:00:03Z","data":{"message_id":"msg-001","status":"DELIVERED_TO_RECIPIENT","recipient_id":"user-b"}}
    ],
    "next_cursor": "a7a6a7ca-ccec-4ec7-84a1-c745ae4fa190:15"
  }
}
```

The bridge also emits PRESENCE_CHANGED (see the Stage-6 handoff). Status data contains
message_id/status and optional recipient_id/error_code, no text/target. Keep
outbound text/target from submission/snapshot. Apply the entire page, then save
next_cursor; empty pages preserve it. Reconcile messages by ID.

Real MESSAGE_RECEIVED/recent_received now include target and conversation_kind.
For a direct delivery target.user_id is the local recipient;
conversation_peer_id is the authenticated sender. The UI uses sender_id as the
direct conversation peer only after explicit DIRECT metadata is validated.
Legacy test fixtures with no target remain in aggregate Recent activity with
an unavailable-channel label. Real wire deliveries missing target are rejected.

Mock retains 256 unified events (journal configurable 2–4096). Expired,
foreign, malformed or future cursors return 409:

```json
{"error":{"code":"RESYNC_REQUIRED","message":"resync required","retryable":true}}
```

Stop the old polling loop, fetch `/api/state`, replace model/cursor atomically,
then start one new loop. Discard late old responses using a UI generation or
AbortController. Do not retry the old cursor or resend commands during resync.
Agent restart and upstream chat journal overflow also invalidate cursors.
Snapshot and cursor share the adapter boundary to avoid recovery gaps.

## HTTP status/error mapping and framing

Message is currently lowercase code with underscores changed to spaces. Branch
on code, not message. Retryable indicates possible recovery, not blind replay.

| HTTP | Code | retryable | Action |
|---|---|---|---|
| 400 | INVALID_REQUEST | false | Fix schema/input/framing or conflicting request ID |
| 401 | UNAUTHENTICATED | false | Reopen trusted launch URL (local token wrong/missing) |
| 401 | SESSION_EXPIRED | false | Log in again for new remote commands |
| 403 | FORBIDDEN_HOST, FORBIDDEN_ORIGIN | false | Use exact local origin |
| 404 | NOT_FOUND | false | Fix route or missing static asset |
| 409 | INVALID_STATE | false | Refresh state/logout before new login |
| 409 | RESYNC_REQUIRED | true | Fetch snapshot, restart polling |
| 409 | PROTOCOL_ERROR | true | Inspect integration; do not blindly resend |
| 411 | LENGTH_REQUIRED | false | POST requires Content-Length |
| 413 | SIZE_LIMIT | false | Reduce body/asset size |
| 415 | UNSUPPORTED_MEDIA_TYPE | false | Use exact application/json |
| 429 | BACKPRESSURE | true | Back off; retain command ID within dedup window |
| 431 | HEADERS_TOO_LARGE | false | Reduce headers/request line |
| 501 | FILE_SERVICE_NOT_READY | false | Disable file actions until adapter exists |
| 503 | INTERRUPTED | true | Retry poll when available |
| 503 | SESSION_PROVIDER_NOT_READY | false | Install/configure Member 2 session provider and restart |
| 500 | LOCAL_ERROR | false | Surface local agent error |

Parsing precedes auth/routing: e.g. upload >16 KiB gets 413 before 501. Early
EOF/read timeout may close connection without JSON; handle network failures.
HTTP/1.1, strict CRLF, one request/connection, response Connection: close and
byte-accurate Content-Length. POST requires a single decimal Content-Length
(no leading zeros except 0); GET bodies rejected. No Transfer-Encoding,
Expect, Content-Encoding, Upgrade, duplicate headers, multipart or keep-alive.
Body ≤16 KiB; headers ≤8 KiB; line <2 KiB; target ≤1024 characters; JSON nesting
≤10, duplicate keys/malformed UTF-8 rejected. Socket read timeout 3 seconds per
blocking read. 16 concurrent connections total including polls/static; excess
gets 429. No per-client long-poll quota. Static assets ≤1 MiB, restricted names,
only .html/.js/.css/.png/.ico/.woff2 under classpath ui/.

## File proposal — not frozen or implemented

Every recognized file endpoint currently returns this exact HTTP 501 after
framing/auth validation:

```json
{"error":{"code":"FILE_SERVICE_NOT_READY","message":"file service not ready","retryable":false}}
```

Proposed upload: POST `/api/uploads`, Content-Type application/octet-stream,
Content-Length matching raw file bytes, X-Agent-Token required; no multipart,
Base64 or browser filesystem path. Browser supplies length via File/Blob body.
Proposed 200 after local staging: `{"data":{"upload_id":"upload-001"}}`.
Current JSON body reader cannot stage real files. Member 4 must define quotas,
upload/idle timeout, size limit, staging lifetime and cleanup before activation.

Proposed POST `/api/transfers` command and 202 response:

```json
{"request_id":"file-req-001","upload_id":"upload-001","recipient_id":"user-b","filename":"notes.txt"}
```

```json
{"data":{"transfer_id":"transfer-001"}}
```

Agent derives size/hash from staged bytes, never trusts filename as a path.
Proposed accept/reject/cancel body `{}` and 200:

```json
{"data":{"transfer_id":"transfer-001","state":"ACCEPTED"}}
```

Reject/cancel return REJECTED/CANCELLED. Proposal: same terminal action is
idempotent; incompatible terminal action gets 409 INVALID_STATE; unknown ID
gets 404 NOT_FOUND. COMPLETED cannot be cancelled. Accept uses a configured
safe agent directory, never a browser-supplied path. File command dedup window
still needs Member 4 agreement; chat dedup rules do not automatically apply.

Proposed transfer snapshot / FILE_OFFERED event data (zero-byte file example):

```json
{"transfer_id":"transfer-001","direction":"RECEIVE","sender_id":"user-a","recipient_id":"user-b","filename":"empty.txt","state":"OFFERED","total_bytes":0,"transferred_bytes":0,"sha256":"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855","download_available":false}
```

Proposed TRANSFER_PROGRESS data for a separate 1024-byte transfer:

```json
{"transfer_id":"transfer-002","direction":"RECEIVE","total_bytes":1024,"transferred_bytes":512}
```

Proposed TRANSFER_STATE_CHANGED failure data:

```json
{"transfer_id":"transfer-002","state":"FAILED","error_code":"CHECKSUM_MISMATCH","download_available":false}
```

States follow protocol.md: OFFERED, ACCEPTED, TRANSFERRING, VERIFYING, COMPLETED,
FAILED, CANCELLED, REJECTED. Sender progress = unique bytes acknowledged by
server; receiver = unique bytes written locally. 100% bytes/FILE_FINISH is not
verified completion. Download available only for verified received COMPLETED.

Proposed download: same-origin fetch `/api/transfers/{id}/download` with token
header, check HTTP status, read Blob, create temporary object URL and download
anchor, then revoke object URL after use. Normal navigation cannot add token
header; never put token in query strings. Success serves raw bytes with a safe
agent-generated Content-Disposition filename, not JSON. Current adapter has
no binary download implementation and returns 501.

Implemented PRESENCE_CHANGED data:
`{"revision":1,"available":true,"users":[{"user_id":"user-b","display_name":"User B","status":"ONLINE"}]}`.
Session loss emits available false with an empty list; see Stage-6 handoff.
Proposed generic ERROR data:
`{"code":"REMOTE_FAILED","message":"Remote operation failed.","retryable":false}`.
The generic ERROR event is not emitted today. File schemas and limits still
require Member 4 agreement and executable file-service tests.
