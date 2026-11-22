# Scripts

Setup, launch and verification scripts. Run from the repository root with JDK 21.

- `bash scripts/run-mock-agent.sh [port]`: JDK 21 + Maven development-only local HTTP mock; default port 0 selects a free port. Prints a private launch URL. Includes `src/main/resources` for Member 5's packaged UI. No real TLS/UDP/presence/file transfer. See [API contract](../docs/local-http-api.md).
- `bash scripts/test-http-bridge.sh`: loopback bridge and runnable mock socket checks; no real server integration.

## System acceptance

`node scripts/run-system-acceptance.cjs --clients 20 --seed 20261115 --execute true`
runs real HTTP/TLS/UDP acceptance and records results. Use `--clients 2` to omit the 20-session scenario.
Without `--execute true`, the command creates a manual plan marked PREPARED_NOT_RUN.
See [the runbook](../docs/system-runbook.md).

## Server (Member 2)

Run from the repository root after `mvn -q compile`. Each has a `.sh` (Linux/macOS/Git Bash) and `.cmd` (Windows cmd) version.

| Script | Purpose |
|---|---|
| `gen-dev-certs` | Development CA, server keystore (SAN localhost/127.0.0.1 + optional LAN IP), client truststore. Needs `STREAMCOLLAB_KEYSTORE_PASSWORD`. |
| `create-demo-accounts` | `config/accounts.properties` with alice, bob, carol, user01..user20 (salted PBKDF2). |
| `run-server` | Compiles, then starts `org.streamcollab.server.app.ServerMain` with `config/local-server.properties` (classpath includes Jackson for the UDP codec). |
| `probe-login` | TLS handshake + HELLO/LOGIN check against a running server (no Client Agent needed). |
| `test-server` | Server unit tests + 20-client TLS integration test via `mvn test` (JUnit 5). |
| `test-twenty-sessions` | 20 real TLS + encrypted UDP sessions: concurrent chat, logout/timeout cleanup, reconnect, slow receiver bounded; prints `target/twenty-udp-sessions.md`. |
| `build-report` | Builds the canonical PDF at `docs/report-latex/main.pdf` using LaTeX. |
| `package-submission` | Builds the submission zip (`dist/`): tracked source, docs, required LaTeX report PDF; no secrets, runtime data or build output. |

## Windows / Git Bash

Use JDK 21 on PATH and run the commands above in Git Bash. `.gitattributes`
enforces LF for every `.sh` file, including with `core.autocrlf=true`.
The mock launcher and Stage-5 test script select `;` for the Windows Java
classpath and convert temporary paths using Git Bash's `cygpath` (including
the javac argument-file path). macOS/Linux continue using `:`.

If an existing checkout still contains CRLF scripts after pulling the change,
normalize only their line endings in Git Bash, preserving their other content:

```sh
sed -i 's/\r$//' scripts/*.sh
bash scripts/test-http-bridge.sh
bash scripts/run-mock-agent.sh
```

See [verification scope and Windows retest checklist](../docs/test-results/2026-11-07-shell-portability.md).

## Client Agent integration

- `bash scripts/run-agent.sh [port]`: Maven-based client launcher. Requires a
  real Member 2 `ClientSessionProvider` (Java ServiceLoader) for login/binding;
  starts the HTTP UI but returns 503 on login if no provider is installed.
- `bash scripts/test-client-agent.sh`: verified TLS + encrypted reliable UDP
  integration against a scripted test-only relay, including recipient receipts,
  heartbeat loss/reconnect and account history isolation.
- `agent-classpath.sh`: shared native classpath setup for these scripts. Optional
  `AGENT_PROVIDER_CLASSPATH` adds a provider JAR using the host Java separator.

See [Stage-6 handoff](../docs/client-agent.md). These new Maven
scripts were tested on macOS; Windows execution still needs independent retest.

Stage-6 teardown follow-up: `test-client-agent.sh` now runs five deterministic
shutdown regressions before integration, and waits for all UDP bindings to
terminate without uncaught background errors. Member 5 confirmed the Windows
launcher at `b4cda86`; the new teardown patch still needs Windows retest. See
[teardown evidence](../docs/test-results/udp-teardown.md).
