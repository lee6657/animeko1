#!/usr/bin/env bash
# Test and ship the same libtorrent release, including its resume data API.
lt_version=2.0.16
lt_source="libtorrent-rasterbar-$lt_version"
lt_url="https://github.com/arvidn/libtorrent/releases/download/v$lt_version/$lt_source.tar.gz"
lt_sha256=8463b8d786141c3923dbf54ab34e5c3312af9913b591239cb0e30f66ead34b9b
