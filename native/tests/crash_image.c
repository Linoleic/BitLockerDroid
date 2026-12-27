/* Linux host only. The runner supplies a private regular file via an inherited fd.
 * Replace only the decrypted block boundary, not the filesystem adapters. */
#define _GNU_SOURCE 1
#include <assert.h>
#include <errno.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#include "dislocker/dislocker_priv.h"
#include "dislocker/fatfs_device.h"
#include "dislocker/ntfs3g_device.h"

int crash_read_file(dis_ctx_t *, int, const char *, uint8_t *, size_t);

static int image, is_ntfs, in_sync, write_index;
static int barriers, fail_data;
static int skip_trace, write_count;
static int short_once, sync_once, fail_nth, fail_length;
static off_t fail_offset;
static int reject_index, rejected, repaired;
static off_t cut_cluster = -1;
static const char *cut;
static void *mount_handle;
enum { MAX_BATCH = 4 * 1024 * 1024, TAIL = 37 };
static uint8_t data[8192 + 2 * MAX_BATCH + TAIL];

static void checkpoint(const char *name)
{
    if (cut && !strcmp(cut, name)) _exit(77); /* No close, unmount or stdio cleanup. */
}

int dis_read_decrypted(dis_ctx_t *ctx, uint8_t *buf, off_t offset, size_t size)
{
    assert(offset >= 0 && (uint64_t)offset + size <= ctx->volume_size);
    assert(pread(image, buf, size, offset) == (ssize_t)size);
    return (int)size;
}

int dis_write_encrypted(dis_ctx_t *ctx, const uint8_t *buf, off_t offset, size_t size)
{
    if (fail_length && offset < fail_offset + fail_length && fail_offset < offset + (off_t)size) {
        if (reject_index) {
            rejected++;
            errno = EIO;
            return -EIO;
        }
        if (rejected) repaired++;
    }
    if (fail_nth && offset < fail_offset + fail_length && fail_offset < offset + (off_t)size &&
        --fail_nth == 0) {
        errno = EIO;
        return -EIO;
    }
    if (short_once && size >= 512 * 1024) {
        short_once = 0;
        size /= 2;
    }
    if (fail_data && size >= 512 * 1024) {
        fail_data = 0;
        errno = EIO;
        return -1;
    }
    if (skip_trace) {
        assert(offset >= 0 && (uint64_t)offset + size <= ctx->volume_size);
        assert(pwrite(image, buf, size, offset) == (ssize_t)size);
        write_count++;
        if (write_index > 0 && --write_index == 0) _exit(77);
        return (int)size;
    }
    /* Save preimages so the parent can discard exactly the writes since the
     * last successful device sync, including overlapping write ranges. */
    uint8_t *old = malloc(size);
    assert(old);
    dis_read_decrypted(ctx, old, offset, size);
    printf("W %lld %zu\n", (long long)offset, size);
    assert(fwrite(old, 1, size, stdout) == size && fflush(stdout) == 0);
    free(old);
    assert(pwrite(image, buf, size, offset) == (ssize_t)size);
    if (cut_cluster >= 0 && offset / 4096 <= cut_cluster &&
        (offset + (off_t)size - 1) / 4096 >= cut_cluster) _exit(77);
    if (write_index > 0 && --write_index == 0) _exit(77);
    if (in_sync) checkpoint("sync-write");
    return (int)size;
}

int dis_blk_sync(dis_ctx_t *ctx)
{
    (void)ctx;
    if (sync_once) {
        sync_once = 0;
        errno = EIO;
        return -EIO;
    }
    assert(fsync(image) == 0);
    barriers++;
    if (skip_trace) return 0;
    puts("B");
    assert(fflush(stdout) == 0);
    return 0;
}

static void sync_volume(void)
{
    in_sync = 1;
    int rc = is_ntfs ? dis_ntfs_sync(mount_handle) : dis_fatfs_sync(mount_handle);
    assert(rc == 0);
    in_sync = 0;
}

static void write_bytes(const char *path, int offset, int length, int value)
{
    memset(data, value, length);
    int64_t n = is_ntfs ? dis_ntfs_write(mount_handle, path, offset, data, length)
                        : dis_fatfs_write(mount_handle, path, offset, data, length);
    assert(n == length);
}

