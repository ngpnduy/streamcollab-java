# Seeded network simulator

The executable fixture is `src/test/java/org/streamcollab/fixtures/ImpairedDatagramIo.java`.
Inject its factory into `ReliableUdpAdapter` and `ServerSessionProvider`.
It schedules encrypted UDP datagrams on their original sockets. Source addresses, AEAD authentication,
replay checks and session binding remain in the real transport path.

Each socket has a seeded random generator and a maximum of 256 queued datagrams.
Loss drops a datagram, duplication schedules an identical copy, delay schedules a later send,
and reordering adds extra delay to selected packets. Queue overflow is counted as a drop.
The fixture records send/drop/duplicate/reorder counts, peak queue depth and I/O errors.

`SystemAcceptanceTest` applies the simulator to server sends and client sends (DATA and ACK).
The client's initial bind request uses the bootstrap socket directly; the server's bind reply uses the simulator.
The fixed seed reproduces the decision sequence for a given send order. OS scheduling and retry timing can change
the total number of decisions, so the evidence includes actual observed counts.

Run:

```sh
mvn -Dtest=SystemAcceptanceTest -Dstreamcollab.seed=20261115 test
```

Profiles run in order: baseline, 5% loss, 50 ms delay, 3% duplication, 5% reordering, then combined
5% loss / 50 ms delay / 2% duplication / 3% reordering. Each profile uses fresh sessions and controllers.
The test fails on corruption, missing completion, unexpected queue overflow or simulator I/O errors.
