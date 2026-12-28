# The shared core with its C interface for Swift. Started by Scripts/core.sh for each architecture.
cmake_minimum_required(VERSION 3.22)
project(echo_mac LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
# Do not pick libsecp256k1 or OpenSSL up from Homebrew.
set(CMAKE_DISABLE_FIND_PACKAGE_PkgConfig TRUE)
add_library(OpenSSL::Crypto STATIC IMPORTED GLOBAL)
set_target_properties(OpenSSL::Crypto PROPERTIES
    IMPORTED_LOCATION "${OPENSSL_SOURCE}/libcrypto.a"
    INTERFACE_INCLUDE_DIRECTORIES "${OPENSSL_SOURCE}/include")
get_filename_component(shared ../../shared-native ABSOLUTE)
add_subdirectory("${shared}" shared-native)

# One object file with all libraries inside. Only the C interface stays visible, so TorKit with
# its own cryptography can never take a function of OpenSSL from here or the other way round.
add_executable(EchoCore EchoCore.cpp)
set_target_properties(EchoCore PROPERTIES SUFFIX .o)
target_include_directories(EchoCore PRIVATE "${shared}/third_party")
target_compile_options(EchoCore PRIVATE -Wall -Wextra)
target_link_libraries(EchoCore PRIVATE echo_core)
target_link_options(EchoCore PRIVATE -r -nostdlib "LINKER:-exported_symbol,_echo_*")
