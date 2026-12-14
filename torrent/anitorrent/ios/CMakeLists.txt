cmake_minimum_required(VERSION 3.20)
project(ani_bridge LANGUAGES CXX)

# Inherit libtorrent's public compile definitions and Boost include path.
find_package(LibtorrentRasterbar 2.0.16 EXACT CONFIG REQUIRED)
if(CMAKE_SYSTEM_NAME STREQUAL "Linux")
    add_executable(fastresume-test fastresume_test.cpp)
    target_link_libraries(fastresume-test PRIVATE LibtorrentRasterbar::torrent-rasterbar)
    return()
endif()
add_library(ani_bridge STATIC bridge.cpp tracker_tls.cpp)
target_link_libraries(ani_bridge PRIVATE LibtorrentRasterbar::torrent-rasterbar)
