#!/usr/bin/env bash
# File service module and compatibility tests. Requires JDK 21 + Maven 3.9.x.
set -euo pipefail
cd "$(dirname "$0")/.."
repo=${MAVEN_REPO_LOCAL:-"$HOME/.m2/repository"}
mvn -q "-Dmaven.repo.local=$repo" test \
  -Dtest=FileServiceTest,AimdControllerTest,SessionStorageTest,SessionStorageConcurrencyTest,BoundedFileTasksTest,ReliableFilePortTest,FileRelayCompatibilityTest
