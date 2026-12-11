#!/usr/bin/env bash
set -euo pipefail

# Run these regression tests on a Linux host without a disk or image.
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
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

run_test() {
    local name=$1
    shift
    local binary="$build_dir/$name"
    binaries+=("$binary")
    printf '\n=== %s ===\n' "$name"
    "$compiler" -std=c11 -O2 -o "$binary" "$@"
    "$binary"
}

run_test host_test "${core_headers[@]}" tests/host_test.c \
    "$dislocker/src/encryption/aes_xts.c" "$dislocker/src/crypto/crypto_mbedtls.c" \
    "$mbedtls/library/aes.c" "$mbedtls/library/sha256.c" "$mbedtls/library/platform.c" \
    "$mbedtls/library/platform_util.c" "$mbedtls/library/error.c"

run_test fatfs_sync_test "${core_headers[@]}" -Ithird_party/fatfs \
    tests/fatfs_sync_test.c -pthread

run_test io_fd_test "${core_headers[@]}" -DIO_RESPONSE_TIMEOUT_MS=1000 \
    tests/io_fd_test.c "$dislocker/src/io.c" -pthread

run_test spindown_test tests/spindown_test.c

run_test smart_reader_test -Idaemon -DSMART_READER_TEST=1 -D_XOPEN_SOURCE=700 \
    tests/smart_reader_test.c daemon/smart_reader.c

printf '\nAll host native tests passed.\n'
