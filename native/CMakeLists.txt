cmake_minimum_required(VERSION 3.22.1)
project(entropic_jni C)

# Reproducible Android NDK CMake build configuration for EntropicLinux JNI libraries.
# Sources live in ../app/src/main/cpp/ (kept unmodified during UI/Kotlin changes).
# Output targets match ../app/src/main/jniLibs/arm64-v8a/libentropic_{hwc,wl}.so.

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

set(ENTROPIC_CPP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../app/src/main/cpp")

add_library(entropic_hwc SHARED
    "${ENTROPIC_CPP_DIR}/entropic_hwc.c"
)
target_compile_options(entropic_hwc PRIVATE
    -O3
    -Wall
    -Wextra
    -Wno-unused-parameter
    -fvisibility=hidden
)
target_link_libraries(entropic_hwc
    android
    log
    dl
    m
)

add_library(entropic_wl SHARED
    "${ENTROPIC_CPP_DIR}/entropic_wl.c"
)
target_compile_options(entropic_wl PRIVATE
    -O3
    -Wall
    -Wextra
    -Wno-unused-parameter
    -fvisibility=hidden
)
target_link_libraries(entropic_wl
    log
    android
    nativewindow
    vulkan
    dl
)
