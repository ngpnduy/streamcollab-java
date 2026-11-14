# StreamCollab

A Java client-server collaboration application for the Computer Networks assignment: login and presence, global and
direct chat, and file transfer, carried over a **custom reliable, encrypted UDP protocol**, with a browser UI served by a
local Java Client Agent.

```
Browser ──HTTP (127.0.0.1)──> Client Agent ──TCP/TLS 1.3 (login, keys)──> Relay Server
                                           ──reliable UDP, AES-GCM (chat, files, presence)──>
```

| Part | Owner | State |
|---|---|---|
| Server: TLS control, accounts, sessions, presence, chat routing, file relay | Member 2 | Done; unit tests + 20 real UDP sessions ([server.md](docs/server.md), [results](docs/test-results/2026-11-14-member2-twenty-udp-sessions.md)) |
| Reliable UDP transport, protocol codec | Member 1 | Done ([protocol.md](docs/protocol.md)) |
| Client Agent, UDP security, chat service, local HTTP bridge | Member 3 | Done |
| File transfer service, congestion control (AIMD) | Member 4 | Done ([handoff](docs/member4-handoff.md)) |
| Browser UI, system test plans | Member 5 | Done; system runs in progress ([runbook](docs/member5-system-runbook.md)) |

Technical report: [docs/report/StreamCollab-Technical-Report.pdf](docs/report/StreamCollab-Technical-Report.pdf).

## 1. Requirements

- **JDK 21** — `java -version` must print `21.x` (`keytool` is included).
- **Maven 3.9+** — `mvn -version`. The first build downloads Jackson, JUnit and plugins (internet needed once).
- **Bash** for the `.sh` scripts — built in on Linux/macOS; on Windows use **Git Bash** (Windows `cmd` versions exist for
  the server scripts).
- Optional: Node.js 18+ for the UI unit tests.

Run every command from the repository root.

## 2. Quick start on one machine (server + two clients)

**Step 1 — Build**

```sh
mvn -q compile
```

**Step 2 — Create development TLS certificates** (once). Pick any keystore password and keep it in the terminal:

```sh
export STREAMCOLLAB_KEYSTORE_PASSWORD=change-me
bash scripts/gen-dev-certs.sh
```

Windows `cmd`: `set STREAMCOLLAB_KEYSTORE_PASSWORD=change-me` then `scripts\gen-dev-certs.cmd`.
This creates `config/certs/server-keystore.p12` (server) and `config/certs/client-truststore.p12` (clients, password
`changeit`).

**Step 3 — Create demo accounts** (`alice`, `bob`, `carol`, `user01`…`user20`; you choose one shared password):

```sh
bash scripts/create-demo-accounts.sh        # prompts; or set STREAMCOLLAB_DEMO_PASSWORD first
```

**Step 4 — Create the server configuration**

```sh
cp config/server.example.properties config/local-server.properties
```

Defaults: TCP 9000 (TLS login), UDP 9001 (data), heartbeat 2 s, session timeout 10 s. After pulling a new version, copy
the example again (an old copy with a removed key stops the server with `unknown server setting`).

**Step 5 — Start the server** (same terminal as step 2, so the keystore password is set):

```sh
bash scripts/run-server.sh                  # Windows cmd: scripts\run-server.cmd
```

Expected: `StreamCollab server running (TLS control port 9000). Press Ctrl+C to stop.`

Optional check from another terminal: `bash scripts/probe-login.sh alice` → `TLS OK: TLSv1.3 …`, `HELLO_ACK`, `LOGIN_OK`.

**Step 6 — Start two Client Agents**, each in its own terminal, trusting the development CA:

```sh
export JAVA_TOOL_OPTIONS="-Djavax.net.ssl.trustStore=config/certs/client-truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit"
bash scripts/run-agent.sh 8766              # second terminal: same export, then: bash scripts/run-agent.sh 8767
```

Each agent prints a **private launcher URL** (`http://127.0.0.1:8766/#agent_token=…`). Do not share or record it.

**Step 7 — Use the application.** Open both URLs in a browser. Sign in as `alice` in one and `bob` in the other with
server host `localhost`, port `9000` and the demo password.

- Both show **Online** and list each other in the user list.
- Send a message to **Everyone** (global) and one to the other user (direct). A direct message shows
  *Delivered* after the recipient's agent acknowledges it; a global message shows *Accepted by server*.
