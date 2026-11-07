# Scripts

Reserved for verified setup/run/test and development-certificate scripts. Owners add scripts when the corresponding functionality exists. Do not add launch scripts that imply nonexistent main classes are implemented.

- `bash scripts/run-mock-agent.sh [port]`: JDK 21 development-only local HTTP mock; default port 0 selects a free port. Prints a private launch URL. Includes `src/main/resources` for Member 5's packaged UI. No real TLS/UDP/presence/file transfer. See [API contract](../docs/local-http-api.md).
- `bash scripts/test-member3-stage5.sh`: loopback bridge and runnable mock socket checks; no real server integration.

## Windows / Git Bash

Use JDK 21 on PATH and run the commands above in Git Bash. `.gitattributes`
enforces LF for every `.sh` file, including with `core.autocrlf=true`.
The mock launcher and Stage-5 test script select `;` for the Windows Java
classpath and convert temporary paths using Git Bash's `cygpath` (including
the javac argument-file path). macOS/Linux continue using `:`.

If an existing checkout still contains CRLF scripts after pulling the change,
normalize only their line endings in Git Bash, preserving their other content:

```sh
sed -i 's/\r$//' scripts/*.sh
bash scripts/test-member3-stage5.sh
bash scripts/run-mock-agent.sh
```

See [verification scope and Windows retest checklist](../docs/test-results/2026-11-07-shell-portability.md).
