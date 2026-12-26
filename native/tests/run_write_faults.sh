#!/usr/bin/env bash
# Requires dosfstools and exfatprogs. Only freshly created regular files are formatted.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
tmp=$(mktemp -d "${TMPDIR:-/tmp}/bld-write-faults.XXXXXXXX")
trap 'rm -f -- "$tmp/ntfs" "$tmp/fat" "$tmp/image"; rmdir -- "$tmp"' EXIT
cc=${CC:-cc}
ntfs=third_party/libntfs-3g/include
fat=third_party/fatfs
"$cc" -std=c11 -O2 -I"$fat" tests/fatfs_image_fault_test.c "$fat/ffunicode.c" -o "$tmp/fat"
"$cc" -std=c11 -O2 -Idislocker/include -Ithird_party/mbedtls/include \
    -I"$ntfs" -I"$ntfs/ntfs-3g" -DHAVE_CONFIG_H -D_FILE_OFFSET_BITS=64 \
    -ffunction-sections -fdata-sections -Wl,--gc-sections -pthread \
    tests/ntfs_create_fault_test.c -o "$tmp/ntfs"

status=0
for fs in fat32 exfat; do
    cases=(control directory barrier)
    if [[ $fs == fat32 ]]; then cases+=(mirror fsinfo); else cases+=(vbr-read vbr-write); fi
    for fault in "${cases[@]}"; do
        truncate -s 128M "$tmp/image"
        if [[ $fs == fat32 ]]; then
            mkfs.fat -F 32 "$tmp/image" >/dev/null
        else
            mkfs.exfat "$tmp/image" >/dev/null
        fi
        "$tmp/fat" "$tmp/image" "$fs" "$fault" || status=1
        rm -- "$tmp/image"
    done
done
"$tmp/ntfs" || status=1
exit "$status"
