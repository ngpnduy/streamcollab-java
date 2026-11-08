# Member 3 — Client Agent integration and handoff

Date: 2026-11-07. This working tree imports the supplied group-main ZIP snapshot
`5884baea7d85ef5293fc363ae7c279f4c8fffcd2` onto the existing Member 3 baseline
`8dbc201`. The checkout was clean before import; 65 added/changed snapshot
files were incorporated. Existing Member 3 code and the LF/Windows fixes were
preserved. This is a source snapshot merge, not a fabricated Git merge commit.

## Available now

- `ClientAgent`: HTTP launcher, real TLS connector, `ClientConnectionSupervisor`
  lifecycle, explicit fresh login after loss, session-scoped dispatcher and cleanup.
- `SecureUdpBinding`: connects Member 1's `UdpTranport.bindPeer`/UDP workers to
  `UdpSessionCrypto` with real AES-GCM, authenticated headers, replay checks and
  a route restricted to the verified source endpoint + 32-bit wire session ID.
- `AgentDispatcher`: separate CHAT/CONTROL streams, MessageCodec DTOs,
  authenticated delivery/receipt/presence, bounded transport admission and heartbeat.
- HTTP/UI: incoming GLOBAL/DIRECT metadata, real presence when supplied,
  explicit mock/live mode, session-provider readiness, account history isolation.
- Executable integration fixture: actual verified localhost TLS plus encrypted
  reliable UDP and recipient receipts; fixture-only login/endpoint setup.

## Run the agent

Requires JDK 21 and Maven (initial dependency downloads may require network):

```sh
bash scripts/run-agent.sh
# Fixed local HTTP port:
bash scripts/run-agent.sh 8766
```

Open its private fragment URL locally; token bootstrap is unchanged. Stop with
Ctrl-C. Git Bash scripts select Windows classpath separators and native temp
paths. macOS was tested here; the new Maven launcher still needs Windows retest.

**No Member 2 server/session implementation exists in the supplied ZIP.** No
production provider is invented or silently substituted with the mock. Without
one, the HTTP/UI starts DISCONNECTED and `/api/login` returns HTTP 503:

```json
{"error":{"code":"SESSION_PROVIDER_NOT_READY","message":"session provider not ready","retryable":false}}
```

`GET /api/state` reports `agent_mode: "live"`, `session_provider_ready: false`,
`presence_available: false`, `presence_revision: null`, `online_users: []`.
Snapshot also includes connection_reason for actionable asynchronous failure
feedback (safe state-machine codes, not exception details).
To keep testing simulated UI flows use `bash scripts/run-mock-agent.sh`; its
state says `agent_mode: "mock"` and its UI explicitly labels simulated receipts.

## Member 2: implement the session seam

Implement `org.streamcollab.client.app.ClientSessionProvider`:

1. `authenticate(endpoint, verifiedChannel, credentials)` runs only after JSSE
   verifies trust and hostname. It must implement the agreed TLS login framing,
   validate LOGIN_OK and return an `Identity` with server-authenticated user ID,
   opaque session ID and owned sensitive session material. Close/erase owned
   secrets on `Identity.close()`; consume credentials promptly. Do not log frames.
2. `bind(endpoint, channel, identity)` must perform the agreed authenticated UDP
   endpoint proof/challenge exchange. An opened socket or source address is not
   proof. Return a `Binding` only after server confirmation. Binding exposes the
   authenticated server peer ID and its `ReliableTransport`, and owns its resources.
3. The helper `SecureUdpBinding.fromVerifiedEndpoint(...)` may be called after
   successful binding. Supply a fresh shared secret delivered over verified TLS,
   the exact shared key-context string, exact 32-bit transport session ID, opposite
   client/server roles and the agreed `TransportFeedback` controller. It takes
   ownership of the UDP socket. The caller must erase its original secret buffer.
   Never reset packet numbers by reinstalling the same key/context.

Register exactly one public no-arg provider class using the service file:

```text
META-INF/services/org.streamcollab.client.app.ClientSessionProvider
```

The file contains that implementation's fully-qualified class name. It may live
in the project resources or an external provider JAR supplied as a native Java
classpath through `AGENT_PROVIDER_CLASSPATH`. No test classes are added to the
production launch classpath. Configure the JVM truststore for team certificates;
do not disable certificate/hostname validation. The launcher uses default JSSE
trust settings, a 5-second connect timeout and 10-second TLS read timeout.

Still to agree with Member 2: exact LOGIN/LOGIN_OK JSON/errors, identity and
32-bit session mapping (no ad hoc hash/truncation), HMAC proof bytes/challenge
replay rules, UDP endpoint confirmation, heartbeat policy and session expiry.
The existing four-byte big-endian `TcpFrames` framing can be reused after the
message schema is agreed. Test fixture handshake fields are not that contract.

## Session/receipt behavior

The agent publishes ONLINE only after supervisor authentication/binding and
activation of the associated dispatcher. It opens bounded transport streams
asynchronously. Application send can wait for stream opening without blocking
the HTTP handler. Transport completion is PEER_RECEIVED only and never updates
chat to ACCEPTED_BY_SERVER or DELIVERED_TO_RECIPIENT.

