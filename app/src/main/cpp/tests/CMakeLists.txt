cmake_minimum_required(VERSION 3.22.1)
project(computationalcam_host_tests LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_executable(fireraw_core_tests
    test_core_foundation.cpp
)

target_include_directories(fireraw_core_tests PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/../core
    ${CMAKE_CURRENT_SOURCE_DIR}/../burst
    ${CMAKE_CURRENT_SOURCE_DIR}/../ai
)

add_executable(fireraw_cfa_color_tests
    test_cfa_and_color.cpp
)

target_include_directories(fireraw_cfa_color_tests PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/../core
    ${CMAKE_CURRENT_SOURCE_DIR}/../burst
    ${CMAKE_CURRENT_SOURCE_DIR}/../ai
)
