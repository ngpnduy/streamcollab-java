# Member 5 system check runbook

This is the shared checklist for the two-client walkthrough and the 20-session check. It records what actually ran and keeps unfinished integration work visible. A prepared report is not a passing result.

## Prepare a run

From the repository root:

```sh
node scripts/run-member5-system-check.cjs --clients 2 --base-port 8766 --seed 20261108
```

For the 20-session scenario:

```sh
node scripts/run-member5-system-check.cjs --clients 20 --base-port 8800 --seed 20261108
```

An explicit `--output` must name a new directory. Every report lists the direct-message sender and recipient pairs in both formats.

The command creates a private folder under `runtime/member5-system/`. It contains:

- `run.json`: commit, Java/OS details, seed, ports, accounts and current integration gates;
- `result.md`: a short human-readable record for expected and actual results;
- one runtime directory per client so sessions cannot share local state by accident.

Passwords and launcher tokens are never accepted as command-line options and are not copied into the report. Keep screenshots cropped so private launcher URLs stay out of evidence.

## Before calling a scenario ready

- Member 2 supplies test accounts, a server command and a working login/session contract.
- Member 3 supplies a live Client Agent launcher and trusted incoming chat/receipt events.
- Member 4 supplies the file service and final file-state schema.
- Member 1 supplies the agreed loss, delay, duplication and reordering hook.

If one of these is missing, leave the affected case as **Waiting for integration**. Do not substitute mock receipts, preview progress or generated downloads for real evidence.

## Two-client check

1. Start the server, then two agents with different accounts, HTTP ports and runtime directories.
2. Confirm both clients reach Online and presence names the correct peer.
3. Send one global message and confirm it appears once in the global conversation.
4. Send a direct message in both directions. Confirm each message appears once and only in the intended conversation.
5. Confirm the UI keeps transport acknowledgement, server acceptance and recipient delivery distinct.
6. Disconnect one client, wait for the agreed timeout, then reconnect with a fresh session. Confirm stale events do not return.
7. Stop both agents and the server. Record clean shutdowns and any leftover processes or files.

## Twenty-session check

Use headless agents; do not open 20 browser windows.

1. Start clients at a bounded rate and count Online, failed and timed-out logins.
2. `user01` sends one global message. Count unique deliveries and duplicates.
3. `user02` through `user11` send direct messages to the fixed recipients listed in run.json and result.md.
4. Disconnect clients 05, 10, 15 and 20. Confirm the remaining sessions stay usable.
5. Reconnect those accounts with new sessions and verify the server does not need a restart.

Record counts rather than impressions: attempted logins, successful logins, logical sends, unique deliveries, duplicates, defined failures and clean shutdowns.

## File and impaired-network checks

Generate files only after Member 1 and Member 4 confirm the actual chunk size:

```sh
node scripts/generate-member5-fixtures.cjs <chunk-size>
```

Exercise the empty, binary, boundary-minus, boundary, boundary-plus and 100 MiB files. A transfer is complete only after the received size and SHA-256 match the manifest. Cancellation, disconnect and hash mismatch must leave no downloadable partial file.

Run a no-fault baseline first. Then apply loss, delay, duplication and reordering one at a time before the agreed combined case. Save the seed and actual fault trace. The pass condition is functional recovery without duplicate application delivery, not a latency benchmark.

## Evidence handoff

Copy the completed `result.md` into `docs/test-results/` only after removing tokens, passwords, machine-specific private paths and unrelated personal information. State whether the result came from preview, Java mock, localhost integration or LAN integration.
