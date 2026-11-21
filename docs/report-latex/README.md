# StreamCollab report

Concise English report based on `streamcollab-java` commit `d1b069e` and the assignment PDF in that repository. The supplied HCMUT class, cover identity and student information are retained. No material from `streaprous` is used.

- `main.tex`: report entry point; defines `\listjava` and the automatic figure-placeholder macro.
- `chapters/`: architecture, protocol, reliability/congestion, concurrency, files/security, evaluation and one-page reflection.
- `code/`: seven exact Java excerpts and a provenance manifest. Listing numbers retain the original source line numbers.
- `diagrams/`: editable TikZ/LaTeX sources and Mermaid specifications; generated vector PDFs are in `graphics/`.
- `FIGURES.md`: instructions for drawing diagrams, obtaining screenshots and repeating tests.
- `verify-excerpts.py`: checks excerpt bytes and source hashes against the application checkout.

Build with `bash build.sh`. This compiles the four vector diagrams and then uses `latexmk` to run LaTeX/BibTeX until the table of contents, citations and page references settle. Output: `main.pdf`.

A single `pdflatex main.tex` run after auxiliary-file cleanup can leave Contents empty. Always use the build script (or `latexmk -pdf main.tex` when only report text changes). In Overleaf select `main.tex` as the main document and use Recompile; upload the generated diagram PDFs too.

Example for a new excerpt:

```tex
\listjava{ack.java}{85}{ACK validation from AckFrame.}{lst:example}
```

Arguments are excerpt filename under `code/`, original first line number, caption and reference label. Excerpts are copied verbatim; full paths/ranges are in the appendix and manifest. If source changes, deliberately regenerate the excerpt, hash, line ranges and report discussion together.

All four diagrams are drawn and embedded. One screenshot placeholder remains for the successful three-machine LAN demo: save the image as `graphics/demo-success.png`; see `FIGURES.md`. The results section cites existing recorded experiments; writing the report does not imply a new test execution.
