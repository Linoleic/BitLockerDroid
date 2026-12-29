/* Experimental range mode. Keep the first version of each modified sector.
 * The working copy also tracks caller data already written by this group. */
enum { SECTOR = 512, MAX_PAGES = MAX_RECORDS - 2 };
struct bitmap_page {
    uint64_t offset;
    unsigned char occupied[SECTOR];
};
static struct bitmap_page pages[MAX_PAGES];
static size_t page_count;

static struct bitmap_page *find_page(uint64_t offset)
{
    for (size_t i = 0; i < page_count; i++)
        if (pages[i].offset == offset) return pages + i;
    return NULL;
}

static void check_bitmap_log(const struct record *records, size_t n)
{
    require_ok(n >= 2);
    for (size_t i = 0; i < 2; i++)
        require_ok(records[i].offset == regions[i + 1] && records[i].length == lengths[i + 1]);
    for (size_t i = 2; i < n; i++) {
        uint64_t off = records[i].offset;
        require_ok(records[i].length == SECTOR && !(off % SECTOR) && off >= regions[0] &&
                   off + SECTOR <= regions[0] + lengths[0]);
        for (size_t j = 2; j < i; j++) require_ok(records[j].offset != off);
    }
}

/* libntfs may submit unaligned bitmap windows. Save complete sectors but
 * compare only bytes covered by this request. Publish all new records and
 * sync once before allowing any part of the corresponding image write. */
static void save_bitmap(const uint8_t *buf, uint64_t off, size_t size)
{
    size_t before = used;
    while (size) {
        size_t skip = off % SECTOR, n = SECTOR - skip;
        if (n > size) n = size;
        uint64_t base = off - skip;
        if (!find_page(base)) {
            unsigned char old[SECTOR];
            require_ok(pread(image, old, SECTOR, base) == SECTOR);
            if (memcmp(old + skip, buf, n)) {
                struct record r = {identity.st_dev, identity.st_ino, base, SECTOR, 0, 0x554e444f};
                require_ok(page_count < MAX_PAGES && used + sizeof(r) + SECTOR <= LIMIT);
                r.checksum = checksum(r, old);
                pages[page_count].offset = base;
                memcpy(pages[page_count++].occupied, old, SECTOR);
                require_ok(pwrite(journal, &r, sizeof(r), used) == sizeof(r));
                used += sizeof(r);
                require_ok(pwrite(journal, old, SECTOR, used) == SECTOR);
                used += SECTOR;
            }
        }
        off += n;
        buf += n;
        size -= n;
    }
    if (used == before) return;
    uint64_t declared = used;
    require_ok(pwrite(journal, &declared, sizeof(declared), 0) == sizeof(declared) &&
               !fsync(journal));
    extra_syncs++;
    if (group_cut("bitmap-synced") || (page_count > 1 && group_cut("next-sector"))) _exit(77);
}

/* Omit caller bytes only after their allocation sector has been journaled.
 * Repeated writes to the same cluster within a transaction remain forbidden. */
static unsigned char *page_byte(size_t index)
{
    struct bitmap_page *page = find_page(regions[0] + index - index % SECTOR);
    require_ok(page != NULL);
    return &page->occupied[index % SECTOR];
}
