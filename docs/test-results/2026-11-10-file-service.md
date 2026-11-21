# Member 4 verification — 2026-11-10 (Asia/Ho_Chi_Minh)

Status: PASS for the scopes below; production file E2E NOT RUN.

## Base and environment

- Git base: `881a0372c7ca86f82d9013e71fe46d3204060005` (`main`), fetched from origin
  before preparing this branch. Existing team code is retained unchanged.
- Operator: Codex. macOS / Darwin arm64; Temurin JDK 21.0.13+9; Maven 3.9.9.
- Worktree used for verification: `/tmp/streamcollab-member4-submit`.
- JDK/Maven and dependency cache are outside the repository. No generated classes,
  credentials, large fixtures or runtime logs are part of this contribution.
- Earlier ZIP validation used an older base; its 71-test result is superseded by
  this branch's 76-test run. The later review on 881a037 before the storage fix had
  74 passing tests but a separate race probe reproduced a startup failure.

## Commands and results

Focused run:

```sh
JAVA_HOME=/tmp/member4-tools/jdk-21.0.13+9/Contents/Home \
  /tmp/member4-tools/apache-maven-3.9.9/bin/mvn -q -o \
  -Dmaven.repo.local=/tmp/member4-m2 test \
  -Dtest=FileServiceTest,AimdControllerTest,SessionStorageTest,SessionStorageConcurrencyTest,BoundedFileTasksTest,ReliableFilePortTest,FileRelayCompatibilityTest
```

Full run, from the same source:

```sh
JAVA_HOME=/tmp/member4-tools/jdk-21.0.13+9/Contents/Home \
  /tmp/member4-tools/apache-maven-3.9.9/bin/mvn -q -o \
  -Dmaven.repo.local=/tmp/member4-m2 test
```

The full suite was allowed to open localhost sockets for existing server integration
tests. Portable rerun with JDK 21 and Maven on PATH:

```sh
bash scripts/test-file-service.sh
mvn test
```

| Suite | Tests | Failures / errors |
|---|---:|---:|
| FileServiceTest | 10 | 0 / 0 |
| AimdControllerTest | 1 | 0 / 0 |
| SessionStorageTest | 1 | 0 / 0 |
| SessionStorageConcurrencyTest | 2 | 0 / 0 |
| BoundedFileTasksTest | 2 | 0 / 0 |
| ReliableFilePortTest | 3 | 0 / 0 |
| FileRelayCompatibilityTest | 1 | 0 / 0 |
| Existing project tests | 56 | 0 / 0 |
| **Total** | **76** | **0 / 0** |

No skipped tests were reported. Counts are JUnit methods, not individual loop inputs.
Maven does not automatically execute the separate main-method `*Check` programs or
browser JS tests; this record does not claim those were rerun.

## Evidence and boundaries

- MockTransportPair: 0, 1, 32767, 32768, 32769 and 104857600 bytes; binary seed 17.
  Files.mismatch verifies byte equality; FileService verifies offered SHA-256.
  Empty SHA-256: `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`.
- Duplicate chunks do not increase progress. Sender completion waits for the
  recipient's FILE_COMPLETE; a late cancel preserves the verified receive file.
- Regressions cover hash failure, offset failure, conflicting duplicate, hash I/O
  failure, timeout, session loss, admission, UTF-8 filename boundaries and error codes.
- Failed reject/cancel/complete sends still close the stream. A failed completion
  notification retains the recipient's verified file without asserting sender success.
- Bounded task tests reject overflow before execution and interrupt on shutdown.
  Adapter tests cover 32-send admission, retry identity/buffer ownership and closure
  while opening a stream. The adapter never consumes receive events.
- Storage regression: 25 groups of eight simultaneous startup/close operations
  preserve live data and leave only the persistent root guard. A child JVM holds a
  session while the parent creates another; killing the child allows the next
  constructor to reap the abandoned directory. Unmarked directories remain untouched.
  The original external FileService race probe also ran 100 groups of eight session
  lifecycles after the fix and reported zero failures (800 starts).
- AIMD uses explicit timestamps to check pacing, loss recovery, late ACK, discard
  and reset. This is correctness coverage, not throughput/fairness benchmarking.
- Relay compatibility: two FileService instances pass control through MessageCodec
  and WireMapping into the existing Router/FileRelay and back. 0 and 32769 bytes
  (seed 31) reach COMPLETED and match. Sender identity now comes from the decoded
  FileOfferBody.senderId, with an assertion on the recipient envelope; no out-of-band
  sender fixture is used. This is in-memory application integration, not encrypted
  UDP/browser file E2E. Existing encrypted-chat tests also run in the full suite.
- Fixtures are temporary and cleaned by JUnit/service closure. Build evidence is
  generated under `target/surefire-reports/`, which remains Git-ignored.

## Remaining verification gates

- Member 1: configure AimdController per peer through the existing provider/adapter
  factories and test actual feedback, pacing, retry/loss and simultaneous chat.
- Member 3: route FILE events, use sender_id from the authenticated server message,
  enforce session/stream identity, and connect file-service lifecycle and backpressure.
- Members 3/5: streaming upload/download, HTTP event mapping and browser E2E.
- Windows, real disk-full conditions, multi-machine performance/fairness and all
  possible cancel/complete or storage crash interleavings have not been tested.

This contribution is a module/integration handoff. It does not claim the complete
production file flow or all original Member 4 acceptance criteria are finished.
