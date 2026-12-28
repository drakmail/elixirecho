find_program(CARGO_EXECUTABLE cargo PATHS "$ENV{HOME}/.cargo/bin" REQUIRED)
pkg_check_modules(ARTI REQUIRED IMPORTED_TARGET GLOBAL sqlite3 liblzma libzstd)

set(ECHO_CARGO_TARGET_DIR "${CMAKE_BINARY_DIR}/arti" CACHE PATH "Cargo build directory for the Arti library")
set(archive "${ECHO_CARGO_TARGET_DIR}/release/libecho_tor_socks.a")
set(cargo_command "${CMAKE_COMMAND}" -E env
    "CARGO_TARGET_DIR=${ECHO_CARGO_TARGET_DIR}" ZSTD_SYS_USE_PKG_CONFIG=1 "${CARGO_EXECUTABLE}")
set(cargo_options --locked --release)
set(cargo_tests ${cargo_options} -p echo-tor-core -p echo-tor-socks)
file(GLOB_RECURSE rust_sources CONFIGURE_DEPENDS src/*.rs ../core/src/*.rs)
add_custom_command(OUTPUT "${archive}"
    COMMAND ${cargo_command} build ${cargo_options}
    DEPENDS Cargo.toml ../Cargo.toml ../Cargo.lock ../core/Cargo.toml ../../relays.txt
        ../../../rust-toolchain.toml ${rust_sources}
    WORKING_DIRECTORY "${CMAKE_CURRENT_SOURCE_DIR}"
    COMMENT "Building the in-process Arti client"
    VERBATIM)
add_custom_target(build_echo_tor DEPENDS "${archive}")
add_library(echo_tor STATIC IMPORTED GLOBAL)
set_target_properties(echo_tor PROPERTIES IMPORTED_LOCATION "${archive}")
target_link_libraries(echo_tor INTERFACE PkgConfig::ARTI OpenSSL::SSL ${CMAKE_DL_LIBS})
add_dependencies(echo_tor build_echo_tor)

if(BUILD_TESTING)
    # Resolve and build dev dependencies at build time. CTest runs offline.
    add_custom_target(build_arti_tests ALL
        COMMAND ${cargo_command} test ${cargo_tests} --no-run
        WORKING_DIRECTORY "${CMAKE_CURRENT_SOURCE_DIR}"
        VERBATIM)
    add_dependencies(build_arti_tests build_echo_tor)
    add_test(NAME arti_tests COMMAND ${cargo_command} test ${cargo_tests} --offline
        WORKING_DIRECTORY "${CMAKE_CURRENT_SOURCE_DIR}")
    set_tests_properties(arti_tests PROPERTIES TIMEOUT 180)
endif()
