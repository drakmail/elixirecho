cmake_minimum_required(VERSION 3.22)
project(echo_core LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Code of several clients. It knows nothing about Qt, JNI or Android. The Android
# build brings its own OpenSSL.
if(NOT TARGET OpenSSL::Crypto)
    find_package(OpenSSL 3.5 REQUIRED COMPONENTS Crypto)
endif()
add_subdirectory(third_party)

add_library(echo_core STATIC core/snapshot.cpp)
target_include_directories(echo_core PUBLIC .)
target_compile_options(echo_core PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(echo_core PUBLIC mlspp secp256k1 OpenSSL::Crypto)
