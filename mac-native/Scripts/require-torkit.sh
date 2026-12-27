#!/bin/bash
# The static library of TorKit is too big for Git. Say how to get it before the compiler fails.
set -euo pipefail
cd "$(dirname "$0")/.."
library=Vendor/TorKit.xcframework/macos-arm64_x86_64/libtorkit.a
if [[ ! -s $library ]]; then
    echo "$library is missing. Build it once with ./Scripts/torkit.sh, see Vendor/README.md" >&2
    exit 1
fi
