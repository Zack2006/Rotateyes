# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

cmake_minimum_required(VERSION 3.22.1)
project(rotateyes_vision LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Point CMake to the prebuilt Tencent ncnn Android package for the active ABI
set(ncnn_DIR "${NCNN_ROOT}/${ANDROID_ABI}/lib/cmake/ncnn")
find_package(ncnn REQUIRED)

add_library(rotateyes_vision SHARED
    yuv_preprocess.cpp
    yunet_ncnn.cpp
    jni_bridge.cpp
)

target_link_libraries(rotateyes_vision
    PRIVATE
        ncnn
        android
        log
)

# Android 15/16 16 KB ELF page-size alignment + dead-code stripping
target_link_options(rotateyes_vision PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,--gc-sections"
)
