#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
./Scripts/reference.sh
mkdir -p .build/crypto
(cd .build/crypto && xcrun clang -I../../Vendor/common -O2 -c ../../Echo/Crypto/*.c)
compiler=(xcrun swiftc -D TESTING -import-objc-header Echo/Crypto/Bridge.h)
"${compiler[@]}" Echo/Engine/Crypto.swift Echo/Engine/MLS*.swift Tests/MLSTests.swift .build/crypto/*.o -o .build/mlstest
.build/mlstest
"${compiler[@]}" Echo/Engine/*.swift Echo/Models.swift Tests/Integration.swift Tests/Reliability.swift .build/crypto/*.o -o .build/test-echo
deno run --allow-net=127.0.0.1:17777 --config=.reference/elixirecho/bots/deno.json .reference/elixirecho/tools/test-relay.js 17777 &
pid=$!
deno run --allow-net=127.0.0.1:17778 Tests/Blossom.js &
media=$!
trap 'kill "$pid" "$media" 2>/dev/null || true' EXIT
sleep 0.6
kill -0 "$pid" "$media"
.build/test-echo
