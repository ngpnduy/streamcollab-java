# StreamCollab - Reliable UDP Communication

> Chat and transfer files over encrypted UDP. A lost file fragment can be retried while chat continues on a separate ordered stream.

[Quick start](#quick-start) · [Wire protocol](docs/protocol.md) · [Verification](#verification) · [Technical report](docs/report-latex/main.pdf)

![Alice receives a verified file from Bob and a delivery receipt for her reply](docs/images/direct-chat.png)

---

## Architecture

```mermaid
flowchart LR
    A[Browser] <-->|Loopback HTTP| B[Java agent]
    B <-->|TLS · TCP 9000| C[Relay server]
    B <-->|Encrypted UDP · 9001| C
    C <-->|TLS and UDP| D[Other agents]
```

Each browser talks to a local Java agent. The agent signs in over TLS, binds its UDP socket to the session, then exchanges chat, presence and file data through the relay.

| Design | Effect |
|---|---|
| Per-stream ordering and selective ACKs | Only missing fragments need a retry. A gap blocks delivery within its stream. |
| Receiver credit and paced CUBIC | Credit protects receiver buffers. A shared congestion window limits traffic across the session. |
| Bounded relay queues | A slow recipient can be disconnected before its queue grows beyond the configured limit. |
| Application receipts | Direct delivery requires a response from the recipient's agent. Group chat confirms server acceptance. |

The relay can read the data it forwards. Sessions are temporary. Save received files before signing out.

[Architecture](docs/architecture.md) · [Design decisions](docs/design-decisions.md) · [Security boundaries](docs/security.md)

---

## Quick start

Use **JDK 21**, **Maven 3.9+** and **Bash** (Git Bash on Windows). The password command uses OpenSSL. A [Bash-only alternative](config/README.md#development-credentials) is available. Run each terminal from the repository root.

### 1. Prepare a fresh checkout

```bash
git clone https://github.com/ngpnduy/streamcollab-java.git
cd streamcollab-java
mvn -q compile
cp config/server.example.properties config/local-server.properties
export STREAMCOLLAB_KEYSTORE_PASSWORD="$(openssl rand -hex 24)"
bash scripts/gen-dev-certs.sh
bash scripts/create-demo-accounts.sh
```

Enter a local demo password when prompted. Use it for both `alice` and `bob`.
The certificate script replaces existing development certificates. Keep the keystore password for future server starts.

### 2. Start the server

Run this in the same terminal. The example configuration listens on loopback.

```bash
bash scripts/run-server.sh
```

### 3. Start two agents

In each of two new terminals, run the commands below. Change `8766` to `8767` in the second terminal.

```bash
export JAVA_TOOL_OPTIONS="-Djavax.net.ssl.trustStore=config/certs/client-truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit"
bash scripts/run-agent.sh 8766
```

Open the private URL printed by each agent in a separate browser tab. Sign in to `localhost` on TCP port `9000` as `alice` and `bob`. Select **Group chat** to reach everyone online, or select a person to send a direct message and attach a file.

> [!IMPORTANT]
> Keep launch URLs private. Each contains a local access token. For clients on other machines, follow the [network and certificate setup](config/README.md).

---

## Verification

```bash
mvn -B clean verify
node --test src/test/js/*.test.js
bash scripts/check-transport.sh
```

The JavaScript tests and acceptance runner use Node.js 22. Run the following command to reproduce the system checks with real loopback sockets.

```bash
node scripts/run-system-acceptance.cjs --clients 20 --seed 20261115 --execute true
```

| Scenario | Observed result |
|---|---|
| 20 simultaneous sessions | 20 logins, 380 group deliveries with zero duplicates, 10 direct receipts with zero misroutes |
| Two-client transfer | 100 MiB uploaded, relayed and downloaded with matching bytes and SHA-256 |
| Loss, delay, duplication and reordering | All five fault profiles passed with a 65,537-byte file |

These scenarios run separately on one host. The [test guide](docs/testing.md) explains the workload, limits and generated evidence.

---

[Documentation](docs/README.md) · [Contributing](CONTRIBUTING.md) · [Contributors](https://github.com/ngpnduy/streamcollab-java/graphs/contributors)
