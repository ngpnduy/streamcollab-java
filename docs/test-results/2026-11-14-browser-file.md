# Member 3 browser file acceptance

Tested source: `67576f9` (team main, includes Member 3 file integration `8313723`).
Environment: macOS, JDK 21, Opera headless (Chromium 155.0.8059.85).
Two browser tabs used separate live Client Agent processes and test accounts
Alice and Bob. Both agents connected to the team server over TLS and authenticated
UDP on loopback. The browser drove the packaged UI controls.

| Scenario | Observed result |
|---|---|
| Open private launcher URLs and sign in | Both agents online. Browser cleared both URL fragments. |
| Alice shares a 32,769-byte binary file | Bob sees the offer. Download is unavailable before verification. |
| Bob accepts and downloads | Both tabs reach COMPLETED. The downloaded bytes match the source. |
| Bob declines a second offer | Both tabs show REJECTED. |
| Alice cancels a third offer | Both tabs show CANCELLED. |
| Stop the server with another offer pending | Bob sees FAILED, the sign-in form reappears, and download is disabled. |
| Restart the server and sign in again | Both accounts reconnect. Bob's new session has no old transfers. |

Source and download SHA-256:
`6fc2f14625bc86370e5024c47bfa390ae030c8bdd71f68b55439fd4fb0e5ec21`.
The input was generated with Python `random.Random(77).randbytes(32769)`.

To reproduce, use the README's server and client setup, start two agents with
separate HTTP ports, and open one tab per private launcher URL. Follow the
scenarios above and compare source and downloaded bytes or SHA-256. Use a
disposable local server for the stop/restart case. This run covers two tabs in
Opera on macOS. Windows browser and cross-machine behavior were outside this run.

Follow-up: the full Maven suite initially hit a transient local UDP port
collision in the 20-client test. The client now retries socket connection
with a fresh ephemeral port before sending the authenticated bind. After the
change, the full Maven suite passed (78 tests). Stage 5, Stage 6, the transport
checks and 23 JavaScript tests also passed on the integrated checkout.
