# Report figures and test evidence

Four diagrams are embedded. Architecture is generated from TikZ by `bash build.sh`; the concurrency diagram remains available as an optional asset. The session, chat and file sequence PNGs are preserved unchanged from the former Markdown report; matching Mermaid sources are bundled in `diagrams/`. The PNGs require no Mermaid installation to compile the report.

| Diagram | Editable source | Included image |
|---|---|---|
| Architecture | `diagrams/architecture.tex` | `graphics/architecture.pdf` |
| Session lifecycle | `diagrams/session-sequence.mmd` | `graphics/session-sequence.png` |
| Chat lifecycle | `diagrams/chat-sequence.mmd` | `graphics/chat-sequence.png` |
| File lifecycle | `diagrams/file-sequence.mmd` | `graphics/file-sequence.png` |
| Concurrency (optional, not included) | `diagrams/concurrency.tex` | `graphics/concurrency.pdf` |

To update a sequence image, render its Mermaid source and replace the corresponding PNG. Older TikZ message/file diagrams are retained as alternatives but are not built or included. Sequence arrows illustrate one valid order; concurrent HTTP/UDP progress need not have a single global ordering. The file diagram shows success; rejection/cancellation are explained in the surrounding text.

The testing chapter contains dated results and limitations. Demo screenshots remain optional and must come from an actual run.

## Optional demo images

If demo evidence is added later, save readable images in `graphics/` and add explicit figure calls in the relevant chapter. Saving an image alone does not insert it into the report.

Topology: one machine runs the server and Carol's Client Agent; the other two run Alice and Bob. Use a small number of cropped panels with readable text:

1. **Presence and chat:** show Alice, Bob and Carol online. Send `GLOBAL-DEMO-01` from Alice to Everyone, then `PRIVATE-ALICE-BOB-01` directly to Bob. Capture Bob's and Carol's views: both receive the global message, only Bob receives the direct message. Select the relevant conversation in each view.
2. **Successful file transfer:** Alice offers a file, Bob accepts, waits for completion and downloads it. Capture the completed transfer and download availability. Download before logout, because file storage is session-scoped.
3. **Integrity (if captured):** compute SHA-256 on Alice's original and Bob's downloaded file and show the matching values. Do not infer matching bytes from a progress bar alone.

Use two or three panels at most; avoid shrinking a full desktop into unreadable text. Add labels identifying Alice, Bob and Carol/server. Record the actual date, operating systems/JDK, commit and file size in the image annotation or adjacent report text. Do not invent values or mark an unsuccessful step as passed.

On macOS use Command + Shift + 4 to capture a region. Hide credentials, launch-token fragments, authorization headers and key material. Successful UI screenshots establish the visible LAN workflow, not 20-client capacity, loss recovery or CUBIC fairness.

To add separate images for readability, use figure calls with unique labels in the relevant chapter, for example:

```tex
\reportfigure{demo-chat.png}{Global and direct chat across three LAN clients.}
  {Insert actual chat screenshots.}{fig:demo-chat}
\reportfigure{demo-file.png}{Completed file transfer and matching SHA-256.}
  {Insert actual file and hash screenshots.}{fig:demo-file}
```

Reference the labels of the figures you add. Only describe matching SHA-256 if you actually verified it.

## Automated tests (separate from the demo image)

Automated results are included in the testing chapter with dated source records. No test-log screenshot is required. To run the suite separately, use the following command from `streamcollab-java` with JDK 21:

```sh
node scripts/run-system-acceptance.cjs --clients 20 --seed 20261115 --execute true
```

This starts test endpoints locally; it does not drive your three LAN machines. Record the actual date, environment and output when collecting new evidence.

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

Open every page after inserting figures. Check image readability, page breaks, captions and references. Confirm that every included figure renders and that no unresolved references remain.
