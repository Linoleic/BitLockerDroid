/* In-memory FVE decoding. No device access or ownership of caller buffers. */
#ifndef BLD_METADATA_PARSER_H
#define BLD_METADATA_PARSER_H

#include "dislocker/dislocker.h"

int fve_decode_header(const volume_header_t *vh, uint16_t *sector_size,
	uint64_t regions[3], int *needs_vista_block);
size_t fve_record_size(const bitlocker_information_t *info);
int fve_record_crc_valid(const uint8_t *record, size_t size,
	const bitlocker_validations_t *validation);
int fve_validate_record(const bitlocker_information_t *info, size_t size);

#endif
