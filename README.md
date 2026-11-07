# StreamCollab

A five-person Computer Networks assignment: a Java client-server collaboration application with reliable UDP messaging and file transfer.

**Status:** runnable browser UI/mock, reliable UDP transport, crypto and Client Agent orchestration are implemented. The real agent requires Member 2's session provider/server; without it login returns `503 SESSION_PROVIDER_NOT_READY`. Member 4's file service is not yet included. Mock, scripted integration fixtures and real team-server results must be distinguished.

## Run and verify

```sh
bash scripts/run-mock-agent.sh      # JDK 21; simulated login/chat receipts
bash scripts/run-agent.sh           # JDK 21 + Maven; real orchestration, no fake login
bash scripts/test-member3-stage6.sh # TLS/encrypted UDP integration with TEST-only server
bash scripts/check-member1.sh       # protocol and transport checks
bash scripts/test-member3-stage5.sh # HTTP bridge/mock checks
node --test src/test/js/*.test.js
```

Open the private URL from the chosen launcher; do not share its token. The
agent discovers a `ClientSessionProvider` using Java ServiceLoader. No provider
is bundled until Member 2's login/binding protocol is agreed. See
[Member 3 integration/handoff](docs/member3-stage6-client-agent.md) for the
provider interface, launch setup, exact event examples and remaining gates.

## Agreed stack

- Java 21, Maven, JDK sockets and virtual threads.
- TCP/TLS for authentication and session setup; custom reliable UDP for chat/files.
- Java cryptographic facilities for TLS and AES-GCM.
- Browser HTML/CSS/JavaScript served by a local Java Client Agent.
- Single central relay server; no P2P data path or automatic transfer resume.

## Start here

1. Read [team assignments](task_assignment.md).
2. Read [decisions](docs/decisions.md) and [architecture](docs/architecture.md).
3. Follow [Java conventions](docs/java-development.md) and [module interfaces](docs/module-interfaces.md).
4. Use the [documentation index](docs/README.md) for protocol, UI API, state diagrams, and tests.

## Development setup

Install JDK 21 and Maven 3.9.x, select JDK 21 for the project, and open `pom.xml` in your Java IDE. All members must record and align their exact JDK/Maven patch versions before integration. No preview Java features are needed.

```sh
java -version
mvn -version
mvn validate
mvn compile
```

These Maven commands are build checks; executable test mains are run by the
scripts above. Maven may need internet access for initial dependency/plugin
downloads. There is no executable fat JAR configuration.

Copy the example properties to Git-ignored local configuration when implementing startup. They contain design defaults, not yet a functioning configuration loader. Keep private keys, account data, downloads, and logs out of Git.

## Suggested repository names

- `streamcollab-java` — recommended: short and explicit about the backend language.
- `reliable-udp-collab` — emphasizes the networking focus.
- `cn-assignment1-streamcollab` — emphasizes course/submission context.

Changing the remote repository name does not require changing the Java package namespace.
