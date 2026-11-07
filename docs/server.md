# Server: sessions, routing and integration contract

Owner: Member 2. Reviewers: Member 3 (TLS/binding/security), Member 1 (transport seam), Member 4 (file relay).

**Status:** implemented in `src/main/java/org/streamcollab/server/` with unit and integration tests.
UDP traffic runs through the `TransportAdapter` seam, which wraps Member 1's transport and Member 3's
security module once they are merged. Until then the server runs in *control-only* mode: TLS handshake and
login work, and UDP sessions cannot bind. Items marked **Proposed** need the listed reviewer's agreement.

## 1. Package layout

| Package | Responsibility | Main classes |
|---|---|---|
| `server.app` | Startup, config, TLS control channel, inbound dispatch, transport seam | `ServerMain`, `StreamCollabServer`, `ServerConfig`, `ControlServer`, `InboundDispatcher`, `TransportAdapter`, `WireMapping`, `Json`, `ControlProbe` |
| `server.auth` | Accounts, PBKDF2 hashes, login rate limiting | `AccountStore`, `PasswordHasher`, `Authenticator`, `AccountTool` |
| `server.sessions` | Session registry, UDP binding proof, expiry, error codes | `SessionManager`, `Session`, `BindingProof`, `ErrorCode` |
| `server.presence` | Heartbeat replies, presence snapshots | `PresenceService` |
| `server.routing` | Message model, chat routing/receipts, file relay, bounded outbound | `Router`, `ChatRouter`, `FileRelay`, `OutboundSender`, `Messages`, `StreamKey` |

Dependency direction: `app -> auth, presence, routing -> sessions`. No server package depends on client or UI code.

## 2. TCP/TLS control protocol (assignment steps 2 and 3)

Transport: TLS 1.3 (TLS 1.2 allowed) on `server_tcp_port` (default 9000), server certificate from the
development CA. Clients must verify the certificate chain **and** the host name/IP (SAN).

Framing: `length:uint32 big-endian (1..65536) || UTF-8 JSON`. Envelope `{type, request_id?, body}`,
snake_case fields, unknown fields rejected. Errors: `{"type":"ERROR","request_id":..,"body":{code,message,retryable}}`.

| Client → Server | Server → Client | Notes |
|---|---|---|
| `HELLO {protocol_version: 1, client_name?}` | `HELLO_ACK {protocol_version, server_name, server_instance_id, server_time, udp_port, udp_available, max_udp_payload_bytes, heartbeat_interval_ms, session_timeout_ms}` | Required first message (handshake acknowledgment). Wrong version → `PROTOCOL_ERROR`, close. |
| `LOGIN {username, password}` | `LOGIN_OK {user_id, display_name, session_id, server_instance_id, udp_port, bind_key, key_material, heartbeat_interval_ms, session_timeout_ms, udp_bind_timeout_ms}` | `bind_key`, `key_material`: 32 random bytes each, base64url. Failure: `AUTH_FAILED` (same message for unknown user / wrong password / disabled), `BACKPRESSURE` (server full or PBKDF2 busy). |
| `PING {}` | `PONG {server_time}` | Keep-alive / diagnostics. |
| `LOGOUT {session_id}` | `LOGOUT_OK {}` | Only for the session created on this connection. |

- One login per connection. The connection may stay open (recommended, for LOGOUT) or be closed; closing it
  does **not** end the session — UDP heartbeat expiry does.
- Bounds: `max_control_connections` concurrent connections (excess closed at accept), TLS handshake timeout,
  idle timeout, frame size checked before allocation, invalid UTF-8/JSON closes the connection.
- **Proposed (Member 3):** `key_material` is the input to the security module's directional key derivation
  (e.g. HKDF). The server installs it with `TransportAdapter.installSessionKeys` *before* sending `LOGIN_OK`,
  then wipes its copy. Keys never appear in logs or UI events.

Example (`scripts/probe-login.sh alice`; secrets redacted):

