#!/bin/bash
# Used by the integration tests, never by the app.
set -euo pipefail
cd "$(dirname "$0")/.."
repo=.reference/elixirecho
# The web client of this commit is in the history of this repository.
revision=e965356e5c2f656282eb22d55aa68d94eb7971db
if ! git cat-file -e "$revision^{commit}" 2>/dev/null; then
    echo "Commit $revision is missing. If this is a shallow clone, run git fetch --unshallow" >&2
    exit 1
fi
rm -rf "$repo"
mkdir -p "$repo"
git -C "$(git rev-parse --show-toplevel)" archive "$revision" web/app bots/deno.json tools/test-relay.js |
    tar -xf - -C "$repo"
