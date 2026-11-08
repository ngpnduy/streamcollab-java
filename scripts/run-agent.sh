#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/agent-classpath.sh
mvn -q "-Dmaven.repo.local=$AGENT_JAVA_REPO" compile
java -cp "$AGENT_CP" org.streamcollab.client.app.ClientAgent "$@"
