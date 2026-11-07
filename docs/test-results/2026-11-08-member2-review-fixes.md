# Member 2 — fixes for the server review (2026-11-08)

Source: review report "Member2_Bao_cao_loi_va_rui_ro_Server_StreamCollab" (items 01–06), applied on branch
`feature/member2-server` after merging the Member 2 work package into `main` (Members 1/3/5 code included).

## Item → change → regression test

| # | Review finding | Change | Regression test |
|---|---|---|---|
| 01 | Concurrent duplicate `CHAT_SEND` routed twice (check-then-act on `Dedup`) | `ChatRouter.Dedup.claim()` claims `(session, message_id)` atomically (PROCESSING → recorded receipt); only the winner routes; PROCESSING entries are never evicted; retryable failures release the claim | `ServerChatRouterTest.concurrentDuplicateSendsAreRoutedExactlyOnce` (1000 concurrent pairs, 8 threads → exactly one `CHAT_DELIVER` per ID) |
| 02 | Receipt after the deadline accepted if the sweep had not run | `onChatReceipt` checks `now - deadline >= 0` (monotonic) and fails with `TIMEOUT`; sweep uses the same boundary; completion stays exactly-once (`remove(key, value)`) | `receiptAfterDeadlineButBeforeSweepIsTimeout`, `receiptVersusSweepRaceHasSingleOutcome` (300 races), `missingReceiptTimesOutAndLateReceiptIsIgnored` (boundary `=`) |
| 03 | `message_id` scope: docs said "per client", pending map was global → second sender got `INVALID_REQUEST` | Option B: IDs unique per sending client; server delivers under `sender_user_id:message_id` and resolves receipts by that delivery ID; sender keeps its own ID; `:` reserved | `sameLocalIdFromTwoSendersDoesNotCollide`, `globalChatReachesEveryoneElse...` (delivery ID), integration test DM receipts |
| 04 | Global chat skipped a slow recipient but still answered `ACCEPTED_BY_SERVER` | Policy (proposed D14): `ACCEPTED_BY_SERVER` = accepted and queued for everyone online now. Deliveries use a bounded per-recipient reliable queue; overflow disconnects the recipient with `SLOW_CONSUMER`; no silent skip | `slowRecipientIsQueuedThenDisconnectedNeverSilentlySkipped`, `queuedMessagesAreDeliveredInOrderWhenRecipientCatchesUp`, `slowConsumerDisconnectFailsPendingDirectMessage` |
| 05 | Receipts/control bypassed `OutboundSender` bounds (`sendUnchecked`) | Chat receipts and `UDP_BIND_OK` now use the same bounded reliable gate; `sendUnchecked` is limited to file chunks (relay window) and file control (bounded per transfer) | `receiptsToASlowSenderAreBounded` (≤ window outstanding, sender disconnected on overflow) |
| 06 | File chunk size vs UDP payload budget | Confirmed with Member 1's code: messages are segmented (≤ 1005-byte fragments), so chunks may exceed one datagram. Server limits now derive from `ProtocolLimits` (chunk ≤ 65381 B, file ≤ 100 MiB, ≤ 5 transfers/peer, UDP payload ≤ 1200, control frame ≤ 64 KiB) and startup rejects larger values; relay window sized in bytes and messages (512 KiB, ≤ 8 chunks) to fit the transport's 32-message / 1 MiB per-peer budget | `relayWindowIsBoundedInBytesWhateverTheChunkSize`, `configDefaultsValidationAndRedaction`, `wireMappingRoundTripsThroughSharedCodec` |

Additional merge changes (D13 "one shared protocol implementation"):

- `WireMapping` now maps to/from the shared `AppMessage` (`MessageCodec`) and `FileChunkCodec`; every outbound
  shared type round-trips through `MessageCodec` in a test. Server-only types (`UDP_BIND`, `UDP_BIND_OK`, `LOGOUT`,
  `SESSION_ENDED`, `ERROR`) are listed as open shared-schema items in server.md section 5.
- `ControlFraming` is built on the shared `TcpFrames`.
- SHA-256 accepted in either case (shared codec rule) and compared case-insensitively.
- Config: new `outbound_queue_per_session`, `file_relay_window_bytes`, `file_relay_window_max_chunks`; removed
  `file_relay_window_chunks`. **Re-copy `config/server.example.properties` to `config/local-server.properties`**
  (an old local copy fails at startup with "unknown server setting").

## Run record

Status: PASS (with the limitation below)

- UTC timestamp: 2026-11-07T21:30Z (approx.)
- Commit: branch `feature/member2-server` (see `git log`)
- Environment: mock transport (in-memory) + real localhost TLS; no real UDP
- JDK / Maven / OS: OpenJDK 21.0.12, Ubuntu 24.04. **Maven not run** (no Maven Central access in that
  environment): sources compiled with `javac -Xlint:all`, Jackson 2.16.1 jars from a local cache, tests executed with
  a JUnit-API-compatible runner.
- Result: 53/53 server test methods passed; concurrency-sensitive classes repeated 5× without failure.
  Negative check: re-introducing the old non-atomic claim and the missing deadline check makes items 01 and 02 fail.
- Other members' checks on the merged tree (`ChatServiceSmokeTest`, `ClientConnectionSupervisorSmokeTest`,
  `ConnectionStateMachineSmokeTest`, `LoopbackHttpBridgeSmokeTest`, `MockAgentSmokeTest`, `UdpSessionCryptoSmokeTest`,
  `ApplicationWireCheck`, all `transport/*Check`) still pass. `LocalTlsHandshakeSmokeTest` needs a keystore argument and
  was not run.
- Smoke run: `ServerMain` with `server.example.properties` + `ControlProbe`: TLS 1.3, `HELLO_ACK`, `LOGIN_OK`,
  `LOGOUT_OK`, `AUTH_FAILED` for a wrong password.
- Limitation: does not prove UDP reliability, AES-GCM or end-to-end chat/file; needs the server `TransportAdapter` and the
  client login/bind implementation.
- Follow-up: run `bash scripts/test-member2-server.sh` (Maven) on a team machine and record the result here.
