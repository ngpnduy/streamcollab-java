#!/usr/bin/env bash
# System check: 20 real TLS + encrypted reliable UDP sessions against the real server (loopback):
# concurrent login, global/direct chat, concurrent logout/silent loss, reconnect, slow receiver bounded.
# Usage: bash scripts/test-twenty-sessions.sh       (JDK 21 + Maven; about 15-30 s)
# Result counts: target/twenty-udp-sessions.md  -> copy into docs/test-results/ as evidence.
set -euo pipefail
cd "$(dirname "$0")/.."
if ! java -version 2>&1 | grep -q 'version "21\.'; then
  echo 'JDK 21 required' >&2
  exit 1
fi
repo=${MAVEN_REPO_LOCAL:-"$HOME/.m2/repository"}
mvn -q "-Dmaven.repo.local=$repo" test -Dtest=ServerTwentyUdpSessionsTest -Dsurefire.failIfNoSpecifiedTests=false
echo
cat target/twenty-udp-sessions.md