static void resize_probe(int size)
{
    int rc = is_ntfs ? dis_ntfs_truncate(mount_handle, "/probe.bin", size)
                     : dis_fatfs_truncate(mount_handle, "/probe.bin", size);
    assert(rc == 0);
}

static void seed(const char *path, int size, int value)
{
    int64_t ref = is_ntfs ? dis_ntfs_create(mount_handle, "/", path + 1, 0)
                          : dis_fatfs_create(mount_handle, "/", path + 1, 0);
    assert(ref >= 0);
    write_bytes(path, 0, size, value);
    sync_volume();
}

static void batch_write(const char *operation, int batch)
{
    assert(is_ntfs && (batch == 512 * 1024 || batch == 2 * 1024 * 1024 || batch == MAX_BATCH));
    int offset = !strcmp(operation, "append") ? 8192 : 0;
    const char *cuts[] = {"first", "second", "tail"};
    int stage = -1, index = 0;
    if (!strncmp(cut, "block-", 6)) {
        assert(sscanf(cut, "block-%d-%d", &stage, &index) == 2);
        assert(stage >= 0 && stage < 3 && index > 0);
    }
    for (int i = 0; i < 3; i++) {
        int length = i == 2 ? TAIL : batch;
        /* Distinguish reordered sectors, duplicate batches and a stale tail. */
        for (int j = 0; j < length; j += 512) {
            unsigned sector = (i * batch + j) / 512;
            int n = length - j < 512 ? length - j : 512;
            memset(data + j, 'B' + i, n);
            data[j] = sector & 255;
            data[j + 1] = sector >> 8;
        }
        if (stage == i) write_index = index;
        if (i == 1 && !strcmp(cut, "data-error")) {
            fail_data = 1;
            assert(dis_ntfs_write(mount_handle, "/probe.bin", offset, data, length) < 0);
            assert(!fail_data);
            int before = barriers;
            sync_volume();
            assert(barriers > before);
            checkpoint("data-error");
        }
        assert(dis_ntfs_write(mount_handle, "/probe.bin", offset, data, length) == length);
        if (stage == i) _exit(78); /* No such block in this request. */
        offset += length;
        checkpoint(cuts[i]);
    }
    if (!strcmp(operation, "saf")) {
        int before = barriers;
        resize_probe(offset);
        assert(barriers > before);
        checkpoint("finalized");
    }
    int before = barriers;
    sync_volume();
    assert(barriers > before);
    checkpoint("synced");
}

static int64_t now_ns(void)
{
    struct timespec t;
    assert(clock_gettime(CLOCK_MONOTONIC, &t) == 0);
    return (int64_t)t.tv_sec * 1000000000 + t.tv_nsec;
}

#ifdef BLD_METADATA_ONLY
/* Pre-submitted contiguous requests. Only the outer caller emits ACK. */
static void group_trial(const char *phase, int mib)
{
    const int total = 32 << 20, limit = mib << 20;
    int serial = !strcmp(phase, "serial") || !strcmp(phase, "serial-cut");
    int measure = serial ? !strcmp(phase, "serial") : !strcmp(phase, "bench");
    int request = serial ? MAX_BATCH : limit;
    uint8_t *buf = malloc(measure ? total : request);
    assert(buf);
    skip_trace = 1;
    for (int j = 0; j < (measure ? total : request); j += MAX_BATCH)
        memset(buf + j, 'B' + j / MAX_BATCH, MAX_BATCH);
    int before = barriers;
    int64_t start = now_ns();
    if (measure) {
        int64_t first = 0;
        for (int j = 0; j < total; j += request) {
            assert(dis_ntfs_write(mount_handle, "/probe.bin", 8192 + j,
                                  buf + j, request) == request);
            if (!j) first = now_ns() - start;
        }
        sync_volume();
        printf("%lld %lld %d %d\n", (long long)(now_ns() - start), (long long)first,
               write_count, barriers - before);
        free(buf);
        return;
    }
    assert(dis_ntfs_write(mount_handle, "/probe.bin", 8192, buf, request) == request);
    printf("ACK %d\n", request);
    assert(fflush(stdout) == 0);
    int n = !strncmp(phase, "tail", 4) ? request - MAX_BATCH + TAIL : request;
    for (int j = 0; j < request; j += MAX_BATCH)
        memset(buf + j, 'K' + j / MAX_BATCH, MAX_BATCH);
    if (!strncmp(phase, "block-", 6)) {
        write_index = atoi(phase + 6);
        assert(write_index > 0);
    }
    if (serial) write_index = 1;
    assert(dis_ntfs_write(mount_handle, "/probe.bin", 8192 + request, buf, n) == n);
    printf("ACK %d\n", request + n);
    assert(fflush(stdout) == 0);
    if (write_index) _exit(78);
    _exit(77);
}
#endif

