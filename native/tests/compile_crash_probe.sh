#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
nt=$2
extra=()
if [[ ${3:-} == --undo || ${3:-} == --metadata ]]; then
    extra=(tests/ntfs_prototype/undo.c -lz -Wl,--wrap=main,--wrap=dis_ntfs_write,--wrap=dis_write_encrypted)
    if [[ $3 == --metadata ]]; then
        extra+=(-DBLD_METADATA_ONLY -Wl,--wrap=ntfs_attr_pwrite,--wrap=dis_read_decrypted,--wrap=dis_blk_sync)
    fi
fi
mapfile -t sources < <(sed -n 's|^ *${NTFS3G_DIR}/\(src/[^ ]*\.c\)[[:space:]]*$|\1|p' third_party/CMakeLists.txt)
(( ${#sources[@]} > 0 ))
for i in "${!sources[@]}"; do sources[i]="$nt/${sources[i]}"; done
"${CC:-cc}" -std=gnu11 -O1 -D_FILE_OFFSET_BITS=64 -DHAVE_CONFIG_H -pthread \
    -Wno-address-of-packed-member -I"$nt/include" -I"$nt/include/ntfs-3g" \
    -Idislocker/include -Ithird_party/mbedtls/include -Ithird_party/fatfs \
    tests/crash_image{,_read}.c dislocker/src/{fatfs,ntfs3g}_device.c \
    third_party/fatfs/{ff,ffunicode}.c "${sources[@]}" "${extra[@]}" -o "$1"
