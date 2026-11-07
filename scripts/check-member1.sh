#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
repo=${MAVEN_REPO_LOCAL:-"$HOME/.m2/repository"}
mvn -q "-Dmaven.repo.local=$repo" test-compile
classpath=target/classes:target/test-classes
version=$(sed -n 's/.*<jackson.version>\(.*\)<\/jackson.version>.*/\1/p' pom.xml)
for artifact in jackson-core jackson-annotations jackson-databind; do
    classpath="$classpath:$repo/com/fasterxml/jackson/core/$artifact/$version/$artifact-$version.jar"
done
for source in src/test/java/org/streamcollab/unit/{protocol,transport}/*Check.java; do
    class=${source#src/test/java/}
    class=${class%.java}
    echo "Running ${class##*/}"
    java -ea -cp "$classpath" "${class//\//.}"
done
