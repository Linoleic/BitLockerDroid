#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
tmp=$(mktemp -d)
trap 'rm -f -- "$tmp/probe"; rmdir -- "$tmp"' EXIT
nt=third_party/libntfs-3g
mapfile -t sources < <(sed -n 's|^ *${NTFS3G_DIR}/\(src/[^ ]*\.c\)[[:space:]]*$|\1|p' third_party/CMakeLists.txt)
(( ${#sources[@]} > 0 ))
"${CC:-cc}" -std=gnu11 -O1 -D_FILE_OFFSET_BITS=64 -DHAVE_CONFIG_H -pthread \
    -Wno-address-of-packed-member -I"$nt/include" -I"$nt/include/ntfs-3g" \
    -Idislocker/include -Ithird_party/mbedtls/include -Ithird_party/fatfs \
    tests/crash_image{,_read}.c dislocker/src/{fatfs,ntfs3g}_device.c \
    third_party/fatfs/{ff,ffunicode}.c "${sources[@]/#/$nt/}" -o "$tmp/probe"
python3 -B tests/crash_images.py "$tmp/probe" "$@"
