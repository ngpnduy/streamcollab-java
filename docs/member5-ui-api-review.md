# Member 5 UI/API handoff — 2026-11-06

Stage-6 update (2026-11-07): the historical findings below describe the earlier
mock integration. Incoming target metadata and a trusted presence dispatcher
are now implemented; see [new handoff](member3-stage6-client-agent.md) and
[verification](test-results/member3-stage6.md). Member 2 production provider and
Member 4 file service remain absent.

## Source and scope

UI supplied in `streamcollab-java-main.zip`; archive comment identifies
`3dcecb272494df63b1861e31c630acf2fbcdffb6`. The included preview report references
`14bd5d4`; this review uses the supplied archive files, not a verified Git object
for that earlier commit. Imported the UI and JS tests into the working tree,
preserving the existing Member 3 Java implementation and current API document.
The ZIP's Java directories contain placeholders, so it was not used to replace
working backend sources. Previously missing UI is now available and reviewed.

## Findings and changes

- Original `api.js` was entirely in-memory: no HTTP login, token, snapshots or
  polling. Preserved it as `preview-api.js`; `api.js` now adapts the Java bridge.
  Preview requires explicit `#preview=1`; authentication errors do not fall back.
- Added server host, integer TCP port, username/password inputs. The Java mock
  accepts fictional credentials; production authentication remains untested.
- Token is extracted from the trusted launcher fragment, removed immediately,
  kept in a closure and sent only in X-Agent-Token. Refresh without token shows
  an actionable launch instruction. Hash navigation to a new token/preview
  reloads the adapter. Scripts/styles remain external for bridge CSP.
- Snapshot precedes a single long-poll generation. RESYNC_REQUIRED replaces
  the snapshot/cursor; stale generations are aborted. Cursor stays literal
  because the bridge rejects percent encoding. Status events are reconciled
  through snapshots after admission to handle events preceding HTTP responses.
- Outgoing payloads map preview string targets to GLOBAL/DIRECT wire objects.
  Uncertain retry preserves the command request ID. Send remains busy across
  rerenders so duplicate submits are not admitted while the request is pending.
- Switching recipient now filters chat; original code changed only the title.
  The Java bridge's incoming deliveries omit conversation target, so the UI
  shows them in aggregate activity with an explicit unavailable-channel label.
  Correct incoming per-conversation routing remains an API extension.
- Receiving preview progress now says received locally; sending says server
  acknowledgement; both are labeled simulated. Verification remains distinct.
- Real-agent mode disables file actions and exposes FILE_SERVICE_NOT_READY,
  rather than reporting timer-driven transfer success. Presence is explicitly
  unavailable; no fabricated online people are injected in agent mode.
- User content uses textContent. Narrow composer input can shrink without
  causing horizontal overflow. Existing visual style and responsive layout remain.

## Verification

Environment: macOS, Microsoft OpenJDK 21.0.11; Node.js bundled in the desktop
runtime (not on shell PATH); in-app browser. No Chrome or physical phone claim.

```text
bash scripts/test-member3-stage5.sh
PASS: 46 Member 3 stage 5 loopback HTTP checks (mock gateway/chat transport)
PASS: 19 development mock checks (no real network service)

node --test src/test/js/member5-agent-api.test.js src/test/js/member5-ui-copy.test.js
10 tests, 10 pass, 0 fail
```

Java counts are assertions over real loopback sockets with fake application
services. JS tests include token bootstrap/no-token failure, explicit preview,
resync cursor replacement, uncertain retry IDs and target encoding, early
receipt reconciliation, conversation filtering and directional file labels.

Browser checks against Java mock on 127.0.0.1:8765:

| Check | Result |
|---|---|
| Token removed from displayed URL; bootstrap snapshot | PASS |
| Fictional login → ONLINE and workspace | PASS |
| Global send → Accepted by server | PASS (simulated application receipt) |
| Direct send → Delivered, global message absent from direct view | PASS (simulated receipt) |
| HTML-like text displayed literally | PASS; no image/script execution observed |
| File actions disabled; presence unavailable | PASS |
| Logout → Offline/login | PASS |
| Refresh without token → launch URL instruction | PASS |
| Separate preview login and incoming offer acceptance | PASS |
| Preview receiving progress says received locally (simulated) | PASS |
| Desktop 1280 px three-panel layout | PASS (visual inspection) |
| 390 px layout width | PASS: document width equals viewport width (390), no horizontal overflow |
| Browser error/warning console during initial agent checks | None observed |

## Remaining integration gates

Real TLS/auth/UDP dispatcher and presence are not wired. File endpoints remain
501, with quotas/staging/lifecycle/binary handlers and schema agreement pending
Member 4. Incoming messages need channel/target metadata for correct conversation
routing. Real failure/reconnect scenarios, file integrity, loss/reordering,
20-client tests and physical mobile/browser certification remain NOT RUN.
Mock/browser checks above do not establish these properties.
