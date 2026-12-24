cmake_minimum_required(VERSION 3.22)
project(nvim_android C)

add_library(nvim_android SHARED jni/bridge.c jni/runtime_env.c)

target_compile_features(nvim_android PRIVATE c_std_11)
target_compile_options(nvim_android PRIVATE
    -Wall
    -Wextra
    -Wpedantic
    -Werror
)

find_library(android_log log)
target_link_libraries(nvim_android PRIVATE ${android_log})
