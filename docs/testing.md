# Verification

Use JDK 21, Maven 3.9 or later, Bash and Node.js 22. Run from the repository root.
The integration tests create temporary accounts and certificates and use
OS-assigned loopback ports. No running server or demo accounts are required.

```bash
mvn -B clean verify
node --test src/test/js/*.test.js
bash scripts/check-transport.sh
```

Maven runs JUnit and builds the JAR. The standalone protocol checks use Java
entry points outside JUnit discovery. The [script index](../scripts/README.md)
lists additional component checks run in CI.

## Reproduce the system checks

```bash
node scripts/run-system-acceptance.cjs --clients 20 --seed 20261115 --execute true
```

Without `--execute true` the runner only prepares a plan. With it, the runner
starts Maven and copies evidence to a fresh `runtime/system-acceptance/run-*/`
directory. Check `result.md`, the Maven exit status and the generated evidence.
The two-client mode omits the twenty-session test.

| Test | What to verify |
|---|---|
| `ServerEncryptedChatTest` | Two clients bind over UDP, exchange group and direct messages, and deliver chat while a file fragment is held back. |
| `ServerTwentyUdpSessionsTest` | 20 sessions, 380 unique group deliveries, 10 correctly routed direct receipts, four fresh logins after disconnect and bounded slow-consumer queues. |
| `SystemAcceptanceTest` | Byte equality and SHA-256 after HTTP upload, UDP relay and download. Sizes include 0, 32,767, 32,768, 32,769 and 104,857,600 bytes. |

The twenty-session test runs real sockets in one JVM. The large transfer and
fault profiles run separately with two clients. These results do not establish
WAN throughput or a maximum server capacity.

## Fault injection

`ImpairedDatagramIo` schedules encrypted datagrams on the original sockets.
Each socket has a seeded random generator and a 256-datagram queue. Overflow
counts as loss. Both client and server sends pass through the fixture, except
for the client's initial bind request. Timing and retry order can change the
number of decisions for a given seed.

| Profile | Loss | Delay | Duplicate | Reorder |
|---|---:|---:|---:|---:|
| Loss | 5% | 0 | 0 | 0 |
| Delay | 0 | 50 ms | 0 | 0 |
| Duplication | 0 | 0 | 3% | 0 |
| Reordering | 0 | 0 | 0 | 5% |
| Combined | 5% | 50 ms | 2% | 3% |

Each impaired run uses 65,537 bytes. Inspect `target/system-acceptance.md`
for observed packet counts and hashes. `target/twenty-udp-sessions.md` records
routing, reconnects and peak queue sizes.

## Browser check

Follow the [quick start](../README.md#quick-start). Confirm both accounts appear
online, send a group message, then send a direct message. Offer a file to the
other account, accept it, download the verified copy and compare its bytes.
Repeat with a declined offer. Sign out and check that presence updates.

## Historical records

These records describe the revisions and environments named in each file.

- [Twenty UDP sessions](test-results/2026-11-14-twenty-udp-sessions.md)
- [System acceptance and browser check](test-results/2026-11-15-system-acceptance.md)
- [Windows rerun](test-results/2026-11-20-windows-rerun.md)
- [Runner and fixture integration](test-results/2026-11-21-pr-integration.md)
