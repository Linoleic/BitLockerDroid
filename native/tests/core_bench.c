/* In-memory native regression harness. No volume, credentials or device I/O. */
#define _GNU_SOURCE 1
#include <inttypes.h>
#include <time.h>

/* Exercise the same private stretch_user_key as the app, without adding an
 * exported API or substituting the JNI microbenchmark's synthetic loop. */
#include "../dislocker/src/encryption/vmkey.c"
#include "core_vectors.h"

enum { MIB = 1024 * 1024, OFFSET = MIB, SIZE = 16 * MIB, WARMUP = 3, SAMPLES = 10 };
static uint8_t plain[SIZE], encrypted[SIZE], output[SIZE], key[32];
static const char *backend;

#define REQUIRE(test) do { \
    if (!(test)) { \
        fprintf(stderr, "core_bench:%d failed: %s\n", __LINE__, #test); \
        exit(EXIT_FAILURE); \
    } \
} while (0)

static int64_t now_ns(void)
{
    struct timespec t;
    REQUIRE(clock_gettime(CLOCK_MONOTONIC, &t) == 0);
    return (int64_t)t.tv_sec * 1000000000 + t.tv_nsec;
}

static void sample(const char *op, int sector, int round, int bytes, int64_t ns)
{
    REQUIRE(ns > 0);
    printf("%s,%s,%d,%d,%d,%d,%" PRId64 "\n",
           backend, op, sector, round, round < WARMUP, bytes, ns);
}

static void run_region(int xts, int sector, int check_only, const uint8_t expected[32])
{
    dis_ctx_t ctx = {0};
    ctx.fd = -1;
    ctx.volume_size = OFFSET + SIZE;
    ctx.sector_size = sector;
    ctx.algorithm = xts ? AES_XTS_128 : AES_128_NO_DIFFUSER;
    ctx.fvek_len = xts ? 32 : 16;
    memcpy(ctx.fvek, key, ctx.fvek_len);
    REQUIRE(dis_init_xts(&ctx));

    /* First sector has an independent known answer. Check the whole region
     * before timing, then compare each sample outside its timed interval. */
    int bytes = check_only ? 2 * sector : SIZE;
    REQUIRE(dis_encrypt_region(&ctx, plain, encrypted, OFFSET, bytes) == bytes);
    uint8_t digest[32];
    REQUIRE(mbedtls_sha256_ret(encrypted, sector, digest, 0) == 0);
    REQUIRE(memcmp(digest, expected, 32) == 0);
    REQUIRE(dis_decrypt_region(&ctx, encrypted, output, OFFSET, bytes) == bytes);
    REQUIRE(memcmp(output, plain, bytes) == 0);
    if (check_only) return;

    for (int i = 0; i < WARMUP + SAMPLES; ++i) {
        int64_t start = now_ns();
        int n = dis_encrypt_region(&ctx, plain, output, OFFSET, bytes);
        int64_t elapsed = now_ns() - start;
        REQUIRE(n == bytes && memcmp(output, encrypted, bytes) == 0);
        sample(xts ? "xts_encrypt" : "cbc_encrypt", sector, i, bytes, elapsed);
        start = now_ns();
        n = dis_decrypt_region(&ctx, encrypted, output, OFFSET, bytes);
        elapsed = now_ns() - start;
        REQUIRE(n == bytes && memcmp(output, plain, bytes) == 0);
        sample(xts ? "xts_decrypt" : "cbc_decrypt", sector, i, bytes, elapsed);
    }
}

int main(int argc, char **argv)
{
    if (argc != 2 || (strcmp(argv[1], "check") && strcmp(argv[1], "software") &&
                      strcmp(argv[1], "hardware"))) {
        fprintf(stderr, "usage: core_bench check|software|hardware\n");
        return 2;
    }
    int check_only = !strcmp(argv[1], "check");
    int hw = !strcmp(argv[1], "hardware");
    backend = argv[1];
#ifdef HAVE_ARMV8_CE
    dislocker_set_armv8_ce_enabled(hw);
    dislocker_set_armv8_sha2_enabled(hw);
    REQUIRE(dislocker_is_armv8_ce_enabled() == hw);
    REQUIRE(dislocker_is_armv8_sha2_enabled() == hw);
#else
    REQUIRE(!hw);
#endif
    for (int i = 0; i < 32; ++i) key[i] = i;
    int size = check_only ? 8192 : SIZE;
    for (int i = 0; i < size; ++i) plain[i] = i % 251;
    if (!check_only) puts("backend,operation,sector,round,warmup,bytes,elapsed_ns");
    for (int i = 0; i < CORE_CIPHER_VECTOR_COUNT; ++i) {
        const core_cipher_vector_t *v = &core_cipher_vectors[i];
        int xts = !strcmp(v->algorithm, "AES_XTS_128");
        REQUIRE(xts || !strcmp(v->algorithm, "AES_128_NO_DIFFUSER"));
        REQUIRE(v->byte_offset == OFFSET && (v->sector_size == 512 || v->sector_size == 4096));
        run_region(xts, v->sector_size, check_only, v->ciphertext_sha256);
    }

    for (int i = 0; i < (check_only ? 1 : WARMUP + SAMPLES); ++i) {
        uint8_t result[32];
        int64_t start = now_ns();
        int ok = stretch_user_key(core_stretch_password_hash, core_stretch_salt, result);
        int64_t elapsed = now_ns() - start;
        REQUIRE(ok && memcmp(result, core_stretch_sha256, 32) == 0);
        if (!check_only) sample("stretch", 0, i, 0, elapsed);
    }
    if (check_only) puts("Core vectors passed");
    return 0;
}
