# Security boundaries

The relay authenticates accounts and reads application data to route it.
A server operator can read chat and files. StreamCollab provides encryption
between the agent and the relay, with no end-to-end confidentiality across the relay.

## Identity

The agent checks certificate trust and the server name before sending credentials.
The server checks salted PBKDF2-HMAC-SHA256 hashes and applies login rate limits.
A session becomes active only after the authenticated bind associates its UDP
endpoint with the TLS session. A claimed session ID alone cannot authorize a packet.

## Key installation and authenticated packet format

1. Server creates **fresh random session secret** via `UdpSessionCrypto.newSessionSecret()`.
2. Server transfers the secret and a session identifier to the authenticated client
   **over the verified TLS channel**, not over UDP or local HTTP. See [server control frames](server.md).
3. Client calls `install(secret, sessionId, PeerRole.CLIENT)`, server calls
   `install(secret, sessionId, PeerRole.SERVER)`.
4. HKDF-SHA256 binds output to protocol version and `sessionId`; it derives
   independent 32-byte AES keys for client-to-server and server-to-client plus
   independent 4-byte nonce prefixes for both directions.
5. For each datagram, the transport **allocates a new monotonically increasing
   64-bit nonnegative packet number** including retransmissions. This must be
   unique for the entire lifetime of that directional key.
6. Nonce = 4-byte derived directional prefix || 8-byte big-endian packet number.
   GCM uses a 128-bit tag. Caller-supplied serialized header **plus** packet
   number are authenticated (AAD); body bytes are encrypted.
7. `seal(packetNumber, header, payload)` returns `ciphertext || tag`; the final
   network packet is the header followed by the returned bytes. See [wire offsets](protocol.md).
8. `open(packetNumber, header, encryptedBody)` verifies the GCM tag **before**
   recording a packet number in the anti-replay window. Replay/too-old packets
   throw `REPLAY_REJECTED` and are not delivered to ACK/state processing.

## Replay and cleanup

`ReplayWindow` tracks a bounded history of packet numbers. A retransmitted
fragment keeps its stream sequence and gets a new packet number. Session loss
discards the old context. Login creates a new one.

## Local access

The HTTP listener binds to loopback. The UI sends `X-Agent-Token` on API
requests. Keep the launch URL, account files, development CA key and server
keystore private. Only the client truststore is distributed to clients.
Use the [configuration guide](../config/README.md) when changing hosts.

`bash scripts/test-udp-security.sh` checks authentication and replay behavior.
`bash scripts/test-connection.sh` exercises trust and hostname checks.
