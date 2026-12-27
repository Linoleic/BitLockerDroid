/* Host-only specialization of undo.c for the private 128 MiB fixture.
 * The independently parsed layout is fixed for the life of the trial. */
#include "ntfs-3g/attrib.h"
#include "ntfs-3g/inode.h"

enum { CLUSTER = 4096, RECORD = 1024, REGIONS = 3 };
static const size_t lengths[REGIONS] = {CLUSTER, RECORD, CLUSTER};
static uint64_t regions[REGIONS], target_inode;
static unsigned char occupied[CLUSTER];
static const uint8_t *payload;
static size_t remaining;
static int64_t append_at;
static int checked_attr;

static void load_layout(void)
{
    const char *layout = getenv("BLD_TEST_LAYOUT");
    unsigned long long bitmap, target, index, inode;
    require_ok(layout && sscanf(layout, "%llu,%llu,%llu,%llu",
                                &bitmap, &target, &index, &inode) == 4);
    regions[0] = bitmap;
    regions[1] = target;
    regions[2] = index;
    target_inode = inode;
    for (int i = 0; i < REGIONS; i++) {
        require_ok(regions[i] && regions[i] <= (uint64_t)identity.st_size - lengths[i]
                   && !(regions[i] % lengths[i]));
        for (int j = 0; j < i; j++)
            require_ok(regions[i] + lengths[i] <= regions[j] ||
                       regions[j] + lengths[j] <= regions[i]);
    }
}

static void prepare_metadata(void)
{
    uint8_t log[sizeof(uint64_t) + REGIONS * sizeof(struct record) + 2 * CLUSTER + RECORD];
    uint64_t declared = sizeof(log);
    memcpy(log, &declared, sizeof(declared));
    used = sizeof(declared);
    for (int i = 0; i < REGIONS; i++) {
        struct record r = {identity.st_dev, identity.st_ino, regions[i], lengths[i], 0, 0x554e444f};
        uint8_t *old = log + used + sizeof(r);
        require_ok(pread(image, old, r.length, r.offset) == (ssize_t)r.length);
        if (!i) memcpy(occupied, old, CLUSTER);
        else require_ok(!memcmp(old, i == 1 ? "FILE" : "INDX", 4));
        r.checksum = checksum(r, old);
        memcpy(log + used, &r, sizeof(r));
        used += sizeof(r) + r.length;
    }
    require_ok(used == sizeof(log) && pwrite(journal, log, used, 0) == (ssize_t)used &&
               !fsync(journal));
    extra_syncs++;
    if (!strcmp(stop, "before-write")) _exit(77);
}

static void begin_chunk(const uint8_t *buf, int64_t offset, size_t size)
{
    payload = buf;
    remaining = size;
    append_at = offset;
    checked_attr = 0;
}

s64 __real_ntfs_attr_pwrite(ntfs_attr *, s64, s64, const void *);
s64 __wrap_ntfs_attr_pwrite(ntfs_attr *na, s64 pos, s64 size, const void *buf)
{
    if (active && buf == payload) {
        if (pos != na->data_size) _exit(82);
        require_ok(!checked_attr && na->ni->mft_no == target_inode && na->type == AT_DATA &&
                   na->name == AT_UNNAMED && NAttrNonResident(na) && !na->data_flags &&
                   !NInoAttrList(na->ni) && na->initialized_size == pos &&
                   na->allocated_size == pos &&
                   pos == append_at && size == (s64)remaining);
        checked_attr = 1;
    }
    return __real_ntfs_attr_pwrite(na, pos, size, buf);
}

static void check_range(const uint8_t *buf, off_t off, size_t size)
{
    require_ok(off >= 0 && off < identity.st_size && size <= (size_t)(identity.st_size - off));
    for (int i = 0; i < REGIONS; i++)
        if ((uint64_t)off >= regions[i] && off + size <= regions[i] + lengths[i]) return;
    /* A write to the final MFT record can include unchanged cluster padding.
     * Reject any actual change beyond the single record saved in the log. */
    if ((uint64_t)off == regions[1] && size > RECORD && size <= CLUSTER - off % CLUSTER) {
        uint8_t tail[CLUSTER];
        size_t n = size - RECORD;
        require_ok(pread(image, tail, n, off + RECORD) == (ssize_t)n &&
                   !memcmp(tail, buf + RECORD, n));
        return;
    }

    /* Only omit verified caller bytes in previously free whole clusters.
     * libntfs-3g may pad the final short request with zeros. */
    require_ok(checked_attr && remaining && !(off % CLUSTER) && !(size % CLUSTER));
    size_t real = size < remaining ? size : remaining;
    require_ok(size - real < CLUSTER && !memcmp(buf, payload, real));
    for (size_t i = real; i < size; i++) require_ok(!buf[i]);
    for (size_t i = 0; i < size; i += CLUSTER) {
        size_t cluster = (off + i) / CLUSTER;
        unsigned mask = 1u << (cluster % 8);
        require_ok(!(occupied[cluster / 8] & mask));
        occupied[cluster / 8] |= mask;
    }
    payload += real;
    remaining -= real;
}
