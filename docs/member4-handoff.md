# Member 4 implementation handoff

Member 4 provides standalone session-scoped modules with module and in-memory relay
compatibility tests. This is a handoff for integration, **not completion of stages 1–4
in the production system**. Browser upload/download and production agent wiring remain disabled.

## Interfaces

- `FileService(user, storageRoot, FilePort)` owns staging, state, bounded chunk I/O,
  SHA-256 verification, timeout and cleanup. Call `close()` on logout/session loss.
- `offer(recipient, source)`, `accept`, `reject`, `cancel` return completion stages.
  Offer copies a stable local snapshot before advertising its hash. A successful
  operation is not a recipient completion receipt; inspect `snapshot`/`snapshots`.
- Decode authenticated server offers and call `incomingOffer(body.senderId(), body)`;
  the latest shared schema and WireMapping preserve sender_id. Never substitute an
  identity supplied by the browser. Route binary payloads to `incomingChunk` and
  other file controls to `incomingControl(id, message)`.
  Preserve incoming order in a bounded per-transfer dispatch lane. Disk operations
  must not run on the transport peer loop. Do not wait for the entire sender job
  before dispatching subsequent incoming controls (cancel/complete).
- `drainEvents()` returns a bounded queue of immutable snapshots (500 retained).
  The HTTP bridge owns external JSON naming, journal revisions and resynchronization.
- `download(id)` exposes an internal path only for verified received files. The HTTP
  adapter must stream its bytes without returning that path to the browser.
- `ReliableFilePort` allocates one FILE stream per transfer and retries transport
  BACKPRESSURE with the same logical message ID, within 55 seconds. Bind inbound
  streams using `bind(id, streamId)` before responding. It never calls `receive()`.

## Defaults and guarantees

32 KiB chunks; 100 MiB maximum file; five active transfers; 1 GiB retained storage
reservation; 500 transfer snapshots per session. At the snapshot limit, start a new
session rather than silently forgetting IDs. Progress counts unique bytes only.
An offer expires after 120 seconds; an active transfer after 60 seconds without
progress. Empty files use finish/hash without a chunk. Completion requires matching
recipient SHA-256, not transport ACK or 100% progress.

Completed receive files are retained until session close. Failed/cancelled/rejected
transfers release temporary files. A marked session directory is protected by a file
lock; a later service reaps abandoned marked directories and skips live sessions.
A persistent `.member4-root.lock` coordinates publication, abandoned-directory reaping
and close across processes; striped JVM monitors prevent overlapping root locks between
threads. Never delete that guard while any agent can use the root. A marker is only
published while holding the guard, and its owner lock is acquired before releasing it.
New directory names include the owner PID. When an exited owner's marker is still
locked, startup retries within a two-second budget shared by the scan. Cleanup
requires acquiring the marker lock, including for legacy directory names. A marker
that stays busy is eligible for another scan at the next startup.
Unmarked directories are untouched. No resume is supported.

Terminal states are immutable. A cancellation after completion cannot delete a
verified file. Failure notifications are best effort; local cleanup does not depend
on an online peer. I/O cleanup failure is surfaced as `CLEANUP_FAILED` and retried by
session cleanup. Each transfer serializes its own disk work and state; staging,
chunk I/O and hashing no longer hold a service-wide lock. The admission lock only
protects registration and limits; snapshot notifications have a separate short lock.
Operations on the same transfer may wait for its disk work. This is not a benchmark.

Before submitting a virtual thread, `BoundedFileTasks` admits at most 32 operations;
a separate pool admits five best-effort failure notifications. Overflow returns a
typed BACKPRESSURE failure, without creating another task. The dispatcher must also
bound its own inbound work before invoking synchronous `incomingOffer`/`incomingChunk`.
`ReliableFilePort` bounds pending sends to 32 and prevents retries/reopening after close.

`FileFailure` provides a `Code` enum and `retryable()` (true for admission BACKPRESSURE).
Snapshot `errorCode` is a code name, not an arbitrary rejection explanation. Nullable
snapshot fields are documented on the record. Known FILE_CANCEL/FILE_REJECT machine
errors become FAILED; explicit CANCELLED or free-text cancel reasons remain CANCELLED.
HASH_MISMATCH maps to CHECKSUM_MISMATCH for the proposed UI contract. Terminal sends
close the stream even if encoding or transport fails. If FILE_COMPLETE delivery fails,
the receiver retains its verified download; the sender cannot claim completion.

Filename validation uses the server's 255-byte UTF-8 limit and rejects control
characters and malformed Unicode. File paths remain generated by the agent.

## Congestion handoff to Member 1

Construct `new AimdController(TimeUnit.MILLISECONDS.toNanos(config.initialRttMs()))`
for **each authenticated peer**, and pass it as `TransportFeedback` to `bindPeer`.
The latest `ServerSessionProvider` and `ReliableUdpAdapter` constructors accept a
`Function<String, TransportFeedback>` for this purpose. Their production defaults create a fresh
AimdController for each authenticated session on both client and server. The initial
RTT comes from TransportConfig.defaultConfig() (500 ms). All streams to that peer
share the controller. Custom factories remain available for tests.
Callbacks must remain serialized on the peer loop. Transport owns packet identity,
exactly-once ACK/loss transition reporting and in-flight accounting.

Controller defaults: 1200-byte datagram unit, initial window 10 datagrams, minimum
two, slow start followed by additive increase, one halving per recovery epoch.
Token-bucket pacing allows two datagrams of burst and refills at window / smoothed
RTT. Late ACKs of lost packets do not increase the window. Discard is not congestion
loss. Path reset restores initial parameters. ACK-only traffic remains independent.
The existing peer loop polls every 20 ms; verify its pacing granularity under actual
load before making throughput claims. This is baseline AIMD, not full TCP Reno.

## Required integration work (Members 1/2/3/5)

1. Use the existing forwarded FILE_OFFER sender_id and validate the current server
   session, recipient and stream in the dispatcher. No shared-schema change is needed.
2. Route binary FILE chunks before the agent's JSON decoder. Preserve per-transfer
   event order and reject wrong session/stream/routing identities at the dispatcher.
3. Connect service lifecycle and snapshot events to the HTTP bridge/UI. Implement
   streaming upload/download separately from its current 16 KiB JSON reader.
   An upload-id staging API and its 10-minute unused-upload TTL belong to this step;
   `offer(Path)` currently stages and offers in one operation.
4. Exercise encrypted UDP with the production server, loss/reordering, chat during
   file retry, and actual transport feedback. The in-memory relay test now obtains
   sender_id from the decoded wire message and verifies the recipient. It exercises
   FileRelay/WireMapping but is not encrypted network or browser E2E.

## Verification

With JDK 21 and Maven:

```sh
bash scripts/test-member4.sh
mvn test
```

The module suite is split by responsibility: FileServiceTest, AimdControllerTest,
SessionStorageTest, SessionStorageConcurrencyTest, BoundedFileTasksTest,
ReliableFilePortTest and FileRelayCompatibilityTest.
See [the recorded run](test-results/2026-11-10-member4.md) for the exact commands,
results, test boundaries and missing production integration coverage. See
[the change inventory](member4-changes.vi.md) for the contribution scope relative to the Git base.
