#!/bin/bash
set -euo pipefail

if (( $# > 1 )); then
    printf 'usage: %s [output-directory]\n' "$0" >&2
    exit 2
fi

output_dir=${1:-/tmp}
mkdir -p -- "$output_dir"
output_dir="$(cd -- "$output_dir" && pwd)"
script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
cd -- "$script_dir/.."

mb=third_party/mbedtls
dl=dislocker
sources=(
    tests/host_read.c
    "$dl/src/dislocker.c" "$dl/src/metadata/metadata.c"
    "$dl/src/metadata/parser.c" "$dl/src/metadata/package.c"
    "$dl/src/encryption/aes_xts.c" "$dl/src/encryption/vmkey.c"
    "$dl/src/access/access.c" "$dl/src/crypto/crypto_mbedtls.c"
    "$mb/library/aes.c" "$mb/library/sha256.c" "$mb/library/platform.c"
    "$mb/library/platform_util.c" "$mb/library/error.c"
)

for tool in verify_disk verify_encrypt; do
    "${CC:-cc}" -O2 -D_FILE_OFFSET_BITS=64 -pthread \
        -I"$dl/include" -I"$mb/include" \
        "tests/$tool.c" "${sources[@]}" -o "$output_dir/$tool"
done

"${CC:-cc}" -O2 -D_FILE_OFFSET_BITS=64 -I"$dl/include" \
    tests/verify_disk_test.c -o "$output_dir/verify_disk_test"
"$output_dir/verify_disk_test"

printf 'BUILD OK (%s/verify_disk and %s/verify_encrypt)\n' "$output_dir" "$output_dir"