```json
{"type":"LOGIN","request_id":"r2","body":{"username":"alice","password":"..."}}
{"type":"LOGIN_OK","request_id":"r2","body":{"user_id":"alice","display_name":"Alice","session_id":"s_5A1oj5izNvzVtaySOkVXgmJ2","server_instance_id":"srv_fb9BKX8GOZoW","udp_port":9001,"bind_key":"<redacted>","key_material":"<redacted>","heartbeat_interval_ms":2000,"session_timeout_ms":10000,"udp_bind_timeout_ms":10000}}
```

## 3. UDP endpoint binding (Proposed — Members 2/3)

A source address or a claimed session ID is never sufficient. After `LOGIN_OK` the agent sends, on its control
stream, an AEAD-authenticated packet carrying:

```text
UDP_BIND {session_id, nonce, proof}
nonce = 16..64 chars [A-Za-z0-9_-], fresh per attempt
proof = base64url(HMAC-SHA256(bind_key, "streamcollab-bind-v1\n" + session_id + "\n" + nonce))
```

The server verifies the proof in constant time, rejects reused nonces (≤ 64 per session), records the datagram
source as the session's endpoint, marks the session `ACTIVE`, and answers `UDP_BIND_OK {session_id, user_id}`.
A later bind with a fresh nonce and valid proof moves the endpoint (NAT rebinding / agent restart of the socket).
Every other message must arrive from the bound endpoint; otherwise it is rejected with `PROTOCOL_ERROR`
("re-bind required"). The bind must happen within `udp_bind_timeout_ms`, otherwise the session ends with
`BIND_TIMEOUT`.

## 4. Server session state machine

```mermaid
stateDiagram-v2
    [*] --> AWAITING_BIND: LOGIN ok (TLS)
    AWAITING_BIND --> ACTIVE: valid UDP_BIND
    AWAITING_BIND --> ENDED: BIND_TIMEOUT / LOGOUT / REPLACED
    ACTIVE --> ACTIVE: authenticated message (touch) / re-bind
    ACTIVE --> ENDED: LOGOUT (TLS or UDP)
    ACTIVE --> ENDED: HEARTBEAT_TIMEOUT (no message for session_timeout_ms)
    ACTIVE --> ENDED: TRANSPORT_TIMEOUT (peer lost)
    ACTIVE --> ENDED: REPLACED (same user logs in again)
    ACTIVE --> ENDED: SERVER_SHUTDOWN
    ENDED --> [*]
```

- One live session per user; a new login replaces the old one (latest wins), which makes reconnect after a
  crash immediate. Session IDs are 144-bit random and never reused.
- Only `ACTIVE` sessions appear in presence and can receive messages.
- On `ENDED` (fixed listener order in `StreamCollabServer`): inbound lanes closed → pending direct messages fail
  (`PEER_OFFLINE`) → transfers fail and the other party gets `FILE_CANCEL` → presence marked dirty →
  `SESSION_ENDED {reason}` sent best-effort (LOGOUT, REPLACED, SERVER_SHUTDOWN) → transport/key state released →
  outbound window dropped. Secrets are wiped.

## 5. UDP application messages handled by the server

JSON body fields (snake_case). `FILE_CHUNK` uses the shared binary envelope; `WireMapping` receives its header
fields plus raw bytes. Sender identity always comes from the session — clients cannot send `sender_id`.

