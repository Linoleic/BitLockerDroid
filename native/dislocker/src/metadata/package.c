/* FVE backup and restore I/O, split from metadata.c (GPL-2.0). */
#define _GNU_SOURCE 1
#include "dislocker/dislocker_priv.h"
#include "parser.h"

#include <stdlib.h>
#include <string.h>
#include <sys/time.h>

#pragma pack(push, 1)
typedef struct {
	char     magic[11];             /* "BLDFVEMETA\0" */
	uint32_t version;               /* 1 */
	uint32_t header_len;            /* sizeof(fve_meta_header_t) */
	char     volume_guid[36];       /* formatted GUID string */
	char     disk_label[64];        /* Disk label */
	uint32_t sector_size;           /* 512 or 4096 */
	uint64_t volume_size;           /* total volume bytes */
	uint64_t timestamp_ms;          /* milliseconds epoch */
	uint8_t  payload_sha256[32];    /* SHA-256 of all subsequent payload */
} fve_meta_header_t;

typedef struct {
	uint32_t vbr_size;
} fve_meta_vbr_hdr_t;

typedef struct {
	uint32_t region_count;          /* 3 */
} fve_meta_regions_hdr_t;

typedef struct {
	uint64_t offset;
	uint32_t length;
	uint32_t crc32;
} fve_meta_region_entry_t;
#pragma pack(pop)

static void format_guid(char out[36], const uint8_t guid_bytes[16])
{
	uint32_t d1 = (uint32_t)guid_bytes[0] | ((uint32_t)guid_bytes[1] << 8) | ((uint32_t)guid_bytes[2] << 16) | ((uint32_t)guid_bytes[3] << 24);
	uint16_t d2 = (uint16_t)guid_bytes[4] | ((uint16_t)guid_bytes[5] << 8);
	uint16_t d3 = (uint16_t)guid_bytes[6] | ((uint16_t)guid_bytes[7] << 8);
	char guid_str[64];
	snprintf(guid_str, sizeof(guid_str),
		"%08x-%04x-%04x-%02x%02x-%02x%02x%02x%02x%02x%02x",
		d1, d2, d3,
		guid_bytes[8], guid_bytes[9],
		guid_bytes[10], guid_bytes[11], guid_bytes[12], guid_bytes[13], guid_bytes[14], guid_bytes[15]);
	memcpy(out, guid_str, 36);
}

/* Borrow the immutable package for the duration of this call.
 * The executor only sees bounded slices and partition-relative offsets. */
typedef struct {
	uint64_t offset;
	const uint8_t *data;
	uint32_t length;
} restore_write_t;

typedef struct {
	restore_write_t writes[4]; /* VBR plus up to three metadata copies */
	unsigned count;
} restore_plan_t;

static int plan_restore(const uint8_t *pkg, size_t pkg_len, uint16_t sector_size,
	uint64_t target_size, restore_plan_t *plan);

