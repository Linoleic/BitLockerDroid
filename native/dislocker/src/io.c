/* Volume policy above the absolute, exact-transfer device interface. */
#include "dislocker/dislocker_priv.h"
#include <limits.h>
#include <string.h>

#ifdef __ANDROID__
#include <android/log.h>
#define DLOG(...) __android_log_print(ANDROID_LOG_INFO, "BitLockerIO", __VA_ARGS__)
#else
#define DLOG(...) do { fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#endif

int dis_io_init(dis_ctx_t *ctx)
{
	if (!ctx || ctx->device) return -1;
	ctx->device = dis_device_open(ctx->device_path);
	return ctx->device ? 0 : -1;
}

void dis_io_destroy(dis_ctx_t *ctx)
{
	if (!ctx) return;
	dis_device_close(ctx->device);
	ctx->device = NULL;
}

static int valid_request(const dis_ctx_t *ctx, off_t offset, size_t len)
{
	return ctx && ctx->device && offset >= 0 && ctx->offset >= 0 &&
		len > 0 && len <= INT_MAX &&
		(uint64_t)ctx->offset + (uint64_t)offset <= INT64_MAX - (len - 1);
}

int dis_blk_read(dis_ctx_t *ctx, uint8_t *buf, off_t offset, size_t len)
{
	if (!buf || !valid_request(ctx, offset, len)) return -1;
	off_t absolute = ctx->offset + offset;
	int ret = dis_device_read(ctx->device, buf, absolute, len);
	if (ret >= 0) return ret;
	if (!dis_device_allows_salvage(ctx->device)) return -1;

	// Resilient fallback for bad sectors on larger reads
	if (len > 512) {
		size_t sec_sz = (ctx->sector_size > 0) ? ctx->sector_size : 512;
		size_t done = 0;
		int has_salvaged = 0;
		while (done < len) {
			size_t chunk = (len - done >= sec_sz) ? sec_sz : (len - done);
			int sr = dis_device_read(ctx->device, buf + done, absolute + done, chunk);
			if (sr >= 0) {
				has_salvaged = 1;
			} else {
				// Zero-fill damaged sector to prevent crash
				memset(buf + done, 0, chunk);
			}
			done += chunk;
		}
		if (has_salvaged) {
			DLOG("dis_blk_read: salvaged bad sectors with zero-fill at offset %lld len %zu",
				(long long)offset, len);
			return (int)len;
		}
	}

	return -1;
}

static int dis_blk_write_internal(dis_ctx_t *ctx, const uint8_t *buf, off_t offset, size_t len, int check_barrier)
{
	if (!buf || !valid_request(ctx, offset, len)) return -1;

	if (check_barrier) {
		/* Write barrier: protect BitLocker volume header (sectors 0..15) and metadata blocks */
		size_t header_bytes = 8192;
		if (ctx->information && ctx->information->nb_backup_sectors > 0 && ctx->sector_size > 0) {
			if ((size_t)ctx->information->nb_backup_sectors > SIZE_MAX / ctx->sector_size) {
				dis_set_error("Write barrier violation: invalid backup sector count");
				return -1;
			}
			header_bytes = (size_t)ctx->information->nb_backup_sectors * ctx->sector_size;
		}
		uint64_t write_start = (uint64_t)offset;
		uint64_t write_end = write_start + len;
		if (write_start < header_bytes) {
			dis_set_error("Write barrier violation: offset %lld is in protected BitLocker header area",
				(long long)offset);
			return -1;
		}
		if (ctx->information) {
			uint64_t block_len = ctx->metadata_size > 0x10000 ? ctx->metadata_size : 0x10000;
			for (int i = 0; i < 3; i++) {
				uint64_t info_off = ctx->information->information_off[i];
				if (info_off != 0) {
					uint64_t info_end = (info_off <= UINT64_MAX - block_len)
						? (info_off + block_len) : UINT64_MAX;
					if (write_start < info_end && write_end > info_off) {
						dis_set_error("Write barrier violation: offset %lld overlaps protected FVE metadata block %d",
							(long long)offset, i);
						return -1;
					}
				}
			}
		}
	}

	return dis_device_write(ctx->device, buf, ctx->offset + offset, len);
}

int dis_blk_write(dis_ctx_t *ctx, const uint8_t *buf, off_t offset, size_t len)
{
	return dis_blk_write_internal(ctx, buf, offset, len, 1);
}

int dis_blk_write_raw(dis_ctx_t *ctx, const uint8_t *buf, off_t offset, size_t len)
{
	return dis_blk_write_internal(ctx, buf, offset, len, 0);
}

uint64_t dis_blk_get_size(dis_ctx_t *ctx)
{
	return ctx ? dis_device_size(ctx->device) : 0;
}

int dis_blk_sync(dis_ctx_t *ctx)
{
	return ctx ? dis_device_sync(ctx->device) : -1;
}
