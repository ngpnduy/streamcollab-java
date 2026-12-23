# File transfer

[Sequence diagram](report-latex/diagrams/file-sequence.mmd) · [HTTP routes](local-http-api.md#file-transfer) · [Wire format](protocol.md#application-and-file-encoding)

1. **Stage.** The browser streams bytes to `POST /api/uploads`. The agent stores
   the file in its session directory and returns an opaque upload ID. The file
   name is metadata. The browser never chooses a path on the agent.
2. **Offer.** `POST /api/transfers` associates the upload with a recipient. The
   sender includes size, chunk size and SHA-256 in `FILE_OFFER`. The relay checks
   the sender, recipient and transfer ID. The recipient can accept or decline.
3. **Relay.** After acceptance, the sender streams indexed binary chunks. The
   relay checks offsets and lengths, then forwards through a bounded window.
   Transport fragmentation is independent of application chunk boundaries.
4. **Verify.** After `FILE_FINISH`, the receiver verifies length and SHA-256 before
   making a download available and responding with `FILE_COMPLETE`. An empty
   file takes the same path without data chunks.

Sender progress counts unique bytes acknowledged by the relay. Receiver
progress counts unique bytes written locally. A full progress bar alone cannot
confirm verification.

## Storage ownership

Each agent holds a file lock on its session marker. A new session scans for
abandoned directories under a shared root lock. It skips leases held by the
same JVM before opening their marker files. On POSIX systems, closing a second
descriptor for a marker can release the process lock and let another agent
delete a live transfer. `SessionStorageConcurrencyTest` covers this sequence
with a separate JVM.

## Limits and failure handling

- Each file is limited to 100 MiB. The agent stages up to five uploads per session.
- Declining, cancelling, losing a session or failing verification ends the transfer.
  Start a new offer to retry. Partial transfers cannot resume.
- Agent-managed files are temporary. Save a verified download before signing out.
  The browser's saved copy remains on disk.

Run `bash scripts/test-file-service.sh` for local storage and relay checks.
`SystemAcceptanceTest` covers real HTTP upload and download with encrypted UDP
between the agents and relay.