int dis_metadata_extract_package(dis_ctx_t *ctx, uint8_t **out_pkg, size_t *out_pkg_len)
{
	if (!ctx || !out_pkg || !out_pkg_len) {
		dis_set_error("Invalid argument to dis_metadata_extract_package");
		return DIS_RET_ERROR_DISLOCKER_INVAL;
	}

	*out_pkg = NULL;
	*out_pkg_len = 0;
	if (!ctx->information) {
		int ret = dis_metadata_parse(ctx);
		if (ret != DIS_RET_SUCCESS) {
			dis_set_error("Cannot parse metadata for extraction: %s", dis_get_last_error());
			return ret;
		}
	}

	/* 1. Read Sector 0 (VBR) */
	size_t vbr_size = ctx->sector_size ? ctx->sector_size : 512;
	uint8_t *vbr_buf = malloc(vbr_size);
	if (!vbr_buf) {
		dis_set_error("Out of memory for VBR buffer");
		return DIS_RET_ERROR_ALLOC;
	}
	ssize_t nb = dis_blk_read(ctx, vbr_buf, 0, vbr_size);
	if (nb != (ssize_t)vbr_size) {
		dis_set_error("Failed to read Sector 0 VBR (%zd/%zu bytes)", nb, vbr_size);
		free(vbr_buf);
		return DIS_RET_ERROR_VOLUME_HEADER_READ;
	}

	/* 2. Read up to 3 FVE regions */
	uint8_t *region_bufs[3] = { NULL, NULL, NULL };
	uint32_t region_lens[3] = { 0, 0, 0 };
	uint32_t region_crcs[3] = { 0, 0, 0 };
	uint64_t region_offsets[3] = { 0, 0, 0 };

	int valid_regions = 0;

	for (int i = 0; i < 3; i++) {
		region_offsets[i] = ctx->regions[i];
		if (region_offsets[i] == 0 ||
		    region_offsets[i] > (uint64_t)INT64_MAX - sizeof(bitlocker_information_t))
			continue;

		bitlocker_information_t info;
		ssize_t r_nb = dis_blk_read(ctx, (uint8_t *)&info, (off_t)region_offsets[i], sizeof(info));
		if (r_nb != (ssize_t)sizeof(info))
			continue;

		size_t msize = fve_record_size(&info);
		if (msize <= sizeof(bitlocker_information_t) ||
		    msize > (size_t)INT64_MAX - sizeof(bitlocker_validations_t) ||
		    region_offsets[i] > (uint64_t)INT64_MAX - msize - sizeof(bitlocker_validations_t))
			continue;

		size_t total_reg_sz = (msize + sizeof(bitlocker_validations_t) > 0x10000) ?
			(msize + sizeof(bitlocker_validations_t)) : 0x10000;

		uint8_t *rbuf = malloc(total_reg_sz);
		if (!rbuf)
			continue;

		r_nb = dis_blk_read(ctx, rbuf, (off_t)region_offsets[i], total_reg_sz);
		if (r_nb < (ssize_t)(msize + sizeof(bitlocker_validations_t))) {
			r_nb = dis_blk_read(ctx, rbuf, (off_t)region_offsets[i], msize + sizeof(bitlocker_validations_t));
			if (r_nb != (ssize_t)(msize + sizeof(bitlocker_validations_t))) {
				free(rbuf);
				continue;
			}
			total_reg_sz = msize + sizeof(bitlocker_validations_t);
		} else {
			total_reg_sz = (size_t)r_nb;
		}

		if (fve_validate_record((const bitlocker_information_t *)rbuf, msize) != DIS_RET_SUCCESS ||
		    !fve_record_crc_valid(rbuf, msize, (const bitlocker_validations_t *)(rbuf + msize))) {
			free(rbuf);
			continue;
		}

		uint32_t crc = crc32_buf(rbuf, (uint32_t)msize);
		region_bufs[i] = rbuf;
		region_lens[i] = (uint32_t)total_reg_sz;
		region_crcs[i] = crc;
		valid_regions++;
	}

	if (valid_regions == 0) {
		dis_set_error("No valid FVE metadata regions found to extract");
		free(vbr_buf);
		return DIS_RET_ERROR_METADATA_CHECK;
	}

	/* 3. Compute total package length */
	size_t header_sz = sizeof(fve_meta_header_t);
	size_t vbr_section_sz = sizeof(fve_meta_vbr_hdr_t) + vbr_size;
	size_t regions_section_sz = sizeof(fve_meta_regions_hdr_t);
	for (int i = 0; i < 3; i++) {
		regions_section_sz += sizeof(fve_meta_region_entry_t) + region_lens[i];
	}
	size_t total_sz = header_sz + vbr_section_sz + regions_section_sz;

	uint8_t *pkg = calloc(1, total_sz);
	if (!pkg) {
		dis_set_error("Out of memory for package (size=%zu)", total_sz);
		free(vbr_buf);
		for (int i = 0; i < 3; i++) free(region_bufs[i]);
		return DIS_RET_ERROR_ALLOC;
	}

	/* Fill header */
	fve_meta_header_t *hdr = (fve_meta_header_t *)pkg;
	memcpy(hdr->magic, "BLDFVEMETA\0", 11);
	hdr->version = 1;
	hdr->header_len = (uint32_t)header_sz;

	format_guid(hdr->volume_guid, ctx->dataset ? ctx->dataset->guid : ctx->volume_header.guid);

	hdr->sector_size = ctx->sector_size ? ctx->sector_size : 512;
	hdr->volume_size = ctx->volume_size;
	if (hdr->volume_size == 0) {
		uint64_t dev_size = dis_blk_get_size(ctx);
		hdr->volume_size = (ctx->offset > 0 && dev_size > (uint64_t)ctx->offset)
			? (dev_size - (uint64_t)ctx->offset) : dev_size;
	}

	struct timeval tv;
	gettimeofday(&tv, NULL);
	hdr->timestamp_ms = (uint64_t)tv.tv_sec * 1000ULL + (uint64_t)(tv.tv_usec / 1000);

	/* Write VBR section */
	size_t cur = header_sz;
	fve_meta_vbr_hdr_t *vbr_hdr = (fve_meta_vbr_hdr_t *)(pkg + cur);
	vbr_hdr->vbr_size = (uint32_t)vbr_size;
	cur += sizeof(fve_meta_vbr_hdr_t);
	memcpy(pkg + cur, vbr_buf, vbr_size);
	cur += vbr_size;
	free(vbr_buf);

	/* Write Regions section */
	fve_meta_regions_hdr_t *regs_hdr = (fve_meta_regions_hdr_t *)(pkg + cur);
	regs_hdr->region_count = 3;
	cur += sizeof(fve_meta_regions_hdr_t);

	for (int i = 0; i < 3; i++) {
		fve_meta_region_entry_t *entry = (fve_meta_region_entry_t *)(pkg + cur);
		entry->offset = region_offsets[i];
		entry->length = region_lens[i];
		entry->crc32 = region_crcs[i];
		cur += sizeof(fve_meta_region_entry_t);
		if (region_lens[i] > 0 && region_bufs[i]) {
			memcpy(pkg + cur, region_bufs[i], region_lens[i]);
			cur += region_lens[i];
			free(region_bufs[i]);
		}
	}

	/* Compute SHA-256 of all payload data following the header */
	size_t payload_len = total_sz - header_sz;
	sha256(pkg + header_sz, payload_len, hdr->payload_sha256);

	/* Never publish an image our restore planner rejects. In particular,
	 * Vista requires the first copy to locate the two remaining regions. */
	restore_plan_t plan;
	int rc = plan_restore(pkg, total_sz, ctx->sector_size, hdr->volume_size, &plan);
	if (rc != DIS_RET_SUCCESS) {
		dis_secure_zero(pkg, total_sz);
		free(pkg);
		return rc;
	}

	*out_pkg = pkg;
	*out_pkg_len = total_sz;
	return DIS_RET_SUCCESS;
}

