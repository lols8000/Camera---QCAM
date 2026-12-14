cmake_minimum_required(VERSION 3.22.1)
project(computationalcam LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Force -O3 optimization even in Debug builds so Helio G88 doesn't crawl on -O0 over 12.5 MP RAW bursts
string(REPLACE "-O0" "-O3" CMAKE_CXX_FLAGS_DEBUG "${CMAKE_CXX_FLAGS_DEBUG}")
string(REPLACE "-O1" "-O3" CMAKE_CXX_FLAGS_DEBUG "${CMAKE_CXX_FLAGS_DEBUG}")
set(CMAKE_CXX_FLAGS_DEBUG "${CMAKE_CXX_FLAGS_DEBUG} -O3 -ffast-math -funroll-loops")
set(CMAKE_CXX_FLAGS_RELEASE "${CMAKE_CXX_FLAGS_RELEASE} -O3 -ffast-math -funroll-loops")

add_library(
    computationalcam
    SHARED
    core/NativeBridge.cpp
)

target_include_directories(
    computationalcam
    PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/core
    ${CMAKE_CURRENT_SOURCE_DIR}/burst
    ${CMAKE_CURRENT_SOURCE_DIR}/ai
)

target_compile_options(
    computationalcam
    PRIVATE
    -O3
    -ffast-math
    -funroll-loops
    -Wall
    -Wextra
    -Wno-unused-parameter
)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    target_compile_definitions(computationalcam PRIVATE FIRERAW_HAS_ARM_NEON=1)
    target_compile_options(computationalcam PRIVATE -march=armv8-a+simd)
else()
    target_compile_definitions(computationalcam PRIVATE FIRERAW_HAS_ARM_NEON=0)
endif()

find_library(log-lib log)
find_library(android-lib android)
find_library(jnigraphics-lib jnigraphics)

target_link_libraries(
    computationalcam
    ${log-lib}
    ${android-lib}
    ${jnigraphics-lib}
)
