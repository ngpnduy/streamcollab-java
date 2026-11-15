# Local system runner

Run `node scripts/run-member5-system-check.cjs --clients 20 --seed 20261115 --execute true`.
It executes real local HTTP/TLS/UDP tests, records environment and seed, and saves PASS/FAIL and logs.
Use `--clients 2` for file/chat/fault acceptance alone.
See `docs/member5-system-runbook.md` for manual and automated workflows.
