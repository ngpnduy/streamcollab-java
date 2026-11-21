---
title: "StreamCollab — Technical Explanation Report"
subtitle: "Assignment 1: Distributed Streaming-based Client-Server Collaboration Application"
---

<div class="meta">

| | |
|---|---|
| Course | Computer Networks — Assignment 1 |
| Team | Member 1 (protocol, reliable UDP) · Member 2 (server, integration) · Member 3 (Client Agent, security, HTTP) · Member 4 (file transfer, congestion control) · Member 5 (UI, system testing) — *fill in names and student IDs* |
| Repository state | `main` + Member 2 integration branch, 2026-11-14 |
| Reproduce | Root `README.md` (setup, run, tests); evidence in `docs/test-results/` |

</div>

# 1. System architecture

StreamCollab is a single central relay. Each user runs a local **Java Client Agent**; the browser talks only to its
own agent over loopback HTTP. Agents never talk to each other: every chat message and every file chunk goes through
the **Java relay server**.

![Topology: browser ↔ local agent (HTTP on 127.0.0.1) ↔ server (TCP/TLS control + reliable UDP data)](img/architecture.png){width=92%}

| Channel | Purpose | Why |
|---|---|---|
| Browser ↔ Agent, HTTP on 127.0.0.1 | UI state, commands, uploads/downloads (token-protected) | Browser JavaScript cannot open raw UDP sockets |
| Agent ↔ Server, TCP + TLS 1.3 | HELLO, LOGIN, LOGOUT; delivers per-session key material and bind key | Credentials and keys need a verified, ordered, encrypted channel |
| Agent ↔ Server, custom reliable UDP | Heartbeat, presence, chat, receipts, file transfer | Assignment requirement; independent streams avoid head-of-line blocking |

**Main components.**

| Package | Owner | Responsibility |
|---|---|---|
| `shared.protocol`, `shared.transport` | Member 1 | Wire layout, segmentation, ACK/retry, streams, receiver credit, UDP workers |
| `shared.security`, `client.connection`, `client.app`, `client.chat`, `client.httpbridge` | Member 3 | AES-GCM sessions, TLS supervisor, login/bind client, chat service, local HTTP bridge |
| `server.*` | Member 2 | TLS control server, accounts, sessions, presence, routing, file relay, UDP adapter wiring |
| `client.files`, `shared.congestion` | Member 4 | Chunked file service with SHA-256 verification, per-session AIMD controller |
| `src/main/resources/ui` | Member 5 | HTML/CSS/vanilla JavaScript interface |

**Server concurrency and state ownership.** The server runs on Java 21 virtual threads. One thread accepts TLS
connections and each connection is served on its own virtual thread (bounded by `max_control_connections`). One UDP
reader serves all sessions; authenticated messages are placed on a **lane per (session, stream)** — a bounded FIFO drained
by at most one virtual thread — so each stream is processed in order while chat, each direct conversation and each file
transfer proceed in parallel. `SessionManager` is the single owner of session state: create/bind/expire happen under one
lock and listeners (chat, file relay, presence, transport cleanup) run after it is released. Every buffer is bounded:
per-recipient outbound window (16 in flight) + queue (1024), relay window per transfer (≤ 8 chunks / 512 KiB), inbound
lanes (256 messages, 16 streams per session). A recipient that cannot keep up is disconnected as `SLOW_CONSUMER` instead
of growing server memory or silently losing messages.

**Trust model.** Clients verify the server certificate (development CA) and host name. Passwords are checked against
salted PBKDF2-HMAC-SHA256 hashes (210 000 iterations). The sender of every message is the authenticated session, never a
payload field. Encryption is client↔server (the relay can read plaintext by design; no end-to-end claim).

# 2. Protocol specification

## 2.1 TLS control channel (TCP)

Frame = 4-byte big-endian length (1–65 536) + UTF-8 JSON `{type, request_id?, body}` (shared `TcpFrames`).

| Client → Server | Server → Client |
|---|---|
| `HELLO {protocol_version: 1}` | `HELLO_ACK {server_instance_id, udp_port, udp_available, heartbeat_interval_ms, session_timeout_ms, ...}` |
| `LOGIN {username, password}` | `LOGIN_OK {user_id, session_id, wire_session_id, udp_port, bind_key, key_material, heartbeat_interval_ms, session_timeout_ms, udp_bind_timeout_ms}` or `ERROR {code, message, retryable}` |
| `PING {}` / `LOGOUT {session_id}` | `PONG {server_time}` / `LOGOUT_OK {}` |

`key_material` (32 random bytes) seeds the UDP keys; `bind_key` (32 random bytes) proves possession when binding.

## 2.2 UDP datagram (version 1)

Every datagram is at most **1200 bytes**: a 29-byte header, the AES-GCM ciphertext and a 16-byte tag. The header is
authenticated as AAD.

