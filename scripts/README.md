# Scripts

Verified setup/run scripts. Run from the repository root after `mvn -q compile`. Each has a `.sh` (Linux/macOS) and `.cmd` (Windows) version.

| Script | Purpose | Owner |
|---|---|---|
| `gen-dev-certs` | Development CA, server keystore (SAN localhost/127.0.0.1 + optional LAN IP), client truststore. Needs `STREAMCOLLAB_KEYSTORE_PASSWORD`. | Member 2 |
| `create-demo-accounts` | `config/accounts.properties` with alice, bob, carol, user01..user20 (salted PBKDF2). | Member 2 |
| `run-server` | Starts `org.streamcollab.server.app.ServerMain` with `config/local-server.properties`. | Member 2 |
| `probe-login` | TLS handshake + HELLO/LOGIN check against a running server (no Client Agent needed). | Member 2 |

Client and test-tool scripts are added by their owners once the corresponding main classes exist.
