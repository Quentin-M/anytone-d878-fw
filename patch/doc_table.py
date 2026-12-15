#!/usr/bin/env python3
"""doc_table.py   writes the sizes, hashes, hook addresses and the change table of patch/table.json into docs/PATCH_DESIGN.md. Run after every build."""
import json, pathlib, re, sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
t = json.load(open(ROOT / "patch/table.json"))
doc = ROOT / "docs/PATCH_DESIGN.md"
s = doc.read_text()


def put(pattern, new):
    global s
    s, n = re.subn(pattern, lambda m: new, s, flags=re.S | re.M)
    if n != 1:
        sys.exit(f"{pattern!r} matched {n} times")


put(r"`\d+ changes`, patched sha256 `[0-9a-f]{64}`", f"`{len(t['changes'])} changes`, patched sha256 `{t['patched_sha256']}`")
for name, at in t["functions"].items():
    put(rf"^\| `{name}` \| `0x[0-9A-F]{{8}}` \| ", f"| `{name}` | `{at}` | ")
rows = [f"| `{c['at']}` | `{c['what'].split()[0]}` | `{c['what'].split('was ')[1].rstrip(')')}` | `{c['old']}` | `{c['new']}` |" for c in t["changes"][1:]]
put(r"^Code block: 1 change.*?(?=^## Proof)",
    f"Code block: 1 change at `0x080963D8`, {t['changes'][0]['length']} bytes. Redirected calls, {len(rows)} of them, from `patch/table.json`:\n\n"
    "| At | New target | Was | Old bytes | New bytes |\n|---|---|---|---|---|\n" + "\n".join(rows) + "\n\n")
doc.write_text(s)
print("docs/PATCH_DESIGN.md matches patch/table.json,", len(rows) + 1, "changes")
