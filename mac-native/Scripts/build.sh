#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
xcodebuild -quiet -project Echo.xcodeproj -scheme Echo -configuration Release \
    -destination 'generic/platform=macOS' -derivedDataPath .build/DerivedData build
mkdir -p build/Echo.app
rsync -a --delete .build/DerivedData/Build/Products/Release/Echo.app/ build/Echo.app/
codesign --verify --deep --strict build/Echo.app
echo "Built $PWD/build/Echo.app"
if otool -arch all -L build/Echo.app/Contents/MacOS/Echo | grep -E '/(WebKit|JavaScriptCore)\.framework/'; then
    echo "Unexpected web runtime dependency in Echo" >&2
    exit 1
fi
if [[ -n "$(find build/Echo.app -type f \( -iname '*.js' -o -iname '*.mjs' -o -iname '*.wasm' \) -print -quit)" ]]; then
    echo "Unexpected script in Echo.app" >&2
    exit 1
fi
ditto -c -k --sequesterRsrc --keepParent build/Echo.app build/Echo-macOS.zip
echo "Packaged $PWD/build/Echo-macOS.zip"
