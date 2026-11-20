# Windows re-run — 2026-11-20

Status: PASS (with one documented environment workaround; its cause was corrected on 2026-11-20, see below)

- Case/system IDs: full JUnit suite (including `SystemAcceptanceTest`, `ServerEncryptedChatTest`), JavaScript UI tests
- Commit: `1805bd1` (`main` after PR #6, final chat UI)
- Operator: Member 5
- Environment: real localhost, single machine
- JDK / Maven / OS: Oracle JDK 21.0.10, Apache Maven 3.10.0, Windows 11 Home (10.0.26300), Git Bash; Node.js for UI tests
- Purpose: confirm that the final `main` (CUBIC transport + redesigned UI) still passes on Windows; the 2026-11-15
  acceptance record was produced on macOS only.

## Commands

```sh
node --test src/test/js/*.test.js
mvn -q test
# re-run of the two tests that failed with the environment error below:
mvn -q -o test -Dtest='SystemAcceptanceTest,ServerEncryptedChatTest' \
  -DargLine="-Djdk.net.unixdomain.tmpdir=<directory whose path contains no spaces>"
```

## Results

| Check | Result |
|---|---|
| JavaScript UI tests | 24 tests, 24 passed |
| `mvn test`, first run | 84 tests: 82 passed, 0 failures, 2 errors (`SystemAcceptanceTest`, `ServerEncryptedChatTest`) |
| Re-run of the 2 tests with `jdk.net.unixdomain.tmpdir` set | `ServerEncryptedChatTest` 2/2 passed (7.9 s); `SystemAcceptanceTest` 1/1 passed (607 s) |
| Combined | 84/84 JUnit tests pass on Windows |

## The two errors in the first run

Both errors were `java.io.IOException: Unable to establish loopback connection`, raised while the **test's
`java.net.http.HttpClient`** was being built, before any StreamCollab code ran:

```text
HttpClientImpl$SelectorManager -> Selector.open -> WEPollSelectorImpl -> PipeImpl
Caused by: java.net.SocketException: Invalid argument: connect  (UnixDomainSockets.connect0)
```

On Windows the JDK builds a selector's wakeup pipe from a Unix-domain socket in the temporary directory.
A standalone `Selector.open()` reproduced the failure on this machine, both inside and outside the tool sandbox, whenever
the socket directory was `%TEMP%` or one of its subfolders, with the short (8.3) and the long profile path alike. The
same call succeeded with `jdk.net.unixdomain.tmpdir` pointing at the project's `target/` folder, **although that path
contains a space**. The first version of this record blamed the space in the profile path; that was wrong. The root
cause inside `%TEMP%` was not identified (likely a local permission or filter on that folder). It is a JDK/environment
issue, not a StreamCollab defect. Workaround: `-DargLine=-Djdk.net.unixdomain.tmpdir=target/uds`; the system runner
now adds it automatically on Windows.

## Observations

- `SystemAcceptanceTest` took about 607 s on this Windows laptop versus about 148 s on the macOS machine of the
  2026-11-15 run. Do not run it live during the oral examination; show the recorded result instead.
- Generated fault-suite evidence (`target/system-acceptance.md`, seed 20261115) — every file passed SHA-256 verification
  with the same hashes as the 2026-11-15 record:

| Case | Size (B) | Datagrams sent | Dropped | Duplicated | Reordered | Result |
|---|---:|---:|---:|---:|---:|---|
| baseline | 0, 32 767, 32 768, 32 769 | – | 0 | 0 | 0 | PASS |
| baseline (streamed HTTP + UDP, disk compare) | 104 857 600 | 254 650 | 0 | 0 | 0 | PASS |
| loss 5 % | 65 537 | 315 | 20 | 0 | 0 | PASS |
| delay 50 ms | 65 537 | 288 | 0 | 0 | 0 | PASS |
| duplicate 3 % | 65 537 | 244 | 0 | 5 | 0 | PASS |
| reorder 5 % | 65 537 | 246 | 0 | 0 | 15 | PASS |
| combined (5 % loss, 50 ms, 2 % dup., 3 % reorder) | 65 537 | 418 | 20 | 12 | 9 | PASS |

  Datagram counts differ slightly from macOS because thread/OS scheduling changes packet counts; the seeds are the same.
- The 100 MiB file repeats one random 32 KiB block (= the agent chunk size), so it verifies size and integrity but not
  chunk order. The 65 537-byte fault-suite files are fully random and do cover ordering under loss and reordering.

## System runner on Windows (after the runner fix)

`node scripts/run-member5-system-check.cjs --clients 2 --seed 20261115 --execute true` — **PASS** in about 10.6 minutes
(`ServerEncryptedChatTest` 2/2, `SystemAcceptanceTest` 1/1). The runner passed
`-DargLine=-Djdk.net.unixdomain.tmpdir=target/uds` and copied `system-acceptance.md`. Before the fix the runner could not
work on this machine: Node.js 24 refuses to spawn `mvn.cmd` without a shell (`EINVAL`, checked directly), and without the
`argLine` the two tests fail as described above. The 20-client mode was not run.

## Limits

Single machine over loopback; the fault injector runs in-process on the encrypted UDP path. No multi-machine LAN run,
throughput or fairness measurement is claimed. The browser walkthrough was not repeated in this run.
