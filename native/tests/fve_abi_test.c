/* Direct ABI checks complement the full C/Rust fixture comparison. */
#include "fve_abi.h"
#include <assert.h>
#include <string.h>
#include <stdio.h>

int main(void)
{
    uint8_t data[513] = {0};
    uint8_t *raw = data + 1; /* Unaligned input is valid. */
    bld_fve_header_v1 h = { .sector_size = 777 };
    bld_fve_record_v1 m = { .algorithm = 777 };
    assert(bld_fve_decode_v1(NULL, 512, &h) == -1);
    assert(bld_fve_decode_v1(raw, 512, NULL) == -1);
    assert(bld_fve_decode_v1(raw, 511, &h) == -11 && h.sector_size == 777);
    assert(bld_fve_validate_v1(raw, 112, &m) == -21 && m.algorithm == 777);
    assert(bld_fve_validate_v1(NULL, 0, &m) == -1);
    assert(bld_fve_size_v1(raw, 11) == 0);
    assert(bld_fve_crc_v1((const uint8_t *)"123456789", 9, 0xcbf43926) == 1);
    assert(bld_fve_crc_v1(NULL, 1, 0) == -1);
    memcpy(raw + 3, "-FVE-FS-", 8);
    raw[0xb0] = 1;
    assert(bld_fve_decode_v1(raw, 512, &h) == 0);
    assert(h.sector_size == 512 && h.regions[0] == 1 && !h.needs_vista);
    puts("FVE ABI checks passed");
    return 0;
}
