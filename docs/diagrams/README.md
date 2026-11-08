# Diagram sources

Mermaid sources can be rendered by compatible Markdown viewers and exported for the final report. Edit sources before regenerating figures.

- [Architecture](architecture.mmd): Member 2.
- [Direct chat sequence](chat-sequence.mmd): Members 1/2/3.
- [File sequence](file-sequence.mmd): Members 1/2/4.
- [Session sequence](session-sequence.mmd): Members 2/3 (login, UDP binding, heartbeat, expiry).
- Lifecycle diagrams are maintained in [state machines](../state-machines.md).

Sequences show application-level messages. Transport ACK/retry traffic is intentionally summarized and is not equivalent to application delivery/completion.
