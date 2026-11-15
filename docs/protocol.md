# Application protocol baseline

Owner: Member 1; security review by Member 3; congestion review by Member 4.

Version 1 is implemented by the shared protocol and transport packages. Run `bash scripts/check-member1.sh` at the project root for the standalone checks. See the [stream lifecycle](diagrams/transport-stream.mmd) and [packet lifecycle](diagrams/transport-packet.mmd).

## Transport channels

- TCP with verified TLS: authentication, session setup and key material establishment.
- UDP: authenticated binding, heartbeat/presence, chat, file transfer, ACK and transport control.
- Local HTTP is specified separately in [local-http-api.md](local-http-api.md).

Application control messages use UTF-8 JSON with `snake_case` fields. File chunks carry binary data, not Base64. Binary integer fields use network byte order. TCP/TLS frames start with a four-byte big-endian positive length (1–65536), followed by exactly that many application bytes. Serialize writes per connection and flush at the handshake boundary. EOF in a frame aborts that connection. TLS authentication and handshake semantics belong to the session owner.

## UDP packet fields

| Field | Meaning |
|---|---|
| `version` | Protocol version; reject unsupported versions |
| `type` | Packet/control kind |
| `session_id` | Key/session context; untrusted until authentication succeeds |
| `stream_id` | Independent logical ordering context |
| `packet_number` | New value for every outgoing datagram, including retry |
| `stream_sequence` | Logical segment order, stable on retransmission |
| `payload_length` | Validated length |
| `flags` | Documented flags only |
| Encrypted payload and authentication tag | AES-GCM authenticated payload; header is authenticated data |

Maximum initial UDP payload is 1200 bytes including all custom header, metadata and authentication tag. Chunk size must be calculated from the final layout, not hardcoded to 1200 bytes of file data.

ACK processing tracks transport receipt, not application delivery. Receiver admission and all incomplete reassembly state are bounded. Retry uses a new packet number while retaining logical segment identity, so both crypto nonce uniqueness and logical duplicate suppression hold.

## Application message families


```text
CHAT_SEND       {message_id, target, text}
CHAT_DELIVER    {message_id, sender_id, target, text, server_time}
CHAT_RECEIPT    {message_id, recipient_id?, status, error?}
PRESENCE_UPDATE {revision, users}
HEARTBEAT      {timestamp}

target = {kind: GLOBAL} | {kind: DIRECT, user_id}
status = ACCEPTED_BY_SERVER | DELIVERED_TO_RECIPIENT | FAILED
```

Direct-message delivery requires an application receipt from the destination agent. Global chat exposes server acceptance only in the baseline. Neither status means the user has read the message. Presence updates are full snapshots with increasing revisions for the current server instance.
### 5.6 File service

```text
async offer_file(recipient_id, local_file_handle) -> TransferId
async accept_file(transfer_id, destination_handle)
async reject_file(transfer_id, reason)
async cancel_transfer(transfer_id)
get_transfer(transfer_id) -> TransferSnapshot

FILE_OFFER    {transfer_id, filename, size_bytes, chunk_size, sha256, sender_id?}
FILE_ACCEPT   {transfer_id}
FILE_REJECT   {transfer_id, reason}
FILE_CHUNK    {transfer_id, chunk_index, offset, data}
FILE_FINISH   {transfer_id}
FILE_COMPLETE {transfer_id, verified_sha256}
FILE_CANCEL   {transfer_id, reason}
```

The offer is addressed to a recipient in its routing envelope. The server stores the authorized sender/recipient association for the transfer and validates subsequent messages against it. Clients cannot redirect an existing transfer by changing a payload field.

```text
TransferSnapshot = {
    transfer_id,
    direction: SEND | RECEIVE,
    state: OFFERED | ACCEPTED | TRANSFERRING | VERIFYING
         | COMPLETED | FAILED | CANCELLED | REJECTED,
    total_bytes,
    transferred_bytes,
    error?
}
```

