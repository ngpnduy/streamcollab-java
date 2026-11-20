# Member 5 integration contract

Status: implemented integration contract. See the system runbook and dated test results for executed coverage.

## Shared semantics

| Topic | Rule | Owners |
|---|---|---|
| IDs and schema | `request_id` deduplicates one UI command; `message_id` identifies one logical chat message across retry; `transfer_id` identifies one file lifecycle; packet number and stream sequence never replace these IDs. Incoming chat includes `conversation_kind` (`GLOBAL`/`DIRECT`), `sender_id`, `message_id`, text and server order/timestamp. | 1, 2, 3, 5 |
| ACK and receipt | UDP ACK means transport receipt/admission only. `ACCEPTED_BY_SERVER` is a server application receipt. `DELIVERED_TO_RECIPIENT` requires a trusted receipt from the recipient agent. None means read by the user. | 1, 2, 3, 5 |
| Backpressure | Credit/window must reflect bounded downstream capacity. A slow recipient eventually stops new file admission; queues and delayed-packet storage have explicit limits. Overflow produces a defined retryable failure or terminal transfer failure, never unbounded memory. | 1, 2, 4 |
| Completion | Chat completes at server acceptance for global and recipient delivery for direct. File reaches 100% bytes before verification, and becomes `COMPLETED` only after the recipient verifies expected size and SHA-256 and publishes a trusted final result. | 2, 3, 4, 5 |

## UI state contract

Chat states shown to the user:

| Internal state | UI copy | Meaning |
|---|---|---|
| `PENDING` | Sending… | Local command is pending; no network claim. |
| `ACCEPTED_BY_SERVER` | Accepted by server | Server application accepted the logical message. |
| `DELIVERED_TO_RECIPIENT` | Delivered | Direct recipient agent acknowledged application delivery. |
| `FAILED` | Not sent — retry | Terminal failure with an actionable reason. |

File states shown to the user:

| State | Required UI evidence |
|---|---|
| `OFFERED` | Sender, recipient, safe filename, size; outgoing can Cancel; incoming can Accept/Decline. |
| `TRANSFERRING` | Direction-specific unique-byte progress; sender progress identifies the acknowledged boundary. |
| `VERIFYING` | 100% bytes may be visible, but no completion/download. |
| `COMPLETED` | Size and SHA-256 verified; download available only for received files. |
| `REJECTED`, `CANCELLED`, `FAILED` | One terminal reason; no progress regression or download; temporary data cleanup follows file contract. |

Late or duplicate events must not move a terminal state backward. UI must preserve one logical message/transfer across retry and resynchronization.

## Twenty-client functional scenario

Purpose: demonstrate functional concurrency on one machine, not LAN/WAN capacity.

Setup:

- One real server and 20 independent authenticated client sessions.
- Unique account/session identity for every client; separate runtime directory and local HTTP port where applicable.
- Headless clients are sufficient; do not open 20 browser windows.
- Record commit, JDK/OS, accounts fixture identifier and timeouts. Never record credentials or agent tokens.

Sequence and pass conditions:

1. Start 20 clients concurrently with a bounded launch rate. Pass when all reach `ONLINE` or each failure has a defined reason.
2. Client 01 sends one global message. Pass when the agreed recipient set receives it once, with no spoofed sender.
3. Clients 02–11 send direct messages to Clients 12–20 using a fixed mapping. Pass when only intended recipients receive each logical message once.
4. Disconnect Clients 05, 10, 15 and 20. Pass when remaining clients stay usable and presence/session cleanup matches the agreed timeout.
5. Reconnect with fresh sessions. Pass when stale sessions/events do not revive and the server requires no restart.

Collect counts for attempted/successful logins, logical sends, unique deliveries, duplicates, defined failures and clean shutdowns. Latency may be diagnostic; it is not a performance acceptance claim.

## Network simulator contract

The simulator applies to outbound and inbound UDP datagrams at a boundary agreed with Members 1 and 3. It must not decrypt, edit authenticated content, bypass endpoint binding or manufacture valid packets.

Configuration:

- loss probability;
- one-way added delay;
- duplication probability;
- bounded reordering window;
- random seed;
- maximum queued datagrams/bytes;
- selected direction and packet classes if the transport exposes safe metadata.

Start with a no-fault baseline, then one fault at a time, then the recorded combined scenario: 5% loss and 50 ms one-way delay plus explicitly chosen duplication/reordering. Preserve the actual fault trace when scheduling can make a seed insufficient for exact replay.

Pass evidence for the integrated scenario:

- chat continues while a file stream recovers;
- no duplicate application delivery;
- final received size and SHA-256 match the fixture manifest;
- delayed queues remain within configured bounds;
- simulator settings, seed/trace, commit and result are saved.

## Test and demo evidence

For every executed case, copy `docs/test-results/TEMPLATE.md` and record expected versus actual behavior. Keep screenshots to visible UI claims and sanitized logs to protocol/state transitions. Label evidence as preview, Java mock, localhost integration or LAN integration.

Demo order remains: session/presence, global/direct chat, concurrent file/chat, controlled recovery, disconnect/cancellation. Use three visible clients; use the separate runner for the 20-client target.

Member 5 explains what each scenario proves, how it resets, which data is simulated and which outcome was measured. A mock receipt, preview progress or generated download is never evidence of real transport or file integrity.

## Implementation gates

- Member 1 confirms the datagram injection interface, stream mapping and ACK/retry semantics.
- Member 2 supplies the 20 test identities and confirms routing/presence outcomes.
- Member 3 supplies incoming conversation metadata, trusted receipt events and runnable agent launch hooks.
- Member 4 freezes file lifecycle, chunk/payload calculation, progress, final verification and cleanup events.
- Member 5 then implements the runner/simulator adapters, executes the matrix and records evidence.

Until these gates are met, UI/mock tests may proceed, but T02, T05–T08 and the integrated demo remain `BLOCKED` or `NOT RUN`.

Status 2026-11-20: all gates were met by 2026-11-15. T02 and T05–T08 have executed evidence in `docs/test-results/` (see `docs/member5-manual-tests.md` for the case-by-case status). The network simulator adapter is `src/test/java/org/streamcollab/fixtures/ImpairedDatagramIo.java`.
