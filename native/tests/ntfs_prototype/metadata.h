#include "ntfs-3g/attrib.h"
#include "ntfs-3g/inode.h"

#include "stage.h"
#include "layout.h"
#include "bitmap.h"

static unsigned char *occupied;
static const uint8_t *payload;
static size_t remaining;
static int64_t append_at;
static int checked_attr;

static void prepare_metadata(void)
{
    int first = ranges ? 1 : 0;
    page_count = 0;
    uint64_t declared = sizeof(uint64_t) + (REGIONS - first) * sizeof(struct record);
    for (int i = first; i < REGIONS; i++) declared += lengths[i];
    capacity = declared + (ranges ? MAX_PAGES * (sizeof(struct record) + SECTOR) : 0);
    require_ok(capacity <= LIMIT);
    uint8_t *log = malloc(capacity);
    require_ok(log != NULL);
    memcpy(log, &declared, sizeof(declared));
    used = sizeof(declared);
    for (int i = first; i < REGIONS; i++) {
        struct record r = {identity.st_dev, identity.st_ino, regions[i], lengths[i], 0, 0x554e444f};
        uint8_t *old = log + used + sizeof(r);
        require_ok(pread(image, old, r.length, r.offset) == (ssize_t)r.length);
        if (!i) {
            if (!occupied) occupied = malloc(lengths[0]);
            require_ok(occupied != NULL);
            memcpy(occupied, old, lengths[0]);
        } else require_ok(!memcmp(old, i == 1 ? "FILE" : "INDX", 4));
        r.checksum = checksum(r, old);
        memcpy(log + used, &r, sizeof(r));
        used += sizeof(r) + r.length;
    }
    require_ok(used == declared);
    if (ranges) {
        candidate = log;
        if (!staged) publish();
    } else {
        require_ok(pwrite(journal, log, used, 0) == (ssize_t)used && !fsync(journal));
        free(log);
        extra_syncs++;
    }
    if (!staged && !strcmp(stop, "before-write")) _exit(77);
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
        if ((uint64_t)off >= regions[i] && off + size <= regions[i] + lengths[i]) {
            if (ranges && !i) save_bitmap(buf, off, size);
            return;
        }
    /* The last MFT record or index block can include cluster padding.
     * Only allow bytes outside the log if they are unchanged. */
    for (int i = 1; i < REGIONS; i++) {
        if ((uint64_t)off != regions[i] || size <= lengths[i] ||
            size > cluster_bytes - off % cluster_bytes) continue;
        uint8_t tail[MAX_CLUSTER];
        size_t n = size - lengths[i];
        require_ok(pread(image, tail, n, off + lengths[i]) == (ssize_t)n &&
                   !memcmp(tail, buf + lengths[i], n));
        return;
    }

    /* Only omit verified caller bytes in previously free whole clusters.
     * libntfs-3g may pad the final short request with zeros. */
    require_ok(checked_attr && remaining && !(off % cluster_bytes) && !(size % cluster_bytes));
    size_t real = size < remaining ? size : remaining;
    require_ok(size - real < cluster_bytes && !memcmp(buf, payload, real));
    for (size_t i = real; i < size; i++) require_ok(!buf[i]);
    for (size_t i = 0; i < size; i += cluster_bytes) {
        size_t cluster = (off + i) / cluster_bytes;
        unsigned mask = 1u << (cluster % 8);
        require_ok(cluster / 8 < lengths[0]);
        unsigned char *byte = ranges ? page_byte(cluster / 8) : &occupied[cluster / 8];
        require_ok(!(*byte & mask));
        *byte |= mask;
    }
    payload += real;
    remaining -= real;
}
