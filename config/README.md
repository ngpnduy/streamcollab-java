# Configuration

Start with the [quick start](../README.md#quick-start). Run commands from the repository root.

| File | Purpose |
|---|---|
| [server.example.properties](server.example.properties) | Server settings and resource bounds. Copy to `config/local-server.properties` before editing. Unknown keys fail validation. |
| [client.example.properties](client.example.properties) | Reference values only. The agent reads its HTTP port from the command line, server address from the UI and session parameters from TLS login. |
| `config/accounts.properties` | Local account hashes created by `scripts/create-demo-accounts.sh`. The server reads accounts at startup. |
| `config/certs/` | Local development CA, server keystore and client truststore. |

## Development credentials

The certificate generator and server read `STREAMCOLLAB_KEYSTORE_PASSWORD`.
Use a unique password of at least six characters, keep it in a password manager
and set it again in a new server terminal. The quick start uses OpenSSL to generate
one. Alternatively set the variable in Bash without putting the password in shell history.

```bash
read -rsp "Keystore password: " STREAMCOLLAB_KEYSTORE_PASSWORD
echo
export STREAMCOLLAB_KEYSTORE_PASSWORD
```

The demo account tool sets one shared password for `alice`, `bob`, `carol` and
`user01` through `user20`. Repeating it resets those accounts. It reads the
password from a console prompt or `STREAMCOLLAB_DEMO_PASSWORD`.
For individual credentials, compile first and run the following command.

```bash
java -cp target/classes org.streamcollab.server.auth.AccountTool add config/accounts.properties alice Alice
```

## Multiple machines

1. Set `server_bind_address` to the server interface address or `0.0.0.0`.
   Restrict inbound TCP 9000 and UDP 9001 to the intended clients.
2. On the server, regenerate the development certificates with the exact host
   clients will use, for example `bash scripts/gen-dev-certs.sh 192.168.1.20`.
   This replaces the CA, server keys and client truststore. Restart the server.
3. Transfer only `config/certs/client-truststore.p12` through a trusted channel
   and place it at the same path in every client checkout. The default client
   truststore password is `changeit`. Restart each agent with the new truststore.
4. Enter the certificate's IP address or DNS name in the UI. Agents on separate
   hosts may all use HTTP port 8766. Keep that listener on loopback.

## Troubleshooting

| Symptom | Check |
|---|---|
| TLS handshake fails | Verify the host matches a certificate subject alternative name and the agent trusts the current CA. |
| Login reaches `BIND_TIMEOUT` | Check the advertised UDP port, firewall and `transport_adapter_class`. |
| Address already in use | Stop the previous local process or choose a free agent port. |
| Login on a second device ends the first session | Use a different account for each active client. |
| Browser returns `UNAUTHENTICATED` | Reopen the full private launch URL from the current agent. |
