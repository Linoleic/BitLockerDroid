# Keep the crypto backend usable without volume, filesystem or device code.
add_library(bld_crypto STATIC
    src/encryption/aes_xts.c
    src/encryption/aes_xts_armv8ce.c
    src/encryption/sha256_armv8ce.c
    src/crypto/crypto_mbedtls.c
)

# The public crypto contexts embed mbedTLS types.
target_include_directories(bld_crypto PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/include)
target_link_libraries(bld_crypto PUBLIC mbedtls_core PRIVATE log)

# Only these implementations can emit optional instructions. vmkey.c also
# needs the feature macro for runtime dispatch, but must remain baseline ARMv8.
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set_source_files_properties(
        src/encryption/aes_xts_armv8ce.c
        src/encryption/sha256_armv8ce.c
        PROPERTIES
        COMPILE_FLAGS "-march=armv8-a+crypto"
    )
    target_compile_definitions(bld_crypto PUBLIC HAVE_ARMV8_CE=1)
endif()

add_library(bld_block_device STATIC src/block_device.c)
target_include_directories(bld_block_device PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/include)
target_link_libraries(bld_block_device PRIVATE log)

add_library(dislocker_core STATIC
    src/dislocker.c
    src/metadata/metadata.c
    src/metadata/parser.c
    src/metadata/package.c
    src/encryption/vmkey.c
    src/access/access.c
    src/io.c
)

target_include_directories(dislocker_core PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/include)
target_link_libraries(dislocker_core PUBLIC bld_crypto PRIVATE bld_block_device)

option(BLD_FVE_SHADOW "Compare Rust metadata results with C" OFF)
if(BLD_FVE_SHADOW)
    add_subdirectory(../rust fve_shadow)
    target_compile_definitions(dislocker_core PRIVATE BLD_FVE_SHADOW)
    target_link_libraries(dislocker_core PRIVATE bld_fve_shadow)
endif()

# Mounts borrow the core volume. No filesystem symbols are needed by the core.
add_library(bld_filesystem STATIC
    src/fs_session.c
    src/ntfs3g_device.c
    src/fatfs_device.c
)
target_link_libraries(bld_filesystem
    PUBLIC dislocker_core
    PRIVATE ntfs3g_core fatfs_core
)
