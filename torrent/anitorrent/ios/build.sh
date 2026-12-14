#!/usr/bin/env bash
set -euo pipefail

# Build on macOS for physical iPhones, including when the host is an Intel Mac.
here=$(cd "$(dirname "$0")" && pwd)
source "$here/libtorrent-version.sh"
out="$here/../build/iosArm64"
sdk="$out/sdk"
mkdir -p "$sdk"

download() {
    local archive="$out/${1##*/}"
    curl --fail --location --retry 4 --retry-all-errors --output "$archive" "$1"
    printf '%s  %s\n' "$2" "$archive" | shasum -a 256 --check
}

options=(
    -G "Unix Makefiles"
    -DCMAKE_SYSTEM_NAME=iOS
    "-DCMAKE_OSX_SYSROOT=$(xcrun --sdk iphoneos --show-sdk-path)"
    -DCMAKE_OSX_ARCHITECTURES=arm64
    -DCMAKE_OSX_DEPLOYMENT_TARGET=14.0
    -DCMAKE_BUILD_TYPE=Release
    -DCMAKE_CXX_STANDARD=17
    -DCMAKE_DISABLE_FIND_PACKAGE_OpenSSL=OFF
    -DCMAKE_REQUIRE_FIND_PACKAGE_OpenSSL=ON
    -DOPENSSL_USE_STATIC_LIBS=ON
    "-DOPENSSL_INCLUDE_DIR=$sdk/include"
    "-DOPENSSL_SSL_LIBRARY=$sdk/lib/libssl.a"
    "-DOPENSSL_CRYPTO_LIBRARY=$sdk/lib/libcrypto.a"
    -DBoost_NO_BOOST_CMAKE=ON
    -DBoost_NO_SYSTEM_PATHS=ON
    "-DBoost_INCLUDE_DIR=$sdk/include"
)

# Cache just the installed headers and archive, never the bridge or CMake build tree.
if [[ ! -f "$sdk/lib/libtorrent-rasterbar.a" || ! -f "$sdk/lib/libssl.a" ]]; then
    download https://github.com/openssl/openssl/releases/download/openssl-3.5.10/openssl-3.5.10.tar.gz \
        809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03
    tar -xzf "$out/openssl-3.5.10.tar.gz" -C "$out"
    (
        cd "$out/openssl-3.5.10"
        perl Configure ios64-xcrun no-shared no-module no-tests no-apps \
            -miphoneos-version-min=14.0 --prefix="$sdk" --libdir=lib
        make -j3 build_libs
        make install_dev
    )
    download https://archives.boost.io/release/1.86.0/source/boost_1_86_0.tar.bz2 \
        1bed88e40401b2cb7a1f76d4bab499e352fa4d0c5f31c0dbae64e24d34d7513b
    mkdir -p "$sdk/include"
    tar -xjf "$out/boost_1_86_0.tar.bz2" -C "$sdk/include" --strip-components=1 boost_1_86_0/boost

    download "$lt_url" "$lt_sha256"
    tar -xzf "$out/$lt_source.tar.gz" -C "$out"
    # The Apple path in libtorrent 2.0 only probes desktop /etc/ssl locations.
    # Use the iOS system trust evaluator on its HTTP context, not on peer TLS.
    patch -d "$out/$lt_source" -p1 -F0 <<'PATCH'
--- a/src/session_impl.cpp
+++ b/src/session_impl.cpp
@@ -50 +50,3 @@
-#include "libtorrent/config.hpp"
+#include "libtorrent/config.hpp"
+#include <openssl/ssl.h>
+extern "C" int ani_verify_tracker(X509_STORE_CTX*, void*);
@@ -609 +611,2 @@
-		m_ssl_ctx.set_default_verify_paths(ec);
+		m_ssl_ctx.set_default_verify_paths(ec);
+		SSL_CTX_set_cert_verify_callback(m_ssl_ctx.native_handle(), ani_verify_tracker, nullptr);
PATCH
    # Never accidentally link the runner's macOS Homebrew libraries into an iPhone binary.
    cmake -S "$out/$lt_source" -B "$out/libtorrent" "${options[@]}" \
        -DBUILD_SHARED_LIBS=OFF -DCMAKE_INSTALL_PREFIX="$sdk" -DCMAKE_INSTALL_LIBDIR=lib \
        -DCMAKE_DISABLE_FIND_PACKAGE_GnuTLS=ON \
        -DCMAKE_DISABLE_FIND_PACKAGE_LibGcrypt=ON
    cmake --build "$out/libtorrent" --parallel 3
    cmake --install "$out/libtorrent"
fi
if [[ ${1:-} == --dependencies ]]; then
    exit 0
fi

cmake -S "$here" -B "$out/bridge" "${options[@]}" \
    -DLibtorrentRasterbar_DIR="$sdk/lib/cmake/LibtorrentRasterbar"
cmake --build "$out/bridge"
xcrun --sdk iphoneos libtool -static -o "$out/libani_bt.a" \
    "$out/bridge/libani_bridge.a" "$sdk/lib/libtorrent-rasterbar.a" \
    "$sdk/lib/libssl.a" "$sdk/lib/libcrypto.a"
xcrun lipo "$out/libani_bt.a" -verify_arch arm64
