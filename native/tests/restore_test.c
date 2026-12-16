/* Exercise the public v1 exporter and restorer against memory only. */
#define _GNU_SOURCE 1
#include "dislocker/dislocker_priv.h"
#include <assert.h>
#include <stdlib.h>
#include <string.h>

enum { HEADER = 171, REGION = 65536, ENTRY = 16, RECORD = 128 };
static uint8_t source[REGION * 4], target[sizeof(source)];
static unsigned writes, syncs, fail_write;
static int fail_sync;
static uint64_t capacity;
static dis_ctx_t ctx;

int dis_blk_read(dis_ctx_t *c, uint8_t *buf, off_t off, size_t n)
{
	if (c && c->offset > 0) {
		if ((uint64_t)c->offset > sizeof(source) || (uint64_t)off > sizeof(source) - c->offset ||
		    n > sizeof(source) - c->offset - off) return -1;
		memcpy(buf, source + c->offset + off, n);
		return (int)n;
	}
	if ((uint64_t)off > sizeof(source) || n > sizeof(source) - off) return -1;
	memcpy(buf, source + off, n);
	return (int)n;
}

uint64_t dis_blk_get_size(dis_ctx_t *unused)
{
	(void)unused;
	return capacity;
}

int dis_blk_write_raw(dis_ctx_t *unused, const uint8_t *buf, off_t off, size_t n)
{
	(void)unused;
	assert((uint64_t)off <= sizeof(target) && n <= sizeof(target) - off);
	if (++writes == fail_write) return (int)n - 1;
	memcpy(target + off, buf, n);
	return (int)n;
}

int dis_blk_sync(dis_ctx_t *unused)
{
	(void)unused;
	++syncs;
	return fail_sync ? -1 : 0;
}

static void put32(uint8_t *p, uint32_t v) { memcpy(p, &v, sizeof(v)); }
static void put64(uint8_t *p, uint64_t v) { memcpy(p, &v, sizeof(v)); }

static uint8_t *fixture(size_t *len, unsigned sector, unsigned copies, int vista)
{
	memset(source, 0, sizeof(source));
	volume_header_t *vh = (volume_header_t *)source;
	memcpy(vh->signature, BITLOCKER_SIGNATURE, 8);
	vh->sector_size = sector;
	if (vista) {
		vh->metadata_lcn = REGION / sector;
		vh->sectors_per_cluster = 1;
	}
	for (unsigned i = 0; i < copies; ++i) {
		uint8_t *data = source + (i + 1) * REGION;
		if (!vista) vh->information_off[i] = (i + 1) * REGION;
		bitlocker_information_t *info = (bitlocker_information_t *)data;
		memcpy(info->signature, BITLOCKER_SIGNATURE, 8);
		info->version = vista ? V_VISTA : V_SEVEN;
		info->size = vista ? RECORD : RECORD / 16;
		info->curr_state = METADATA_STATE_ENCRYPTED;
		info->encrypted_volume_size = sizeof(source);
		for (unsigned j = 0; j < copies; ++j)
			info->information_off[j] = (j + 1) * REGION;
		info->dataset.algorithm = AES_XTS_128;
		info->dataset.header_size = sizeof(info->dataset);
		info->dataset.size = info->dataset.copy_size = sizeof(info->dataset) + 16;
		put32(data + RECORD + 4, crc32_buf(data, RECORD));
	}
	dis_ctx_t exporter = {0};
	uint8_t *pkg = NULL;
	assert(dis_metadata_extract_package(&exporter, &pkg, len) == 0);
	dis_metadata_free(&exporter);
	return pkg;
}

static int restore(uint8_t *pkg, size_t len, uint64_t size)
{
	writes = syncs = 0;
	memset(target, 0, sizeof(target));
	return dis_metadata_restore_package(&ctx, pkg, len, size);
}

