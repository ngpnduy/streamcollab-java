# Functional file names

Scripts and documents are named by behavior, not by the contributor who originally owned them. Team ownership and the historical task assignment are preserved. `task_assignment.md` is unchanged.

## Current commands

```sh
bash scripts/check-transport.sh
bash scripts/test-server.sh
bash scripts/test-twenty-sessions.sh
bash scripts/test-connection.sh
bash scripts/test-udp-security.sh
bash scripts/test-chat-service.sh
bash scripts/test-http-bridge.sh
bash scripts/test-client-agent.sh
bash scripts/test-file-service.sh
node scripts/run-system-acceptance.cjs --clients 20 --seed 20261115 --execute true
node scripts/generate-file-fixtures.cjs 32768
```

New acceptance bundles go under `runtime/system-acceptance/`; generated fixtures go under `runtime/file-fixtures/`. The twenty-session test writes `target/twenty-udp-sessions.md`, overridable with `-Dstreamcollab.sessionsReport=<path>`.

## Storage and existing artifacts

New file sessions use `.streamcollab-owner` and `.streamcollab-root.lock`. The reaper still touches only directories carrying its own ownership marker and never removes an unmarked directory. Older ownership markers are deliberately not migrated or reaped by the new version, so a new process cannot delete an old process's live storage. Stop old agents normally before upgrading so they clean up their own sessions. Any abandoned old directories require separate cleanup after all old agents have stopped. Existing runtime logs and external historical paths are not renamed.

## Reports

`docs/report-latex/` contains the editable HCMUT report, diagrams and compiled PDF. Its updated command names correspond to this branch; the measured results keep their original dates. Contributor names in the workload table and historical branch names remain provenance, not current file names.
