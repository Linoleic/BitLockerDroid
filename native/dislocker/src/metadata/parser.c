/* In-memory BitLocker parsing, derived from dislocker v0.7.3
 * (src/metadata/metadata.c), GPL-2.0. */
#include "parser.h"
#include "dislocker/crypto.h"
#include <string.h>

#ifdef BLD_FVE_SHADOW
#include "fve_abi.h"
#ifdef BLD_FVE_STRICT
#include <stdlib.h>
#include <stdio.h>
static void compare(const char *stage, int match)
{
	if (!match) { fprintf(stderr, "FVE mismatch: %s\n", stage); abort(); }
}
#else
#include <android/log.h>
static void compare(const char *stage, int match)
{
	/* No device paths, identifiers or record contents. C remains authoritative. */
	__android_log_print(match ? ANDROID_LOG_INFO : ANDROID_LOG_ERROR,
		"FveShadow", "%s %s", stage, match ? "match" : "mismatch");
}
#endif
#endif

static int decode_header(const volume_header_t *vh, uint16_t *sector_size,
	uint64_t regions[3], int *needs_vista_block)
{
	/* Windows 10 1903+ exFAT may leave the logical sector size unset. */
	*sector_size = vh->sector_size ? vh->sector_size : 512;
	if (*sector_size != 512 && *sector_size != 1024 &&
	    *sector_size != 2048 && *sector_size != 4096)
		return DIS_RET_ERROR_VOLUME_HEADER_CHECK;

	*needs_vista_block = 0;
	if (!memcmp(vh->signature, BITLOCKER_TO_GO_SIGNATURE, sizeof(vh->signature))) {
		memcpy(regions, vh->bltg_header, sizeof(vh->bltg_header));
	} else if (memcmp(vh->signature, BITLOCKER_SIGNATURE, sizeof(vh->signature))) {
		return DIS_RET_ERROR_VOLUME_HEADER_CHECK;
	} else if (vh->information_off[0] && vh->information_off[0] != UINT64_MAX) {
		memcpy(regions, vh->information_off, sizeof(vh->information_off));
	} else {
		/* Vista stores the remaining offsets in the first information block. */
		uint64_t cluster_size = (uint64_t)vh->sectors_per_cluster * *sector_size;
		if (!cluster_size || !vh->metadata_lcn || vh->metadata_lcn > INT64_MAX / cluster_size)
			return DIS_RET_ERROR_METADATA_OFFSET;
		regions[0] = vh->metadata_lcn * cluster_size;
		*needs_vista_block = 1;
	}
	return DIS_RET_SUCCESS;
}

int fve_decode_header(const volume_header_t *vh, uint16_t *sector_size,
	uint64_t regions[3], int *needs_vista_block)
{
	int rc = decode_header(vh, sector_size, regions, needs_vista_block);
#ifdef BLD_FVE_SHADOW
	bld_fve_header_v1 h;
	int other = bld_fve_decode_v1((const uint8_t *)vh, sizeof(*vh), &h);
	compare("header", other == rc && (rc != DIS_RET_SUCCESS ||
		(h.sector_size == *sector_size && h.needs_vista == *needs_vista_block &&
		 !memcmp(h.regions, regions, *needs_vista_block ? sizeof(uint64_t) : sizeof(h.regions)))));
#endif
	return rc;
}

size_t fve_record_size(const bitlocker_information_t *info)
{
	size_t size = info->version == V_SEVEN ? (size_t)info->size << 4 : info->size;
#ifdef BLD_FVE_SHADOW
	compare("size", size == bld_fve_size_v1((const uint8_t *)info, sizeof(*info)));
#endif
	return size;
}

int fve_record_crc_valid(const uint8_t *record, size_t size,
	const bitlocker_validations_t *validation)
{
	int valid = size <= UINT32_MAX && crc32_buf(record, (uint32_t)size) == validation->crc32;
#ifdef BLD_FVE_SHADOW
	compare("crc", valid == bld_fve_crc_v1(record, size, validation->crc32));
#endif
	return valid;
}

static int validate_record(const bitlocker_information_t *info, size_t size)
{
	if (size <= sizeof(*info) || fve_record_size(info) != size ||
	    memcmp(info->signature, BITLOCKER_SIGNATURE, sizeof(info->signature)))
		return DIS_RET_ERROR_METADATA_CHECK;
	if (info->version != V_VISTA && info->version != V_SEVEN)
		return DIS_RET_ERROR_METADATA_VERSION_UNSUPPORTED;
	if (info->curr_state != METADATA_STATE_ENCRYPTED)
		return DIS_RET_ERROR_VOLUME_STATE_NOT_SAFE;

	const bitlocker_dataset_t *ds = &info->dataset;
	if (ds->header_size < sizeof(*ds) || ds->size < ds->header_size ||
	    ds->size > ds->copy_size ||
	    ds->size > size - offsetof(bitlocker_information_t, dataset) ||
	    ds->size - ds->header_size < sizeof(datum_header_safe_t))
		return DIS_RET_ERROR_DATASET_CHECK;

	/* Diffuser IDs are recognized here and rejected during cipher init. */
	switch (ds->algorithm) {
	case AES_XTS_128:
	case AES_XTS_256:
	case AES_128_NO_DIFFUSER:
	case AES_256_NO_DIFFUSER:
	case AES_128_DIFFUSER:
	case AES_256_DIFFUSER:
		return DIS_RET_SUCCESS;
	default:
		return DIS_RET_ERROR_CRYPTO_ALGORITHM_UNSUPPORTED;
	}
}

int fve_validate_record(const bitlocker_information_t *info, size_t size)
{
	int rc = validate_record(info, size);
#ifdef BLD_FVE_SHADOW
	bld_fve_record_v1 m;
	int other = bld_fve_validate_v1((const uint8_t *)info, size, &m);
	compare("record", other == rc && (rc != DIS_RET_SUCCESS ||
		(m.volume_size == info->encrypted_volume_size && m.metadata_size == size &&
		 m.next_counter == info->dataset.next_counter && m.version == info->version &&
		 m.algorithm == info->dataset.algorithm)));
#endif
	return rc;
}
