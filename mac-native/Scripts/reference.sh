#!/bin/bash
# Used by the integration tests, never by the app.
set -euo pipefail
cd "$(dirname "$0")/.."
repo=.reference/elixirecho
revision=e965356e5c2f656282eb22d55aa68d94eb7971db
if ! test -d "$repo"; then
    git init -q "$repo"
    git -C "$repo" fetch --depth 1 https://github.com/leag1234/elixirecho.git "$revision"
    git -C "$repo" checkout -q --detach FETCH_HEAD
fi
if ! test "$(git -C "$repo" rev-parse HEAD)" = "$revision" || ! git -C "$repo" diff --quiet HEAD -- web/app bots/deno.json tools/test-relay.js; then
    echo "Expected a clean Echo checkout at $revision in $repo" >&2
    exit 1
fi
