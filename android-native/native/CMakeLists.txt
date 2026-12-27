cmake_minimum_required(VERSION 3.22)
project(echo_android LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
get_filename_component(root "${CMAKE_CURRENT_SOURCE_DIR}/../../linux-native" ABSOLUTE)
if(ANDROID)
    # Do not pick libsecp256k1 up from the build host.
    set(CMAKE_DISABLE_FIND_PACKAGE_PkgConfig TRUE)
    add_library(OpenSSL::Crypto STATIC IMPORTED GLOBAL)
    set_target_properties(OpenSSL::Crypto PROPERTIES
        IMPORTED_LOCATION "${SSL_ROOT}/lib/libcrypto.a"
        INTERFACE_INCLUDE_DIRECTORIES "${SSL_ROOT}/include")
else()
    find_package(JNI REQUIRED)
    find_package(OpenSSL 3.5 REQUIRED)
endif()
add_subdirectory("${root}/third_party" third_party)
add_library(echo SHARED bridge.cpp mls.cpp nostr.cpp "${root}/src/protocol/snapshot.cpp")
target_include_directories(echo PRIVATE "${root}/third_party" "${root}/src/protocol")
target_compile_options(echo PRIVATE -Wall -Wextra -Wpedantic -fvisibility=hidden)
target_link_libraries(echo PRIVATE mlspp secp256k1 OpenSSL::Crypto)
if(ANDROID)
    target_sources(echo PRIVATE tor.cpp)
    target_link_libraries(echo PRIVATE "${TOR_LIB}" "${SSL_ROOT}/lib/libssl.a" OpenSSL::Crypto log dl m)
    target_link_options(echo PRIVATE -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
else()
    target_include_directories(echo PRIVATE ${JNI_INCLUDE_DIRS})
    # Build the desktop reference directly from its current sources. Tests
    # must not accidentally compare against stale desktop build products.
    find_package(Qt6 6.10 REQUIRED COMPONENTS Core)
    file(GLOB reference CONFIGURE_DEPENDS
        "${root}/src/application/*.cpp" "${root}/src/application/*.h"
        "${root}/src/protocol/*.cpp" "${root}/src/domain/*.cpp")
    add_executable(peer ../tools/peer.cpp ${reference})
    set_target_properties(peer PROPERTIES AUTOMOC ON)
    target_include_directories(peer PRIVATE "${root}/src")
    target_link_libraries(peer PRIVATE Qt6::Core mlspp secp256k1 OpenSSL::Crypto)
endif()
