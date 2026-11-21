# Member 4 implementation handoff

Member 4 provides standalone session-scoped modules with module and in-memory relay
compatibility tests. AgentFiles connects these modules to the production Agent dispatcher and HTTP bridge.
The packaged browser UI uses authenticated upload/download and file lifecycle endpoints.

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
A persistent `.streamcollab-root.lock` coordinates publication, abandoned-directory reaping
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
HASH_MISMATCH maps to CHECKSUM_MISMATCH for the shared UI contract. Terminal sends
close the stream even if encoding or transport fails. If FILE_COMPLETE delivery fails,
the receiver retains its verified download; the sender cannot claim completion.

Filename validation uses the server's 255-byte UTF-8 limit and rejects control
characters and malformed Unicode. File paths remain generated by the agent.

## Congestion integration

Production client/server factories now create a CubicController per authenticated peer.
AimdController remains available for focused tests. The controller receives serialized sent,
acknowledged, lost, timedOut, discarded and pathReset callbacks from the transport.
The transport owns packet identity, unique wire-byte accounting and retry scheduling.
See docs/protocol.md for the implemented CUBIC and pacing rules.

## Integrated application path

1. AgentFiles uses the existing forwarded FILE_OFFER sender_id and validates the current server
   session, recipient and stream in the dispatcher. No shared-schema change is needed.
2. The dispatcher routes binary FILE chunks before the agent's JSON decoder. Preserve per-transfer
   event order and reject wrong session/stream/routing identities at the dispatcher.
3. AgentFiles supplies streaming upload staging with a 10-minute unused-upload TTL.
   The HTTP bridge exposes lifecycle actions, snapshot events and verified downloads.
4. SystemAcceptanceTest exercises encrypted UDP with the production server, loss/reordering,
   HTTP file transfer and chat, using the production congestion algorithm. The in-memory relay test now obtains
   sender_id from the decoded wire message and verifies the recipient. It exercises
   FileRelay/WireMapping but is not encrypted network or browser E2E.

## Verification

With JDK 21 and Maven:

```sh
bash scripts/test-file-service.sh
mvn test
```

The module suite is split by responsibility: FileServiceTest, AimdControllerTest,
SessionStorageTest, SessionStorageConcurrencyTest, BoundedFileTasksTest,
ReliableFilePortTest and FileRelayCompatibilityTest.
See [the recorded run](test-results/2026-11-10-file-service.md) for the exact commands,
results, test boundaries and missing production integration coverage. See
[the change inventory](file-service-changes.md) for the contribution scope relative to the Git base.