/* Re-sign the payload so malformed layouts reach the structural checks. */
static void reject(uint8_t *pkg, size_t len)
{
	sha256(pkg + HEADER, len - HEADER, pkg + HEADER - 32);
	int rc = restore(pkg, len, sizeof(target));
	if (!rc || writes || syncs)
		fprintf(stderr, "Expected rejection before I/O, rc=%d writes=%u syncs=%u\n", rc, writes, syncs);
	assert(rc && !writes && !syncs);
}

int main(void)
{
	size_t len;
	capacity = sizeof(target);
	uint8_t *pkg = fixture(&len, 512, 3, 0);
	assert(restore(pkg, len, 0) == 0 && writes == 4 && syncs == 1);
	assert(!memcmp(target, source, sizeof(source)));

	enum { VBR = HEADER + 4, COUNT = VBR + 512, FIRST = COUNT + 4,
		LAST = FIRST + 2 * (ENTRY + REGION) };
	assert(len == LAST + ENTRY + REGION);
	uint8_t *bad = malloc(len + 1);
	assert(bad);
#define RESET() memcpy(bad, pkg, len)
	RESET();
	reject(bad, len - 1);
	RESET();
	bad[19] ^= 1; /* volume GUID is not covered by the payload hash */
	reject(bad, len);
	RESET();
	put64(bad + 123, sizeof(target) - 512);
	reject(bad, len);
	RESET();
	memset(bad + FIRST, 0, ENTRY * 3);
	reject(bad, FIRST + ENTRY * 3);
	RESET();
	/* A failed read during export can leave an offset in an empty slot. */
	put32(bad + LAST + 8, 0);
	put32(bad + LAST + 12, 0);
	sha256(bad + HEADER, LAST + ENTRY - HEADER, bad + HEADER - 32);
	assert(!restore(bad, LAST + ENTRY, sizeof(target)) && writes == 3 && syncs == 1);
	RESET();
	reject(bad, LAST + ENTRY - 1);
	RESET();
	reject(bad, COUNT + 3);
	RESET();
	bad[len] = 0;
	reject(bad, len + 1);
	RESET();
	put32(bad + COUNT, 0);
	reject(bad, len);
	RESET();
	put32(bad + COUNT, 4);
	reject(bad, len);
	RESET();
	put32(bad + HEADER, 4096);
	reject(bad, len);
	RESET();
	bad[VBR + 3] ^= 1;
	reject(bad, len);
	RESET();
	put32(bad + LAST + 8, UINT32_MAX);
	reject(bad, len);
	RESET();
	bad[LAST + 12] ^= 1;
	reject(bad, len);
	RESET();
	bad[LAST + ENTRY + RECORD + 4] ^= 1;
	reject(bad, len);
	RESET();
	bad[LAST + ENTRY + 8] = 0xff;
	reject(bad, len);
	RESET();
	put64(bad + LAST, REGION);
	reject(bad, len);
	const uint64_t offsets[] = { 0, 1, 2 * REGION, 3 * REGION - 512,
		3 * REGION + 512, UINT64_MAX };
	for (unsigned i = 0; i < sizeof(offsets) / sizeof(offsets[0]); ++i) {
		RESET();
		put64(bad + LAST, offsets[i]);
		put64(bad + VBR + 0xb0 + 16, offsets[i]);
		reject(bad, len);
	}
	RESET();
	bad[len - 1] ^= 1;
	assert(restore(bad, len, sizeof(target)) == -4 && !writes);
	assert(restore(pkg, len, sizeof(target) - 1) == -101 && !writes);
	capacity = 0;
	assert(restore(pkg, len, 0) != 0 && !writes);
	capacity = sizeof(target);
	ctx.offset = 512;
	assert(restore(pkg, len, sizeof(target)) != 0 && !writes);
	capacity += ctx.offset;
	assert(!restore(pkg, len, sizeof(target)) && writes == 4);
	capacity = 0;
	ctx.offset = INT64_MAX - 511;
	assert(restore(pkg, len, sizeof(target)) != 0 && !writes);
	capacity = sizeof(target);
	ctx.offset = 0;
	ctx.sector_size = 4096;
	assert(restore(pkg, len, sizeof(target)) == -101 && !writes);
	ctx.sector_size = 0;
	fail_write = 2;
	assert(restore(pkg, len, sizeof(target)) == -102 && writes == 2);
	fail_write = 0;
	fail_sync = 1;
	assert(restore(pkg, len, sizeof(target)) == -102 && syncs == 1);
	fail_sync = 0;
	free(bad);
	free(pkg);
	for (unsigned sector = 512; sector <= 4096; sector *= 2) {
		for (unsigned copies = 1; copies <= 3; ++copies) {
			pkg = fixture(&len, sector, copies, 0);
			assert(!restore(pkg, len, sizeof(target)) && writes == copies + 1 && syncs == 1);
			assert(!memcmp(target, source, sizeof(target)));
			free(pkg);
		}
	}
	pkg = fixture(&len, 512, 3, 1);
	assert(!restore(pkg, len, sizeof(target)) && !memcmp(target, source, sizeof(target)));
	put64(pkg + VBR + 0x38, (UINT64_C(1) << 55) + REGION / 512);
	reject(pkg, len);
	free(pkg);

	/* The first Vista record is required even if the parser can fall back
	 * to a later copy. Other missing records remain exportable. */
	for (int damaged = 0; damaged < 3; ++damaged) {
		free(fixture(&len, 512, 3, 1));
		source[(damaged + 1) * REGION + RECORD + 4] ^= 1;
		dis_ctx_t exporter = {0};
		assert(dis_metadata_parse(&exporter) == 0);
		pkg = NULL;
		writes = syncs = 0;
		int rc = dis_metadata_extract_package(&exporter, &pkg, &len);
		assert(!writes && !syncs);
		if (damaged == 0) {
			assert(rc != 0 && !pkg && !len);
		} else {
			assert(!rc && pkg && !restore(pkg, len, sizeof(target)));
			assert(writes == 3 && syncs == 1);
		}
		dis_metadata_free(&exporter);
		free(pkg);
	}

	/* Non-zero partition offset extract + restore round-trip and 1-corrupt-of-3 tolerance. */
	memset(source, 0, sizeof(source));
	enum { PART_OFF = 512 }; /* Leave room for all three record headers. */
	volume_header_t *pvh = (volume_header_t *)(source + PART_OFF);
	memcpy(pvh->signature, BITLOCKER_SIGNATURE, 8);
	pvh->sector_size = 512;
	for (unsigned i = 0; i < 3; ++i) {
		uint64_t rel_off = (i + 1) * (uint64_t)REGION;
		uint8_t *data = source + PART_OFF + rel_off;
		pvh->information_off[i] = rel_off;
		bitlocker_information_t *info = (bitlocker_information_t *)data;
		memcpy(info->signature, BITLOCKER_SIGNATURE, 8);
		info->version = V_SEVEN;
		info->size = RECORD / 16;
		info->curr_state = METADATA_STATE_ENCRYPTED;
		info->encrypted_volume_size = sizeof(source) - PART_OFF;
		for (unsigned j = 0; j < 3; ++j)
			info->information_off[j] = (j + 1) * (uint64_t)REGION;
		info->dataset.algorithm = AES_XTS_128;
		info->dataset.header_size = sizeof(info->dataset);
		info->dataset.size = info->dataset.copy_size = sizeof(info->dataset) + 16;
		put32(data + RECORD + 4, crc32_buf(data, RECORD));
	}
	/* Corrupt copy 0 completely; healthy copies 1 and 2 must still export and restore cleanly. */
	source[PART_OFF + REGION + RECORD + 4] ^= 0xff;
	dis_ctx_t offset_exporter = {0};
	offset_exporter.offset = PART_OFF;
	capacity = sizeof(source);
	pkg = NULL;
	assert(dis_metadata_extract_package(&offset_exporter, &pkg, &len) == 0);
	dis_metadata_free(&offset_exporter);
	ctx.offset = PART_OFF;
	assert(restore(pkg, len, sizeof(source) - PART_OFF) == 0 && writes == 3 && syncs == 1);
	ctx.offset = 0;
	free(pkg);
	puts("Restore preflight, round trips and failure injection passed");
	return 0;
}
