/* Synthetic volume images only. The production parser and CRC are linked
 * unchanged. Memory reads replace the block device, including short reads. */
#define _GNU_SOURCE 1
#include "dislocker/dislocker_priv.h"
#include <inttypes.h>
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static const uint8_t *image;
static size_t image_size;

#ifdef RUST_METADATA
extern int rust_check_metadata(const uint8_t *, size_t, size_t, unsigned);
#else
int dis_blk_read(dis_ctx_t *ctx, uint8_t *buf, off_t offset, size_t len)
{
    (void)ctx;
    if (offset < 0 || len > INT_MAX) return -1;
    if ((uint64_t)offset >= image_size) return 0;
    size_t remaining = image_size - (size_t)offset;
    if (len > remaining) len = remaining;
    memcpy(buf, image + offset, len);
    return (int)len;
}

#endif

#ifndef METADATA_BENCH
static const char *result_name(int result)
{
#define RESULT(code) case code: return #code
    switch (result) {
        RESULT(DIS_RET_SUCCESS);
        RESULT(DIS_RET_ERROR_VOLUME_HEADER_READ);
        RESULT(DIS_RET_ERROR_VOLUME_HEADER_CHECK);
        RESULT(DIS_RET_ERROR_METADATA_OFFSET);
        RESULT(DIS_RET_ERROR_METADATA_CHECK);
        RESULT(DIS_RET_ERROR_METADATA_VERSION_UNSUPPORTED);
        RESULT(DIS_RET_ERROR_VOLUME_STATE_NOT_SAFE);
        RESULT(DIS_RET_ERROR_DATASET_CHECK);
        RESULT(DIS_RET_ERROR_CRYPTO_ALGORITHM_UNSUPPORTED);
        default: return "unexpected";
    }
#undef RESULT
}

int main(int argc, char **argv)
{
    if (argc != 2) return 2;
    FILE *file = fopen(argv[1], "rb");
    if (!file) return 2;
    /* Bound the test adapter independently of values in the image. */
    static uint8_t data[4 * 1024 * 1024];
    image_size = fread(data, 1, sizeof(data), file);
    int bad = fgetc(file) != EOF || ferror(file);
    fclose(file);
    if (bad) return 2;
    image = data;
    dis_ctx_t ctx = {0};
    int rc = dis_metadata_parse(&ctx);
    printf("{\"result\":\"%s\"", result_name(rc));
    if (rc == DIS_RET_SUCCESS) {
        printf(",\"sector_size\":%u,\"algorithm\":%u,\"volume_size\":%" PRIu64
               ",\"metadata_size\":%zu,\"version\":%u,\"copy\":%" PRIu32,
               (unsigned)ctx.sector_size, (unsigned)ctx.algorithm, ctx.volume_size,
               ctx.metadata_size, (unsigned)ctx.information->version, ctx.dataset->next_counter);
    }
    puts("}");
    dis_metadata_free(&ctx);
    return ctx.metadata || ctx.information || ctx.dataset;
}
#else
/* Generated from the host tests' independent Python fixtures at build time. */
#include "metadata_images.h"

static int64_t now_ns(void)
{
    struct timespec t;
    if (clock_gettime(CLOCK_MONOTONIC, &t)) exit(2);
    return (int64_t)t.tv_sec * 1000000000 + t.tv_nsec;
}

static int measure(size_t block, unsigned copy)
{
    for (int round = 0; round < 13; ++round) {
        int64_t start = now_ns();
        for (int i = 0; i < 1024; ++i) {
#ifdef RUST_METADATA
            int ok = rust_check_metadata(image, image_size, block, copy);
#else
            dis_ctx_t ctx = {0};
            int rc = dis_metadata_parse(&ctx);
            int ok = copy == 0 ? rc == DIS_RET_ERROR_METADATA_CHECK :
                rc == DIS_RET_SUCCESS && ctx.sector_size == 512 &&
                ctx.metadata_size == block && ctx.volume_size == (1ULL << 30) &&
                ctx.algorithm == AES_XTS_128 && ctx.information->version == V_SEVEN &&
                ctx.dataset->next_counter == copy;
            dis_metadata_free(&ctx);
#endif
            if (!ok) {
                fprintf(stderr, "Unexpected metadata result for %zu/%u\n", block, copy);
                return 1;
            }
        }
        int64_t elapsed = now_ns() - start;
        printf("%zu,%u,%d,%d,1024,%" PRId64 "\n", block, copy, round, round < 3, elapsed);
    }
    return 0;
}

int main(int argc, char **argv)
{
    if (argc != 2 || (strcmp(argv[1], "forward") && strcmp(argv[1], "reverse"))) return 2;
    size_t count = sizeof(images) / sizeof(images[0]);
    puts("block_bytes,valid_copy,round,warmup,iterations,elapsed_ns");
    for (size_t i = 0; i < count; ++i) {
        size_t n = !strcmp(argv[1], "forward") ? i : count - 1 - i;
        image = images[n].data;
        image_size = images[n].length;
        if (measure(images[n].block, images[n].copy)) return 1;
    }
    return 0;
}
#endif
