/* Exercise the production direct backend against a disposable image. */
#define _GNU_SOURCE 1
#include "dislocker/dislocker_priv.h"
#include <assert.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

void dis_set_error(const char *fmt, ...) { (void)fmt; }

int main(void)
{
	dis_ctx_t ctx = {0};
#ifdef __ANDROID__
	strcpy(ctx.device_path, "/data/local/tmp/bld-image-XXXXXX");
#else
	strcpy(ctx.device_path, "/tmp/bld-image-XXXXXX");
#endif
	int fd = mkstemp(ctx.device_path);
	assert(fd >= 0 && ftruncate(fd, 16384) == 0);
	ctx.offset = 512;
	ctx.sector_size = 512;
	assert(dis_io_init(&ctx) == 0);
	assert(unlink(ctx.device_path) == 0);
	assert(dis_io_init(&ctx) < 0);
	assert(dis_blk_get_size(&ctx) == 16384);
	uint8_t buf[512], actual[512];
	memset(buf, 0x5a, sizeof(buf));
	assert(dis_blk_write(&ctx, buf, 0, sizeof(buf)) < 0);
	assert(dis_blk_write_raw(&ctx, buf, 0, sizeof(buf)) == 512);
	assert(dis_blk_write(&ctx, buf, 8192, sizeof(buf)) == 512);
	assert(dis_blk_sync(&ctx) == 0);
	assert(pread(fd, actual, sizeof(actual), 8704) == 512);
	assert(!memcmp(actual, buf, sizeof(buf)));
	assert(dis_blk_read(&ctx, actual, 0, sizeof(actual)) == 512);
	assert(!memcmp(actual, buf, sizeof(buf)));
	assert(dis_blk_read(&ctx, actual, 16384, sizeof(actual)) < 0);
	assert(dis_blk_read(&ctx, actual, INT64_MAX, sizeof(actual)) < 0);

	/* Partition offset >= 8192 and straddling metadata write barriers. */
	dis_io_destroy(&ctx);
	assert(ftruncate(fd, 131072) == 0);
	ctx.offset = 16384;
	ctx.sector_size = 512;
	bitlocker_information_t fake_info = {0};
	fake_info.information_off[0] = 32768;
	ctx.information = &fake_info;
	ctx.metadata_size = 65536;
	dis_ctx_t ctx2 = {0};
#ifdef __ANDROID__
	strcpy(ctx2.device_path, "/data/local/tmp/bld-image2-XXXXXX");
#else
	strcpy(ctx2.device_path, "/tmp/bld-image2-XXXXXX");
#endif
	int fd3 = mkstemp(ctx2.device_path);
	assert(fd3 >= 0 && ftruncate(fd3, 131072) == 0);
	ctx2.offset = 16384;
	ctx2.sector_size = 512;
	ctx2.information = &fake_info;
	ctx2.metadata_size = 65536;
	assert(dis_io_init(&ctx2) == 0);
	assert(unlink(ctx2.device_path) == 0);
	assert(dis_blk_write(&ctx2, buf, 0, sizeof(buf)) < 0);
	uint8_t straddle[1024];
	memset(straddle, 0x33, sizeof(straddle));
	assert(dis_blk_write(&ctx2, straddle, 32768 - 512, sizeof(straddle)) < 0);
	assert(dis_blk_write(&ctx2, buf, 8192, sizeof(buf)) == 512);
	dis_io_destroy(&ctx2);
	close(fd3);

	dis_io_destroy(&ctx);
	dis_io_destroy(&ctx);
	assert(dis_blk_read(&ctx, actual, 0, sizeof(actual)) < 0);
	assert(dis_blk_write_raw(&ctx, buf, 0, sizeof(buf)) < 0);
	assert(dis_blk_sync(&ctx) < 0 && dis_blk_get_size(&ctx) == 0);
	close(fd);
	puts("Direct image offset, barrier and sync tests passed");
	return 0;
}
