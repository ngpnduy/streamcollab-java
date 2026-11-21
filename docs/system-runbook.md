# System acceptance runbook

Use JDK 21, Maven and Node.js 18+. The runner can prepare a manual plan or execute real local acceptance tests.

## Execute

```sh
node scripts/run-system-acceptance.cjs --clients 20 --seed 20261115 --execute true
```

Use `--clients 2` for the two-Agent and file/fault suite alone.
Use `--output runtime/my-run` to choose a new output directory.
Existing result directories are rejected to preserve earlier evidence.

The runner invokes Maven with `ServerEncryptedChatTest`, `SystemAcceptanceTest` and, for 20 clients,
`ServerTwentyUdpSessionsTest`. It records PASS only after a successful test process.
A failed assertion, build error or timeout records FAIL and produces a nonzero exit code.

Artifacts include `run.json`, `result.md`, `test.log`, `system-acceptance.md` and, for 20 clients,
`twenty-udp-sessions.md`. Metadata includes commit, dirty-working-tree flag, Java/OS,
seed and test names. Tests create disposable credentials and certificates and bind OS-assigned ports.
Planned ports in the manual plan are not the executed test ports.

Options: `--timeout-minutes N` (default 40; the full two-Agent suite took about 10 minutes on a Windows laptop).
`run.json` records the exact Maven arguments, the timeout, which evidence files were copied and which were missing.

### Windows

On Windows the JDK opens each NIO selector (used by `java.net.http.HttpClient`) through a Unix-domain socket in the
temporary directory. On some machines that fails inside `%TEMP%` with `Unable to establish loopback connection`.
The runner therefore passes `-DargLine=-Djdk.net.unixdomain.tmpdir=target/uds` on Windows (relative to the project,
so spaces in the checkout path do not matter); set `STREAMCOLLAB_UDS_TMPDIR` to use another folder. When running
`mvn test` by hand, add the same `-DargLine=...` option. The runner starts `mvn.cmd` through the shell because current
Node.js refuses to spawn `.cmd` files directly.

## Manual browser walkthrough

Run the README setup with one server and two separate Agent processes.
Sign in as Alice and Bob, send global and direct messages, upload a binary file, accept and download it.
Compare the source/download SHA-256. Exercise reject, cancel and server restart.
The recipient sees verified completion before a download is offered.
Keep launcher tokens, passwords and private keys out of screenshots.

To prepare an operator worksheet without executing:

```sh
node scripts/run-system-acceptance.cjs --clients 2 --base-port 8766 --seed 20261115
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
The 100 MiB file in `SystemAcceptanceTest` repeats one random 32 KiB block, which equals the agent's chunk size, so it
checks size, completion and integrity but cannot detect chunks written in the wrong order. Small files in the fault
suite are fully random. For order-sensitive manual tests, generate non-repeating files with
`node scripts/generate-file-fixtures.cjs <chunk-bytes> [seed]`.

Windows override paths must be existing directories containing only ASCII letters, digits, underscores, dots,
colons, slashes, backslashes or hyphens. Spaces and shell operators/expansion characters are rejected before
launching Maven. The default relative `target/uds` is created automatically and also works in a checkout whose
parent path contains spaces.
