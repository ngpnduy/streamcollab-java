# Server: sessions, routing and integration contract

Owner: Member 2. Reviewers: Member 3 (TLS/binding/security), Member 1 (transport seam), Member 4 (file relay).

**Status:** implemented in `src/main/java/org/streamcollab/server/` with unit and integration tests, merged with
Members 1/3/5 on main and updated for the 2026-11-08 review (items 01–06, see
[test-results/2026-11-08-member2-review-fixes.md](test-results/2026-11-08-member2-review-fixes.md)). UDP traffic runs
through `ReliableUdpAdapter`, which multiplexes authenticated sessions on one server socket.
The example configuration enables this adapter. An empty adapter setting selects control-only operation.
UDP binds are completed on a per-peer worker, never on the shared reader thread (fix of 2026-11-14: a blocking bind on
the reader pinned virtual-thread carriers and stalled all sessions on 2-CPU machines).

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
| `LOGIN {username, password}` | `LOGIN_OK {user_id, display_name, session_id, wire_session_id, server_instance_id, udp_port, bind_key, key_material, heartbeat_interval_ms, session_timeout_ms, udp_bind_timeout_ms}` | `bind_key`, `key_material`: 32 random bytes each, base64url. Failure: `AUTH_FAILED` (same message for unknown user / wrong password / disabled), `BACKPRESSURE` (server full or PBKDF2 busy). |
| `PING {}` | `PONG {server_time}` | Keep-alive / diagnostics. |
| `LOGOUT {session_id}` | `LOGOUT_OK {}` | Only for the session created on this connection. |

- One login per connection. The connection may stay open (recommended, for LOGOUT) or be closed; closing it
  does **not** end the session — UDP heartbeat expiry does.
- Bounds: `max_control_connections` concurrent connections (excess closed at accept), TLS handshake timeout,
  idle timeout, frame size checked before allocation, invalid UTF-8/JSON closes the connection.
-  `key_material` is the input to the security module's directional key derivation
  (e.g. HKDF). The server installs it with `TransportAdapter.installSessionKeys` *before* sending `LOGIN_OK`,
  then wipes its copy. Keys never appear in logs or UI events.

Example (`scripts/probe-login.sh alice`; secrets redacted):

```json
{"type":"LOGIN","request_id":"r2","body":{"username":"alice","password":"..."}}
{"type":"LOGIN_OK","request_id":"r2","body":{"user_id":"alice","display_name":"Alice","session_id":"s_5A1oj5izNvzVtaySOkVXgmJ2","wire_session_id":1,"server_instance_id":"srv_fb9BKX8GOZoW","udp_port":9001,"bind_key":"<redacted>","key_material":"<redacted>","heartbeat_interval_ms":2000,"session_timeout_ms":10000,"udp_bind_timeout_ms":10000}}
```

## 3. UDP endpoint binding

A source address or a claimed session ID is never sufficient. The TLS response supplies a positive 32-bit `wire_session_id` for UDP header lookup. After
`LOGIN_OK` the agent sends a CONTROL datagram (type 4, stream ID and stream sequence zero).
Both endpoints derive directional bootstrap keys using `key_material` and context
`"bind:" + session_id`. DATA/ACK use the separate context `session_id`. The encrypted bind body carries

```text
UDP_BIND {session_id, nonce, proof}
nonce = 16..64 chars [A-Za-z0-9_-], fresh per attempt
proof = base64url(HMAC-SHA256(bind_key, "streamcollab-bind-v1\n" + session_id + "\n" + nonce))
```

The server verifies the proof in constant time, rejects reused nonces (≤ 64 per session), records the datagram
source as the session's endpoint, marks the session `ACTIVE`, and answers `UDP_BIND_OK {session_id, user_id}`.
The client repeats the identical sealed request if the reply is lost. Only the current bound endpoint can retrieve the cached sealed reply this way. A later bind with a fresh packet number, nonce and valid proof moves the endpoint while preserving packet counters. An agent restart performs a fresh login.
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

Shared message types are encoded with Member 1's `MessageCodec` (JSON envelope `{type, request_id?, recipient_id?, body}`)
and `FileChunkCodec` (binary FILE_CHUNK); `server.app.WireMapping` converts them to the server's records (decision D13,
no second codec). Sender identity always comes from the session — the shared codec rejects unknown fields such as a
client-supplied `sender_id`.