| Direction | Type | Body | Stream |
|---|---|---|---|
| C→S | `UDP_BIND` | `session_id, nonce, proof` | control |
| S→C | `UDP_BIND_OK` | `session_id, user_id` | control |
| C→S | `HEARTBEAT` | `timestamp` (client clock) | control |
| S→C | `HEARTBEAT` | `timestamp` (echo), `server_time` | control |
| C→S | `LOGOUT` | `{}` | control |
| S→C | `PRESENCE_UPDATE` | `revision, users[{user_id, display_name, status}]` | control |
| S→C | `SESSION_ENDED` | `reason` | control |
| S→C | `ERROR` | `code, message, retryable, ref_id?` | control |
| C→S | `CHAT_SEND` | `message_id, target{kind, user_id?}, text` | global / dm |
| S→C | `CHAT_DELIVER` | `message_id, sender_id, target, text, server_time` | global / dm |
| C↔S | `CHAT_RECEIPT` | `message_id, recipient_id?, status, error?{code,message,retryable}` | global / dm |
| C→S | `FILE_OFFER` | `transfer_id, recipient_id, filename, size_bytes, chunk_size, sha256` | file |
| S→C | `FILE_OFFER` | `transfer_id, sender_id, filename, size_bytes, chunk_size, sha256` | file |
| C↔S | `FILE_ACCEPT` / `FILE_REJECT` / `FILE_FINISH` / `FILE_COMPLETE` / `FILE_CANCEL` / `FILE_CHUNK` | as in task_assignment.md 5.6 | file |

**Proposed additions to the shared schema (Member 1):** `target` in `CHAT_DELIVER` (so the UI can place the
message in the right conversation), `error` in `CHAT_RECEIPT`, `recipient_id` as the `FILE_OFFER` routing
envelope, `sender_id` in the forwarded `FILE_OFFER`, and the `UDP_BIND`, `UDP_BIND_OK`, `SESSION_ENDED`,
`ERROR` types. `message_id`/`transfer_id`: 1–64 chars `[A-Za-z0-9_-]`, unique per client (UUID recommended).

Stream selection (`StreamKey`): `control`, `global`, `dm:<userA>:<userB>` (sorted pair), `file:<transfer_id>`.
The adapter maps a key to a transport `StreamId` per peer with `openStream(peer, CONTROL|CHAT|FILE)`.

## 6. Routing rules

**Global chat.** Fan-out to every other ACTIVE session; sender receives `ACCEPTED_BY_SERVER` only (baseline).
A recipient whose outbound window is full misses that message (logged, counted) — server memory never grows
because one client is slow.

**Direct chat.** Recipient offline → `CHAT_RECEIPT FAILED/PEER_OFFLINE`. Otherwise the server answers
`ACCEPTED_BY_SERVER`, sends `CHAT_DELIVER` only to the recipient and records a pending entry. Only a
`CHAT_RECEIPT DELIVERED_TO_RECIPIENT` from **that recipient's session** completes it; the server forwards it with
`recipient_id` taken from the session. Each pending entry ends exactly once: receipt, `FAILED/TIMEOUT` after
`chat_receipt_timeout_ms`, or `FAILED/PEER_OFFLINE` when the recipient's session ends. Timeout wins over a late
receipt. Neither status means "read".

**Duplicates.** A repeated `CHAT_SEND` (same session + `message_id`) is not re-delivered; the latest receipt is
re-sent. Retryable failures are not cached so a retry is evaluated again. Window: `chat_dedup_window` per session.

**File relay.** `FILE_OFFER` fixes the sender/recipient pair. ACCEPT/REJECT/COMPLETE are accepted only from the
recipient session, CHUNK/FINISH only from the sender, CANCEL from either. Validation:
`offset == chunk_index × chunk_size`, `0 < len ≤ chunk_size`, non-final chunks full, `offset + len ≤ size_bytes`,
no chunks for 0-byte files, `FILE_COMPLETE.verified_sha256 == offered sha256` (else `HASH_MISMATCH`, both sides
get `FILE_CANCEL`). `FILE_FINISH` is not completion; the sender gets `FILE_COMPLETE` only after recipient
verification. Terminal states are final (a COMPLETED transfer is never cancelled), duplicates are idempotent,
transfer IDs are never reused, tombstones keep late messages recognisable for `file_tombstone_ms`.
The server never reassembles or stores files.

## 7. Concurrency and state ownership

