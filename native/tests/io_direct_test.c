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
	dis_io_destroy(&ctx);
	dis_io_destroy(&ctx);
	assert(dis_blk_read(&ctx, actual, 0, sizeof(actual)) < 0);
	assert(dis_blk_write_raw(&ctx, buf, 0, sizeof(buf)) < 0);
	assert(dis_blk_sync(&ctx) < 0 && dis_blk_get_size(&ctx) == 0);
	close(fd);
	puts("Direct image offset, barrier and sync tests passed");
	return 0;
}
