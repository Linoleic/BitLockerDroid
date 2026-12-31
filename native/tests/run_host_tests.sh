#!/usr/bin/env bash
set -euo pipefail

# Run these regression tests on a Linux host without a disk or image.
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
sh tests/fuse_recovery_test.sh
compiler=${CC:-cc}
build_dir=$(mktemp -d "${TMPDIR:-/tmp}/bitlockerdroid-native.XXXXXX")
binaries=()

cleanup() {
    rm -f -- "${binaries[@]}"
    rmdir -- "$build_dir"
}
trap cleanup EXIT

dislocker=dislocker
mbedtls=third_party/mbedtls
core_headers=(-I"$dislocker/include" -I"$mbedtls/include")

build_test() {
    local name=$1
    shift
    local binary="$build_dir/$name"
    binaries+=("$binary")
    printf '\n=== %s ===\n' "$name"
    "$compiler" -std=c11 -O2 -o "$binary" "$@"
}

run_test() {
    local name=$1
    build_test "$@"
    "$build_dir/$name"
}

run_test host_test "${core_headers[@]}" tests/host_test.c \
    "$dislocker/src/encryption/aes_xts.c" "$dislocker/src/crypto/crypto_mbedtls.c" \
    "$mbedtls/library/aes.c" "$mbedtls/library/sha256.c" "$mbedtls/library/platform.c" \
    "$mbedtls/library/platform_util.c" "$mbedtls/library/error.c"

# Check the same in-memory vectors as the Android benchmark without timing CI.
build_test core_bench "${core_headers[@]}" -D_FILE_OFFSET_BITS=64 \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/core_bench.c "$dislocker/src/dislocker.c" "$dislocker/src/access/access.c" \
    "$dislocker/src/encryption/aes_xts.c" "$dislocker/src/crypto/crypto_mbedtls.c" \
    "$mbedtls/library/aes.c" "$mbedtls/library/sha256.c" "$mbedtls/library/platform.c" \
    "$mbedtls/library/platform_util.c" "$mbedtls/library/error.c"
"$build_dir/core_bench" check

# The JNI lifecycle tests use the JDK headers only, no JVM or Android runtime.
jdk=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}
run_test session_test "${core_headers[@]}" -I. -Itests/host_include \
    -I"$jdk/include" -I"$jdk/include/linux" -D_FILE_OFFSET_BITS=64 \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/session_test.c "$dislocker/src/dislocker.c" "$dislocker/src/fs_session.c" -pthread

run_test fuse_access_test -Wall -Wextra -Werror tests/fuse_access_test.c

# Compile every daemon call with strict handle types, then exercise NTFS lookup.
ntfs_headers=third_party/libntfs-3g/include
run_test fuse_ntfs_test "${core_headers[@]}" -Itests/host_include -Ithird_party/fatfs \
    -I"$ntfs_headers" -I"$ntfs_headers/ntfs-3g" -DHAVE_CONFIG_H -D_FILE_OFFSET_BITS=64 \
    -Werror=incompatible-pointer-types -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/fuse_ntfs_test.c -pthread

run_test fuse_dispatch_test "${core_headers[@]}" -Itests/host_include -Ithird_party/fatfs \
    -I"$ntfs_headers" -I"$ntfs_headers/ntfs-3g" -DHAVE_CONFIG_H -D_FILE_OFFSET_BITS=64 \
    -Werror=incompatible-pointer-types -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/fuse_dispatch_test.c -pthread

run_test fuse_statfs_test "${core_headers[@]}" -Itests/host_include -Ithird_party/fatfs \
    -I"$ntfs_headers" -I"$ntfs_headers/ntfs-3g" -DHAVE_CONFIG_H -D_FILE_OFFSET_BITS=64 \
    -Werror=incompatible-pointer-types -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/fuse_statfs_test.c -pthread

run_test fuse_status_test "${core_headers[@]}" -Itests/host_include -Ithird_party/fatfs \
    -I"$ntfs_headers" -I"$ntfs_headers/ntfs-3g" -DHAVE_CONFIG_H -D_FILE_OFFSET_BITS=64 \
    -Werror=incompatible-pointer-types -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/fuse_status_test.c -pthread

