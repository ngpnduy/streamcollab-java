# Report figures and test evidence

Four diagrams are already rendered as vector PDFs and embedded in the report. Edit their TikZ sources and run `bash build.sh` to regenerate them and the report. Mermaid files remain as readable alternative specifications.

| Diagram | Editable source | Generated image |
|---|---|---|
| Architecture | `diagrams/architecture.tex` | `graphics/architecture.pdf` |
| Message lifecycle | `diagrams/message-sequence.tex` | `graphics/message-sequence.pdf` |
| File lifecycle | `diagrams/file-sequence.tex` | `graphics/file-sequence.pdf` |
| Concurrency | `diagrams/concurrency.tex` | `graphics/concurrency.pdf` |

The message sequence is one valid order; ACK and application-receipt arrival order can differ. The concurrency diagram distinguishes the peer-loop owner from socket I/O and application lanes. The file diagram separates verified completion from FINISH.

Only the successful three-machine LAN demonstration remains an insertion frame. The screenshots must come from the real demo; the diagrams and automated test results are separate evidence.

## Required demo image

Save a readable screenshot composite as `graphics/demo-success.png`. The LaTeX macro will automatically replace the placeholder after `bash build.sh`.

Topology: one machine runs the server and Carol's Client Agent; the other two run Alice and Bob. Use a small number of cropped panels with readable text:

1. **Presence and chat:** show Alice, Bob and Carol online. Send `GLOBAL-DEMO-01` from Alice to Everyone, then `PRIVATE-ALICE-BOB-01` directly to Bob. Capture Bob's and Carol's views: both receive the global message, only Bob receives the direct message. Select the relevant conversation in each view.
2. **Successful file transfer:** Alice offers a file, Bob accepts, waits for completion and downloads it. Capture the completed transfer and download availability. Download before logout, because file storage is session-scoped.
3. **Integrity (if captured):** compute SHA-256 on Alice's original and Bob's downloaded file and show the matching values. Do not infer matching bytes from a progress bar alone.

Use two or three panels at most; avoid shrinking a full desktop into unreadable text. Add labels identifying Alice, Bob and Carol/server. Record the actual date, operating systems/JDK, commit and file size in the image annotation or adjacent report text. Do not invent values or mark an unsuccessful step as passed.

On macOS use Command + Shift + 4 to capture a region. Hide credentials, launch-token fragments, authorization headers and key material. Successful UI screenshots establish the visible LAN workflow, not 20-client capacity, loss recovery or CUBIC fairness.

If you need separate images for readability, replace the single `\reportfigure` call in `chapters/evaluation.tex` with separate calls and unique labels, for example:

```tex
\reportfigure{demo-chat.png}{Global and direct chat across three LAN clients.}
  {Insert actual chat screenshots.}{fig:demo-chat}
\reportfigure{demo-file.png}{Completed file transfer and matching SHA-256.}
  {Insert actual file and hash screenshots.}{fig:demo-file}
```

Also change the preceding reference `Figure~\ref{fig:demo}` to reference the two new labels. Only describe matching SHA-256 if you actually verified it.

## Automated tests (separate from the demo image)

The report retains the recorded automated results and their reproduction command. No test-log screenshot is required by the current LaTeX. To repeat the suite, run from `streamcollab-java` with JDK 21:

```sh
node scripts/run-system-acceptance.cjs --clients 20 --seed 20261115 --execute true
```

This starts test endpoints locally; it does not drive your three LAN machines. Keep new measurements separate from the recorded 15 November results unless you deliberately update the date, environment and results in the report.

## Optional browser screenshot and manual hash check

Follow the project README to create development certificates/accounts, start the server and start two agents on ports 8766 and 8767. Open their private launcher URLs and sign in as Alice and Bob.

1. Send a direct message. Capture the recipient view and sender delivery status.
2. Select a binary file, offer it, accept it as Bob, wait for verified download, and download the file.
3. Compare source/download on macOS:

```sh
shasum -a 256 /absolute/path/to/source.bin /absolute/path/to/download.bin
cmp /absolute/path/to/source.bin /absolute/path/to/download.bin
```

Both hashes must match; `cmp` must exit successfully with no output. Show filenames/size and completed state in the screenshot. Test reject and cancel separately; neither should expose a partial download. For global chat, the sender status is server acceptance, not a receipt from everyone.

Hide passwords, authorization headers, launcher token fragments and private local paths. Screenshots must not display key material. The existing committed screenshot in `streamcollab-java/docs/test-results/img/2026-11-15-browser-file.png` is historical evidence; it is not automatically inserted because the report reserves images for your own selection.

## Optional packet capture

Capture the loopback interface (`lo0` on macOS) during a two-client transfer. Filter `udp.port == 9001` (or your configured server UDP port), and optionally `tcp.port == 9000` for TLS. A packet-details image can show the custom header, total datagram size and opaque ciphertext. It cannot establish correct decryption or replay rejection; use the security tests for those assertions. Do not claim the encrypted payload displays plaintext JSON.

## Build and visual review

From `docs/report-latex`:

```sh
python3 verify-excerpts.py ../..
bash build.sh
```

The report is self-contained: the application checkout is only needed to verify excerpt provenance, not to compile. PDFLaTeX must have the supplied template's Vietnamese font packages (`vntex`, T5), plus `tikz`, `standalone`, `listings`, `tabularx`, `cleveref` and the other packages in `main.tex`. Overleaf with a full TeX Live installation is another option.

Open every page after inserting figures. Check image readability, page breaks, captions and references. Search for `Figure placeholder` to confirm that the demo screenshot frame has been replaced before final submission.
