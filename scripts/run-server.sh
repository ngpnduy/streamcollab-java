#!/usr/bin/env bash
# Starts the server with the encrypted reliable UDP adapter.
# Requires (once): scripts/gen-dev-certs.sh, scripts/create-demo-accounts.sh, config/local-server.properties
#   STREAMCOLLAB_KEYSTORE_PASSWORD=<pw> bash scripts/run-server.sh [config/local-server.properties]
set -euo pipefail
cd "$(dirname "$0")/.."
CONFIG="${1:-config/local-server.properties}"
if [[ ! -f "$CONFIG" ]]; then
  echo "Missing $CONFIG - copy config/server.example.properties to it first." >&2
  exit 2
fi
# Same runtime classpath as the Client Agent: target/classes + Jackson (the shared UDP message codec).
source scripts/agent-classpath.sh
mvn -q "-Dmaven.repo.local=$AGENT_JAVA_REPO" compile
exec java -cp "$AGENT_CP" org.streamcollab.server.app.ServerMain --config "$CONFIG"
