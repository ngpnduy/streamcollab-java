# System acceptance — 2026-11-15

## Environment and scope

- macOS, Apple Silicon; Eclipse Temurin JDK 21.0.13; Maven; Node.js; Google Chrome.
- Branch: `codex/assignment-completion`, based on merge commit `055bc8a56289fbaf51b6b3461ff7d361cc5705e5`, plus the completion changes in the working tree.
- Base seed: `20261115`. Tests use temporary accounts/certificates and OS-assigned ports.
- Automated integration tests use real loopback HTTP, TLS and encrypted UDP sockets in one JVM. A separate browser run starts one server and two agents as separate processes.
- This record supersedes earlier missing-integration notes for the scenarios below. Older dated records remain historical evidence.

## Results

| Check | Result |
|---|---|
| JUnit suite, including system acceptance | 84 tests; 0 failures, errors or skipped tests |
| JavaScript UI and runner tests | 23 tests passed |
| Member 1 transport checks | 14 standalone checks passed |
| Member 3 Stage 2 | 27 lifecycle, 43 supervisor and 3 real TLS checks passed |
| Member 3 Stage 3 | 47 encryption/replay checks passed |
| Member 3 Stage 4 | 638 chat service checks passed |
| Member 3 Stage 5 | 46 HTTP and 19 mock checks passed |
| Member 3 Stage 6 | 5 teardown and 41 Agent integration checks passed; bindings cleaned up |
| Real file transfer | 0, 32767, 32768, 32769 and 104857600 bytes passed byte comparison and SHA-256 verification |
| Fault profiles | Loss, delay, duplication, reordering and combined faults passed with concurrent direct chat |
| Twenty sessions | 20 successful logins, 380 unique global deliveries and 10 recipient-only direct deliveries with receipts |
| Disconnect/reconnect | Four accounts disconnected and rejoined with new session IDs; other sessions remained usable |
| Slow consumer | Per-recipient queue stayed within 64 queued + 16 in flight; the slow session was removed and other clients received all 300 messages |
| Browser with separate processes | Login, direct chat, upload, accept, verified download, reject, cancel and logout passed |

The large file was generated and streamed from disk through HTTP and UDP, then downloaded to disk and compared. Its SHA-256 was:

```text
72b451a5144ddb5aabb601107a7beb78369ad1319cf1a39209ddf6b50cf910f4
```

The browser test used a clean temporary source checkout, followed the README startup commands and transferred a 32769-byte binary file. Download SHA-256:

```text
346e2310c7233f7723048e8289ba7a299d635ded9723dfea5248773f5b7684b8
```

![Browser chat and verified file download](img/2026-11-15-browser-file.png)

## Reproduction

Select JDK 21 in `JAVA_HOME` and `PATH`, then run from the repository root:

```sh
mvn test
bash scripts/check-member1.sh
bash scripts/test-member3-stage2.sh
bash scripts/test-member3-stage3.sh
bash scripts/test-member3-stage4.sh
bash scripts/test-member3-stage5.sh
bash scripts/test-member3-stage6.sh
node --test src/test/js/*.test.js
node scripts/run-member5-system-check.cjs --clients 20 --seed 20261115 --execute true
```

For this recorded run, the runner executed the four system test methods first. The remaining 80 JUnit tests ran with:

```sh
mvn -o -q -Dtest='*,!SystemAcceptanceTest,!ServerEncryptedChatTest,!ServerTwentyUdpSessionsTest' test
```

Offline mode was used because dependencies were already cached. New installations should omit `-o`.
The successful system bundle is locally stored in `runtime/final-acceptance-v2/` (Git-ignored). Future runner invocations create new timestamped bundles containing environment metadata, result, Maven log and generated evidence.
Follow the README two-agent setup to repeat the browser actions; browser automation is not part of `mvn test`.

## Changes validated

