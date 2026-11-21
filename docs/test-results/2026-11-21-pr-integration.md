# PR integration review — 2026-11-21

PR #8 provides functional file names; PR #7 updates the system runner, fixture generator and report. The integration keeps the functional names and preserves `task_assignment.md`.

Review fixes:
- Resolve rename/content conflicts in the runner and fixture generator. Update new documentation/test references to the current names, including `twenty-udp-sessions.md`.
- Reject spaces, shell operators and expansion characters in the Windows selector-directory override before assembling the cmd.exe command. A regression test covers unsafe inputs and a valid Windows path.
- Correct the report's byte-valued CUBIC formula and remove the unsupported claim that CUBIC is never slower than AIMD. Credit counts fragments while congestion budgets count bytes.

Validation on macOS / Temurin JDK 21.0.13:
- JavaScript suite: 26 tests passed.
- Updated runner with `--clients 20 --seed 20261115 --execute true`: four integration test methods passed, including 20 real UDP sessions, 100 MiB transfer and fault profiles.
- Bundle: `runtime/system-acceptance/run-2026-11-21T04-37-17-861Z/`. Both generated evidence files were copied; no missing evidence.
- Fixtures: three executions verified every file's size/SHA-256; same seed reproduced identical manifests, a different seed changed large-file content, adjacent 32 KiB blocks differed.
- No Java application changes relative to merged PR #8; its full 84-test regression record remains applicable.

The Windows argument-builder paths were unit tested here; Windows execution itself relies on the separately recorded 2026-11-20 run and was not repeated on this Mac. The archived November 14 PDF is not rebuilt; the current LaTeX report remains in `docs/report-latex/`.
