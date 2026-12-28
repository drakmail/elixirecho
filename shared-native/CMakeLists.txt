cmake_minimum_required(VERSION 3.22)
project(echo_core LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Code of several clients. It knows nothing about Qt, JNI, Android or Swift. The builds for
# Android and macOS bring their own OpenSSL.
if(NOT TARGET OpenSSL::Crypto)
    find_package(OpenSSL 3.5 REQUIRED COMPONENTS Crypto)
endif()
option(ECHO_SANITIZE "Find memory errors and undefined behaviour" OFF)
if(ECHO_SANITIZE)
    add_compile_options(-fsanitize=address,undefined -fno-sanitize-recover=undefined -fno-omit-frame-pointer)
    add_link_options(-fsanitize=address,undefined)
endif()
add_subdirectory(third_party)

add_library(echo_core STATIC core/bytes.cpp core/mls.cpp core/nostr.cpp core/snapshot.cpp)
set_target_properties(echo_core PROPERTIES CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON)
target_include_directories(echo_core PUBLIC . PRIVATE third_party)
target_compile_options(echo_core PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(echo_core PUBLIC OpenSSL::Crypto PRIVATE mlspp secp256k1)

# The list of relays as a C++ header.
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS relays.txt)
file(STRINGS relays.txt relays REGEX "^[^#]")
list(TRANSFORM relays REPLACE ".+" "    \"\\0\",\n")
list(JOIN relays "" relays)
file(CONFIGURE OUTPUT include/relaylist.h CONTENT "// Made by CMake from relays.txt.
#pragma once

namespace echo {
inline constexpr const char *Relays[] = {
@relays@};
} // namespace echo
" @ONLY)
add_library(echo_relays INTERFACE)
target_include_directories(echo_relays INTERFACE "${CMAKE_CURRENT_BINARY_DIR}/include")

option(ECHO_CORE_TESTS "Build the tests of the shared code" ${PROJECT_IS_TOP_LEVEL})
if(ECHO_CORE_TESTS)
    enable_testing()
    add_executable(core_tests tests/main.cpp tests/bytes_tests.cpp tests/mls_tests.cpp tests/nostr_tests.cpp tests/saved_tests.cpp)
    target_include_directories(core_tests PRIVATE third_party)
    target_compile_definitions(core_tests PRIVATE SAVED="${CMAKE_CURRENT_SOURCE_DIR}/tests/saved")
    target_compile_options(core_tests PRIVATE -Wall -Wextra -Wpedantic)
    target_link_libraries(core_tests PRIVATE echo_core mlspp secp256k1)
    # One process for each file, so ctest -j can run them at the same time.
    foreach(part bytes mls nostr saved)
        add_test(NAME core_${part} COMMAND core_tests ${part}_tests)
    endforeach()
endif()
