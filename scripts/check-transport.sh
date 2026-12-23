#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/agent-classpath.sh
mvn -q "-Dmaven.repo.local=$AGENT_JAVA_REPO" test-compile
classpath="target/test-classes${AGENT_CP_SEPARATOR}$AGENT_CP"
for source in src/test/java/org/streamcollab/unit/{protocol,transport}/*Check.java; do
    class=${source#src/test/java/}
    class=${class%.java}
    echo "Running ${class##*/}"
    java -ea -cp "$classpath" "${class//\//.}"
done
