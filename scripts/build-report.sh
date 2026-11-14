#!/usr/bin/env bash
# Builds docs/report/StreamCollab-Technical-Report.pdf from docs/report/report.md.
# Needs pandoc and Chrome/Chromium (headless print). Diagrams: docs/report/img/*.png exported from
# docs/diagrams/*.mmd (re-export with mermaid-cli `mmdc` after changing a diagram).
set -euo pipefail
cd "$(dirname "$0")/../docs/report"
chrome="${CHROME:-$(command -v google-chrome || command -v chromium || command -v chromium-browser || true)}"
[[ -n "$chrome" ]] || { echo "Chrome/Chromium not found (set CHROME=...)" >&2; exit 1; }
pandoc report.md --standalone --embed-resources --css report.css --metadata lang=en -o report.html
"$chrome" --headless --no-sandbox --disable-gpu --no-pdf-header-footer \
  --print-to-pdf=StreamCollab-Technical-Report.pdf "file://$PWD/report.html" 2>/dev/null
rm -f report.html
echo "Wrote docs/report/StreamCollab-Technical-Report.pdf"