- Production peers use CUBIC with per-peer pacing, timeout recovery and application-limited epoch handling. AIMD remains available for comparison tests.
- A remote CLOSE cannot discard a pending terminal message before its ACK. Periodic ACK refresh also works after the final stream closes or receiver credit reaches zero.
- Send-worker completion wakes the peer loop; queued traffic checks pacing every millisecond instead of waiting for the idle 20 ms poll. The final system acceptance test completed in approximately 148 seconds on this machine.
- The system runner executes actual tests when requested; preparation alone remains `PREPARED_NOT_RUN`.
- A bounded seeded datagram fixture introduces faults on the actual encrypted UDP path, preserving endpoint addresses and replay protection.

Initial attempts exposed an HTTP test-client upgrade mismatch and slow paced dispatch for the large file. The HTTP test client now explicitly uses HTTP/1.1; the transport wakeup/polling changes address dispatch delay. The initial interrupted large-file run is not counted as a pass. Results above come from the subsequent completed run.

## Limits

This is functional acceptance on loopback, not a LAN throughput benchmark. It does not establish Windows/Linux behavior, multi-machine capacity or Internet deployment readiness. The seed determines fault decisions per datagram stream, but thread and OS scheduling can change packet counts. The client's first raw bootstrap datagram bypasses the outgoing fixture; the server's response and subsequent encrypted traffic are covered. No test claims TCP wire compatibility or ECN support for the custom UDP CUBIC implementation.

## Generated fault-suite evidence


Java 21.0.13, Mac OS X, seed 20261115

Real loopback HTTP/TLS/UDP with CUBIC and disk-backed file service.

- baseline size=0 SHA-256=e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855 PASS
- baseline size=32767 SHA-256=cf61fe23f0d1bb9c34cfd0b039614f9c1825ecb579cd56b5ed855092579726ce PASS
- baseline size=32768 SHA-256=abdab64ed1d8b433274cd486eb8acafd62d9119b8717f7ce8bcc9ed4d3688629 PASS
- baseline size=32769 SHA-256=293a95e3a927f34aee3df353cf257be98915bc7526a95e557e24ee198e3ccd08 PASS
- baseline size=104857600 SHA-256=72b451a5144ddb5aabb601107a7beb78369ad1319cf1a39209ddf6b50cf910f4 PASS (streamed HTTP upload/download and disk comparison)
  - profile=Profile[loss=0.0, delayMs=0, duplicate=0.0, reorder=0.0, seed=20261115], sent=224310, dropped=0, duplicates=0, reordered=0, peak_queue=5
- loss size=65537 SHA-256=5f65d0cebc3c012a87ade6f986221a79309eee1174a72766d2babf1ad3e0f2de PASS
  - profile=Profile[loss=0.05, delayMs=0, duplicate=0.0, reorder=0.0, seed=20261215], sent=287, dropped=18, duplicates=0, reordered=0, peak_queue=3
- delay size=65537 SHA-256=5f65d0cebc3c012a87ade6f986221a79309eee1174a72766d2babf1ad3e0f2de PASS
  - profile=Profile[loss=0.0, delayMs=50, duplicate=0.0, reorder=0.0, seed=20261315], sent=283, dropped=0, duplicates=0, reordered=0, peak_queue=12
- duplicate size=65537 SHA-256=5f65d0cebc3c012a87ade6f986221a79309eee1174a72766d2babf1ad3e0f2de PASS
  - profile=Profile[loss=0.0, delayMs=0, duplicate=0.03, reorder=0.0, seed=20261415], sent=224, dropped=0, duplicates=5, reordered=0, peak_queue=4
- reorder size=65537 SHA-256=5f65d0cebc3c012a87ade6f986221a79309eee1174a72766d2babf1ad3e0f2de PASS
  - profile=Profile[loss=0.0, delayMs=0, duplicate=0.0, reorder=0.05, seed=20261515], sent=229, dropped=0, duplicates=0, reordered=15, peak_queue=3
- combined size=65537 SHA-256=5f65d0cebc3c012a87ade6f986221a79309eee1174a72766d2babf1ad3e0f2de PASS
  - profile=Profile[loss=0.05, delayMs=50, duplicate=0.02, reorder=0.03, seed=20261615], sent=416, dropped=20, duplicates=12, reordered=9, peak_queue=6
