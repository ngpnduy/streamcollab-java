# Script index

Run from the repository root. Use JDK 21 and Maven 3.9+ for Java commands.
The [quick start](../README.md#quick-start) includes setup and launch order.

| Script | Purpose |
|---|---|
| `gen-dev-certs.sh [host ...]` | Replace development certificates and truststore. |
| `create-demo-accounts.sh [count]` | Create or refresh demo credentials. |
| `run-server.sh [config]` | Compile and start the relay. |
| `probe-login.sh alice --logout` | Check TLS and account login against a running server. A second login can replace an existing session. |
| `run-agent.sh [port]` | Start the live agent. Omit the port for OS allocation. |
| `run-mock-agent.sh [port]` | Simulate login and receipts for UI development. |
| `agent-classpath.sh` | Shared Bash helper for Maven dependencies and platform classpath separators. |
| `build-report.sh` | Rebuild the original report with LaTeX and latexmk. |

The certificate, account, server and login probe scripts also have Windows
`.cmd` entry points. Use Git Bash for the Bash-only agent and smoke tests.

## Checks

```bash
bash scripts/check-transport.sh
bash scripts/test-connection.sh
bash scripts/test-udp-security.sh
bash scripts/test-chat-service.sh
bash scripts/test-http-bridge.sh
bash scripts/test-client-agent.sh
```

For focused JUnit runs, use `test-server.sh`, `test-file-service.sh` or
`test-twenty-sessions.sh`. Maven's full suite includes these tests.

- `node scripts/generate-file-fixtures.cjs 32768 20261115` creates seeded files and hashes under `runtime/file-fixtures/`, including a 100 MiB file.
- `node scripts/run-system-acceptance.cjs --clients 20 --seed 20261115 --execute true` runs the [system tests](../docs/testing.md) and collects evidence.
