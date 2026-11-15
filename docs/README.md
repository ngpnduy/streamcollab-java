# Documentation index

These documents describe the shared design and implementation. The current verification record is dated 2026-11-15; older dated results describe their original scope. Team design decisions do not imply instructor approval.

| Document | Purpose | Owner |
|---|---|---|
| [Decisions](decisions.md) | Adopted choices and unresolved questions | Member 2 |
| [Architecture](architecture.md) | Components, boundaries, security, data paths | Member 2 |
| [Server](server.md) | Control protocol, UDP binding, routing, file relay, concurrency, bounds, transport seam | Member 2 |
| [Java development](java-development.md) | Build, packages, concurrency, naming | Member 2; all members review |
| [Module interfaces](module-interfaces.md) | Java mapping and integration behavior | Member 1; affected owners review |
| [Protocol](protocol.md) | Message semantics and wire-spec completion checklist | Member 1 |
| [State machines](state-machines.md) | Session, message and transfer lifecycle | Members 1–4 |
| [Local HTTP API](local-http-api.md) | Browser/agent contract | Members 3 and 5 |
| [Demo plan](demo-plan.md) | Team-designed scenarios, rehearsal and defense questions | Member 5; all members present their modules |
| [Test plan](test-plan.md) | Acceptance scenarios and evidence | Member 5 |
| [Diagrams](diagrams/README.md) | Editable architecture and sequence sources | Relevant module owners |
| [Report](report/README.md) | Compiled technical report (PDF + source) and section ownership | Member 2 |
| [Test results](test-results/) | Recorded runs, e.g. [20 real UDP sessions](test-results/2026-11-14-member2-twenty-udp-sessions.md) | Each owner |

## Contract authority and changes

The decision register defines the stack/scope. The specialist documents own detailed contracts; `task_assignment.md` owns responsibilities and summarizes those contracts. Update both a specialist contract and its assignment summary in the same change whenever shared semantics change.

Unresolved items are explicitly labeled **Open**. They are not permission to invent incompatible behavior independently. Owners must resolve these items with affected members before dependent implementation. Examples are normative for their listed fields, but placeholder IDs are illustrative.

Recorded functional results are linked below. Local tests do not establish LAN throughput or instructor approval.

- [Member 3 Stage 6: Client Agent, provider seam and HTTP examples](member3-stage6-client-agent.md)
- [Member 3 Stage 6 verification and remaining integration gates](test-results/member3-stage6.md)

- [Member 4: module interfaces and integration handoff](member4-handoff.md)
- [Member 4: verification record](test-results/2026-11-10-member4.md)


## Current executable verification

- [System acceptance runbook](member5-system-runbook.md)
- [Acceptance matrix](test-plan.md)
- [2026-11-15 completion evidence](test-results/2026-11-15-system-acceptance.md)
