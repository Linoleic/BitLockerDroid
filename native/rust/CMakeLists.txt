find_program(RUSTC rustc REQUIRED)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(triple aarch64-linux-android)
elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
    set(triple armv7-linux-androideabi)
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(triple x86_64-linux-android)
else()
    message(FATAL_ERROR "No Rust metadata target for ${ANDROID_ABI}")
endif()

set(flags --edition=2021 --target=${triple} -Copt-level=3 -Cpanic=abort -Ccodegen-units=1 -Crelocation-model=pic)
set(core ${CMAKE_CURRENT_SOURCE_DIR}/fve-probe/src/lib.rs)
set(bridge ${CMAKE_CURRENT_SOURCE_DIR}/fve_abi.rs)
set(rlib ${CMAKE_CURRENT_BINARY_DIR}/libfve_probe.rlib)
set(archive ${CMAKE_CURRENT_BINARY_DIR}/libfve_shadow.a)
add_custom_command(OUTPUT "${archive}"
    BYPRODUCTS "${rlib}"
    COMMAND "${RUSTC}" ${flags} --crate-type=rlib --crate-name=fve_probe -Funsafe-code "${core}" -o "${rlib}"
    COMMAND "${RUSTC}" ${flags} --crate-type=staticlib --extern "fve_probe=${rlib}" "${bridge}" -o "${archive}"
    DEPENDS "${core}" "${bridge}" "${RUSTC}"
    VERBATIM)
add_custom_target(fve_shadow_build DEPENDS "${archive}")
add_library(fve_rust_archive STATIC IMPORTED GLOBAL)
add_dependencies(fve_rust_archive fve_shadow_build)
set_target_properties(fve_rust_archive PROPERTIES IMPORTED_LOCATION "${archive}"
    INTERFACE_INCLUDE_DIRECTORIES "${CMAKE_CURRENT_SOURCE_DIR}")

# Keep Rust symbols private to each ELF. On ARMv7 the Rust archive also
# supplies division helpers with unwind dependencies. Resolve them from
# the NDK runtime first, just like the C-only build.
add_library(bld_fve_shadow INTERFACE)
target_link_options(bld_fve_shadow INTERFACE "-Wl,--exclude-libs,libfve_shadow.a")
if(ANDROID_ABI STREQUAL "armeabi-v7a")
    execute_process(COMMAND "${CMAKE_C_COMPILER}" "--target=${CMAKE_C_COMPILER_TARGET}"
        --print-libgcc-file-name OUTPUT_VARIABLE builtins
        OUTPUT_STRIP_TRAILING_WHITESPACE COMMAND_ERROR_IS_FATAL ANY)
    target_link_libraries(bld_fve_shadow INTERFACE "${builtins}")
endif()
target_link_libraries(bld_fve_shadow INTERFACE fve_rust_archive)
