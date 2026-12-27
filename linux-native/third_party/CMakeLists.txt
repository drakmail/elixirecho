# Only the core, HPKE, byte strings and MLS wire codec are needed. No gRPC,
# delivery service, test-vector generator, or separate network client.
file(GLOB mls_sources CONFIGURE_DEPENDS
    mlspp/echo/*.cpp mlspp/src/*.cpp mlspp/lib/bytes/src/*.cpp
    mlspp/lib/hpke/src/*.cpp mlspp/lib/tls_syntax/src/*.cpp)
add_library(mlspp STATIC ${mls_sources})
target_include_directories(mlspp SYSTEM PUBLIC
    mlspp/include mlspp/lib/bytes/include mlspp/lib/hpke/include mlspp/lib/tls_syntax/include)
target_compile_definitions(mlspp PUBLIC WITH_OPENSSL3 WITH_PQ)
target_compile_definitions(mlspp PRIVATE DISABLE_GREASE)
target_include_directories(mlspp SYSTEM PRIVATE .)
target_link_libraries(mlspp PUBLIC OpenSSL::Crypto)

find_package(PkgConfig QUIET)
if(PkgConfig_FOUND)
    pkg_check_modules(SECP QUIET IMPORTED_TARGET GLOBAL libsecp256k1>=0.6)
endif()
if(TARGET PkgConfig::SECP)
    add_library(secp256k1 ALIAS PkgConfig::SECP)
else()
    add_library(secp256k1 STATIC
        secp256k1/src/secp256k1.c secp256k1/src/precomputed_ecmult.c
        secp256k1/src/precomputed_ecmult_gen.c)
    target_compile_definitions(secp256k1 PRIVATE ENABLE_MODULE_EXTRAKEYS ENABLE_MODULE_SCHNORRSIG)
    target_include_directories(secp256k1 PUBLIC secp256k1/include)
endif()
