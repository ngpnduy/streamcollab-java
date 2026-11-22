# StreamCollab report

Primary English report, consolidated from the former Markdown report and the assignment PDF. Java excerpts retain their `d1b069e` provenance; the testing chapter cites later dated records explicitly. The supplied HCMUT class, cover identity and student information are retained. No material from `streaprous` is used.

- `main.tex`: report entry point; defines `\listjava` and the automatic figure-placeholder macro.
- `chapters/`: architecture, protocol, reliability/congestion, concurrency, files/security, recorded test evidence and one-page reflection.
- `code/`: seven verified Java excerpts and a provenance manifest; the concise report prints two representative excerpts. Listing numbers retain the original source line numbers.
- `diagrams/`: editable TikZ/LaTeX sources and Mermaid specifications; generated vector PDFs are in `graphics/`.
- `FIGURES.md`: diagram sources, build instructions and optional demo evidence guidance.
- `verify-excerpts.py`: checks excerpt bytes and source hashes against the application checkout.

Build with `bash build.sh`. This compiles the architecture and concurrency vector diagrams (the three sequence PNGs are bundled) and then uses `latexmk` to run LaTeX/BibTeX until the table of contents, citations and page references settle. Output: `main.pdf`.

A single `pdflatex main.tex` run after auxiliary-file cleanup can leave Contents empty. Always use the build script (or `latexmk -pdf main.tex` when only report text changes). In Overleaf select `main.tex` as the main document and use Recompile; upload the generated diagram PDFs too.

Example for a new excerpt:

```tex
\listjava{ack.java}{85}{ACK validation from AckFrame.}{lst:example}
```

Arguments are excerpt filename under `code/`, original first line number, caption and reference label. Excerpts are copied verbatim; full paths/ranges are in the manifest. If source changes, deliberately regenerate the excerpt, hash, line ranges and report discussion together.

Four diagrams are embedded: architecture from TikZ, plus session/chat/file sequence images preserved from the former Markdown report, with editable Mermaid sources in `diagrams/`. The testing chapter cites dated repository records and distinguishes Windows workarounds from clean runs. No demo screenshot placeholder is currently included. Optional evidence guidance is in `FIGURES.md`.