Sender progress counts unique file bytes acknowledged by the server; receiver progress counts unique bytes written locally. The UI labels these stages accordingly. `FILE_FINISH` is not completion. Only successful recipient verification followed by `FILE_COMPLETE` permits sender state `COMPLETED`.

Validate offsets, chunk lengths, total size, and transfer identity. Do not trust filenames as paths. Zero-byte files complete through metadata, finish, and checksum verification without requiring a data chunk. Terminal state transitions are idempotent; a completed transfer is not retroactively cancelled. Late or duplicate control messages must have defined behavior.

## Ordering and receipts

Chat order is per stream; there is no total global order across all streams. `CHAT_RECEIPT: ACCEPTED_BY_SERVER` is an application decision by the server, distinct from UDP ACK. A direct recipient agent acknowledges delivery at the application layer. The server verifies that receipts come from the actual recipient before forwarding them to the sender. No read receipt is claimed.

The binding exchange and heartbeats must not depend on a blocked file stream. Presence snapshots carry increasing revisions scoped to a server instance; clients reset revision state on a new server/session context.

## Receiver credit (current transport implementation)

The ACK credit field is an absolute session-wide window measured in logical DATA fragments. The receiver advertises the smaller of free application event slots and free reassembly fragment slots across open streams. An unused assembly slot contributes the maximum fragment count of one message. An existing assembly contributes its missing fragments. Stream admission and ordering checks still apply. One event slot supports a conservative window of one fragment even for a multi-fragment message.

A newly bound sender may dispatch one bootstrap fragment. After each authenticated ACK, only a newer ACK packet number can replace the window, while ranges from an older ACK can still confirm DATA. New DATA requires fewer outstanding distinct fragments than the advertised window. Successful admission to the outbound queue reserves a slot until the logical fragment is acknowledged or its operation is discarded. A retry uses its existing reservation and still obeys the congestion/pacing budget. ACK-only traffic can advertise credit even when the DATA window is zero.

The peer loop recomputes credit after transferring completed messages to the bounded event queue. A change requests an ACK. Receipt ranges and positive windows are refreshed at one-second intervals to recover from a lost final or reopening ACK, subject to the ACK dispatch rate limit. These thresholds are implementation defaults. On the server, `consumeStreams` holds one event slot until its handler finishes. Other streams can consume their own events while a file handler waits for relay capacity.

## Version 1 wire layout

All binary fields use big-endian order. The 29-byte UDP header contains the following fields at zero-based offsets.

| Offset | Bytes | Field |
|---|---:|---|
| 0 | 1 | Version = 1 |
| 1 | 1 | DATA = 1, ACK = 2. Type 4 is authenticated session bootstrap. Type 3 is reserved. |
| 2 | 1 | Flags = 0 |
| 3 | 4 | Opaque session identifier |
| 7 | 4 | Positive DATA stream ID, zero for ACK |
| 11 | 8 | Nonnegative unique packet number per direction |
| 19 | 8 | Nonnegative logical segment sequence, zero for ACK |
| 27 | 2 | Unsigned plaintext length |

The wire size must equal 29 + plaintext length + 16 and fit in 1200 bytes. Supply the serialized header as authenticated data to the session sealer/opener. The receiver looks up a verified (source, session ID) pair before invoking the opener. Returning plaintext means authentication and replay admission both succeeded. Version or layout mismatch drops the datagram.

DATA plaintext starts with a two-byte UTF-8 message ID length, 1–128 ID bytes, eight-byte first sequence, then three four-byte fields (fragment index, fragment count, total message bytes). All remaining bytes belong to that fragment. The stream sequence equals first sequence plus fragment index. The fixed fragment capacity is 1005 bytes. Empty messages use one empty fragment. At most eight messages await reassembly per stream, with one slot reserved for a missing head. Counters never wrap into valid new IDs.

ACK plaintext contains four-byte receiver credit, four-byte range count, then 16 bytes per range (inclusive start and end as 64-bit integers), sorted and disjoint. At most 71 ranges fit. For example, `00000001 00000000` advertises one fragment with no ranges. Changing the final word to `00000001` without appending a range makes the frame invalid.

