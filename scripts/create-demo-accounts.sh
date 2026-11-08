#!/usr/bin/env sh
# Creates config/accounts.properties with alice, bob, carol and user01..user20 (development only).
#   mvn -q compile
#   STREAMCOLLAB_DEMO_PASSWORD=<pw> ./scripts/create-demo-accounts.sh     (or omit it to be prompted)
set -eu
exec java -cp target/classes org.streamcollab.server.auth.AccountTool demo config/accounts.properties "${1:-20}"