| Direction | Type | Body (shared schema) | Stream |
|---|---|---|---|
| C→S | `HEARTBEAT` | `timestamp` (client clock) | control |
| S→C | `HEARTBEAT` | `timestamp` (echo) | control |
| S→C | `PRESENCE_UPDATE` | `revision, users[{user_id, display_name, status}]` | control |
| C→S | `CHAT_SEND` | `message_id, target{kind, user_id?}, text` | global / dm |
| S→C | `CHAT_DELIVER` | `message_id` (= delivery ID, see below), `sender_id, target{kind, user_id?}, text, server_time` (epoch ms) | global / dm |
| C↔S | `CHAT_RECEIPT` | `message_id, recipient_id?, status` | global / dm |
| C→S | `FILE_OFFER` | top-level `recipient_id` + `transfer_id, filename, size_bytes, chunk_size, sha256` | file |
| S→C | `FILE_OFFER` | same; top-level `recipient_id` = the addressed recipient | file |
| C↔S | `FILE_ACCEPT` / `FILE_REJECT` / `FILE_FINISH` / `FILE_COMPLETE` / `FILE_CANCEL` | as in task_assignment.md 5.6 | file |
| C↔S | `FILE_CHUNK` | binary `FileChunkCodec` envelope: transfer_id, chunk_index, offset, raw data | file |

Session messages in the shared codec use the following bodies.

| Direction | Type | Body |
|---|---|---|
| C→S | `UDP_BIND` | `session_id, nonce, proof` |
| S→C | `UDP_BIND_OK` | `session_id, user_id` |
| C→S | `LOGOUT` | `{}` |
| S→C | `SESSION_ENDED` | `reason` (`LOGOUT`, `REPLACED`, `SLOW_CONSUMER`, `SERVER_SHUTDOWN`, ...) |
| S→C | `ERROR` | `code, message, retryable, ref_id?` |

