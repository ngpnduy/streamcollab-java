# System acceptance runbook

Use JDK 21, Maven and Node.js 18+. The runner can prepare a manual plan or execute real local acceptance tests.

## Execute

```sh
node scripts/run-member5-system-check.cjs --clients 20 --seed 20261115 --execute true
```

Use `--clients 2` for the two-Agent and file/fault suite alone.
Use `--output runtime/my-run` to choose a new output directory.
Existing result directories are rejected to preserve earlier evidence.

The runner invokes Maven with `ServerEncryptedChatTest`, `SystemAcceptanceTest` and, for 20 clients,
`ServerTwentyUdpSessionsTest`. It records PASS only after a successful test process.
A failed assertion, build error or timeout records FAIL and produces a nonzero exit code.

Artifacts include `run.json`, `result.md`, `test.log`, `system-acceptance.md` and, for 20 clients,
`member2-twenty-udp-sessions.md`. Metadata includes commit, dirty-working-tree flag, Java/OS,
seed and test names. Tests create disposable credentials and certificates and bind OS-assigned ports.
Planned ports in the manual plan are not the executed test ports.

## Manual browser walkthrough

Run the README setup with one server and two separate Agent processes.
Sign in as Alice and Bob, send global and direct messages, upload a binary file, accept and download it.
Compare the source/download SHA-256. Exercise reject, cancel and server restart.
The recipient sees verified completion before a download is offered.
Keep launcher tokens, passwords and private keys out of screenshots.

To prepare an operator worksheet without executing:

```sh
node scripts/run-member5-system-check.cjs --clients 2 --base-port 8766 --seed 20261115
```

Its status is PREPARED_NOT_RUN until an actual run is performed.

## Coverage and limits

The two-Agent suite exercises real HTTP, TLS, AES-GCM UDP, filesystem writes, relay and congestion control.
It covers empty and chunk-boundary files, a 100 MiB baseline file, and seeded faults in both directions.
Chat is sent during file transmission. A separate deterministic transport scenario holds a file fragment
until chat arrives, then permits retry and checks the recovered bytes.

The 20-session suite checks concurrent login, presence, routing, unique deliveries, logout, heartbeat expiry,
relogin and a bounded slow-consumer queue. All automated clients run on one machine, in one JVM.
Browser acceptance and separate-process setup have their own evidence. No LAN capacity claim is inferred.