static int invalid_layout(const char *reason)
{
	dis_set_error("Invalid .fvemeta layout: %s", reason);
	return -3;
}

static int plan_restore(const uint8_t *pkg, size_t pkg_len, uint16_t sector_size,
	uint64_t target_size, restore_plan_t *plan)
{
	const fve_meta_header_t *hdr = (const fve_meta_header_t *)pkg;
	if (memcmp(hdr->magic, "BLDFVEMETA\0", 11) != 0 || hdr->version != 1) {
		dis_set_error("Invalid or unsupported .fvemeta format (magic or version mismatch)");
		return -2;
	}

	if (hdr->header_len != sizeof(fve_meta_header_t) || hdr->header_len >= pkg_len) {
		dis_set_error("Corrupted .fvemeta header length (%u)", hdr->header_len);
		return -3;
	}

	/* Check SHA-256 integrity of payload */
	size_t payload_len = pkg_len - hdr->header_len;
	uint8_t computed_sha[32];
	sha256(pkg + hdr->header_len, payload_len, computed_sha);
	if (memcmp(computed_sha, hdr->payload_sha256, 32) != 0) {
		dis_set_error("Integrity check failed: .fvemeta payload SHA-256 mismatch");
		return -4;
	}

	/* Safety Guard: Check sector size */
	if (hdr->sector_size != 512 && hdr->sector_size != 1024 &&
	    hdr->sector_size != 2048 && hdr->sector_size != 4096) {
		dis_set_error("Safety violation: invalid backup sector size (%u)", hdr->sector_size);
		return -101;
	}
	if (sector_size != 0 && sector_size != hdr->sector_size) {
		dis_set_error("Safety violation: target sector size (%u) does not match backup (%u)",
			sector_size, hdr->sector_size);
		return -101;
	}

	if (!hdr->volume_size || target_size < hdr->volume_size ||
	    target_size - hdr->volume_size > 32ULL * 1024 * 1024) {
		dis_set_error("Target partition size (%llu) incompatible with backup volume (%llu)",
			(unsigned long long)target_size, (unsigned long long)hdr->volume_size);
		return DIS_RET_ERROR_RESTORE_SIZE_MISMATCH;
	}

	size_t cur = hdr->header_len;
	if (pkg_len - cur < sizeof(fve_meta_vbr_hdr_t))
		return invalid_layout("missing VBR length");
	const fve_meta_vbr_hdr_t *vbr = (const fve_meta_vbr_hdr_t *)(pkg + cur);
	cur += sizeof(*vbr);
	if (vbr->vbr_size != hdr->sector_size || vbr->vbr_size > pkg_len - cur ||
	    vbr->vbr_size > target_size)
		return invalid_layout("invalid VBR size");

	uint64_t regions[3] = {0};
	uint16_t logical_sector;
	int vista;
	if (fve_decode_header((const volume_header_t *)(pkg + cur), &logical_sector,
			regions, &vista) != DIS_RET_SUCCESS || logical_sector != hdr->sector_size)
		return invalid_layout("inconsistent volume header");
	plan->writes[0] = (restore_write_t){ 0, pkg + cur, vbr->vbr_size };
	plan->count = 1;
	cur += vbr->vbr_size;

	if (pkg_len - cur < sizeof(fve_meta_regions_hdr_t))
		return invalid_layout("missing region count");
	const fve_meta_regions_hdr_t *entries = (const fve_meta_regions_hdr_t *)(pkg + cur);
	cur += sizeof(*entries);
	if (!entries->region_count || entries->region_count > 3)
		return invalid_layout("invalid region count");

	for (uint32_t i = 0; i < entries->region_count; ++i) {
		if (pkg_len - cur < sizeof(fve_meta_region_entry_t))
			return invalid_layout("truncated region entry");
		const fve_meta_region_entry_t *entry = (const fve_meta_region_entry_t *)(pkg + cur);
		cur += sizeof(*entry);
		uint64_t off = entry->offset;
		uint32_t len = entry->length;
		/* The exporter retains empty slots for unavailable copies. */
		if (!len) {
			if (entry->crc32 || (vista && i == 0))
				return invalid_layout("invalid empty region");
			continue;
		}
		if (len > 1024U * 1024U || len > pkg_len - cur ||
		    len < sizeof(bitlocker_information_t) + sizeof(bitlocker_validations_t))
			return invalid_layout("invalid region length");
		if (off != regions[i] || off % logical_sector || off > target_size ||
		    len > target_size - off)
			return invalid_layout("invalid region offset or extent");
		for (unsigned j = 0; j < plan->count; ++j) {
			const restore_write_t *prev = &plan->writes[j];
			if (off < prev->offset + prev->length && prev->offset < off + len)
				return invalid_layout("overlapping writes");
		}

		const bitlocker_information_t *info = (const bitlocker_information_t *)(pkg + cur);
		size_t size = fve_record_size(info);
		if (size > len - sizeof(bitlocker_validations_t) ||
		    fve_validate_record(info, size) != DIS_RET_SUCCESS)
			return invalid_layout("invalid metadata record");
		/* The v1 hash covers only the payload. Cross-check the header
		 * against each validated copy rather than trusting its identity. */
		char guid[36];
		format_guid(guid, info->dataset.guid);
		if (memcmp(guid, hdr->volume_guid, sizeof(guid)) ||
		    (info->encrypted_volume_size && info->encrypted_volume_size != hdr->volume_size))
			return invalid_layout("metadata does not match backup volume");
		/* Export reads up to 64 KiB, or the record and its validation
		 * when larger. Do not allow extra padding to overwrite user data. */
		if (len > 0x10000 && len != size + sizeof(bitlocker_validations_t))
			return invalid_layout("excess region padding");
		const bitlocker_validations_t *check =
			(const bitlocker_validations_t *)(pkg + cur + size);
		if (check->crc32 != entry->crc32 || !fve_record_crc_valid(pkg + cur, size, check)) {
			dis_set_error("Invalid .fvemeta CRC for region %u", i);
			return -4;
		}
		if (vista && i == 0) {
			regions[1] = info->information_off[1];
			regions[2] = info->information_off[2];
		}
		plan->writes[plan->count++] = (restore_write_t){ off, pkg + cur, len };
		cur += len;
	}
	if (cur != pkg_len || plan->count == 1)
		return invalid_layout("trailing data or no usable metadata");
	return DIS_RET_SUCCESS;
}

