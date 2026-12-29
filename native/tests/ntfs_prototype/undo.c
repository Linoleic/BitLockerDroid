/* Linux experiment only. The runner supplies two private regular files.
 * There is no journal discovery, disk scanning or NTFS bitmap repair. */
#define _GNU_SOURCE 1
#include <stdio.h>
#include <errno.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include <zlib.h>
#include "dislocker/dislocker_priv.h"
#include "dislocker/ntfs3g_device.h"

enum { LIMIT = 8 << 20, MAX_RECORDS = 128 };
struct record {
    uint64_t device, inode, offset, length;
    uint32_t checksum, magic;
};
static int image, journal, enabled, active;
static struct stat identity;
static size_t used, count;
static size_t total_bytes, peak_bytes, extra_syncs;
static const char *stop;
#ifdef BLD_METADATA_ONLY
static size_t group_limit, groups_done;
static int ranges;
static int fail_last_chunk, data_failed;
static int group_cut(const char *phase)
{
    return group_limit && groups_done == 1 && !strcmp(stop, phase);
}
#endif

int __real_main(int, char **);
int __real_dis_write_encrypted(dis_ctx_t *, const uint8_t *, off_t, size_t);
int64_t __real_dis_ntfs_write(dis_ntfs_handle_t, const char *, int64_t, const uint8_t *, int64_t);

/* Abort this private probe without acknowledging or discarding a failed update. */
static void require_ok(int ok)
{
    if (!ok) _exit(79);
}

static uint32_t checksum(struct record rec, const uint8_t *bytes)
{
    rec.checksum = 0;
    return crc32(crc32(0, (const Bytef *)&rec, sizeof(rec)), bytes, rec.length);
}

#ifdef BLD_METADATA_ONLY
#include "metadata.h"
#endif

static void finish(void)
{
    require_ok(!fsync(image));
#ifdef BLD_METADATA_ONLY
    if (group_cut("image-synced")) _exit(77);
#endif
    require_ok(!ftruncate(journal, 0) && !fsync(journal));
    extra_syncs += 2;
    total_bytes += used;
    if (used > peak_bytes) peak_bytes = used;
    used = count = 0;
}

static void recover(size_t length)
{
    struct record records[MAX_RECORDS];
    uint64_t declared;
    size_t starts[MAX_RECORDS], n = 0, pos = sizeof(declared);
    require_ok(length > pos && length <= LIMIT);
    uint8_t *log = malloc(length);
    require_ok(log && pread(journal, log, length, 0) == (ssize_t)length);
    memcpy(&declared, log, sizeof(declared));
    require_ok(declared == length);
    /* Validate the complete log before changing even one byte of the image. */
    while (pos < length) {
        require_ok(n < MAX_RECORDS && length - pos >= sizeof(struct record));
        struct record *r = &records[n];
        memcpy(r, log + pos, sizeof(*r));
        pos += sizeof(*r);
        require_ok(r->magic == 0x554e444f && r->device == identity.st_dev &&
                   r->inode == identity.st_ino && r->offset < (uint64_t)identity.st_size &&
                   r->length && r->length <= (uint64_t)identity.st_size - r->offset &&
                   r->length <= length - pos && r->checksum == checksum(*r, log + pos));
        starts[n++] = pos;
        pos += r->length;
    }
#ifdef BLD_METADATA_ONLY
    require_ok(ranges ? n >= 2 : n == REGIONS);
    discover_layout(records, starts, log, n);
    if (ranges) {
        check_bitmap_log(records, n);
    } else {
        for (size_t i = 0; i < n; i++)
            require_ok(records[i].offset == regions[i] && records[i].length == lengths[i]);
    }
#endif
    /* Overlaps require reverse order. Retain every record until all restores
     * are durable so another restart can repeat the entire sequence. */
    while (n) {
        struct record *r = &records[--n];
        require_ok(pwrite(image, log + starts[n], r->length, r->offset) == (ssize_t)r->length);
        if (!strcmp(stop, "during-undo")) _exit(77);
    }
    finish();
    free(log);
}

int __wrap_main(int argc, char **argv)
{
    struct stat st;
    const char *fd = getenv("BLD_TEST_JOURNAL_FD");
    require_ok(argc >= 5 && fd && !strcmp(argv[2], "ntfs"));
    image = atoi(argv[1]);
    journal = atoi(fd);
    stop = argv[4];
    off_t maximum = 1LL << 30;
#ifdef BLD_METADATA_ONLY
    const char *mode = getenv("BLD_TEST_BITMAP_RANGES");
    staged = mode && !strcmp(mode, "2");
    ranges = staged || (mode && !strcmp(mode, "1"));
    if (ranges) maximum = 1LL << 40;
#endif
    require_ok(!fstat(image, &identity) && S_ISREG(identity.st_mode) &&
               identity.st_nlink == 1 && identity.st_size >= (32 << 20) &&
               identity.st_size <= maximum);
    require_ok(!fstat(journal, &st) && S_ISREG(st.st_mode) && st.st_nlink == 1 &&
               st.st_dev == identity.st_dev && st.st_ino != identity.st_ino);
#ifdef BLD_METADATA_ONLY
    if (!strcmp(argv[3], "group")) {
        require_ok(argc == 6);
        int mib = atoi(argv[5]);
        require_ok(mib == 4 || mib == 8 || mib == 16 || mib == 32);
        group_limit = (size_t)mib << 20;
    }
#endif
    if (st.st_size) {
        require_ok(!strcmp(argv[3], "remount"));
        recover(st.st_size);
    }
    enabled = !strcmp(argv[3], "append") || !strcmp(argv[3], "measure") ||
              !strcmp(argv[3], "boundary");
    if (!strcmp(argv[3], "group")) enabled = 1;
#ifdef BLD_METADATA_ONLY
    if (enabled) discover_layout(NULL, NULL, NULL, 0);
#endif
    int result = __real_main(argc, argv);
    if (!strcmp(argv[3], "measure") || !strcmp(argv[3], "group"))
        printf("%zu %zu %zu\n", total_bytes, peak_bytes, extra_syncs);
    return result;
}

