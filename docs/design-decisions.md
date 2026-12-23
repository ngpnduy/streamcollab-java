# Design decisions

## Separate control and data paths

TLS handles authentication and session setup. After login, the agent proves that
its UDP socket belongs to the same session. A client can pass the TLS handshake
and still fail to appear online when UDP is blocked. The two ports and bind
timeout make this failure visible.

## Keep ordering local to a stream

A missing file fragment holds back later data on its file stream. Chat has a
different sequence space and can still be delivered. The streams share the
socket, congestion window and link capacity, so they can still compete for
bandwidth. `BoundSessionCheck` exercises this distinction by withholding a
fragment while delivering chat.

## Bound both ends of a transfer

Receiver credit counts fragments. CUBIC tracks bytes in flight and paces writes.
The server also caps the number of pending messages and bytes it relays.
A slow consumer can exhaust its own allowance and lose its session. These limits
bound memory even when the sender is faster than the recipient.

## Serialize state changes per peer

The send worker performs socket I/O. `PeerLoop` processes the result and
incoming ACKs. An ACK can reach the loop before the send result. Keeping it
until the result arrives prevents double counting. A later ACK can also cancel
a scheduled retry before dispatch. Per-peer serialization keeps these races
local. Slow work inside the loop would delay every stream for that peer.

## Distinguish transport delivery from user-facing status

A transport ACK confirms a fragment at the next hop. The relay acknowledges a
group message after accepting it for fan-out. A direct message reaches
`DELIVERED_TO_RECIPIENT` only after the destination agent responds. Neither
status proves that a human read it.

## Trust one relay

A central relay simplifies presence, access checks and delivery receipts. It
can inspect plaintext, consumes bandwidth on both legs of each transfer and is
a single point of failure. Sessions and transfers do not survive a server restart.
