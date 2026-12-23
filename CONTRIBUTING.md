# Contributing to StreamCollab

Use JDK 21, Maven 3.9+, Bash and Node.js 22. Start with the
[quick start](README.md#quick-start) and [component boundaries](docs/architecture.md).

## Project layout

| Path | Responsibility |
|---|---|
| `src/main/java/org/streamcollab/client/` | Session supervisor, chat, file service and loopback HTTP bridge |
| `src/main/java/org/streamcollab/server/` | TLS login, sessions, presence, routing and file relay |
| `src/main/java/org/streamcollab/shared/` | Codecs, security, reliable UDP and congestion control |
| `src/main/resources/ui/` | Browser HTML, CSS and JavaScript served by the agent |
| `src/test/java/` and `src/test/js/` | Unit, integration, protocol and browser-state checks |

Keep shared code independent of the application and UI. Preserve per-stream
ordering, bound new queues and release session-owned resources on cancellation.
For wire changes, update the [protocol](docs/protocol.md) and test both peers,
including malformed frames and timeouts.

## Before opening a pull request

1. Create a focused branch from `main`. Use descriptive English names, comments and commit messages.
2. Run `mvn -B clean verify`, `node --test src/test/js/*.test.js` and the relevant [standalone checks](scripts/README.md#checks).
3. Describe the behavior change and how to reproduce it. For network tests include the seed and topology.
4. Review the diff for credentials, launch URLs, private keys and runtime data. Keep generated output local.

The [original technical report](docs/report-latex/) records a fixed revision.
Document current behavior in the engineering guides under `docs/`.
