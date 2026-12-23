# Connection lifecycle

`ClientAgent` uses `ClientConnectionSupervisor` to coordinate the TLS connection,
login, UDP binding and cleanup. The browser observes transitions through the
[HTTP event journal](local-http-api.md). See the [session sequence](report-latex/diagrams/session-sequence.mmd).

## State flow

`DISCONNECTED -> CONNECTING -> AUTHENTICATING -> ONLINE`

- `startLogin()` means the user requested login. It **does not** open a socket.
- `tlsVerified()` must be called only after successful JSSE TLS verification of certificate and host identity.
- `sessionReady()` must be called only after successful account authentication **and** authenticated UDP binding.
- `sessionLost()` moves `ONLINE -> RECONNECTING`; a supervisor closes old session resources, fails pending work once, and requires fresh credentials for `retry()`.
- `retry()` moves `RECONNECTING|FAILED -> CONNECTING`; the caller supplies fresh credentials.
- `fail("TIMEOUT")` (or another stable uppercase code) moves `CONNECTING|AUTHENTICATING|RECONNECTING -> FAILED`.
- `logout()` returns to `DISCONNECTED` from any state and is idempotent. The supervisor cancels tasks/operations and closes sockets.

The state machine intentionally does not own I/O or run callbacks. Its caller owns routing each returned `ConnectionTransition` into the single ordered UI event dispatcher, producing `CONNECTION_CHANGED` events with the current state; never put credentials or keys in the event. Transitions are synchronized, but **if multiple threads call it**, the caller must serialize dispatch in state-transition order to avoid reordering visible UI events.

## Concurrent logout

Blocking work runs on virtual threads. A short lock protects state transitions.
Each login attempt captures the current epoch. Logout advances the epoch, closes
resources and invalidates late completions, so a delayed bind cannot reopen a
session after logout. The server also invalidates a previous session when a new
login succeeds for the same account.

## Failure checks

Run `bash scripts/test-connection.sh` to check transitions, mocked login and
binding outcomes, and a real TLS handshake. The TLS fixture checks certificate
trust and hostname mismatch. Run `mvn -Dtest=ServerEncryptedChatTest test` for
the real login, UDP bind and messaging path.
