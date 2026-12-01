cmake_minimum_required(VERSION 3.22.1)
project("worickrecorder" LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(worickrecorder SHARED
    nanovg.c
    recorder_ui.cpp
    NativeRecorder.cpp
    recorder_jni_bridge.cpp
)

target_include_directories(worickrecorder PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_compile_definitions(worickrecorder PRIVATE
    NANOVG_GLES3_IMPLEMENTATION
    SHAWARMA_ANDROID
)

find_library(log-lib log)
find_library(android-lib android)
find_library(gles3-lib GLESv3)
find_library(egl-lib EGL)
find_library(mediandk-lib mediandk)
find_library(aaudio-lib aaudio)
find_library(camera2ndk-lib camera2ndk)

target_link_libraries(worickrecorder
    ${log-lib}
    ${android-lib}
    ${gles3-lib}
    ${egl-lib}
    ${mediandk-lib}
    ${aaudio-lib}
    ${camera2ndk-lib}
    m
)
