#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p target/udp-security-checks
javac -encoding UTF-8 -d target/udp-security-checks \
  src/main/java/org/streamcollab/shared/security/*.java \
  src/test/java/org/streamcollab/unit/UdpSessionCryptoSmokeTest.java
java -cp target/udp-security-checks org.streamcollab.unit.UdpSessionCryptoSmokeTest
