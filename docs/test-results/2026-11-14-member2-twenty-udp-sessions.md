# Member 2 — twenty real UDP sessions (2026-11-14)

Status: **PASS** (localhost integration, single JVM; see limitations)

Acceptance criterion (team plan): *"Có kết quả 20 phiên gửi tin và ngắt kết nối đồng thời."* — results of 20
sessions sending messages and disconnecting at the same time, with direct chat reaching only its recipient,
global chat reaching every online user, logout/timeout cleaning up sessions, and a slow receiver not growing
server queues without bound.

## What ran

`src/test/java/org/streamcollab/integration/ServerTwentyUdpSessionsTest.java` — the real stack end to end:
TLS 1.3 login (`ControlServer`), HMAC UDP binding, AES-GCM authenticated datagrams (`UdpSessionCrypto`), Member 1's
reliable UDP transport with per-session AIMD, the server's `ReliableUdpAdapter`, and Member 3's client
`ServerSessionProvider`. Each of the 20 clients has its own TLS connection, its own UDP socket, sends a heartbeat
every 500 ms and acknowledges direct messages like the Client Agent. The scenario follows the Member 5 plan in
`docs/member5-system-runbook.md` (fixed direct pairs user02..user11 → user12..user20; disconnect 05/10/15/20;
reconnect) and adds the slow-receiver case.

Run it: `bash scripts/test-member2-twenty-sessions.sh` (Maven) — the counts below are written to
`target/member2-twenty-udp-sessions.md` on every run.

## Results (run 2026-11-14T08:40Z, repeated 4× with the same outcome)

| Step | Expected | Actual |
|---|---|---|
| 1. Concurrent logins | 20/20 Online, presence lists 20 | attempted 20, succeeded 20, failed 0 (≈0.8 s for all); every presence snapshot lists 20 users |
| 2. Concurrent chat | each global message once at every other user; each DM only at its recipient; DELIVERED receipts | 20 global messages sent at once → 380 deliveries, each client exactly 19 unique, **0 duplicates**; 10 DMs: **0 misrouted**, 10/10 `DELIVERED_TO_RECIPIENT` with the right `recipient_id` |
| 3. Concurrent disconnect while chatting | logout and silent loss cleaned up; others unaffected | user05/user15 `LOGOUT`, user10/user20 `HEARTBEAT_TIMEOUT` (silent) while user01..04 sent 20 global messages; 16 sessions left after ≈2.8 s (session timeout 3 s); UDP peers released 20 → 16; all 16 got every message sent during the disconnect and see 16 users; DM to an offline user → `FAILED` |
| 4. Reconnect, no restart | fresh sessions, chat works | 4/4 logged in again with **new session IDs**; 20 sessions; a reconnected user's message reached all 19 others |
| 5. Slow receiver | server queue bounded, others unaffected | user20 stopped reading but kept heartbeating; user01 sent 300 global messages; server-side queue for user20 peaked at **64/64 queued + 16/16 in flight** (configured bound), then the session ended `SLOW_CONSUMER`; **18/18** other clients received all 300 |

Server state at the end: 19 active sessions, 19 UDP peers (user20 removed), no restart.

## Defect found and fixed during this work

`ServerEncryptedChatTest` (two agents, real UDP) failed every time on a 2-CPU machine: the server's single UDP reader
thread completed each `UDP_BIND` inside `synchronized` with a blocking `join()` on the peer-loop attach. That pins the
virtual thread's carrier; with two carriers all UDP input stalled, heartbeats were lost and sessions timed out.
`ReliableUdpAdapter` now hands each bind to a per-peer virtual worker (ordered, at most 8 pending) and waits for the
attach outside the monitor, so the reader keeps serving every other session. After the fix the two-agent chat path
passes; the 20-session test would deadlock the same way without it.

Second robustness fix: in one full-suite run the server's shutdown waited forever for a peer owner to terminate
(`ReliableUdpAdapter.close` joined every `UdpTranport.shutdown()` without a limit; 20 peer loops kept polling). The
adapter now waits at most 5 s for peers and the send worker, logs a warning and finishes closing (the socket is already
closed by then). Root cause in the transport shutdown is reported to Member 1; it did not recur in later runs.

Full suite after both fixes: **78/78 JUnit test methods pass** (including `ServerEncryptedChatTest`), the 20 standalone
`*Check`/`*SmokeTest` classes pass, and the 23 UI unit tests (`node --test`) pass.

Remaining flake (not server code, reported to Members 3/4): in `ServerEncryptedChatTest.filesThroughHttp`, rejecting
the second (empty) offer sometimes returns HTTP 400 right after Bob's UI shows `OFFERED` (2 of 4 runs here).

## Environment and limitations

- Ubuntu 24.04, OpenJDK 21.0.12, 2 CPUs; loopback (127.0.0.1); all 20 clients in one JVM with the server.
- Maven Central was not reachable from this environment: compiled with `javac`, Jackson 2.16.1 from a local cache,
  JUnit tests executed with a JUnit-API-compatible runner. **Re-run with `bash scripts/test-member2-twenty-sessions.sh`
  on a team machine and append the output below.**
- Not covered here: separate machines/LAN, the browser UI for 20 users (headless by design), impaired networks (Member 1
  hook / Member 5 runs), file transfers under 20-session load.
- Also verified manually with the scripts from a clean copy: `run-server.sh` + two `run-agent.sh` processes, login
  as alice/bob over the HTTP API, direct message → `DELIVERED_TO_RECIPIENT`, global → received; agent shutdown → server
  logs `LOGOUT` for both.

## Team machine re-run

- Date / commit / operator:
- `java -version` / `mvn -version` / OS:
- Output of `target/member2-twenty-udp-sessions.md`:
