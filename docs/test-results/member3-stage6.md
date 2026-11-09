# Member 3 Stage 6 verification — 2026-11-07

Baseline: imported group ZIP `5884baea7d85ef5293fc363ae7c279f4c8fffcd2` over
Member 3 `8dbc201`, plus the Stage-6 implementation in this change. Environment:
macOS, Microsoft OpenJDK 21.0.11, Maven, desktop-bundled Node.js.

| Command | Result / scope |
|---|---|
| `bash scripts/test-member3-stage6.sh` | 41 assertions PASS; real verified localhost TLS and AES-GCM reliable UDP; scripted TEST server |
| `bash scripts/check-member1.sh` | All 13 protocol/transport executable checks PASS |
| `bash scripts/test-member3-stage5.sh` | 46 bridge + 19 development mock assertions PASS |
| `node --test src/test/js/*.test.js` | 15 tests PASS |
| `bash scripts/test-member3-stage2.sh` | 27 lifecycle + 43 supervisor checks and 3 real TLS scenarios PASS |
| `bash scripts/test-member3-stage3.sh` | 47 crypto/replay assertions PASS |
| `bash scripts/test-member3-stage4.sh` | 638 ChatService assertions PASS |
| Real ClientAgent launcher/UI without Member 2 provider | Starts; token fragment removed; login stays Offline and returns SESSION_PROVIDER_NOT_READY |

Stage-6 assertions cover: missing-provider fail-closed behavior, verified TLS and
fixture endpoint/key setup, two client agents with actual encrypted UDP chat,
transport ACK without application acceptance, explicit acceptance, global
metadata with no recipient receipt, direct metadata and receipt from destination
agent through test relay, stable command IDs and no duplicate delivery,
placeholder file 501, increasing presence, heartbeat loss, pending command failure,
fresh reconnect contexts without replay, rejection of misrouted direct messages,
logout and account history isolation.

The fixture uses a trusted one-day localhost certificate generated in a temporary
directory. Temporary secrets/certificates and private launcher URLs are not stored
in this report. Fixture login has no real account/password validation, and fixture
endpoint registration is not the future production HMAC proof exchange.

Not run: Member 2 production server/account/login/binding integration, actual file
transfer or checksum E2E, 20 clients, production congestion/fault-injection demo,
and Windows execution of the new Maven-based launcher. The prior Windows shell
fix was teammate-tested; that does not certify the new Stage-6 scripts.

Follow-up: Member 5 independently reported Windows launcher + 41 assertions PASS
on `b4cda86`, but also an uncaught UDP teardown exception. See
[UDP teardown reproduction and fix](member3-udp-teardown.md). The amended Stage-6
harness now waits for binding cleanup and checks background errors before PASS.
