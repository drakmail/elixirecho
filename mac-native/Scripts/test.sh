#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
./Scripts/require-torkit.sh
./Scripts/reference.sh
mkdir -p .build/crypto
xcrun swiftc Echo/EmojiCompletion.swift Tests/EmojiTests.swift -o .build/test-emoji
.build/test-emoji
xcrun swiftc Echo/NotificationPreferences.swift Tests/Notifications.swift -o .build/test-notifications
.build/test-notifications
(cd .build/crypto && xcrun clang -I../../Vendor/common -O2 -c ../../Echo/Crypto/*.c)
compiler=(xcrun swiftc -D TESTING -import-objc-header Echo/Crypto/Bridge.h)
"${compiler[@]}" Echo/Engine/Crypto.swift Echo/Engine/MLS*.swift Tests/MLSTests.swift .build/crypto/*.o -o .build/mlstest
.build/mlstest
tor=Vendor/TorKit.xcframework/macos-arm64_x86_64
"${compiler[@]}" -I "$tor/Headers" "$tor/libtorkit.a" \
    -lsqlite3 -llzma -framework IOKit -framework SystemConfiguration -Xlinker -dead_strip \
    Echo/TorKit.swift Echo/Engine/*.swift Echo/Models.swift Tests/Peer.swift Tests/Networks.swift \
    Tests/Integration.swift Tests/Reliability.swift .build/crypto/*.o -o .build/test-echo
deno run --allow-net=127.0.0.1:17777 --config=.reference/elixirecho/bots/deno.json .reference/elixirecho/tools/test-relay.js 17777 &
pid=$!
deno run --allow-net=127.0.0.1:17778 Tests/Blossom.js &
media=$!
trap 'kill "$pid" "$media" 2>/dev/null || true' EXIT
sleep 0.6
kill -0 "$pid" "$media"
.build/test-echo
