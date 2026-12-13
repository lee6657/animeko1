#!/usr/bin/env bash
set -euo pipefail

# Build on macOS for physical iPhones, including when the host is an Intel Mac.
here=$(cd "$(dirname "$0")" && pwd)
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
    -DCMAKE_CXX_FLAGS=-DTORRENT_USE_COMMONCRYPTO=1
    -DBoost_NO_BOOST_CMAKE=ON
    -DBoost_NO_SYSTEM_PATHS=ON
    "-DBoost_INCLUDE_DIR=$sdk/include"
)

# Cache just the installed headers and archive, never the bridge or CMake build tree.
if [[ ! -f "$sdk/lib/libtorrent-rasterbar.a" ]]; then
    download https://archives.boost.io/release/1.86.0/source/boost_1_86_0.tar.bz2 \
        1bed88e40401b2cb7a1f76d4bab499e352fa4d0c5f31c0dbae64e24d34d7513b
    mkdir -p "$sdk/include"
    tar -xjf "$out/boost_1_86_0.tar.bz2" -C "$sdk/include" --strip-components=1 boost_1_86_0/boost

    download https://github.com/arvidn/libtorrent/releases/download/v2.0.16/libtorrent-rasterbar-2.0.16.tar.gz \
        8463b8d786141c3923dbf54ab34e5c3312af9913b591239cb0e30f66ead34b9b
    tar -xzf "$out/libtorrent-rasterbar-2.0.16.tar.gz" -C "$out"
    # Never accidentally link the runner's macOS Homebrew libraries into an iPhone binary.
    cmake -S "$out/libtorrent-rasterbar-2.0.16" -B "$out/libtorrent" "${options[@]}" \
        -DBUILD_SHARED_LIBS=OFF -DCMAKE_INSTALL_PREFIX="$sdk" -DCMAKE_INSTALL_LIBDIR=lib \
        -DCMAKE_DISABLE_FIND_PACKAGE_OpenSSL=ON -DCMAKE_DISABLE_FIND_PACKAGE_GnuTLS=ON \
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
    "$out/bridge/libani_bridge.a" "$sdk/lib/libtorrent-rasterbar.a"
xcrun lipo "$out/libani_bt.a" -verify_arch arm64