## Stream and packet lifecycle

After endpoint verification, both sides call `UdpTranport.bindPeer` with the same session ID and opposite client/server roles. Publish its returned route only for the verified endpoint. A bound peer starts with a bidirectional management stream numbered 1. The client allocates odd application IDs from 3, the server even IDs from 2. Up to 31 active application streams per initiator share the session. The opener and responder can both send on each application stream. Each direction has its own sequence starting at zero.

A management message is one reliable DATA fragment on stream 1. Its six bytes are opcode (OPEN=1, CLOSE=2, RESET=3), stream ID (four bytes), and purpose (CONTROL=1, CHAT=2, FILE=3 for OPEN, otherwise zero). The peer applies operations in management sequence order. It withholds ACK for an early operation and re-ACKs a previously applied operation when retried. OPEN completes after remote admission. Management operations have a bounded 30-second deadline, use the DATA congestion budget and can proceed at zero application credit. Failure of the ordered management stream tears down the local session.

Close cancels outstanding sends on that stream. Await their receipts before closing if successful delivery is required. Remote close/reset drains contiguous completed messages into the event queue before the close event. It discards incomplete assemblies. Failed DATA writes, deadline expiry or retry exhaustion initiate RESET. Late DATA on a removed stream is dropped. Session owners detach old routes and security keys on disconnect or replacement.

DATA admission is capped at 32 pending messages, 1 MiB pending payload and 1024 scheduled fragments per peer. Each scheduler cycle offers CONTROL, CHAT, CONTROL, CHAT, FILE. ACK-only packets have a separate 20 ms rate limit and elicit no ACK. Packet numbers change on retry. A logical fragment keeps its original sequence, message ID and window reservation. At most ten retries are scheduled per fragment.

## Timing and congestion callbacks

A peer begins with a one-second RTO. Each ACK snapshot samples the newest newly acknowledged in-flight DATA packet with a positive elapsed time. RTT starts at the sample with deviation half the sample. Later updates weight new RTT by 1/8 and absolute deviation by 1/4. The timer clamps smoothed RTT plus four deviations to 200 ms–5 s. An early ACK retains its receive time until the write result arrives.

Supply one `TransportFeedback` per bound peer. The transport polls its byte budget with monotonic time and the current in-flight wire bytes. Return zero until the next pacing opportunity. DATA includes management and retry traffic. A successful DATA write reports `sent`. Timeout reports `lost` once. Late ACKs identify a previously lost packet. `discarded` releases other outstanding transmissions removed by completion or cancellation. `pathReset` clears session accounting. ACK-only bytes are excluded.

## Application and file encoding

Use `MessageCodec` for the strict UTF-8 JSON envelope. An initial FILE_OFFER carries a required top-level `recipient_id`. The session owner verifies the route and subsequent transfer association. Control/chat streams deliver JSON. FILE streams deliver binary chunks. MessageReceived includes the negotiated purpose.

The binary FILE_CHUNK envelope contains version 1 (one byte), UTF-8 transfer ID length (two bytes), transfer ID (1–128 bytes), nonnegative chunk index and absolute byte offset (eight bytes each), followed by raw file data. The enclosing reassembled message supplies its length. Maximum chunk data is 65381 bytes and maximum file size is 100 MiB. File owners validate offsets against the negotiated offer and perform filesystem and hash checks.

## Verification and integration boundaries

`ApplicationWireCheck` exercises the application families, binary boundary, and consecutive/truncated TLS frames. `BoundSessionCheck` uses two real loopback UDP endpoints and isolated security/controller fixtures. It withholds the first file fragment, admits later fragments, delivers chat, releases the file, verifies recovered bytes, and checks CLOSE and timeout RESET. `UdpAckOnlyCheck` covers slow consumption and lost credit updates. See the remaining checks in the same runner for duplicate suppression, ACK races and retry cleanup.