static void measure_append(int batch)
{
    assert(is_ntfs && (batch == 512 * 1024 || batch == 2 * 1024 * 1024 || batch == MAX_BATCH));
    memset(data, 'B', batch);
    int before = barriers;
    skip_trace = 1;
    int64_t start = now_ns();
    for (int offset = 0; offset < 32 * 1024 * 1024; offset += batch) {
        data[0] = offset / batch;
        assert(dis_ntfs_write(mount_handle, "/probe.bin", 8192 + offset, data, batch) == batch);
    }
    sync_volume();
    int64_t elapsed = now_ns() - start;
    skip_trace = 0;
    assert(barriers > before && write_count > 0);
    printf("%lld %d %d\n", (long long)elapsed, write_count, barriers - before);
}

/* Exercise actual NTFS allocation limits without filling the host filesystem.
 * This mode does not need preimages. Keep stdout for write results only. */
static void capacity_trial(const char *operation, const char *arg, int batch)
{
    skip_trace = 1;
    if (!strcmp(operation, "fill")) {
        int bytes = atoi(arg);
        assert(bytes > 0 && bytes <= 128 * 1024 * 1024 && bytes % 4096 == 0);
        assert(dis_ntfs_create(mount_handle, "/", "fill.bin", 0) >= 0);
        for (int offset = 0; offset < bytes; offset += MAX_BATCH) {
            int n = bytes - offset;
            write_bytes("/fill.bin", offset, n < MAX_BATCH ? n : MAX_BATCH, 'F');
        }
    } else if (!strcmp(operation, "release")) {
        assert(dis_ntfs_delete(mount_handle, "/fill.bin") == 0);
    } else {
        assert(batch == 512 * 1024 || batch == 2 * 1024 * 1024 || batch == MAX_BATCH);
        int first = !strcmp(arg, "first");
        int attempts = !strcmp(arg, "retry") ? 3 : 1;
        int offset = 8192 + (first ? 0 : batch);
        memset(data, first ? 'B' : 'C', batch);
        for (int i = 0; i < attempts; i++) {
            errno = 0;
            int64_t n = dis_ntfs_write(mount_handle, "/probe.bin", offset, data, batch);
            int error = errno;
            printf("%lld %d\n", (long long)n, n < 0 ? error : 0);
            if (n >= 0) break;
        }
    }
    int before = barriers;
    sync_volume();
    assert(barriers > before);
    assert(dis_ntfs_umount(mount_handle) == 0);
}

static void persistent_trial(const char *arg, int batch)
{
    char mode[24];
    long long target;
    assert(sscanf(arg, "%23[^:]:%lld", mode, &target) == 2 && target > 0);
    assert(batch == 512 * 1024 || batch == 2 * 1024 * 1024 || batch == MAX_BATCH);
    skip_trace = 1;
    write_bytes("/probe.bin", 8192, batch, 'B');
    sync_volume();
    fail_offset = target;
    fail_length = 4096;
    reject_index = 1;
    memset(data, 'C', batch);
    int64_t n = dis_ntfs_write(mount_handle, "/probe.bin", 8192 + batch, data, batch);
    assert(rejected > 0);
    printf("%lld", (long long)n);
    for (int i = 0; i < 3; i++) {
        int before = rejected;
        /* Changing paths forces the adapter to close its cached writer. */
        int rc;
        if (!strcmp(mode, "switch") || !strcmp(mode, "same")) {
            const char *path = !strcmp(mode, "same") ? "/probe.bin" : "/guard.bin";
            rc = (int)dis_ntfs_write(mount_handle, path, 0, (const uint8_t *)"X", 1);
        } else {
            rc = dis_ntfs_sync(mount_handle);
        }
        printf(" %d %d", rc, rejected - before);
    }
    reject_index = !strcmp(mode, "offline");
    if (!strcmp(mode, "sync") || !strcmp(mode, "switch") || !strcmp(mode, "same")) {
        int before = barriers;
        int rc = dis_ntfs_sync(mount_handle);
        printf(" %d %d %d", rc, repaired, barriers - before);
    }
    int before = rejected;
    sync_once = !strcmp(mode, "barrier");
    int rc = dis_ntfs_umount(mount_handle);
    assert(!sync_once);
    mount_handle = NULL;
    printf(" %d %d %d\n", rc, rejected - before, repaired);
}

