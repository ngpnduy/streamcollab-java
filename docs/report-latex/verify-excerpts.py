"""Verify that report excerpts match their recorded source revision."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
report = Path(__file__).resolve().parent
source = Path(sys.argv[1]) if len(sys.argv) > 1 else report.parent.parent
manifest = json.loads((report / "code/manifest.json").read_text())
head = subprocess.check_output(["git", "-C", str(source), "rev-parse", "HEAD"], text=True).strip()
if head != manifest["commit"]:
    print("NOTE: checkout revision differs; validating exact file contents.")
for item in manifest["excerpts"]:
    content = (source / item["source"]).read_bytes()
    assert hashlib.sha256(content).hexdigest() == item["source_sha256"], item["source"]
    excerpt = "\n".join(content.decode().splitlines()[item["first_line"]-1:item["last_line"]]) + "\n"
    assert excerpt == (report / "code" / item["excerpt"]).read_text(), item["excerpt"]
    print("PASS:", item["excerpt"], item["source"])
