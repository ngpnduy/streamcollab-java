# UDP teardown race: reproduction and fix

## Report

Member 5 tested `b4cda86` on Windows 11, Oracle JDK 21.0.10 and Maven 3.10.0
(versions as reported by the teammate). Stage 6 passed its 41 assertions, the
launcher opened the UI on Chrome, and login correctly returned
SESSION_PROVIDER_NOT_READY. However, background teardown still printed:

```text
UDP send worker is closed.
UdpSendWorker.Port.offerOwned -> PeerDispatcher.dispatchNext -> PeerLoop.run
```

Passing foreground assertions did not prove clean background shutdown.

## Root cause and behavior change

1. Checking `Port.isOpen()` and offering DATA/ACK are separate operations. The
   send worker can close between them. Previously the offer threw an unchecked
   exception. Closed-port offers now return false under the same lifecycle lock
   as close, without taking ownership or reserving an I/O result. Rejected DATA
   remains pending, and rejected ACK is not marked sent.
2. On its next iteration the peer owner detects the closed endpoint. It exits
   normally through cleanup and fails pending operations/its termination future
   with typed IO_ERROR (or normal cancellation if shutdown was requested),
   instead of rethrowing this expected lifecycle condition as an uncaught error.
   Unexpected runtime/errors still propagate; there is no blanket exception filter.
3. SecureUdpBinding previously closed socket/worker before requesting peer-loop
   shutdown, and erased crypto while a peer owner could still be sealing a packet.
   It now stops transport admission/owners first, closes I/O, and erases crypto
   only after owner and send-worker termination. Cleanup is asynchronous and
   idempotent; it does not block the HTTP/API lock waiting for owner threads.

`UdpTranport.shutdown()` exposes owner cleanup completion while `close()` remains
nonblocking. `SecureUdpBinding.termination()` includes owners, the send worker
and crypto cleanup. These futures report unexpected cleanup failures.

## Verification performed locally

Environment: macOS, JDK 21. Windows execution of this new patch is NOT RUN locally.

Before the production fix, the new closed-DATA regression failed deterministically
with the original `IllegalStateException: UDP send worker is closed` in
Port.offerOwned/PeerDispatcher.tryDispatch. The test also uses a latch to force
worker closure after the peer's open check and before dispatch, without relying
on scheduler timing or repeatedly racing threads until a failure happens.

After the fix:

| Command | Result |
|---|---|
| `bash scripts/test-member3-stage6.sh` | Five teardown scenarios PASS, 41 integration assertions PASS, every UDP binding terminated, no uncaught background exception |
| `bash scripts/check-member1.sh` | All 14 executable protocol/transport checks PASS (including UdpTeardownCheck) |
| `git diff --check` | PASS |

The five teardown scenarios cover closed DATA, closed ACK, the forced peer-owner
race with pending-send failure, actual crypto lifetime during an in-flight
binding close, and preservation of unexpected programming-error reporting.

Stage 6 now runs UdpTeardownCheck before the existing integration test. Its
integration harness retains all created bindings, awaits their termination,
and fails if cleanup futures or captured background exceptions report errors.
It prints PASS only after this gate, rather than exiting immediately after the
41 foreground assertions.

## Member 5 Windows retest

After pulling the fix on the Member 3 branch, run in Git Bash with JDK 21/Maven:

```sh
bash scripts/test-member3-stage6.sh
```

Expect five teardown PASS lines, the original 41 integration assertions and:

```text
PASS: all UDP bindings terminated; no uncaught background exception
```

There should be no uncaught shutdown stack trace. Record commit, tool versions,
exit code, stdout and stderr; remove any private launch URL/token. Launcher and
UI retest is optional unless a new startup issue appears; this patch changes
transport shutdown, not the missing Member 2 provider or login schema.