| Offset | Bytes | Field |
|---:|---:|---|
| 0 | 1 | version = 1 |
| 1 | 1 | type: DATA = 1, ACK = 2, authenticated bootstrap (bind) = 4 |
| 2 | 1 | flags = 0 |
| 3 | 4 | opaque session identifier (wire session id) |
| 7 | 4 | stream ID (0 for ACK) |
| 11 | 8 | packet number — new for every datagram, including retransmissions (also the GCM nonce counter) |
| 19 | 8 | logical segment sequence — stable across retransmissions (0 for ACK) |
| 27 | 2 | plaintext length |

**DATA plaintext**: message-ID length (2) + message ID (1–128 bytes) + first sequence (8) + fragment index, fragment count,
total message bytes (4 each) + fragment bytes (≤ 1005). Large application messages are **segmented** into fragments and
reassembled per stream (at most 8 incomplete messages per stream).
**ACK plaintext**: receiver credit (4) + range count (4) + up to 71 inclusive ranges of 64-bit sequences (16 bytes each).

**Streams.** Stream 1 is the management stream (OPEN/CLOSE/RESET, 6-byte messages). The client opens odd IDs, the server
even IDs; up to 31 application streams per side, each with a purpose CONTROL, CHAT or FILE. Order is guaranteed per
stream only, so a retransmitting file stream does not block chat.

## 2.3 Application messages (JSON on CONTROL/CHAT streams)

```text
UDP_BIND        {session_id, nonce, proof}            (bootstrap packet, type 4)
UDP_BIND_OK     {session_id, user_id}
HEARTBEAT       {timestamp}
PRESENCE_UPDATE {revision, users[{user_id, display_name, status}]}   full snapshot
CHAT_SEND       {message_id, target, text}            target = {kind: GLOBAL} | {kind: DIRECT, user_id}
CHAT_DELIVER    {message_id, sender_id, target, text, server_time}
CHAT_RECEIPT    {message_id, recipient_id?, status, error?}
                status = ACCEPTED_BY_SERVER | DELIVERED_TO_RECIPIENT | FAILED
FILE_OFFER      {transfer_id, filename, size_bytes, chunk_size, sha256, sender_id?}  + top-level recipient_id
FILE_ACCEPT | FILE_REJECT{reason} | FILE_FINISH | FILE_COMPLETE{verified_sha256} | FILE_CANCEL{reason}
FILE_CHUNK      binary: version(1) | transfer-id length(2) | transfer id | chunk index(8) | offset(8) | raw data
```

Semantics: `ACCEPTED_BY_SERVER` = the server accepted the message and queued it for every recipient online at that moment;
`DELIVERED_TO_RECIPIENT` (direct only) = the recipient's agent acknowledged it; no read receipts. Recipients see chat under
the server-assigned delivery ID `sender:message_id`, so client IDs only need to be unique per client. `FILE_FINISH` is not
completion: the sender reaches COMPLETED only after the recipient verified size and SHA-256 and sent `FILE_COMPLETE`.

**Limits.** Message ≤ 64 KiB; chat text ≤ 4000 bytes; file ≤ 100 MiB; chunk data ≤ 65 381 bytes (agent default 32 KiB);
5 active transfers per user; 32 pending messages / 1 MiB pending payload per peer in the transport.

# 3. Security

| Mechanism | Implementation |
|---|---|
| Server authentication | TLS 1.3 (1.2 allowed), development CA from `scripts/gen-dev-certs`; client checks chain **and** SAN host name; no trust-all fallback |
| User authentication | Pre-created accounts, PBKDF2-HMAC-SHA256, 16-byte salt, 210 000 iterations; same error for unknown user/wrong password; rate limit per user and IP |
| UDP keys | Fresh 32-byte `key_material` per login over TLS → HKDF-SHA256 (bound to protocol version and session id) → separate AES-256 keys and 4-byte nonce prefixes per direction |
| Payload encryption | AES-256-GCM; nonce = direction prefix ‖ 64-bit packet number; header as AAD; tag verified before replay check; 256-packet replay window |
| Endpoint binding | `proof = HMAC-SHA256(bind_key, "streamcollab-bind-v1\n" + session_id + "\n" + nonce)`, single-use nonces; afterwards only the bound address is accepted |
| Local HTTP | Loopback only, random launcher token per agent, no secrets in URLs written to logs/reports |

# 4. Sequence diagrams

**Session lifecycle** (login, binding, heartbeat, expiry):

![Session sequence](img/session-sequence.png){width=74%}

**Lifecycle of a chat message** — transport ACK, server acceptance and recipient delivery are three different events:

![Chat sequence](img/chat-sequence.png){width=80%}

**Lifecycle of a file transfer** — chunks are relayed through a bounded window; completion requires recipient verification:

![File sequence](img/file-sequence.png){width=80%}

# 5. Reliability, flow control and congestion control

- **Reliability.** Every DATA fragment is acknowledged by range ACKs. RTO starts at 1 s, then smoothed RTT + 4 × deviation,
  clamped to 200 ms–5 s. A retransmission keeps its logical sequence and message ID but takes a **new packet number**
  (so GCM nonces never repeat and duplicates are suppressed by sequence). At most 10 retries per fragment, then the stream
  is reset and the session owner is told.
- **Flow control.** The receiver advertises an absolute credit (free event slots and reassembly slots); the sender keeps
  outstanding distinct fragments below it. The server's lanes hold one event slot until the handler finishes, so a slow
  relay propagates backpressure to the sending client.
