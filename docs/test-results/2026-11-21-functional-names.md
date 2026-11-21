# Functional naming verification — 2026-11-21

Branch: `codex/functional-file-names`, based on `1805bd1`, with the naming changes in the working tree. Environment: macOS/Apple Silicon, Temurin JDK 21.0.13. Existing Maven dependencies were used offline.

- 41 tracked files renamed by responsibility. All tracked paths are free of member-number naming; historical ownership and branch references are preserved.
- `task_assignment.md` remains byte-identical to the starting checkout. Personal notes, patches and the root `.gitignore` change are excluded.
- `node --test src/test/js/*.test.js`: 24 passed.
- `node scripts/run-system-acceptance.cjs --clients 20 --seed 20261115 --execute true`: PASS, four integration test methods, including 20 real UDP sessions, 100 MiB file and six network profiles. Bundle: `runtime/system-acceptance/run-2026-11-21T04-27-50-514Z/`. The renamed `twenty-udp-sessions.md` was copied into the bundle successfully.
- Remaining JUnit tests: PASS. Aggregate Surefire reports: 84 tests, zero failures/errors/skips.
- Renamed scripts `check-transport.sh`, `test-connection.sh`, `test-udp-security.sh`, `test-chat-service.sh`, `test-http-bridge.sh`, and `test-client-agent.sh`: PASS.
- `generate-file-fixtures.cjs 32768`: eight fixtures generated under `runtime/file-fixtures/`; every size and SHA-256 rechecked, including 100 MiB.
- Storage regression confirms that new ownership markers allow cleanup of new abandoned storage, while old markers do not authorize deletion of an older Agent's files. Existing concurrency/process-lock tests pass.
- Shell syntax checks: PASS. All seven report excerpts match the source hashes. Both the external report and `docs/report-latex/` compile with the new command names; the changed PDF page was visually checked.

These are local regression results, not a new three-machine LAN demo. Report experiment dates remain unchanged. Older runtime artifacts and the archived November 14 PDF retain their historical context; current commands are in `docs/file-naming.md` and the current LaTeX report.