```mermaid
flowchart LR
    T[Transport adapter<br/>one UDP receive loop] -->|onMessage| D[InboundDispatcher]
    D --> L1[lane alice/global]
    D --> L2[lane alice/file:t1]
    D --> L3[lane bob/dm:alice:bob]
    L1 & L3 --> CR[ChatRouter]
    L2 --> FR[FileRelay]
    CR & FR --> OS[OutboundSender<br/>per-session window]
    OS --> T
    C[ControlServer<br/>virtual thread per TLS conn] --> SM[SessionManager]
    M[maintenance thread] --> SM & CR & FR
    SM -. listeners .-> D & CR & FR & P[PresenceService<br/>single publisher]
```

| What runs concurrently | Owner of mutable state | Protection |
|---|---|---|
| One virtual thread per TLS connection | per-connection state (thread-confined) | admission semaphore |
| Session create/bind/expire from TLS threads, lanes, maintenance | `SessionManager` | one registry lock; listeners called **after** unlock (no lock-order deadlock) |
| One lane per (session, stream), drained by ≤ 1 virtual thread | messages of that stream (FIFO) | bounded queue + atomic "scheduled" flag |
| Many lanes routing chat | pending direct receipts | `ConcurrentHashMap.remove(key, value)` → exactly-once completion |
| Many lanes relaying files | each `RelayTransfer` | `synchronized` transitions, `Semaphore` window |
| Presence changes from anywhere | `PresenceService` | dirty flag + condition; one publisher thread coalesces bursts |
| Expiry sweeps | — | single scheduled thread; each step isolated with try/catch |

Why lanes: one ordered queue per stream keeps per-stream order, while a file lane blocked on a full relay
window cannot delay chat lanes (application-level half of avoiding head-of-line blocking). Virtual threads make
blocking waits cheap, but every queue/window has an explicit bound.

## 8. Bounds and backpressure

| Resource | Bound (default) | When exceeded |
|---|---|---|
| Sessions | `max_sessions` (64) | LOGIN → `BACKPRESSURE` |
| TLS connections | `max_control_connections` (64) | connection closed at accept |
| Control frame | `control_max_frame_bytes` (64 KiB) | `PROTOCOL_ERROR`, close |
| PBKDF2 in parallel | `auth_max_concurrent` (4) | wait ≤ 5 s, then `BACKPRESSURE` |
| Failed logins | `auth_max_failures` per user and per IP / window | `AUTH_FAILED` (retryable) |
| Inbound per stream | `inbound_lane_capacity` (256) | `BACKPRESSURE` (adapter must not exceed this credit) |
| Streams per session | `inbound_max_lanes_per_session` (16) | idle lanes evicted, else `BACKPRESSURE` |
| Outbound chat/control per recipient | `outbound_window_per_session` (512 in flight) | message skipped / `BACKPRESSURE` |
| Pending direct messages | `chat_max_pending_direct_per_session` (256) | `FAILED/BACKPRESSURE` |
| Relay memory per transfer | `file_relay_window_chunks × chunk_size` (64 × 1200 B) | sender lane waits ≤ `file_relay_admission_timeout_ms`, then transfer fails `BACKPRESSURE` |
| Active transfers | 4 per user, 64 total | `FILE_REJECT BACKPRESSURE` |
| File size / name | 1 GiB / 255 UTF-8 bytes | `FILE_REJECT INVALID_REQUEST` |

**Backpressure chain for a slow recipient:** recipient transport stops ACKing → relay window (64 chunks) fills →
the sender's file lane waits → its queue fills → the adapter stops granting credit on that stream → the sender's
transport stops sending. Chat lanes are unaffected. If the recipient never drains, the transfer fails explicitly.

## 9. Transport adapter contract (Members 1/3)

`org.streamcollab.server.app.TransportAdapter` (loaded from `transport_adapter_class`, constructor
`(ServerConfig)`):

```java
void start(InboundHandler handler);                         // bind UDP server_udp_port
CompletionStage<Void> send(Session, StreamKey, Outbound);   // completes on peer ACK, fails once
void installSessionKeys(Session, byte[] keyMaterial);       // before LOGIN_OK
void closeSession(Session, EndReason);                      // close_peer + remove_session_keys
// InboundHandler (implemented by InboundDispatcher):
BindResult onBind(sessionId, source, nonce, proof);
CompletionStage<Void> onMessage(sessionId, source, streamId, Inbound);   // completes when admitted
void onPeerTimedOut(sessionId);
```