static void fault_trial(const char *arg, int batch)
{
    assert(batch == 512 * 1024 || batch == 2 * 1024 * 1024 || batch == MAX_BATCH);
    skip_trace = 1;
    int replay = !strcmp(arg, "replay");
    if (!replay) {
        write_bytes("/probe.bin", 8192, batch, 'B');
        sync_volume();
    }
    if (!strcmp(arg, "short"))
        short_once = 1;
    else if (!replay && strcmp(arg, "sync")) {
        long long target;
        assert(sscanf(arg, "%lld:%d:%d", &target, &fail_length, &fail_nth) == 3);
        assert(target >= 0 && fail_length > 0 && fail_nth > 0);
        fail_offset = target;
    }
    /* Distinct sectors make a misplaced continuation after short I/O visible. */
    for (int j = 0; j < batch; j += 512) {
        memset(data + j, 'C', 512);
        data[j] = (batch + j) / 512;
        data[j + 1] = (batch + j) / 512 / 256;
    }
    int64_t n = dis_ntfs_write(mount_handle, "/probe.bin", 8192 + batch, data, batch);
    if (fail_nth) exit(78); /* No such metadata write in this append. */
    assert(!short_once);
    sync_once = !strcmp(arg, "sync");
    int before = barriers;
    int rc = dis_ntfs_sync(mount_handle);
    assert(!sync_once);
    int retry = rc ? dis_ntfs_sync(mount_handle) : 0;
    printf("%lld %d %d %d\n", (long long)n, rc, retry, barriers - before);
    /* Inspect the result before unmount can flush or repair it. */
}

