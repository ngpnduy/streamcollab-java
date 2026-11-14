# Scripts

Reserved for verified setup/run/test and development-certificate scripts. Owners add scripts when the corresponding functionality exists. Do not add launch scripts that imply nonexistent main classes are implemented.

- `bash scripts/run-mock-agent.sh [port]`: JDK 21 + Maven development-only local HTTP mock; default port 0 selects a free port. Prints a private launch URL. Includes `src/main/resources` for Member 5's packaged UI. No real TLS/UDP/presence/file transfer. See [API contract](../docs/local-http-api.md).
- `bash scripts/test-member3-stage5.sh`: loopback bridge and runnable mock socket checks; no real server integration.

## Member 5 system check

- `node scripts/run-member5-system-check.cjs --clients 2 --base-port 8766 --seed 20261108`: prepares a reproducible two-client run bundle under `runtime/member5-system/`.
- Use `--clients 20 --base-port 8800` for the 20-session plan.
- The command records only safe metadata and creates a separate runtime directory for each client. It does not claim to launch live clients while the Member 2/3 provider, Member 4 file service and Member 1 impairment hook are unavailable.

See [the Member 5 runbook](../docs/member5-system-runbook.md) for the manual sequence and evidence rules.

## Server (Member 2)

Run from the repository root after `mvn -q compile`. Each has a `.sh` (Linux/macOS/Git Bash) and `.cmd` (Windows cmd) version.

| Script | Purpose |
|---|---|
| `gen-dev-certs` | Development CA, server keystore (SAN localhost/127.0.0.1 + optional LAN IP), client truststore. Needs `STREAMCOLLAB_KEYSTORE_PASSWORD`. |
| `create-demo-accounts` | `config/accounts.properties` with alice, bob, carol, user01..user20 (salted PBKDF2). |
| `run-server` | Compiles, then starts `org.streamcollab.server.app.ServerMain` with `config/local-server.properties` (classpath includes Jackson for the UDP codec). |
| `probe-login` | TLS handshake + HELLO/LOGIN check against a running server (no Client Agent needed). |
| `test-member2-server` | Server unit tests + 20-client TLS integration test via `mvn test` (JUnit 5). |
| `test-member2-twenty-sessions` | 20 real TLS + encrypted UDP sessions: concurrent chat, logout/timeout cleanup, reconnect, slow receiver bounded; prints `target/member2-twenty-udp-sessions.md`. |
| `package-submission` | Builds the submission zip (`dist/`): tracked source, docs, report PDF if present; no secrets, runtime data or build output. |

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
bash scripts/test-member3-stage5.sh
bash scripts/run-mock-agent.sh
```

See [verification scope and Windows retest checklist](../docs/test-results/2026-11-07-shell-portability.md).

## Client Agent integration

- `bash scripts/run-agent.sh [port]`: Maven-based client launcher. Requires a
  real Member 2 `ClientSessionProvider` (Java ServiceLoader) for login/binding;
  starts the HTTP UI but returns 503 on login if no provider is installed.
- `bash scripts/test-member3-stage6.sh`: verified TLS + encrypted reliable UDP
  integration against a scripted test-only relay, including recipient receipts,
  heartbeat loss/reconnect and account history isolation.
- `agent-classpath.sh`: shared native classpath setup for these scripts. Optional
  `AGENT_PROVIDER_CLASSPATH` adds a provider JAR using the host Java separator.

See [Stage-6 handoff](../docs/member3-stage6-client-agent.md). These new Maven
scripts were tested on macOS; Windows execution still needs independent retest.

Stage-6 teardown follow-up: `test-member3-stage6.sh` now runs five deterministic
shutdown regressions before integration, and waits for all UDP bindings to
terminate without uncaught background errors. Member 5 confirmed the Windows
launcher at `b4cda86`; the new teardown patch still needs Windows retest. See
[teardown evidence](../docs/test-results/member3-udp-teardown.md).