**Message IDs (fix for review item 03).** A client's `message_id` / `transfer_id` is 1–64 characters of
`[A-Za-z0-9_.-]` (e.g. the agent's `msg-<uuid>`) and must be unique **per sending client** only. The server delivers a
chat message under the *delivery ID* `<sender_user_id>:<message_id>` (`:` is reserved for this). Recipients echo the
delivery ID in their `CHAT_RECEIPT`; the sender always sees its own original `message_id`. Two senders that choose
the same local ID therefore never collide and a receipt can never be attributed to the wrong sender.

A forwarded file offer includes the authenticated sender in `body.sender_id`. A client offer carrying this field is rejected. A failed chat receipt can carry `body.error.code`.

Stream selection (`StreamKey`): `control`, `global`, `dm:<userA>:<userB>` (sorted pair), `file:<transfer_id>`.
The adapter maps a key to a transport stream per peer with `openStream(peer, CONTROL|CHAT|FILE)`.

## 6. Routing rules

**Global chat (fix for review item 04).** Every other ACTIVE session gets the message through its bounded reliable
outbound queue; then the sender receives `ACCEPTED_BY_SERVER`. Meaning, agreed for UI and report:
*"the server accepted the message and queued it for every user online at that moment"* — not "everyone has
received it". A recipient either receives it (the transport is reliable) or, if it cannot keep up and its queue
overflows, is disconnected with `SLOW_CONSUMER` and drops out of presence. Nothing is skipped silently while a
recipient stays online. Global chat has no per-recipient delivery receipt (baseline scope).

**Direct chat.** Recipient offline → `CHAT_RECEIPT FAILED/PEER_OFFLINE`. Otherwise the server sends
`ACCEPTED_BY_SERVER` first, then `CHAT_DELIVER` only to the recipient, and records a pending entry. Only a
`CHAT_RECEIPT DELIVERED_TO_RECIPIENT` from **that recipient's session** completes it; the server forwards it with
`recipient_id` taken from the session. Each pending entry ends exactly once: receipt, `FAILED/TIMEOUT`, or
`FAILED/PEER_OFFLINE` when the recipient's session ends. Neither status means "read".

**Receipt deadline (fix for review item 02).** The deadline (`chat_receipt_timeout_ms`, monotonic clock) is checked
when the receipt is processed, not only by the periodic sweep. Boundary: a receipt at or after the deadline
(`now - deadline >= 0`) yields `FAILED/TIMEOUT`; the sweep uses the same rule. Completion uses
`ConcurrentHashMap.remove(key, value)`, so a receipt racing the sweep still produces exactly one final status.

**Duplicates (fix for review item 01).** The first `CHAT_SEND` of a (session, `message_id`) atomically claims the
ID (check-and-insert under one lock, state PROCESSING → recorded receipt). Only the claiming call routes. A
duplicate that arrives while the original is still processing is dropped (the original's receipt follows); a later
duplicate gets the latest receipt re-sent. PROCESSING entries are never evicted from the `chat_dedup_window`.
Retryable failures (`PEER_OFFLINE`, `BACKPRESSURE`) release the claim so a retry is evaluated again; an
`ACCEPTED` receipt never overwrites a final one.

**File relay.** `FILE_OFFER` fixes the sender/recipient pair. ACCEPT/REJECT/COMPLETE are accepted only from the
recipient session, CHUNK/FINISH only from the sender, CANCEL from either. Validation:
`offset == chunk_index × chunk_size`, `0 < len ≤ chunk_size`, non-final chunks full, `offset + len ≤ size_bytes`,
no chunks for 0-byte files, `FILE_COMPLETE.verified_sha256 == offered sha256` compared case-insensitively (the shared
codec accepts upper- or lower-case hex; else `HASH_MISMATCH`, both sides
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
| Outbound chat messages + receipts per recipient | `outbound_window_per_session` (16 in flight) + `outbound_queue_per_session` (1024 queued) | session ended `SLOW_CONSUMER` (never silent skip) |
| Presence / heartbeat replies / error notices | free window slot, nothing queued | refused (presence re-sent every `presence_refresh_ms`) |
| Pending direct messages | `chat_max_pending_direct_per_session` (256) | `FAILED/BACKPRESSURE` |
| Relay window per transfer | min(`file_relay_window_max_chunks` (8), `file_relay_window_bytes` (512 KiB) / chunk_size), at least 1 chunk | sender lane waits ≤ `file_relay_admission_timeout_ms`, then transfer fails `BACKPRESSURE` |
| Active transfers | 4 per user (≤ `ProtocolLimits.MAX_ACTIVE_TRANSFERS` = 5), 64 total | `FILE_REJECT BACKPRESSURE` |
| File size / chunk / name | `ProtocolLimits`: 100 MiB / 65381 B / 255 UTF-8 bytes (config may only lower them) | `FILE_REJECT INVALID_REQUEST` |

**Backpressure chain for a slow recipient:** recipient transport stops ACKing → relay window (≤ 8 chunks / 512 KiB) fills →
the sender's file lane waits → its queue fills → the adapter stops granting credit on that stream → the sender's
transport stops sending. Chat lanes are unaffected. If the recipient never drains, the transfer fails explicitly.

**Every outbound path is bounded (fix for review item 05).** Chat deliveries *and* chat receipts go through the same
per-recipient gate (window + queue); a client that does not drain its own receipts is a slow consumer too. Messages
that bypass the gate (`sendUnchecked`) are only file chunks (bounded by the relay window) and file control messages
(at most ~6 per transfer, bounded by the transfer caps), plus one best-effort `SESSION_ENDED`. Worst-case chat memory
per recipient is therefore `(window + queue) × message size`, independent of how much a sender submits.

**Transport budget.** Member 1's `PeerState` refuses a send with `BACKPRESSURE` once a peer has 32 pending messages
or 1 MiB pending payload. The defaults keep chat window (16) + one transfer window (8) within that. With several
transfers to the same recipient the sum can exceed it, so the adapter must treat a transport `BACKPRESSURE` as
"wait and retry until the message deadline", not as a final failure (the server has already bounded the memory).

**Chunk sizing (review item 06, resolved with the shared limits).** The transport segments an application message
into ≤ 1005-byte fragments inside 1200-byte datagrams (docs/protocol.md), so a FILE_CHUNK does not have to fit in one
datagram. The server therefore accepts any `chunk_size` up to `ProtocolLimits.MAX_FILE_CHUNK_SIZE` (65381 B) and
sizes its relay window in bytes and messages. Member 4 chooses the actual chunk size; the server config can only lower the limits,
and startup fails if a value exceeds `ProtocolLimits`.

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
`inbound_lane_capacity` outstanding per stream); never mutate `FileChunk.data`; on a transport `BACKPRESSURE` from
`send`, retry with a short backoff until the deadline (section 8, "Transport budget").

## 10. Error mapping

| Code | Server uses it for |
|---|---|
| `INVALID_REQUEST` | bad IDs/fields/limits, self-target, unknown transfer, wrong participant |
| `AUTH_FAILED` | wrong credentials, rate limit (retryable), invalid bind proof |
| `SESSION_EXPIRED` | unknown/ended session |
| `PEER_OFFLINE` | recipient not online or went offline |
| `TIMEOUT` | no direct receipt, unanswered offer, idle transfer |
| `BACKPRESSURE` | any bound in section 8 |
| `SLOW_CONSUMER` (end reason, not an error code) | a recipient's reliable outbound queue overflowed; sent as `SESSION_ENDED` |
| `PROTOCOL_ERROR` | malformed frames/messages, wrong endpoint, state violations |
| `HASH_MISMATCH` | verified hash differs from offer |
| `CANCELLED`, `FILE_REJECTED`, `IO_ERROR` | relayed cancel/reject reasons; relay send failure |

## 11. Tests and evidence

| Test | Shows |
|---|---|
| `unit/ServerSessionManagerTest` | binding proof, forged/replayed binds, replace-on-login, limits, bind/heartbeat expiry, listener re-entrancy |
| `unit/ServerAuthTest` | salted hashes, account file validation, same error for unknown/wrong/disabled, rate limit + recovery |
| `unit/ServerChatRouterTest` | global fan-out, direct only to recipient, forged receipts ignored, PEER_OFFLINE, timeout vs late receipt; review fixes: 1000 concurrent duplicate pairs → one delivery each (01), receipt after deadline before sweep → TIMEOUT and receipt-vs-sweep race → one outcome (02), same local ID from two senders (03), slow recipient queued in order then disconnected `SLOW_CONSUMER`, never skipped (04), receipts to a slow sender bounded (05) |
| `unit/ServerFileRelayTest` | authorization, chunk validation, 0-byte file, hash mismatch, upper-case SHA-256, byte-sized relay window, bounded window + backpressure timing, cancel wakes blocked sender, disconnect/timeouts, tombstones |
| `unit/ServerPresenceAndDispatchTest` | presence revisions + coalescing, heartbeat liveness, wrong endpoint, per-stream order, lane bounds, UDP logout |
| `unit/ServerWireAndConfigTest` | strict JSON, framing on `TcpFrames`, every outbound type round-trips through `MessageCodec`/`FileChunkCodec`, config validated against `ProtocolLimits` (06) |
| `integration/ServerTwentyClientsTest` | 20 concurrent TLS logins + binds, presence of 20, global/direct chat with receipts, spoofed session rejected, 5 logouts + 5 silent timeouts without restart, re-login, wrong password, wrong CA rejected, malformed control frames contained |
| `integration/ServerEncryptedChatTest` | Two clients on real TLS/UDP, authenticated bind retry, heartbeat, chat receipts and binary relay during file-fragment loss |

Run both integration tests with `mvn test`. The 20-client test isolates server routing using an in-memory UDP adapter.

## 12. Trade-offs to explain (defense)

- **Central relay** (vs P2P): simple authentication, routing, presence and repeatable demo; cost: server is a
  bandwidth bottleneck and single point of failure, and it can read plaintext (client–server encryption only).
- **Lane per stream on virtual threads** (vs one NIO event loop): readable blocking code and natural per-stream
  order; cost: must bound queues/lanes explicitly because threads are cheap but memory is not.
- **Bounded queues + slow-consumer disconnect** (vs unbounded queues or silent drops): predictable memory and
  no message is lost while its recipient stays online; cost: under overload a client that cannot keep up is
  disconnected (it reconnects with a fresh session; chat is not persistent), and slow transfers fail instead of
  waiting forever.
- **Latest-login-wins sessions**: fast reconnect; cost: a second device logs out the first.
- **Presence as full snapshots with revisions** (vs deltas): trivially consistent after loss/resync; cost: O(N)
  bytes per change, fine for 10–20 clients.

## 13. Known limitations

- `ServerEncryptedChatTest` covers two agents on real loopback TLS/UDP, a lost bind reply, invalid binding, and chat during file-fragment loss. Its file test uses the transport API and verifies bytes in memory.
- `ServerTwentyUdpSessionsTest` runs 20 real TLS + encrypted reliable UDP sessions against the real server (concurrent
  login, global/direct chat, concurrent logout and silent loss, reconnect, slow receiver bounded by the outbound gate);
  results in [test-results/2026-11-14-member2-twenty-udp-sessions.md](test-results/2026-11-14-member2-twenty-udp-sessions.md).
  It is loopback in one JVM: no LAN, no browser, no impaired network. `ServerTwentyClientsTest` remains the in-memory
  routing test.
- Plaintext is visible to the server by design (decision D08).
- No persistence: accounts are loaded at startup; sessions, receipts and transfers do not survive a restart.
