# StreamCollab

A five-person Computer Networks assignment: a Java client-server collaboration application with reliable UDP messaging and file transfer.

**Status**

| Part | Owner | State |
|---|---|---|
| Server: TLS handshake, login, sessions, presence, chat routing, file relay | Member 2 | Implemented, JUnit unit + 20-client integration tests ([docs/server.md](docs/server.md)) |
| Reliable UDP transport, protocol codec | Member 1 | Implemented (`shared.transport`, `shared.protocol`); server adapter (`TransportAdapter`) still to be written |
| TLS connection supervisor, UDP security, chat service, local HTTP bridge | Member 3 | Implemented; client login/bind exchange against the server still to be wired |
| File transfer service, congestion control | Member 4 | Pending |
| Browser UI, mock agent, validation contract | Member 5 | Implemented against the mock agent |

The server currently runs in *control-only* mode: the TLS handshake and login work (assignment steps 2-3) and can be checked with the included probe. UDP sessions bind once a `TransportAdapter` wrapping `UdpTranport` + `UdpSessionCrypto` is configured ([server.md](docs/server.md) section 9).

## Run and verify

```sh
bash scripts/run-mock-agent.sh      # JDK 21; simulated login/chat receipts
bash scripts/run-agent.sh           # JDK 21 + Maven; real orchestration, no fake login
bash scripts/test-member3-stage6.sh # TLS/encrypted UDP integration with TEST-only server
bash scripts/check-member1.sh       # protocol and transport checks
bash scripts/test-member3-stage5.sh # HTTP bridge/mock checks
node --test src/test/js/*.test.js
```

Open the private URL from the chosen launcher; do not share its token. The
agent discovers a `ClientSessionProvider` using Java ServiceLoader. The team-server provider
is still pending; the control-channel contract is documented in docs/server.md. See
[Member 3 integration/handoff](docs/member3-stage6-client-agent.md) for the
provider interface, launch setup, exact event examples and remaining gates.

## Agreed stack

- Java 21, Maven, JDK sockets and virtual threads. Jackson for the shared JSON codec; JUnit 5 for the server tests.
- TCP/TLS for authentication and session setup; custom reliable UDP for chat/files.
- Java cryptographic facilities for TLS, PBKDF2 and AES-GCM.
- Browser HTML/CSS/JavaScript served by a local Java Client Agent.
- Single central relay server; no P2P data path or automatic transfer resume.

## Start here

1. Read [team assignments](task_assignment.md).
2. Read [decisions](docs/decisions.md), [architecture](docs/architecture.md) and [server](docs/server.md).
3. Follow [Java conventions](docs/java-development.md) and [module interfaces](docs/module-interfaces.md).
4. Use the [documentation index](docs/README.md) for protocol, UI API, state diagrams, and tests.

## Requirements

- JDK 21 (`java -version` must show 21.x; `keytool` comes with it).
- Maven 3.9.x (`mvn -version`). The first build downloads plugins and JUnit, so it needs internet access once.

## Build and test

```sh
mvn -q compile        # compiles to target/classes
mvn test              # server unit tests + 20-client integration test (creates throw-away certificates)
bash scripts/test-member2-server.sh   # only the server tests
```

## Run the server (step by step)

Run every command from the repository root. Linux/macOS shown first, Windows `cmd` second.

**1. Build**

```sh
mvn -q compile
```

**2. Create development TLS certificates** (once; choose any keystore password)

```sh
export STREAMCOLLAB_KEYSTORE_PASSWORD=change-me
./scripts/gen-dev-certs.sh                 # add your LAN IP for multi-machine demos: ./scripts/gen-dev-certs.sh 192.168.1.20
```

```bat
set STREAMCOLLAB_KEYSTORE_PASSWORD=change-me
scripts\gen-dev-certs.cmd
```

This writes `config/certs/server-keystore.p12` (server) and `config/certs/client-truststore.p12` (give this to clients; password `changeit`).

**3. Create demo accounts** (`alice`, `bob`, `carol`, `user01`..`user20`; you are prompted for one shared demo password, or set `STREAMCOLLAB_DEMO_PASSWORD`)

```sh
./scripts/create-demo-accounts.sh
```

```bat
scripts\create-demo-accounts.cmd
```

Single accounts: `java -cp target/classes org.streamcollab.server.auth.AccountTool add config/accounts.properties dave "Dave"`.

**4. Create the local configuration**

```sh
cp config/server.example.properties config/local-server.properties
```

```bat
copy config\server.example.properties config\local-server.properties
```

Defaults: TCP 9000, UDP 9001, heartbeat 2 s, session timeout 10 s. Every setting is documented in the file; unknown keys are rejected. After pulling a new version, copy the example again: an outdated local copy with a removed key fails at startup with `unknown server setting`.

**5. Start the server** (keep `STREAMCOLLAB_KEYSTORE_PASSWORD` set in this terminal)

```sh
./scripts/run-server.sh
```

```bat
scripts\run-server.cmd
```

Expected: `StreamCollab server running (TLS control port 9000)`. Stop with Ctrl+C.

**6. Check the TLS handshake and login from another terminal**

```sh
./scripts/probe-login.sh alice            # prompts for the password; add --logout to end the session
```

```bat
scripts\probe-login.cmd alice
```

Expected: `TLS OK: TLSv1.3 ...`, then `HELLO_ACK` and `LOGIN_OK` (keys redacted). A wrong password returns `ERROR AUTH_FAILED`. Without a UDP transport the session ends after 10 s with `BIND_TIMEOUT` (visible in the server log).

## Connecting clients

Client Agent launch commands (`org.streamcollab.client.app.ClientMain`) will be added by Member 3. Each local agent needs its own HTTP port and runtime directory. Clients connect to the server's host name or IP, which must appear in the server certificate (step 2), and must trust `config/certs/client-truststore.p12`.

## Repository hygiene

Never commit `config/local-*.properties`, `config/accounts.properties`, anything in `config/certs/`, downloads or logs (all Git-ignored).