For socket-free client/server service tests, construct the test fixture `new MockTransportPair("alice", "server")` and inject `client()` or `server()` as a `ReliableTransport`. Each endpoint has a bounded receive queue. Use the UDP checks for retransmission and wire behavior.

`ServerEncryptedChatTest` runs the team server, TLS login, authenticated UDP bind, direct and global chat, and recipient receipts. The file relay test holds one encrypted fragment while a chat arrives, then allows retry and verifies the recovered bytes. FILE streams carry JSON controls or a binary chunk beginning with version byte 1. Both endpoints accept a per-peer `TransportFeedback` factory for the congestion controller and a `DatagramIo.Factory` for testing loss on the wire.

## Server control channel and UDP binding (Member 2)

The TLS control channel uses the same framing as `TcpFrames` (unsigned 32-bit big-endian length, 1–65536 bytes, UTF-8 JSON). Its HELLO/LOGIN/PING/LOGOUT exchange, the `bind_key`/`key_material` issued in `LOGIN_OK`, and the HMAC endpoint-binding proof are specified in [server.md](server.md) sections 2–3. The server-side mapping between `MessageCodec`/`FileChunkCodec` and the server's message records is `org.streamcollab.server.app.WireMapping` ([server.md](server.md) section 5).

## Member 3 delivery metadata integration (2026-11-07)

`CHAT_DELIVER.body.target` is now required by MessageCodec. GLOBAL has only kind;
DIRECT has kind and the intended recipient's user_id. `server_time` on the wire
is a nonnegative epoch-millisecond integer. HTTP renders it as an ISO timestamp.
This is a shared schema extension for Members 1/2 to review when integrating
server routing; older deliveries without target are rejected by the new codec.
It does not change the packet layout or fabricate a LOGIN_OK/binding schema.
See [Client Agent handoff](member3-stage6-client-agent.md) for the provider seam,
receipt boundary, heartbeat defaults and exact HTTP/UI payloads.


## Congestion control

ServerSessionProvider and ReliableUdpAdapter create one CubicController per authenticated session.
All control/chat/file DATA and retries share its wire-byte budget. ACK-only traffic follows its own
rate-limited path. The retained AimdController is available to focused comparison tests.

CUBIC uses C=0.4, beta=0.7, a cubic window target, Reno-friendly growth and fast convergence.
The initial window is ten 1200-byte datagrams. Reno slow start is used. A retransmission timeout
restarts at one datagram, with a reduced slow-start threshold. Only fresh ACKs grow the window;
late ACKs for lost packets do not grow it. Application-limited time is excluded from epoch growth.
A token bucket limits bursts to two datagrams and refills at window / smoothed RTT.
This custom UDP implementation has no ECN field or TCP fast retransmit. It maps transport timer
expiry to the timeout callback. The algorithm follows the applicable window rules in
[RFC 9438](https://www.rfc-editor.org/rfc/rfc9438.html).

Send-worker results wake the peer loop. A nonempty send queue is checked at 1 ms intervals for
pacing opportunities; idle loops retain the 20 ms timer interval. Budgets still apply to every DATA write.

## Stream closure and final acknowledgements

A received CLOSE can overtake the ACK for the last application message on the reverse path.
The receiver defers CLOSE while that stream has pending sends. RESET still aborts the stream.
ACK ranges continue to refresh after the last stream closes so the final sender can recover a lost ACK.
The normal send deadline bounds this wait. RemoteCloseAckRaceTest reproduces the ordering with
real UDP sockets and deliberately held ACKs.

## System fault testing

SystemAcceptanceTest uses real TLS login, encrypted UDP, HTTP upload/download and disk-backed file storage.
It verifies empty and chunk-boundary files, a streamed 100 MiB baseline, and separate loss/delay/duplicate/reorder
profiles followed by a combined seeded profile. See tools/network_simulator/README.md for parameters.
ServerEncryptedChatTest additionally holds one file fragment until chat arrives, then checks byte recovery.
CubicControllerTest checks pacing, recovery epochs, application-limited behavior and window growth.
