#!/usr/bin/env bash
# Build the canonical LaTeX report, including diagrams and resolved references.
# Requires latexmk and a TeX installation; see docs/report-latex/README.md.
set -euo pipefail
exec bash "$(dirname "$0")/../docs/report-latex/build.sh"