Only a decoded message from the authenticated server binding can update chat or
presence. Direct deliveries must target the current authenticated user. After
ChatService admission, the destination emits a CHAT_RECEIPT with its own user ID
and DELIVERED_TO_RECIPIENT on CONTROL. Global deliveries emit no recipient receipt.
Member 2 must validate that a relayed receipt belongs to the actual recipient and
known message route. The client must not be able to assert server acceptance.

Current heartbeat defaults are every 5 seconds, liveness timeout 15 seconds;
constructor-configurable and pending agreement with Member 2. Heartbeats use
CONTROL; at most one outgoing heartbeat is outstanding. A valid decoded server
application message refreshes liveness. ACK-only packets do not. Timeout/peer
loss fails pending chat and clears presence, closes the bound socket/transport,
erases the crypto context and moves to RECONNECTING.

Reconnect is explicit POST /api/login with freshly entered credentials. The old
context is invalidated before a new supervisor/session is created. Late callbacks
from old contexts are discarded under the same API boundary as snapshots/events.
No password is stored for automatic retry and no pending chat/file is auto-replayed.
Same-account bounded history remains; a different authenticated account clears
history and rotates the browser event cursor before ONLINE.

## Incoming metadata: shared schema change for Members 1/2

The application codec now requires `target` on CHAT_DELIVER. This is an intentional
schema extension to review with Members 1/2; old wire payloads without it are
rejected rather than guessed. Packet framing/version is unchanged. A source-only
legacy DTO constructor is retained for migration, but encoding missing target fails.

Wire direct delivery (`server_time` is epoch milliseconds):

```json
{"type":"CHAT_DELIVER","body":{"message_id":"msg-42","sender_id":"alice","target":{"kind":"DIRECT","user_id":"bob"},"text":"Hello","server_time":1794042000000}}
```

GLOBAL uses `"target":{"kind":"GLOBAL"}` and no user_id. The server derives
sender_id from the authenticated session and target from its authorized route.
Do not infer conversation kind from sender_id or transport stream IDs.

## Five HTTP examples for Member 5

1. Incoming direct event for Bob (same payload fields in recent_received):

```json
{"cursor":"<instance>:21","type":"MESSAGE_RECEIVED","timestamp":"2026-11-07T09:00:00Z","data":{"message_id":"msg-42","sender_id":"alice","target":{"kind":"DIRECT","user_id":"bob"},"conversation_kind":"DIRECT","conversation_peer_id":"alice","text":"Hello","server_time":"2026-11-07T09:00:00Z"}}
```

2. Incoming global event (no direct conversation peer):

```json
{"cursor":"<instance>:22","type":"MESSAGE_RECEIVED","timestamp":"2026-11-07T09:00:01Z","data":{"message_id":"msg-43","sender_id":"alice","target":{"kind":"GLOBAL"},"conversation_kind":"GLOBAL","text":"Everyone","server_time":"2026-11-07T09:00:01Z"}}
```

3. Recipient receipt event at Alice, after trusted server forwarding:

```json
{"cursor":"<instance>:23","type":"MESSAGE_STATUS_CHANGED","timestamp":"2026-11-07T09:00:02Z","data":{"message_id":"msg-42","recipient_id":"bob","status":"DELIVERED_TO_RECIPIENT"}}
```

4. Connection loss event (fresh explicit login is required afterward):

```json
{"cursor":"<instance>:24","type":"CONNECTION_CHANGED","timestamp":"2026-11-07T09:00:15Z","data":{"previous":"ONLINE","connection_state":"RECONNECTING","reason":"SESSION_LOST"}}
```

5. Full presence event (revision is increasing within one session):

```json
{"cursor":"<instance>:25","type":"PRESENCE_CHANGED","timestamp":"2026-11-07T09:00:16Z","data":{"revision":3,"available":true,"users":[{"user_id":"alice","display_name":"Alice","status":"ONLINE"},{"user_id":"bob","display_name":"Bob","status":"ONLINE"}]}}
```

Presence starts unavailable. Ignore repeated/older revisions. On session loss,
PRESENCE_CHANGED sends `{"revision":0,"available":false,"users":[]}`; this is a
reset, not a stale update. Snapshot fields are presence_available,
presence_revision (null if unavailable), online_users. UI excludes its own user
from the picker and can still enter a user ID. Legacy fixture deliveries without
target stay in aggregate activity with an unavailable-channel label.

## Member 4 dependency and verification

No file service exists in the supplied snapshot. Upload/download/transfer remain
501; do not accept arbitrary local paths or return generated files as real data.
The file section in local-http-api.md remains a proposal until the service,
staging/quota/cleanup and final verification contract exist.

Run `bash scripts/test-member3-stage6.sh`. The test-only server generates fresh
keys over verified TLS, supplies test endpoints, relays messages and checks
recipient receipts. It tests real crypto/UDP and client orchestration, but its
endpoint setup is **not a production HMAC binding protocol or account server**.
See [verification evidence](test-results/member3-stage6.md).

## Teardown follow-up

Member 5 verified the `b4cda86` launcher and 41 Stage-6 assertions on Windows,
then reported an uncaught worker-close race. The transport now rejects offers
after worker close without throwing, terminates owners with typed I/O failure,
and defers crypto destruction until owner/send-worker cleanup finishes.
`SecureUdpBinding.termination()` exposes completion without blocking close.
Stage 6 now includes deterministic teardown regression checks and awaits all
bindings before printing success. See [reproduction/fix and Windows retest](test-results/member3-udp-teardown.md).
