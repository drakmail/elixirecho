#!/bin/bash
# Build the shared core and its OpenSSL as one static library, which is not in Git. A repeated
# run only builds what has changed.
set -euo pipefail
mac="$(cd "$(dirname "$0")/.." && pwd)"
build="$mac/.build/core"
export MACOSX_DEPLOYMENT_TARGET=15.0
jobs="$(sysctl -n hw.ncpu)"
archive="$("$mac/../shared-native/bin/openssl-source" "$build")"
for arch in arm64 x86_64; do
    openssl="$build/$arch/$(basename "$archive" .tar.gz)"
    if [[ ! -f "$openssl/.ready" ]]; then
        echo "Building OpenSSL for $arch, see $build/$arch/openssl.log"
        rm -rf "$openssl"
        mkdir -p "$build/$arch"
        tar -xzf "$archive" -C "$build/$arch"
        (
            cd "$openssl"
            # Without atexit no thread of the app can lose OpenSSL while the app quits.
            ./Configure "darwin64-$arch-cc" no-shared no-tests no-apps no-module no-engine no-docs \
                no-autoload-config no-atexit
            make -j"$jobs" build_generated
            make -j"$jobs" libcrypto.a
            touch .ready
        ) >"$build/$arch/openssl.log" 2>&1
    fi
    cmake -S "$mac/Core" -B "$build/$arch/core" -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_OSX_ARCHITECTURES="$arch" -DOPENSSL_SOURCE="$openssl" >/dev/null
    cmake --build "$build/$arch/core" --target EchoCore --parallel "$jobs" >/dev/null
done
library="$mac/Core/libechocore.a"
objects=("$build"/{arm64,x86_64}/core/EchoCore.o)
if [[ ! "$library" -nt "${objects[0]}" || ! "$library" -nt "${objects[1]}" ]]; then
    xcrun libtool -static -o "$library" "${objects[@]}"
fi
