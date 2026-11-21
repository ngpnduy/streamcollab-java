# Member 5: API notes and demo talking points

These notes explain the current design. The authoritative contract is `local-http-api.md`; unfinished schemas still need Member 3's agreement.

## How the UI will connect

The browser calls a Java agent on the same computer. That agent handles TLS, UDP and the session with the central server. JavaScript handles inputs and screen updates. The current `api.js` only changes in-memory data; it does not call any of the endpoints below.

| Endpoint | What the UI needs it for |
|---|---|
| POST /api/login | Send server address and account credentials; show the returned session state. |
| POST /api/logout | End the session and cancel pending work. |
| GET /api/state | Load a consistent snapshot and its event cursor. |
| POST /api/messages | Submit a chat command with a request ID; HTTP 202 returns a message ID, not proof of recipient delivery. |
| POST /api/uploads | Stage raw file bytes on the local agent and obtain an upload ID. |
| POST /api/transfers | Offer that staged file to a specific recipient. |
| POST /api/transfers/{id}/accept | Accept an offer into the agent's safe download directory. |
| POST /api/transfers/{id}/reject | Decline an incoming offer. |
| POST /api/transfers/{id}/cancel | Request cancellation of an active transfer. |
| GET /api/events?after={cursor} | Wait for changes after the last processed cursor. An empty result is a normal poll timeout. |
| GET /api/transfers/{id}/download | Download a received file only after verification succeeds. |

On RESYNC_REQUIRED, reload the snapshot and continue from its cursor. Do not guess missing events. Preserve request_id when retrying the same command within the agreed deduplication window. A new intentional message needs a new request ID.

Before integration, agree on complete snapshot/event JSON, token bootstrap, upload headers and limits, error/status mapping, deduplication duration and cursor expiry with Member 3. Mock fields such as string-valued target and display-name login are internal conveniences, not the wire contract.

## Short presentation script

“My part is the browser UI and system validation. I started with an in-memory preview so we could discuss the screens while the Java agent was being implemented. The preview lets us try chat and file states, but it does not send packets or verify files.

“I keep server acceptance separate from recipient delivery. For files, reaching 100% is followed by verification; completion should come only after the recipient confirms integrity. In this preview, those transitions are driven by timers.

“Our integrated demo will use three clients. We start with login and presence, then global and direct chat, then a file transfer while chat continues. A controlled lost segment shows recovery on the file stream. Finally, a disconnect shows cleanup and a fresh session. Each scenario answers a specific correctness question.

“I record the commit, setup, file hashes and fault settings so another teammate can repeat the run. A separate local runner will exercise 20 clients. That demonstrates functional concurrency, not real-world network capacity.”

Use your own words when presenting. Only describe the integrated scenarios as completed after running them.

## Questions to prepare for

- Why long polling? It fits the agreed HTTP bridge and avoids prohibited WebSockets. It costs repeated HTTP requests and needs cursor recovery.
- Why a local agent? Browser JavaScript cannot directly implement the project's ordinary TCP/UDP socket client. The Java agent owns that work.
- Why a mock? It allows early UI feedback. Its limitation is that successful screens say nothing about the real transport.
- Why no transfer resume? The team's baseline explicitly restarts failed transfers after reconnect; resume requires additional protocol and storage state.
- Is encryption end-to-end? No. The central relay decrypts and encrypts per destination; it is client-server encryption.
- What does disabling Send prove? It prevents overlapping UI submissions. Backend deduplication still needs its own integrated test.

## Preview rehearsal

1. Serve `src/main/resources/ui` locally and open the page. Use a fictional display name.
2. Send one global and one direct message; explain the different status labels.
3. Preview an incoming offer, accept it, and explain that progress and verification are simulated.
4. Repeat with cancellation, rejection and reconnect during transfer.
5. Refresh the page to reset in-memory state. A downloaded sample file remains on disk; refresh does not remove it.

The current preview does not support seeded network faults, real accounts, long polling or 20 connected agents. For the eventual integrated reset, follow `demo-plan.md` and verified startup commands, using separate runtime folders per client.
