#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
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
     src/main/java/org/streamcollab/dev -name '*.java' -print > "$OUT/sources.txt"
javac --release 21 -encoding UTF-8 -d "$JAVA_OUT/classes" @"$JAVA_OUT/sources.txt"
java -cp "$JAVA_OUT/classes${CLASSPATH_SEPARATOR}src/main/resources" org.streamcollab.dev.MockAgent "$@"
