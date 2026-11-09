#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/agent-classpath.sh
AGENT_CP="target/test-classes${AGENT_CP_SEPARATOR}$AGENT_CP"
mvn -q "-Dmaven.repo.local=$AGENT_JAVA_REPO" test-compile
TEST_KEYS="$(mktemp -d)"
trap 'rm -rf "$TEST_KEYS"' EXIT
keytool -genkeypair -noprompt -alias agent-test -keyalg RSA -keysize 2048 -validity 1 \
  -storetype PKCS12 -keystore "$TEST_KEYS/test.p12" -storepass stage6test -keypass stage6test \
  -dname 'CN=localhost' -ext 'SAN=dns:localhost' >/dev/null 2>&1
JAVA_TEST_KEYS="$TEST_KEYS"
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) JAVA_TEST_KEYS="$(cygpath -m "$TEST_KEYS")" ;;
esac
java -ea -cp "$AGENT_CP" org.streamcollab.unit.transport.UdpTeardownCheck
java -ea -cp "$AGENT_CP" org.streamcollab.integration.ClientAgentIntegrationCheck "$JAVA_TEST_KEYS/test.p12" stage6test
