#ifndef BLD_FVE_ABI_H
#define BLD_FVE_ABI_H

#include <stdint.h>
#include <stddef.h>

/* V1 borrows immutable input for one call. Output is caller-owned, aligned,
 * disjoint from input and written only on success. No packed C types cross
 * this boundary. Status codes match DIS_RET_*, -1 means invalid arguments. */
typedef struct {
    uint64_t regions[3];
    uint16_t sector_size, needs_vista;
    uint32_t reserved;
} bld_fve_header_v1;

typedef struct {
    uint64_t volume_size;
    uint32_t metadata_size, next_counter;
    uint16_t version, algorithm;
    uint32_t reserved;
} bld_fve_record_v1;

_Static_assert(sizeof(bld_fve_header_v1) == 32, "header ABI");
_Static_assert(sizeof(bld_fve_record_v1) == 24, "record ABI");

int32_t bld_fve_decode_v1(const uint8_t *, size_t, bld_fve_header_v1 *);
int32_t bld_fve_validate_v1(const uint8_t *, size_t, bld_fve_record_v1 *);
/* Size returns zero for a short prefix. CRC returns 1 for match, 0 otherwise. */
uint32_t bld_fve_size_v1(const uint8_t *, size_t);
int32_t bld_fve_crc_v1(const uint8_t *, size_t, uint32_t expected);
#endif
