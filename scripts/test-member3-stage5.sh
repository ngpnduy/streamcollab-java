#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if ! java -version 2>&1 | grep -q 'version "21\.'; then
  echo 'JDK 21 required.' >&2
  exit 1
fi
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
JAVA_OUT="$OUT"
CLASSPATH_SEPARATOR=':'
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*)
    JAVA_OUT="$(cygpath -m "$OUT")"
    CLASSPATH_SEPARATOR=';'
    ;;
esac
find src/main/java/org/streamcollab/client/connection \
     src/main/java/org/streamcollab/client/chat \
     src/main/java/org/streamcollab/client/httpbridge \
     src/main/java/org/streamcollab/dev \
     -name '*.java' -print > "$OUT/sources.txt"
printf '%s\n' src/test/java/org/streamcollab/unit/LoopbackHttpBridgeSmokeTest.java >> "$OUT/sources.txt"
printf '%s\n' src/test/java/org/streamcollab/unit/MockAgentSmokeTest.java >> "$OUT/sources.txt"
javac -encoding UTF-8 -d "$JAVA_OUT/classes" @"$JAVA_OUT/sources.txt"
java -cp "$JAVA_OUT/classes" org.streamcollab.unit.LoopbackHttpBridgeSmokeTest
java -cp "$JAVA_OUT/classes${CLASSPATH_SEPARATOR}src/main/resources" org.streamcollab.unit.MockAgentSmokeTest
