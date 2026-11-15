# System readiness

The live login provider, file service, browser API integration and network simulator are implemented.
The system runner supports executable acceptance tests with `--execute true`.

Run `mvn test`, the standalone transport and Stage-5/6 scripts, and the JavaScript tests.
Use `docs/member5-system-runbook.md` for repeatable execution and `docs/test-plan.md` for coverage.
Historical evidence under `docs/test-results/` retains the scope and limitations of each original run.

For a live demonstration, follow the root README with separate server and Agent processes.
Review the resulting UI and compare source/download hashes. Multi-machine LAN behavior requires a separate
environment-specific run. Loopback functional evidence does not establish Internet throughput or fairness.
