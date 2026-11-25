cmake_minimum_required(VERSION 3.22)
project(capturejpg)

add_library(capturejpg SHARED
        ssl_hook.cpp
        cpp/http_parser.cpp
        cpp/byte_writer.cpp
        cpp/inline_hook.cpp)

target_compile_options(capturejpg PRIVATE
        -O2
        -fvisibility=hidden
        -fno-exceptions
        -fno-rtti
        -Wall
        -Wno-unused-parameter)

target_link_libraries(capturejpg PRIVATE
        log
        android)

set_target_properties(capturejpg PROPERTIES
        CXX_STANDARD 17
        CXX_STANDARD_REQUIRED ON)
