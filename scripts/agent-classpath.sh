#!/usr/bin/env bash
# Source from the repository root. Keep Windows Java classpaths native.
AGENT_CP_SEPARATOR=':'
AGENT_REPO="${MAVEN_REPO_LOCAL:-$HOME/.m2/repository}"
AGENT_JAVA_REPO="$AGENT_REPO"
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*)
    AGENT_CP_SEPARATOR=';'
    AGENT_JAVA_REPO="$(cygpath -m "$AGENT_REPO")"
    ;;
esac
AGENT_JACKSON_VERSION=$(sed -n 's/.*<jackson.version>\(.*\)<\/jackson.version>.*/\1/p' pom.xml)
AGENT_CP="target/classes"
for artifact in jackson-core jackson-annotations jackson-databind; do
  AGENT_JAR="$AGENT_JAVA_REPO/com/fasterxml/jackson/core/$artifact/$AGENT_JACKSON_VERSION/$artifact-$AGENT_JACKSON_VERSION.jar"
  AGENT_CP="$AGENT_CP${AGENT_CP_SEPARATOR}$AGENT_JAR"
done
AGENT_CP="$AGENT_CP${AGENT_CP_SEPARATOR}$AGENT_JAVA_REPO/com/fasterxml/jackson/datatype/jackson-datatype-jsr310/$AGENT_JACKSON_VERSION/jackson-datatype-jsr310-$AGENT_JACKSON_VERSION.jar"
if [[ -n "${AGENT_PROVIDER_CLASSPATH:-}" ]]; then
  AGENT_CP="$AGENT_CP${AGENT_CP_SEPARATOR}$AGENT_PROVIDER_CLASSPATH"
fi
