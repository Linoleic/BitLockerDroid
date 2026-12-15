/*
 * metadata.c -- BitLocker volume header + metadata parsing.
 *
 * Ported from dislocker v0.7.3 (src/metadata/metadata.c), GPL-2.0.
 * Device I/O, copy selection and lifetime of the selected record.
 */
#define _GNU_SOURCE 1
#include "dislocker/dislocker_priv.h"
#include "parser.h"

#include <stdlib.h>
#include <string.h>

static int get_metadata(dis_ctx_t *ctx, off_t source, uint8_t **metadata_out, size_t *size_out)
{
	bitlocker_information_t information;

	ssize_t nb = dis_blk_read(ctx, (uint8_t *)&information, source, sizeof(information));
	if (nb != (ssize_t)sizeof(information)) {
		dis_set_error("Cannot read metadata header at %lld", (long long)source);
		return FALSE;
	}

	/* A damaged signature invalidates this copy, not the remaining copies. */
	if (memcmp(information.signature, BITLOCKER_SIGNATURE, sizeof(information.signature)) != 0)
		return FALSE;

	size_t size = fve_record_size(&information);
	if (size <= sizeof(bitlocker_information_t)) {
		dis_set_error("Metadata size (%zu) too small", size);
		return FALSE;
	}

	uint8_t *metadata = malloc(size);
	if (!metadata) {
		dis_set_error("Out of memory for metadata");
		return FALSE;
	}

	memcpy(metadata, &information, sizeof(information));

	size_t rest = size - sizeof(information);
	ssize_t nb2 = dis_blk_read(ctx, metadata + sizeof(information), source + sizeof(information), rest);
	if (nb2 != (ssize_t)rest) {
		dis_set_error("Cannot read full metadata at %lld (%zd/%zu)", (long long)source, nb2, rest);
		free(metadata);
		return FALSE;
	}

	*metadata_out = metadata;
	*size_out = size;
	return TRUE;
}

/* Try each metadata region; validate with CRC-32 stored right after the block. */
static int get_metadata_lazy_checked(dis_ctx_t *ctx, uint8_t **metadata_out, size_t *size_out)
{
	for (int i = 0; i < 3; i++) {
		if (ctx->regions[i] == 0 ||
		    ctx->regions[i] > (uint64_t)INT64_MAX - sizeof(bitlocker_information_t)) {
			continue;
		}
		uint8_t *metadata = NULL;
		size_t size = 0;
		if (!get_metadata(ctx, (off_t)ctx->regions[i], &metadata, &size)) {
			continue;
		}

		if (size > (uint64_t)INT64_MAX - ctx->regions[i] - sizeof(bitlocker_validations_t)) {
			free(metadata);
			continue;
		}
		bitlocker_validations_t validations;
		memset(&validations, 0, sizeof(validations));
		ssize_t nb = dis_blk_read(ctx, (uint8_t *)&validations,
			(off_t)(ctx->regions[i] + size), sizeof(validations));
		if (nb != (ssize_t)sizeof(validations)) {
			free(metadata);
			continue;
		}

		if (fve_record_crc_valid(metadata, size, &validations)) {
			*metadata_out = metadata;
			*size_out = size;
			return TRUE;
		}

		free(metadata);
	}

	dis_set_error("No valid metadata block found (CRC mismatch on all copies)");
	return FALSE;
}

int dis_metadata_read_header(dis_ctx_t *ctx)
{
	volume_header_t *vh = &ctx->volume_header;
	int nb = dis_blk_read(ctx, (uint8_t *)vh, 0, sizeof(*vh));
	if (nb != sizeof(*vh)) {
		dis_set_error("Cannot read volume header (%d bytes read)", nb);
		return DIS_RET_ERROR_VOLUME_HEADER_READ;
	}

	int vista;
	int rc = fve_decode_header(vh, &ctx->sector_size, ctx->regions, &vista);
	if (rc != DIS_RET_SUCCESS) {
		dis_set_error("Invalid BitLocker header (signature %.8s, sector size %u, region status %d)",
			vh->signature, vh->sector_size, rc);
		return rc;
	}
	vh->sector_size = ctx->sector_size;
	if (vista) {
		if (ctx->regions[0] > (uint64_t)INT64_MAX - sizeof(bitlocker_information_t)) {
			dis_set_error("Invalid Vista metadata region offset");
			return DIS_RET_ERROR_METADATA_OFFSET;
		}
		bitlocker_information_t info;
		if (dis_blk_read(ctx, (uint8_t *)&info, (off_t)ctx->regions[0],
				sizeof(info)) != sizeof(info)) {
			dis_set_error("Cannot read first Vista metadata block");
			return DIS_RET_ERROR_METADATA_OFFSET;
		}
		ctx->regions[1] = info.information_off[1];
		ctx->regions[2] = info.information_off[2];
	}
	return DIS_RET_SUCCESS;
}

int dis_metadata_parse(dis_ctx_t *ctx)
{
	int result = dis_metadata_read_header(ctx);
	if (result != DIS_RET_SUCCESS)
		return result;

	/* 3. read + validate metadata */
	uint8_t *metadata = NULL;
	size_t metadata_size = 0;
	if (!get_metadata_lazy_checked(ctx, &metadata, &metadata_size)) {
		return DIS_RET_ERROR_METADATA_CHECK;
	}

	bitlocker_information_t *info = (bitlocker_information_t *)metadata;
	result = fve_validate_record(info, metadata_size);
	if (result != DIS_RET_SUCCESS) {
		switch (result) {
		case DIS_RET_ERROR_METADATA_VERSION_UNSUPPORTED:
			dis_set_error("Unsupported BitLocker metadata version %u", info->version);
			break;
		case DIS_RET_ERROR_VOLUME_STATE_NOT_SAFE:
			dis_set_error("Volume state %u is not safely encrypted (cannot open)", info->curr_state);
			break;
		case DIS_RET_ERROR_DATASET_CHECK:
			dis_set_error("Invalid BitLocker dataset (size=%u copy=%u header=%u)",
				info->dataset.size, info->dataset.copy_size, info->dataset.header_size);
			break;
		case DIS_RET_ERROR_CRYPTO_ALGORITHM_UNSUPPORTED:
			dis_set_error("Unsupported disk cipher 0x%04x", info->dataset.algorithm);
			break;
		default:
			dis_set_error("Invalid BitLocker metadata record");
		}
		dis_secure_zero(metadata, metadata_size);
		free(metadata);
		return result;
	}

	ctx->information = info;
	ctx->metadata = metadata;
	ctx->metadata_size = metadata_size;
	ctx->volume_state = info->curr_state;
	ctx->dataset = &info->dataset;
	ctx->algorithm = ctx->dataset->algorithm;
	ctx->volume_size = info->encrypted_volume_size;
	return DIS_RET_SUCCESS;
}

void dis_metadata_free(dis_ctx_t *ctx)
{
	if (ctx->metadata) {
		/* wipe: contains key material / secrets */
		dis_secure_zero(ctx->metadata, ctx->metadata_size);
		free(ctx->metadata);
	}
	ctx->metadata = NULL;
	ctx->information = NULL;
	ctx->dataset = NULL;
}
