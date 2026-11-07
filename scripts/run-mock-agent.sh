#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
find src/main/java/org/streamcollab/client/connection \
     src/main/java/org/streamcollab/client/chat \
     src/main/java/org/streamcollab/client/httpbridge \
     src/main/java/org/streamcollab/dev -name '*.java' -print > "$OUT/sources.txt"
javac --release 21 -encoding UTF-8 -d "$OUT/classes" @"$OUT/sources.txt"
java -cp "$OUT/classes:src/main/resources" org.streamcollab.dev.MockAgent "$@"
