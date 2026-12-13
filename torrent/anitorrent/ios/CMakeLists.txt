cmake_minimum_required(VERSION 3.20)
project(ani_bridge LANGUAGES CXX)

# Inherit libtorrent's public compile definitions and Boost include path.
find_package(LibtorrentRasterbar 2.0.16 EXACT CONFIG REQUIRED)
add_library(ani_bridge STATIC bridge.cpp)
target_link_libraries(ani_bridge PRIVATE LibtorrentRasterbar::torrent-rasterbar)
