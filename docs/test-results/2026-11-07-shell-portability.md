# Shell checkout and launcher portability — 2026-11-07

## Report and fix

Member 5 reported that commit `749ee0d` compiled on Windows/JDK 21 and the UI
worked at mock level, but Git's CRLF checkout broke the Bash launcher/tests.
This is teammate-reported Windows evidence, not a Windows run performed here.

- Added `.gitattributes`: `*.sh text eol=lf`.
- All five current scripts already contain LF in this working tree, so no
  content-wide renormalization was needed here.
- Corrected the mock launcher and Stage-5 test script's multi-entry Java
  classpath to use `;` under MINGW/MSYS/CYGWIN and `:` elsewhere.
- Converted temporary Java paths using `cygpath -m` on those Windows shells,
  including the `@sources.txt` argument-file path, retaining shell quoting.

## Checks performed locally

Environment: macOS, Bash, Microsoft OpenJDK 21.0.11.

| Check | Result |
|---|---|
| `git check-attr text eol -- scripts/*.sh` | All five scripts: text set, eol lf |
| Fresh checkout in a temporary Git repository with `core.autocrlf=true` | All five scripts remain byte-identical LF files |
| `bash -n` on each of the five scripts | PASS |
| Mock launcher startup with real JDK 21 | PASS; stopped the test process afterward |
| Stage-5 real loopback HTTP tests | 46 bridge assertions + 19 mock assertions PASS |
| MINGW branch with stub uname/cygpath/java/javac | Correct Windows classpath and quoted argument paths, including spaces |
| `git diff --check` | PASS |
| Actual Windows/Git Bash + Windows JDK execution | NOT RUN locally; requires teammate retest |

The stub check validates shell argument construction only. It does not prove
MSYS argument conversion, Windows JVM behavior or a real Windows process launch.

## Member 5 retest

Pull the commit containing this fix. In Git Bash:

```sh
git check-attr text eol -- scripts/run-mock-agent.sh scripts/test-member3-stage5.sh
bash scripts/test-member3-stage5.sh
bash scripts/run-mock-agent.sh
```

If files from the previous checkout still have CRLF, run
`sed -i 's/\r$//' scripts/*.sh` before executing the scripts.

Expect 46 bridge and 19 mock assertions to pass, then the launcher to print
its private loopback URL. Open that URL, verify static UI loads, token fragment
is removed, fictional login works, and global/direct mock receipts still work.
Do not paste the token-bearing launch URL into evidence. Record Windows/Git
Bash/JDK versions, commit and sanitized errors if any. Stop mock with Ctrl-C.

Receipts remain simulated. This fix does not change incoming-message schemas,
presence or file service; incoming target metadata and Member 4 file contract
agreement remain the next integration work.