int dis_metadata_restore_package(dis_ctx_t *ctx, const uint8_t *pkg, size_t pkg_len,
	uint64_t target_partition_size)
{
	if (!ctx || !pkg || pkg_len < sizeof(fve_meta_header_t)) {
		dis_set_error("Invalid package or parameter");
		return -1;
	}

	/* dis_blk_write_raw adds ctx->offset. Bound both the relative range
	 * and the final signed device offset before converting to off_t. */
	uint64_t device_size = dis_blk_get_size(ctx);
	uint64_t base = (uint64_t)ctx->offset;
	uint64_t target = target_partition_size ? target_partition_size : ctx->volume_size;
	if (!target && device_size > base)
		target = device_size - base;
	if (ctx->offset < 0 || !target || target > INT64_MAX - base ||
	    (device_size && (base >= device_size || target > device_size - base))) {
		dis_set_error("Unknown or invalid target partition bounds");
		return DIS_RET_ERROR_RESTORE_SIZE_MISMATCH;
	}

	restore_plan_t plan;
	int rc = plan_restore(pkg, pkg_len, ctx->sector_size, target, &plan);
	if (rc != DIS_RET_SUCCESS)
		return rc;

	for (unsigned i = 0; i < plan.count; ++i) {
		const restore_write_t *write = &plan.writes[i];
		int n = dis_blk_write_raw(ctx, write->data, (off_t)write->offset, write->length);
		if (n != (int)write->length) {
			dis_set_error("Restore write at %llu failed (%d/%u bytes)",
				(unsigned long long)write->offset, n, write->length);
			return DIS_RET_ERROR_RESTORE_IO;
		}
	}
	if (dis_blk_sync(ctx) != 0) {
		dis_set_error("Failed to synchronize restored metadata");
		return DIS_RET_ERROR_RESTORE_IO;
	}
	return DIS_RET_SUCCESS;
}
