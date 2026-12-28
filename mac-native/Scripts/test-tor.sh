#!/bin/bash
# Explicit opt-in. Connects to the Tor network and exchanges synthetic messages and a small encrypted file.
set -euo pipefail
cd "$(dirname "$0")/.."
./Scripts/require-torkit.sh
./Scripts/core.sh
tor=Vendor/TorKit.xcframework/macos-arm64_x86_64
xcrun swiftc -I Core Core/libechocore.a -lc++ -I "$tor/Headers" "$tor/libtorkit.a" \
    -lsqlite3 -llzma -framework IOKit -framework SystemConfiguration -Xlinker -dead_strip \
    Echo/TorKit.swift Echo/Engine/*.swift Echo/Models.swift Tests/Peer.swift Tests/TorIntegration.swift \
    -o .build/test-tor
.build/test-tor
