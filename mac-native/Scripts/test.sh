#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
./Scripts/require-torkit.sh
./Scripts/core.sh
xcrun swiftc Echo/EmojiCompletion.swift Tests/EmojiTests.swift -o .build/test-emoji
.build/test-emoji
xcrun swiftc Echo/NotificationPreferences.swift Tests/Notifications.swift -o .build/test-notifications
.build/test-notifications
tor=Vendor/TorKit.xcframework/macos-arm64_x86_64
xcrun swiftc -D TESTING -I Core -I "$tor/Headers" Core/libechocore.a "$tor/libtorkit.a" \
    -lc++ -lsqlite3 -llzma -framework IOKit -framework SystemConfiguration -Xlinker -dead_strip \
    Echo/TorKit.swift Echo/Engine/*.swift Echo/Models.swift Tests/{Peer,Networks,Integration,Interop,Reliability,MLSTests}.swift \
    -o .build/test-echo
deno run --allow-net=127.0.0.1:17777 --config=../bots/deno.json ../tools/test-relay.js 17777 &
pid=$!
deno run --allow-net=127.0.0.1:17778 Tests/Blossom.js &
media=$!
trap 'kill "$pid" "$media" 2>/dev/null || true' EXIT
sleep 0.6
kill -0 "$pid" "$media"
.build/test-echo