int main(int argc, char **argv)
{
    assert(argc == 5 || argc == 6);
    image = atoi(argv[1]);
    struct stat st;
    assert(fstat(image, &st) == 0 && S_ISREG(st.st_mode) && st.st_nlink == 1);
    dis_ctx_t ctx = {0};
    ctx.volume_size = st.st_size;
    ctx.sector_size = 512;
    strcpy(ctx.device_path, "temporary-image");
    is_ntfs = !strcmp(argv[2], "ntfs");
    if (!strcmp(argv[3], "read")) {
        int size = crash_read_file(&ctx, is_ntfs, argv[4], data, sizeof(data));
        if (size < 0) return 1;
        assert(fwrite(data, 1, size, stdout) == (size_t)size);
        return 0;
    }
    if (is_ntfs && !strcmp(argv[3], "space")) {
        mount_handle = dis_ntfs_mount(&ctx, 1);
        int64_t total, available;
        assert(mount_handle && dis_ntfs_get_space(mount_handle, &total, &available) == 0);
        assert(dis_ntfs_umount(mount_handle) == 0);
        printf("%lld\n", (long long)available);
        return 0;
    }
    if (is_ntfs && !strcmp(argv[3], "absent")) {
        assert(crash_read_file(&ctx, 1, "/probe.bin", data, sizeof(data)) == -ENOENT);
        return 0;
    }
    mount_handle = is_ntfs ? (void *)dis_ntfs_mount(&ctx, 0) : (void *)dis_fatfs_mount(&ctx, 0);
    assert(mount_handle);
#ifdef BLD_METADATA_ONLY
    if (is_ntfs && !strcmp(argv[3], "group")) {
        group_trial(argv[4], atoi(argv[5]));
        return 0;
    }
#endif
    if (is_ntfs && !strcmp(argv[3], "gap")) {
        skip_trace = 1;
        if (!strcmp(argv[4], "remove")) {
            assert(dis_ntfs_delete(mount_handle, "/gap.bin") == 0);
        } else {
            assert(argc == 6 && atoi(argv[5]) > 0 && atoi(argv[5]) <= MAX_BATCH);
            seed("/gap.bin", atoi(argv[5]) / 2, 'H');
            seed("/pin.bin", 4096, 'P');
        }
        assert(!dis_ntfs_umount(mount_handle));
        return 0;
    }
    if (is_ntfs && !strcmp(argv[3], "boundary")) {
        assert(argc == 6);
        skip_trace = 1;
        int batch = atoi(argv[5]);
        assert(batch > 0 && batch <= MAX_BATCH);
        int offset = 8192 + 2 * batch + (!strcmp(argv[4], "unaligned") ? TAIL : 0);
        write_bytes("/probe.bin", offset, batch, 'X');
        return 2; /* Both unsupported writes must stop before modifying data. */
    }
    if (is_ntfs && !strcmp(argv[3], "persistent")) {
        assert(argc == 6);
        persistent_trial(argv[4], atoi(argv[5]));
        return 0;
    }
    if (is_ntfs && !strcmp(argv[3], "fault")) {
        assert(argc == 6);
        fault_trial(argv[4], atoi(argv[5]));
        return 0;
    }
    if (is_ntfs && (!strcmp(argv[3], "fill") || !strcmp(argv[3], "release")
                    || !strcmp(argv[3], "capacity"))) {
        capacity_trial(argv[3], argv[4], argc == 6 ? atoi(argv[5]) : 0);
        return 0;
    }
    if (is_ntfs && (!strcmp(argv[3], "remount") || !strcmp(argv[3], "delete")
                    || !strcmp(argv[3], "recreate"))) {
        if (!strcmp(argv[3], "delete"))
            assert(dis_ntfs_delete(mount_handle, "/probe.bin") == 0);
        if (!strcmp(argv[3], "recreate"))
            seed("/probe.bin", 8192, 'A');
        assert(dis_ntfs_umount(mount_handle) == 0);
        return 0;
    }
    if (!strcmp(argv[3], "measure")) {
        measure_append(atoi(argv[4]));
        return 0; /* No unmount writes before the independent readback. */
    }
    if (!strcmp(argv[3], "seed")) {
        seed("/guard.bin", 4096, 'G');
        seed("/probe.bin", 8192, 'A');
        assert((is_ntfs ? dis_ntfs_umount(mount_handle) : dis_fatfs_umount(mount_handle)) == 0);
        return 0;
    }
    cut = argv[4];
    if (!strcmp(argv[3], "replace")) {
        resize_probe(0);
        checkpoint("truncated");
    }
    /* Number only the write phase, after any truncate and its own barrier. */
    if (argc == 6) {
        if (!strncmp(cut, "cluster-", 8)) {
            char *end;
            cut_cluster = strtoll(cut + 8, &end, 10);
            assert(!*end && cut_cluster > 0 && cut_cluster < st.st_size / 4096);
        }
        batch_write(argv[3], atoi(argv[5]));
        if (!strcmp(cut, "clean")) {
            assert(dis_ntfs_umount(mount_handle) == 0);
            return 0;
        }
        return 2;
    }
    if (!strncmp(cut, "block-", 6)) write_index = atoi(cut + 6);
    int offset = !strcmp(argv[3], "append") ? 8192 : 0;
    write_bytes("/probe.bin", offset, 4096, 'B');
    checkpoint("partial");
    int overwrite = !strcmp(argv[3], "overwrite");
    write_bytes("/probe.bin", offset + 4096, overwrite ? 1025 : 61441, 'C');
    checkpoint("written");
    if (write_index > 0) _exit(78); /* Reached the end of the numbered writes. */
    if (overwrite) {
        /* Same ordering as DocumentWritePipeline.copy(truncate = true). */
        resize_probe(5121);
        checkpoint("finalized");
    }
    sync_volume();
    checkpoint("synced");
    return 2; /* Requested checkpoint was never reached. */
}
