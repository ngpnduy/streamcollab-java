# StreamCollab documentation

[Run two clients](../README.md#quick-start) · [Configuration](../config/README.md) · [Test guide](testing.md)

| Question | Reference |
|---|---|
| Where does each component run? | [Architecture](architecture.md) and [design decisions](design-decisions.md) |
| What goes on the wire? | [Packet layout, ACKs, streams and congestion control](protocol.md) |
| How does a login become an active UDP session? | [Connection lifecycle](connection-lifecycle.md) and [security](security.md) |
| How are messages routed and queues bounded? | [Server internals](server.md) |
| When is a file safe to download? | [File transfer](file-transfer.md) |
| How does the browser interact with the agent? | [Local HTTP API](local-http-api.md) and [state machines](state-machines.md) |

## Diagrams

- [System overview](diagrams/architecture.mmd), [stream states](diagrams/transport-stream.mmd) and [packet states](diagrams/transport-packet.mmd)
- Sequence diagrams for [session setup](report-latex/diagrams/session-sequence.mmd), [chat](report-latex/diagrams/chat-sequence.mmd) and [file transfer](report-latex/diagrams/file-sequence.mmd)

## Original technical report

[PDF](report-latex/main.pdf) · [LaTeX sources](report-latex/) · [Recorded test results](test-results/)

The report preserves the code listings and measurements from its original revision.
For excerpt verification, use the source tree from the recorded commit. The checker
compares whole-file hashes, including comments.

```bash
git clone --local --no-checkout . ../streamcollab-report-source
git -C ../streamcollab-report-source checkout --detach d1b069ea5323f3c96215a514db12564e060dfcf4
python3 docs/report-latex/verify-excerpts.py ../streamcollab-report-source
```

Run these commands from the root of a full clone. The [report build instructions](report-latex/README.md) list the optional LaTeX dependencies.
