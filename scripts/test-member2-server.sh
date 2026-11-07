#!/usr/bin/env bash
# Member 2 server tests: unit tests + 20-client TLS integration test (JUnit 5 via Maven Surefire).
# Usage: bash scripts/test-member2-server.sh      (JDK 21 + Maven 3.9; first run downloads JUnit/Jackson)
set -euo pipefail
cd "$(dirname "$0")/.."
if ! java -version 2>&1 | grep -q 'version "21\.'; then
  echo 'JDK 21 required' >&2
  exit 1
fi
repo=${MAVEN_REPO_LOCAL:-"$HOME/.m2/repository"}
mvn -q "-Dmaven.repo.local=$repo" test -Dtest='Server*Test' -Dsurefire.failIfNoSpecifiedTests=false
echo "Member 2 server tests passed"