- File: Alice selects Bob in **Send to**, chooses a file, clicks **Share file**; Bob clicks **Accept**, watches the
  progress bar and downloads after the SHA-256 check. Compare hashes (`sha256sum` / `certutil -hashfile <f> SHA256`).

**Step 8 — Stop.** Ctrl+C in the agent terminals (they log out), then in the server terminal.

## 3. Demo across several machines (LAN)

1. On the server machine, create the certificate with its LAN IP: `bash scripts/gen-dev-certs.sh 192.168.1.20`.
2. Keep `server_bind_address=0.0.0.0` (default) and allow **TCP 9000** and **UDP 9001** through the firewall.
3. Copy `config/certs/client-truststore.p12` to every client machine (same path in the repository clone).
4. Clients run step 6 and sign in with server host `192.168.1.20`. The host must match the certificate; never disable
   certificate checks.

## 4. Tests

| Command | What it checks |
|---|---|
| `mvn test` | All JUnit tests (server, file service, AIMD, integration) |
| `bash scripts/test-member2-server.sh` | Server unit tests + 20-client routing test |
| `bash scripts/test-member2-twenty-sessions.sh` | **20 real TLS + encrypted UDP sessions**: concurrent chat, logout/timeout cleanup, reconnect, slow receiver bounded; prints `target/member2-twenty-udp-sessions.md` |
| `mvn -Dtest=ServerEncryptedChatTest test` | Two Client Agents through the real server: login, chat, files, loss during file transfer |
| `bash scripts/check-member1.sh` | Protocol and transport checks |
| `bash scripts/test-member3-stage6.sh` | Client Agent TLS/UDP integration (earlier stages: `test-member3-stage2.sh` … `stage5.sh`) |
| `bash scripts/test-member4.sh` | File service, storage, congestion controller |
| `node --test src/test/js/*.test.js` | UI unit tests |
| `bash scripts/run-mock-agent.sh` | UI with a simulated agent (no server needed) |

Recorded results: [docs/test-results/](docs/test-results/). System test plans: [member5-system-runbook.md](docs/member5-system-runbook.md).

## 5. Troubleshooting

| Symptom | Fix |
|---|---|
| `unknown server setting: …` at server start | Re-copy `config/server.example.properties` to `config/local-server.properties` |
| `TLS keystore not found` / `keystore password was incorrect` | Run step 2; set the same `STREAMCOLLAB_KEYSTORE_PASSWORD` in the server terminal |
| Agent login fails with a certificate / PKIX / host-name error | Set `JAVA_TOOL_OPTIONS` (step 6) in that terminal; use a host name or IP that is in the certificate |
| `AUTH_FAILED` | Wrong password, or too many failures (wait 60 s) |
| Session ends after ~10 s, `BIND_TIMEOUT` in server log | UDP 9001 blocked by a firewall, or `transport_adapter_class` emptied in the config |
| `Address already in use` | Another server/agent is running; stop it or change the port |

## 6. Repository layout

| Path | Content |
|---|---|
| `src/main/java/org/streamcollab/server` | Relay server (Member 2) |
| `src/main/java/org/streamcollab/shared` | Protocol, transport, security, congestion control (Members 1, 3, 4) |
| `src/main/java/org/streamcollab/client` | Client Agent: connection, chat, files, HTTP bridge (Members 3, 4) |
| `src/main/resources/ui` | Browser UI (Member 5) |
| `config/` | Example configurations; local certificates/accounts are Git-ignored |
| `docs/` | Architecture, protocol, server, decisions, state machines, test results, report |
| `scripts/` | Setup, run, test, report and packaging scripts ([scripts/README.md](scripts/README.md)) |

Design documents: [architecture](docs/architecture.md) · [protocol](docs/protocol.md) · [server](docs/server.md) ·
[decisions](docs/decisions.md) · [state machines](docs/state-machines.md) · [local HTTP API](docs/local-http-api.md) ·
[team assignments](task_assignment.md).

## 7. Report and submission package

```sh
bash scripts/build-report.sh        # docs/report/report.md -> StreamCollab-Technical-Report.pdf (pandoc + Chrome)
bash scripts/package-submission.sh  # dist/StreamCollab-submission-<commit>.zip
```

The package contains the committed source, README, docs and report PDF only — no certificates, accounts, local
configuration, runtime data or build output. Never commit `config/local-*.properties`, `config/accounts.properties` or
anything in `config/certs/`.
