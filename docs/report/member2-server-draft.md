# Report draft — server architecture and concurrency (Member 2)

Draft text for report sections 1 (System architecture) and 7 (Challenges). Shorten when merging with the other members' sections. Details and tables live in [server.md](../server.md); reference them instead of copying.

## 1. System architecture (server part)

Clients never talk to each other directly. Each participant runs a Java Client Agent that connects to one central server over two channels: a TCP/TLS control connection used once for the handshake and login, and a UDP association that carries chat, presence, heartbeats and file data through the team's reliable-UDP transport. The server authenticates users against pre-created accounts (PBKDF2 hashes), issues a random session ID together with per-session key material over TLS, and accepts UDP traffic only after the client proves possession of a per-session bind key from a specific endpoint.

Inside the server, the network edge (TLS listener, transport adapter) is separated from the application logic (sessions, presence, routing). Inbound UDP messages are dispatched to one bounded, ordered lane per (session, stream), drained by virtual threads: messages of one stream keep their order, while chat, each direct conversation and each file transfer progress independently. `SessionManager` is the single owner of session state; chat routing, file relay, presence and transport cleanup react to session events through listeners that are called outside its lock.

Every buffer is bounded (sessions, connections, lane depth, outbound window per recipient, relay window per transfer, pending direct messages). A slow recipient therefore causes backpressure toward the sender or an explicit, documented failure, never unbounded memory growth.

Figure: `docs/diagrams/architecture.mmd`, `docs/diagrams/session-sequence.mmd`, concurrency diagram in server.md section 7.

## 7. Challenges and solutions (Member 2 contributions)

| Challenge | Solution |
|---|---|
| A listener (e.g. presence) reacting to a session end while the registry lock was held could deadlock or re-enter the manager. | State changes happen under one registry lock; listeners are called only after it is released. A unit test re-enters the manager from a listener. |
| A slow or vanished recipient could make the relay buffer an entire file. | Per-transfer relay window (64 chunks). The sender's file lane waits for window space, which stops transport credit for that stream only; after a timeout the transfer fails for both sides. |
| A cancelled transfer could leave the sender's lane blocked waiting for window space. | The terminal transition releases the window once, so the waiting lane wakes, sees the terminal state and stops. |
| 20 simultaneous logins would trigger 20 presence broadcasts to 20 clients (400 messages). | One publisher thread coalesces changes for 100 ms and publishes a single full snapshot with a new revision. |
| A client could try to use another user's session ID or replay a captured bind. | HMAC bind proof with a key only sent over TLS, single-use nonces, and every message must come from the bound endpoint. |
| Delivery receipt and timeout for the same direct message could race. | Pending entries are removed with `remove(key, value)`, so exactly one outcome is reported; timeout wins over a late receipt. |

Other members add one row each for their module.
