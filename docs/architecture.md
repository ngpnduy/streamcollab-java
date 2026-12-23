# System architecture

## Components

```mermaid
flowchart LR
    UA[Browser A] <-->|Local HTTP| CA[Java Client Agent A]
    UB[Browser B] <-->|Local HTTP| CB[Java Client Agent B]
    CA <-->|TCP TLS control| S[Java central server]
    CB <-->|TCP TLS control| S
    CA <-->|Reliable UDP data| S
    CB <-->|Reliable UDP data| S
```

The relay runs as a single Java process. Each participant has a local Java agent that owns sockets, keys and file handles. The browser renders state and submits commands. Multiple agents on one machine use separate HTTP ports and runtime directories.

## Layer boundaries

1. UI: login, presence, conversations, offers, progress and errors.
2. Application: authenticated sessions, routing, chat receipts, transfer lifecycle.
3. Protocol/transport: serialization, encryption boundaries, UDP reliability, stream ordering, flow control and congestion feedback.

Shared packages do not depend on UI or concrete server/client application packages. Security does not own routing; file service does not own UDP ACKs; congestion control does not write sockets. See [design decisions](design-decisions.md).

## Traffic and lifecycle

TCP/TLS establishes identity and session/key material. An authenticated UDP endpoint-binding exchange must complete before accepting normal session traffic. UDP carries chat, file messages, presence and heartbeats. Global chat is application-layer fan-out at the server, not reliance on LAN broadcast. The user enters the server address at login.

The server validates the session and derives sender identity. Direct chat is forwarded only to the authorized recipient. Transfer IDs bind to a sender/recipient pair; the server relays with bounded buffers and propagates backpressure. It does not accumulate a complete file in memory.

## Reliability and scheduling

The agent sends chat through one outbound chat stream, separate from file traffic. The relay assigns distinct outbound streams to group chat, each direct conversation and each transfer. A missing segment can block ordered delivery within its stream, but cannot impose a global ordering dependency on other streams. Selective acknowledgment avoids resending already received data. Congestion control/pacing applies to aggregate traffic to a peer; receiver credit separately protects buffers.

Control/chat receive priority with a nonzero opportunity for file progress. ACK handling bypasses application ordering. The implementation bounds pending sends, reassembly, relay, events, uploads and active transfers.

## Security and trust

TLS certificate and server identity validation stay enabled. UDP uses AES-GCM with directional keys, authenticated headers, fresh packet numbers for every send, and replay checks. Keys are never sent to the browser or logged. Because the server decrypts messages, encryption is client–server, not end-to-end.

The local HTTP server binds to loopback, validates Host/Origin as applicable, and requires an agent-local token for APIs. Static files are restricted to packaged UI assets; uploads/downloads use opaque handles and safe directories, never arbitrary browser-supplied filesystem paths.

## Failure behavior and scope

Heartbeat expiry marks a session offline and releases its resources. Reconnect creates a new session/key context and fails outstanding operations; automatic transfer resume is excluded. Temporary files are cleaned after cancellation/failure. A sender completes a file only after the recipient verifies size/hash and returns `FILE_COMPLETE`.

No multi-server cluster, direct P2P transfer, durable chat history, or read receipts are included.

## Server internals

The server is one process with five packages: `app` (startup, TLS control listener, inbound dispatcher, transport seam), `auth`, `sessions`, `presence` and `routing`. The TLS listener runs one virtual thread per connection. Every inbound UDP message is checked (session exists, ACTIVE, from the bound endpoint) and placed on a bounded lane per (session, stream); a lane is drained in order by at most one virtual thread, so streams progress independently. `SessionManager` is the single owner of session state and notifies chat, file relay, presence and transport cleanup after releasing its lock. All queues and windows are bounded and documented in [server.md](server.md) section 8; the UDP stack plugs in through `TransportAdapter` (section 9).