int __wrap_dis_write_encrypted(dis_ctx_t *ctx, const uint8_t *buf, off_t off, size_t size)
{
#ifdef BLD_METADATA_ONLY
    require_ok(!discovering);
#endif
    if (active && size) {
#ifdef BLD_METADATA_ONLY
        const uint8_t *caller = payload;
        size_t before = remaining;
        check_range(buf, off, size);
        if (fail_last_chunk && remaining < before) {
            data_failed = 1;
            errno = EIO;
            return -EIO;
        }
        if (staged) return stage_write(ctx, buf, off, size, caller, before - remaining);
#else
        struct record r = {identity.st_dev, identity.st_ino, off, size, 0, 0x554e444f};
        if (!used) used = sizeof(uint64_t);
        require_ok(off >= 0 && off < identity.st_size && size <= (size_t)(identity.st_size - off)
                   && ++count <= MAX_RECORDS && sizeof(r) + size <= LIMIT - used);
        uint8_t *old = malloc(size);
        require_ok(old && pread(image, old, size, off) == (ssize_t)size);
        r.checksum = checksum(r, old);
        require_ok(pwrite(journal, &r, sizeof(r), used) == sizeof(r));
        used += sizeof(r);
        require_ok(pwrite(journal, old, size, used) == (ssize_t)size);
        used += size;
        uint64_t declared = used;
        require_ok(pwrite(journal, &declared, sizeof(declared), 0) == sizeof(declared)
                   && !fsync(journal));
        extra_syncs++;
        free(old);
        if (!strcmp(stop, "before-write")) _exit(77);
#endif
    }
    return __real_dis_write_encrypted(ctx, buf, off, size);
}

int64_t __wrap_dis_ntfs_write(dis_ntfs_handle_t mount, const char *path, int64_t offset,
                              const uint8_t *buf, int64_t length)
{
    if (!enabled) return __real_dis_ntfs_write(mount, path, offset, buf, length);
    require_ok(!active && !used && length > 0);
#ifdef BLD_METADATA_ONLY
    require_ok((uint64_t)length <= (group_limit ? group_limit : (4 << 20)));
    require_ok(!strcmp(path, "/probe.bin") && offset >= 8192);
    if (offset % cluster_bytes) _exit(81);
    prepare_metadata();
    if (!staged && group_cut("log-synced")) _exit(77);
#else
    require_ok(length <= (4 << 20));
#endif
    /* Only split a request already supplied in full. Never defer the commit
     * of a completed synchronous call to wait for another request. */
    for (int64_t done = 0; done < length;) {
        int64_t chunk = length - done;
        if (chunk > (4 << 20)) chunk = 4 << 20;
#ifdef BLD_METADATA_ONLY
        begin_chunk(buf + done, offset + done, chunk);
        fail_last_chunk = group_cut("data-error") && done + chunk == length;
#endif
        active = 1;
        int64_t result = __real_dis_ntfs_write(mount, path, offset + done, buf + done, chunk);
        active = 0;
#ifdef BLD_METADATA_ONLY
        if (data_failed && result < 0) _exit(83); /* No acknowledgement. */
#endif
        if (result < 0 && errno == ENOSPC) _exit(80);
        require_ok(result == chunk && used);
#ifdef BLD_METADATA_ONLY
        require_ok(checked_attr && !remaining);
#endif
        done += chunk;
    }
#ifdef BLD_METADATA_ONLY
    if (staged) {
        if (group_cut("collected")) _exit(77);
        publish();
        if (!strcmp(stop, "before-write") || group_cut("log-synced")) _exit(77);
        replay_pending();
    }
#endif
    if (!strcmp(stop, "before-commit")) _exit(77);
#ifdef BLD_METADATA_ONLY
    if (group_cut("tail-cut")) _exit(77);
#endif
    finish();
#ifdef BLD_METADATA_ONLY
    free(candidate);
    candidate = NULL;
    if (group_cut("committed")) _exit(77);
    groups_done++;
#endif
    if (!strcmp(stop, "after-commit")) _exit(77);
    return length;
}
