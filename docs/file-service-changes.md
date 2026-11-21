# Member 4 contribution inventory

Original integration base: `881a0372c7ca86f82d9013e71fe46d3204060005`.
This record describes the original module delivery. Current integration status is in
[the handoff](file-service-handoff.md) and [system acceptance](system-runbook.md).

## Original delivery

- Added the client.files package with offer/accept/reject/cancel, staging, chunk I/O,
  SHA-256 verification, snapshots, timeouts and cleanup.
- Added a ReliableTransport adapter with bounded sends, backpressure retry and stream ownership.
- Added typed FileFailure codes and distinctions between remote failures and user cancellation.
- Bounded virtual-thread tasks before submission and serialized disk/state work per transfer.
- Added SessionStorage with owner and root locks to coordinate threads and processes.
- Added the per-peer AimdController, pacing, recovery, late-ACK handling and reset.
- Added module tests and scripts/test-file-service.sh.

## Compatibility

The contribution reused the shared codecs and forwarded sender_id, and retained the existing
TLS/UDP session binding. Storage regression tests exercised parallel construction, a separate
JVM holding an owner lock, and abandoned-session cleanup after process termination.

## Subsequent integration

AgentFiles now routes FILE traffic and connects service lifecycle, HTTP upload/download and UI events.
The production congestion factory now selects CubicController. AIMD remains available for testing.
There is no transfer resume after reconnect. Environment-specific filesystem and LAN behavior should
be tested on the target demonstration machines.
