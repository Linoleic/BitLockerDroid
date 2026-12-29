/* One synchronous caller owns the request until replay returns. Borrow its
 * verified data bytes, copy transient metadata and synthesize zero padding.
 * Never acknowledge or cross a device barrier while writes are pending. */
enum { MAX_WRITES = 256, MAX_COPIED = 1 << 20 };
static int staged;
static struct pending_write {
    dis_ctx_t *ctx;
    off_t off;
    size_t size, real;
    const uint8_t *bytes;
    uint8_t *copy;
} pending[MAX_WRITES];
static size_t queued, copied;

static int stage_write(dis_ctx_t *ctx, const uint8_t *buf, off_t off, size_t size,
                       const uint8_t *caller, size_t real)
{
    require_ok(queued < MAX_WRITES && size && real <= size);
    struct pending_write *w = &pending[queued++];
    *w = (struct pending_write){ctx, off, size, real, caller, NULL};
    if (!real) {
        require_ok(size <= MAX_COPIED - copied);
        w->copy = malloc(size);
        require_ok(w->copy != NULL);
        memcpy(w->copy, buf, size);
        copied += size;
        w->real = size;
        w->bytes = w->copy;
    }
    return (int)size;
}

static void read_pending(uint8_t *buf, off_t off, size_t size)
{
    for (size_t i = 0; i < queued; i++) {
        const struct pending_write *w = pending + i;
        off_t lo = off > w->off ? off : w->off;
        off_t hi = off + (off_t)size;
        if (hi > w->off + (off_t)w->size) hi = w->off + (off_t)w->size;
        if (hi <= lo) continue;
        size_t skip = lo - w->off, n = hi - lo;
        size_t bytes = skip < w->real ? w->real - skip : 0;
        if (bytes > n) bytes = n;
        uint8_t *out = buf + (lo - off);
        if (bytes) memcpy(out, w->bytes + skip, bytes);
        if (bytes < n) memset(out + bytes, 0, n - bytes);
    }
}

int __real_dis_blk_sync(dis_ctx_t *);
int __wrap_dis_blk_sync(dis_ctx_t *ctx)
{
    require_ok(!queued);
    return __real_dis_blk_sync(ctx);
}

static void replay_pending(void)
{
    require_ok(queued > 0);
    for (size_t i = 0; i < queued; i++) {
        struct pending_write *w = pending + i;
        uint8_t *padded = NULL;
        if (w->real < w->size) {
            require_ok(w->size <= (4u << 20) + 8192);
            padded = calloc(1, w->size);
            require_ok(padded != NULL);
            memcpy(padded, w->bytes, w->real);
        }
        const uint8_t *bytes = padded ? padded : w->bytes;
        size_t request = w->size;
        if (i == queued - 1 && group_cut("replay-short")) request /= 2;
        int written = __real_dis_write_encrypted(w->ctx, bytes, w->off, request);
        if (written != (int)w->size) _exit(83); /* Keep the complete log. */
        free(padded);
        free(w->copy);
    }
    queued = copied = 0;
}
