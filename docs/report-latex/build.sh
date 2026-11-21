#!/usr/bin/env bash
# Build vector diagrams, then rerun LaTeX/BibTeX until references and TOC settle.
set -euo pipefail
cd "$(dirname "$0")"
for name in architecture message-sequence file-sequence concurrency; do
  latexmk -pdf -interaction=nonstopmode -halt-on-error -outdir=graphics "diagrams/$name.tex"
done
latexmk -pdf -interaction=nonstopmode -halt-on-error main.tex
if ! test -s main.toc; then
  echo "ERROR: Table of contents was not generated." >&2
  exit 1
fi
printf '\nReport ready: %s/main.pdf\n' "$PWD"
