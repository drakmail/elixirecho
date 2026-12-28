"""Collect the notices of what the library for the Mac contains, for both architectures."""
from collections import defaultdict
import json
from pathlib import Path
import subprocess

mac = Path(__file__).resolve().parents[1]
crate = mac.parent / "shared-native/tor/swift"


def cargo(*args):
    return subprocess.check_output(["cargo", *args, "--locked", "--offline"], cwd=crate, text=True)


packages = {}
for target in ("aarch64-apple-darwin", "x86_64-apple-darwin"):
    metadata = json.loads(cargo("metadata", "--format-version", "1", "--filter-platform", target))
    # The metadata covers all clients, the tree only this one.
    tree = cargo("tree", "--target", target, "--edges", "normal,build", "--prefix", "none", "--format", "{p}")
    used = {tuple(line.split()[:2]) for line in tree.splitlines() if line}
    packages.update({
        p["id"]: p for p in metadata["packages"] if p["source"] and (p["name"], "v" + p["version"]) in used
    })

tokio = next(p for p in packages.values() if p["name"] == "tokio")
mit = (Path(tokio["manifest_path"]).parent / "LICENSE").read_text().strip()
mit = mit.replace("Copyright (c) Tokio Contributors", "Copyright (c) the authors listed above")
notices = defaultdict(list)
out = ["Echo / TorKit", "", "Rust dependencies and build tools", ""]
for package in sorted(packages.values(), key=lambda p: p["id"]):
    root = Path(package["manifest_path"]).parent
    key = package["name"] + " " + package["version"]
    out.extend([key + "    " + (package["license"] or ""), "https://crates.io/crates/" + key.replace(" ", "/")])
    authors = ", ".join(package["authors"])
    if authors:
        out.append(authors)
    out.append("")
    files = [f for f in sorted(root.iterdir()) if f.is_file() and
             f.name.upper().startswith(("LICENSE", "NOTICE", "COPYING", "COPYRIGHT"))]
    for file in files:
        text = "\n".join(line.rstrip() for line in file.read_text().splitlines()).strip()
        if text:
            notices[text].append(key)
    if not files and package["license"] == "MIT":
        # These packages declare MIT and list authors in the manifest.
        notices[mit].append(key)

for text, crates in notices.items():
    out.extend(["=" * 72, ", ".join(crates), "", text, ""])
(mac / "Resources/Licenses/TorKit.txt").write_text("\n".join(out))