run_test fatfs_sync_test "${core_headers[@]}" -Ithird_party/fatfs \
    tests/fatfs_sync_test.c -pthread

run_test ntfs_sync_test "${core_headers[@]}" \
    -I"$ntfs_headers" -I"$ntfs_headers/ntfs-3g" -DHAVE_CONFIG_H -D_FILE_OFFSET_BITS=64 \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/ntfs_sync_test.c "$dislocker/src/fs_session.c" \
    third_party/libntfs-3g/src/device.c -pthread

run_test io_direct_test "${core_headers[@]}" tests/io_direct_test.c "$dislocker/src/io.c" "$dislocker/src/block_device.c" -pthread

run_test io_fd_test "${core_headers[@]}" -DIO_RESPONSE_TIMEOUT_MS=1000 \
    tests/io_fd_test.c "$dislocker/src/io.c" "$dislocker/src/block_device.c" -pthread

run_test io_daemon_test -I"$dislocker/include" -D_FILE_OFFSET_BITS=64 tests/io_daemon_test.c -pthread

run_test spindown_test tests/spindown_test.c

run_test smart_reader_test -Idaemon -DSMART_READER_TEST=1 -D_XOPEN_SOURCE=700 \
    tests/smart_reader_test.c daemon/smart_reader.c

# Optional cross-check against the same Rust ABI as Android. A prebuilt
# archive lets cross-compilers supply the Linux target without a host rustc.
shadow=()
if [[ -n ${BLD_FVE_ARCHIVE:-} || ${BLD_FVE_SHADOW:-0} == 1 ]]; then
    archive=${BLD_FVE_ARCHIVE:-"$build_dir/libfve_shadow.a"}
    if [[ -z ${BLD_FVE_ARCHIVE:-} ]]; then
        rlib="$build_dir/libfve_probe.rlib"
        binaries+=("$rlib" "$archive")
        rustc --edition=2021 --crate-type=rlib --crate-name=fve_probe -Funsafe-code \
            -Cpanic=abort -O rust/fve-probe/src/lib.rs -o "$rlib"
        rustc --edition=2021 --crate-type=staticlib --extern "fve_probe=$rlib" \
            -Cpanic=abort -O rust/fve_abi.rs -o "$archive"
    fi
    shadow=(-DBLD_FVE_SHADOW -DBLD_FVE_STRICT -Irust "$archive")
    run_test fve_abi_test tests/fve_abi_test.c "${shadow[@]}"
fi

# Link only the header parser and its I/O dependencies from metadata.c.
build_test volume_header_probe "${core_headers[@]}" -D_FILE_OFFSET_BITS=64 \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/volume_header_probe.c tests/host_read.c "$dislocker/src/metadata/metadata.c" "$dislocker/src/metadata/parser.c" "${shadow[@]}"
python3 -B tests/volume_header_cases.py "$build_dir/volume_header_probe"

# Full parser, with production CRC and a memory-only block reader.
build_test metadata_probe "${core_headers[@]}" -D_FILE_OFFSET_BITS=64 \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/metadata_probe.c "$dislocker/src/dislocker.c" "$dislocker/src/metadata/metadata.c" "$dislocker/src/metadata/parser.c" \
    "$dislocker/src/crypto/crypto_mbedtls.c" "${shadow[@]}"
python3 -B tests/metadata_cases.py "$build_dir/metadata_probe"

run_test restore_test "${core_headers[@]}" -D_FILE_OFFSET_BITS=64 \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/restore_test.c "$dislocker/src/dislocker.c" "$dislocker/src/metadata/metadata.c" \
    "$dislocker/src/metadata/parser.c" "$dislocker/src/metadata/package.c" \
    "$dislocker/src/crypto/crypto_mbedtls.c" "$mbedtls/library/sha256.c" \
    "$mbedtls/library/platform_util.c" "${shadow[@]}"

# Exercise private record walkers without linking crypto or using real keys.
build_test protector_test "${core_headers[@]}" -D_FILE_OFFSET_BITS=64 \
    -ffunction-sections -fdata-sections -Wl,--gc-sections tests/protector_test.c
python3 -B -c 'import subprocess, sys; subprocess.run([sys.argv[1]], timeout=10, check=True)' "$build_dir/protector_test"

printf '\nAll host native tests passed.\n'
