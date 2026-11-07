# Configuration

Owner of names/defaults: Member 2. Members 2/3 own the TLS and account details.

| File | Purpose | In Git? |
|---|---|---|
| `server.example.properties` | Every server setting with its default and bound. Copy to `local-server.properties`. | Yes |
| `client.example.properties` | Client Agent defaults (loader owned by Member 3). Copy to `local-client.properties`. | Yes |
| `local-*.properties` | Your local copies | No (ignored) |
| `accounts.properties` | Pre-created accounts with salted PBKDF2 hashes (`scripts/create-demo-accounts`) | No (ignored) |
| `certs/server-keystore.p12` | Server key + certificate signed by the development CA (`scripts/gen-dev-certs`) | No (ignored) |
| `certs/client-truststore.p12` | Development CA certificate for clients (password `changeit`; public data) | No (ignored) |
| `certs/dev-ca.p12` | Development CA private key; keep local | No (ignored) |

The server loader (`org.streamcollab.server.app.ServerConfig`) rejects unknown keys and out-of-range values at
startup. The keystore password should be supplied through `STREAMCOLLAB_KEYSTORE_PASSWORD` rather than the file.

Never commit private keys or account files. Never turn off certificate or host-name verification on clients:
regenerate the certificate with the server's LAN IP instead (`scripts/gen-dev-certs.sh 192.168.1.20`).
