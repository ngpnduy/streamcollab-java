#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if ! java -version 2>&1 | grep -q 'version "21\.'; then
  echo 'JDK 21 required.' >&2
  exit 1
fi
source scripts/agent-classpath.sh
mvn -q "-Dmaven.repo.local=$AGENT_JAVA_REPO" test-compile
TEST_CP="target/test-classes${AGENT_CP_SEPARATOR}$AGENT_CP"
java -cp "$TEST_CP" org.streamcollab.unit.LoopbackHttpBridgeSmokeTest
java -cp "$TEST_CP" org.streamcollab.unit.MockAgentSmokeTest
