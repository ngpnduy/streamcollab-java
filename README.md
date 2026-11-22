# StreamCollab

StreamCollab is a Java collaboration application with login, online presence, global/direct chat and file transfer.
A browser talks to a local Java Client Agent over HTTP. The agent uses TLS for login and a custom encrypted,
reliable UDP protocol for messages and files. A central server relays traffic between clients.

The UDP transport provides independent streams, fragmentation, selective acknowledgements, retry, receiver credit
and per-peer CUBIC congestion control with pacing. File completion requires the receiver's SHA-256 verification.

## Requirements

- JDK 21 and Maven 3.9 or newer. Check `java -version` and `mvn -version`.
- Bash on macOS/Linux, or Git Bash on Windows.
- Node.js 18 or newer for the JavaScript tests and system runner.
- A browser. Internet access is needed for the first Maven dependency download.

Run commands from the repository root.

## Run a server and two clients

Build the application:

```sh
mvn -q compile
```

Create development certificates and accounts, then copy the server configuration:

```sh
export STREAMCOLLAB_KEYSTORE_PASSWORD=change-me
bash scripts/gen-dev-certs.sh
bash scripts/create-demo-accounts.sh
cp config/server.example.properties config/local-server.properties
```

The account script prompts for a shared demo password and creates `alice`, `bob`, `carol` and `user01` through
`user20`. Certificates and local configuration are Git-ignored. Keep the keystore password in the server terminal.

Start the server:

```sh
bash scripts/run-server.sh
```

Defaults are TLS TCP port 9000 and UDP port 9001. Open a separate terminal for each agent:

```sh
export JAVA_TOOL_OPTIONS="-Djavax.net.ssl.trustStore=config/certs/client-truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit"
bash scripts/run-agent.sh 8766
```

For the second agent, repeat the export and run `bash scripts/run-agent.sh 8767`.
Each agent prints a private launcher URL. Open each URL in a browser and sign in as a different user.
Use server host `localhost`, TCP port `9000` and the account password you chose.

- Click a person in the left list to open a private chat, or **Group chat** (below the list) to message everyone. The group chat never shows private messages.
- A direct message becomes Delivered after the recipient Agent sends its application receipt.
- In a private chat, use the paperclip next to the message box (or drag a file onto the chat) and press Send. The recipient accepts or rejects the offer inside the chat.
- Download becomes available after verification. Cancel ends an unfinished transfer.
- Stop agents with Ctrl+C, then stop the server. A new login starts a fresh session.

For LAN use, generate the server certificate with its IP, for example
`bash scripts/gen-dev-certs.sh 192.168.1.20`. Allow TCP 9000 and UDP 9001 through the firewall,
copy only the client truststore to client machines, and log in using that IP.
The configured hostname/IP must match the certificate.

## Tests

```sh
mvn test
bash scripts/check-transport.sh
bash scripts/test-http-bridge.sh
bash scripts/test-client-agent.sh
node --test src/test/js/*.test.js
```

`mvn test` includes module tests, real encrypted chat/file transfers, 20 UDP sessions, CUBIC tests,
a 100 MiB streamed file and seeded network fault scenarios. Allow several minutes for the full suite.

To run and save system acceptance evidence:

```sh
node scripts/run-system-acceptance.cjs --clients 20 --seed 20261115 --execute true
```

Use `--clients 2` to omit the 20-session load scenario. Results, profiles, seed and logs are saved under
`runtime/system-acceptance/`. Tests create temporary certificates/accounts and use OS-assigned ports.
They run real local sockets with test clients in one JVM. The manual browser setup above uses separate processes.

The fault suite tests loss, delay, duplication and reordering separately, followed by 5% loss,
50 ms one-way added delay, 2% duplication and 3% additional delay/reordering in both UDP directions.
The seed controls fault decisions per datagram stream; OS scheduling can change exact packet counts.

## Troubleshooting

| Problem | Action |
|---|---|
| Certificate or hostname error | Set the client truststore and use a hostname/IP on the certificate. |
| AUTH_FAILED | Check the account password. Wait for the rate limit after repeated failures. |
| BIND_TIMEOUT | Check UDP port 9001 and `transport_adapter_class` in the server configuration. |
| Address already in use | Stop the old process or choose another port. |
| Unknown server setting | Compare the local configuration with the current example. |
| JDK 21 required | Select JDK 21 in both PATH and JAVA_HOME. |

## Code and documentation

| Path | Contents |
|---|---|
| `src/main/java/org/streamcollab/server/` | Authentication, sessions, presence and relay server |
| `src/main/java/org/streamcollab/client/` | Client Agent, chat, file service and socket-based HTTP bridge |
| `src/main/java/org/streamcollab/shared/` | Protocol, reliable UDP, cryptography and congestion control |
| `src/main/resources/ui/` | Browser HTML/CSS/JavaScript |
| `src/test/` | Unit, integration, UI and network-fault tests |
| `config/server.example.properties` | Server configuration template |
| `docs/protocol.md` | Packet format, ACK/retry, flow and congestion control |
| `docs/local-http-api.md` | Browser-to-Agent API |
| `docs/test-plan.md` | Acceptance coverage and test commands |
| `docs/test-results/` | Recorded results and their environment limits |
| `docs/report-latex/` | Editable HCMUT report, diagrams and compiled PDF |
| `docs/file-naming.md` | Functional command names and storage upgrade behavior |

The official technical report is maintained in [`docs/report-latex/`](docs/report-latex/).
Read the [compiled report PDF](docs/report-latex/main.pdf), or edit
[`main.tex`](docs/report-latex/main.tex) and the chapter files in that directory.
To rebuild it from the repository root, run:

```sh
bash scripts/build-report.sh
```

This requires `latexmk` and a TeX installation; see the
[report build instructions](docs/report-latex/README.md). The generated PDF is
`docs/report-latex/main.pdf`.

This version uses one relay server, development certificates and in-memory chat/session state.
Files are limited to 100 MiB. Interrupted transfers require a new offer. Tests on loopback establish local
functional behavior; LAN capacity and multi-platform behavior require their own runs.
