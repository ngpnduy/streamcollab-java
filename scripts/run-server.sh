#!/usr/bin/env sh
# Starts the server. Requires: mvn -q compile, scripts/gen-dev-certs.sh, scripts/create-demo-accounts.sh
#   STREAMCOLLAB_KEYSTORE_PASSWORD=<pw> ./scripts/run-server.sh [config/local-server.properties]
set -eu
CONFIG="${1:-config/local-server.properties}"
if [ ! -f "$CONFIG" ]; then
  echo "Missing $CONFIG - copy config/server.example.properties to it first." >&2
  exit 2
fi
exec java -cp target/classes org.streamcollab.server.app.ServerMain --config "$CONFIG"