Rules: pass only packets authenticated with the session's keys; map `peer_id ↔ session_id`; decode with the shared
codec and `WireMapping`; grant per-stream receiver credit as `onMessage` stages complete (never more than
`inbound_lane_capacity` outstanding per stream); never mutate `FileChunk.data`.

## 10. Error mapping

| Code | Server uses it for |
|---|---|
| `INVALID_REQUEST` | bad IDs/fields/limits, self-target, unknown transfer, wrong participant |
| `AUTH_FAILED` | wrong credentials, rate limit (retryable), invalid bind proof |
| `SESSION_EXPIRED` | unknown/ended session |
| `PEER_OFFLINE` | recipient not online or went offline |
| `TIMEOUT` | no direct receipt, unanswered offer, idle transfer |
| `BACKPRESSURE` | any bound in section 8 |
| `PROTOCOL_ERROR` | malformed frames/messages, wrong endpoint, state violations |
| `HASH_MISMATCH` | verified hash differs from offer |
| `CANCELLED`, `FILE_REJECTED`, `IO_ERROR` | relayed cancel/reject reasons; relay send failure |

## 11. Tests and evidence

| Test | Shows |
|---|---|
| `unit/ServerSessionManagerTest` | binding proof, forged/replayed binds, replace-on-login, limits, bind/heartbeat expiry, listener re-entrancy |
| `unit/ServerAuthTest` | salted hashes, account file validation, same error for unknown/wrong/disabled, rate limit + recovery |
| `unit/ServerChatRouterTest` | global fan-out, direct only to recipient, forged receipts ignored, PEER_OFFLINE, timeout vs late receipt, dedup, slow recipient bounded |
| `unit/ServerFileRelayTest` | authorization, chunk validation, 0-byte file, hash mismatch, bounded window + backpressure timing, cancel wakes blocked sender, disconnect/timeouts, tombstones |
| `unit/ServerPresenceAndDispatchTest` | presence revisions + coalescing, heartbeat liveness, wrong endpoint, per-stream order, lane bounds, UDP logout |
| `unit/ServerWireAndConfigTest` | strict JSON, framing limits, wire mapping, config validation/redaction |
| `integration/ServerTwentyClientsTest` | 20 concurrent TLS logins + binds, presence of 20, global/direct chat with receipts, spoofed session rejected, 5 logouts + 5 silent timeouts without restart, re-login, wrong password, wrong CA rejected, malformed control frames contained |

Run with `mvn test`. The integration test uses a fake in-memory transport from the test tree; it proves server
logic, not UDP reliability.

## 12. Trade-offs to explain (defense)

- **Central relay** (vs P2P): simple authentication, routing, presence and repeatable demo; cost: server is a
  bandwidth bottleneck and single point of failure, and it can read plaintext (client–server encryption only).
- **Lane per stream on virtual threads** (vs one NIO event loop): readable blocking code and natural per-stream
  order; cost: must bound queues/lanes explicitly because threads are cheap but memory is not.
- **Bounded windows + explicit failure** (vs unbounded queues): predictable memory; cost: under overload some
  global messages are skipped and slow transfers fail instead of waiting forever.
- **Latest-login-wins sessions**: fast reconnect; cost: a second device logs out the first.
- **Presence as full snapshots with revisions** (vs deltas): trivially consistent after loss/resync; cost: O(N)
  bytes per change, fine for 10–20 clients.

## 13. Known limitations

- UDP path requires Member 1's transport + Member 3's security behind `TransportAdapter`; not demonstrable
  end-to-end until merged.
- Plaintext is visible to the server by design (decision D08).
- No persistence: accounts are loaded at startup; sessions, receipts and transfers do not survive a restart.