- **Congestion control (Member 4).** One AIMD controller per authenticated session on both sides: 1200-byte unit, initial
  window 10 datagrams, slow start then additive increase, one halving per recovery epoch, minimum 2; token-bucket pacing at
  window / smoothed RTT with a 2-datagram burst. Discards are not losses; late ACKs of lost packets do not grow the window.

![Packet lifecycle in the transport](img/transport-packet.png){width=55%}

# 6. Testing and evidence

| Test | Scope | Result |
|---|---|---|
| `ServerTwentyUdpSessionsTest` (Member 2) | 20 real TLS + encrypted UDP sessions, real server | 20/20 logins; 380 global deliveries with 0 duplicates; 10 DMs, 0 misrouted, 10/10 delivered receipts; concurrent logout (2) + silent loss (2) cleaned up in ≈2.8 s, peers 20 → 16; reconnect with new sessions; slow receiver held at 64 queued + 16 in flight, then `SLOW_CONSUMER`, 18/18 others received all 300 messages |
| `ServerEncryptedChatTest` (Members 1/2/3/4) | Two Client Agents over the HTTP API and real UDP | Login, lost bind reply, DM + receipt, global chat, file transfer with SHA-256, reject/cancel/disconnect, chat while a file fragment is lost (AIMD loss callback) |
| Whole JUnit suite + checks | All modules | 78/78 JUnit methods (incl. 1000-pair duplicate race, deadline races, slow consumer), 20 transport/agent checks, 23 UI tests |
| `ServerTwentyClientsTest` | 20 TLS logins + routing with in-memory UDP | pass |
| Member 1 transport checks | Segmentation, ACK, retry scheduling, teardown, bound sessions | pass (`scripts/check-transport.sh`) |
| Member 3 stage tests | TLS supervisor, UDP crypto, chat service (638 assertions), HTTP bridge, agent | pass |
| Member 4 suite | File service, storage locks, AIMD, relay compatibility | pass; browser file E2E pending |
| Manual script run (Member 2) | `run-server.sh` + two `run-agent.sh` processes | alice ↔ bob: DM delivered, global received, clean logout on shutdown |

Full records: `docs/test-results/`. Limitations: the 20-session run is loopback in one JVM; LAN runs, the browser UI under
20 users and impaired-network runs (loss/delay/duplication/reordering with a fixed seed) are scheduled with Member 5.

# 7. Challenges and solutions

| Challenge | Solution |
|---|---|
| **Deadlock on the server UDP reader.** The two-agent test hung on 2-CPU machines: the single reader completed each bind inside `synchronized` and blocked on the peer-loop attach, pinning the virtual thread's carrier; with all carriers pinned, no UDP packet was processed and every session timed out. | Binds run on a per-peer worker (ordered, ≤ 8 pending) and wait outside the monitor; the reader never blocks. The same rule (no blocking inside `synchronized` or `computeIfAbsent`) fixed a stall in our 20-session test. |
| **Packet fragmentation.** Chat and file messages are larger than one 1200-byte datagram. | Messages are segmented into ≤ 1005-byte fragments with message ID, index and count; reassembly is bounded per stream; file chunks may therefore be larger than one datagram. |
| **Head-of-line blocking.** A lost file fragment must not delay chat. | Independent streams with their own sequences; scheduler alternates CONTROL/CHAT/FILE; server lanes per stream. Verified by dropping a file fragment while chatting. |
| **Retransmission vs. encryption.** Re-sending the same ciphertext would reuse a GCM nonce. | Every datagram gets a new packet number (the nonce counter) while the logical sequence stays the same; replay window rejects duplicates. |
| **Duplicate and racing receipts.** Concurrent retries were delivered twice; a receipt after the deadline was accepted; two senders with the same local ID collided (found in code review). | Atomic claim of (session, message_id); deadline checked when the receipt arrives; delivery IDs `sender:message_id`; exactly-once completion with `remove(key, value)`. |
| **Slow consumers.** A recipient that stops reading made queues grow or silently dropped global messages. | Bounded per-recipient window + queue; overflow disconnects that client (`SLOW_CONSUMER`); measured with 20 sessions. |
| **Lost bind reply / NAT rebinding.** | The client retries the identical bind; the server replays its cached reply; a fresh proof can move the endpoint. |
| **Teardown races.** Closing sockets before the peer loop stopped printed errors on Windows (Member 3). | Ordered shutdown: stop peer owners, then workers, then erase keys; closed ports reject offers under the lifecycle lock. |

# 8. Setup, demo and limitations

Setup and the demo walkthrough are in the root `README.md` (JDK 21, Maven; certificates, demo accounts, server, two
agents, browser). Known limitations:

- Single relay server, no persistence: accounts load at startup; sessions, chat history and transfers do not survive a
  restart; no transfer resume.
- The server decrypts traffic (client↔server encryption only); development CA, not a public PKI.
- AIMD is a baseline controller, not full TCP Reno/CUBIC; no throughput benchmark is claimed.
- Evidence so far is single-machine (loopback); a LAN run and impaired-network runs are pending.
