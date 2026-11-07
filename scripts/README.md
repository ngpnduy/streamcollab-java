# Scripts

Reserved for verified setup/run/test and development-certificate scripts. Owners add scripts when the corresponding functionality exists. Do not add launch scripts that imply nonexistent main classes are implemented.

- `bash scripts/run-mock-agent.sh [port]`: JDK 21 development-only local HTTP mock; default port 0 selects a free port. Prints a private launch URL. Includes `src/main/resources` for Member 5's packaged UI. No real TLS/UDP/presence/file transfer. See [API contract](../docs/local-http-api.md).
- `bash scripts/test-member3-stage5.sh`: loopback bridge and runnable mock socket checks; no real server integration.
