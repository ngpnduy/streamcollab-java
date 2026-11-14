#!/usr/bin/env bash
# Builds the submission archive: dist/StreamCollab-submission-<commit>.zip
# Contents = files tracked by Git at HEAD (source, README, docs, scripts, report PDF). Local secrets,
# certificates, accounts, runtime data and build output are never tracked, so they are never included.
# Usage: bash scripts/package-submission.sh        (commit first: uncommitted changes are NOT packaged)
set -euo pipefail
cd "$(dirname "$0")/.."
commit=$(git rev-parse --short HEAD)
if ! git diff --quiet || ! git diff --cached --quiet; then
  echo "Warning: uncommitted changes are not included (packaging HEAD $commit)." >&2
fi
if [[ ! -f docs/report/StreamCollab-Technical-Report.pdf ]]; then
  echo "Missing docs/report/StreamCollab-Technical-Report.pdf - run scripts/build-report.sh and commit it." >&2
  exit 1
fi
if git ls-files | grep -E '(^config/certs/.+\.(p12|jks|crt|key)$|^config/accounts.*\.properties$|^config/local-)' ; then
  echo "Refusing to package: secrets or local configuration are tracked (listed above)." >&2
  exit 1
fi
mkdir -p dist
out="dist/StreamCollab-submission-$commit.zip"
rm -f "$out"
git archive --format=zip --prefix=StreamCollab/ -o "$out" HEAD
echo "Wrote $out ($(git ls-files | wc -l | tr -d ' ') files)"
