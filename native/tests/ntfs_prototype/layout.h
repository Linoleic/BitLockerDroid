/* Host-only discovery for a single append-only fixture. During recovery,
 * present the old metadata to a read-only mount before restoring any bytes. */
#include "ntfs-3g/dir.h"
#include "ntfs-3g/index.h"
#include "ntfs-3g/volume.h"

enum { REGIONS = 3, MAX_CLUSTER = 8192, MAX_BITMAP = 1 << 20 };
static size_t lengths[REGIONS], cluster_bytes;
static uint64_t regions[REGIONS], target_inode;
static int discovering;
static size_t overlay_count;
static const struct record *overlay;
static const size_t *overlay_starts;
static const uint8_t *overlay_log;

int __real_dis_read_decrypted(dis_ctx_t *, uint8_t *, off_t, size_t);
int __wrap_dis_read_decrypted(dis_ctx_t *ctx, uint8_t *buf, off_t off, size_t size)
{
    if (!discovering) {
        int n = __real_dis_read_decrypted(ctx, buf, off, size);
        if (active && queued && n > 0) read_pending(buf, off, n);
        return n;
    }
    require_ok(off >= 0 && off <= identity.st_size && size <= (size_t)(identity.st_size - off));
    require_ok(pread(image, buf, size, off) == (ssize_t)size);
    if (overlay) {
        for (size_t i = 0; i < overlay_count; i++) {
            uint64_t start = overlay[i].offset, end = start + overlay[i].length;
            uint64_t lo = start > (uint64_t)off ? start : (uint64_t)off;
            uint64_t hi = end < off + size ? end : off + size;
            if (lo < hi)
                memcpy(buf + (lo - off), overlay_log + overlay_starts[i] + (lo - start), hi - lo);
        }
    }
    return (int)size;
}

/* Each saved region must fit one physical interval, even if the attribute
 * has several runs elsewhere. Reject holes and split intervals. */
static uint64_t physical(ntfs_attr *na, uint64_t offset, size_t length)
{
    require_ok(na && NAttrNonResident(na) && na->allocated_size > 0 &&
               offset < (uint64_t)na->allocated_size && length &&
               length <= (uint64_t)na->allocated_size - offset);
    VCN first = offset / cluster_bytes, last = (offset + length - 1) / cluster_bytes;
    LCN base = ntfs_attr_vcn_to_lcn(na, first);
    require_ok(base > 0 && base < na->ni->vol->nr_clusters &&
               last - first < na->ni->vol->nr_clusters - base);
    for (VCN v = first + 1; v <= last; v++)
        require_ok(ntfs_attr_vcn_to_lcn(na, v) == base + (v - first));
    return base * cluster_bytes + offset % cluster_bytes;
}

static void discover_layout(const struct record *records, const size_t *starts, const uint8_t *log, size_t n)
{
    overlay_count = n;
    overlay = records;
    overlay_starts = starts;
    overlay_log = log;
    discovering = 1;
    dis_ctx_t ctx = {0};
    ctx.sector_size = 512;
    ctx.volume_size = identity.st_size;
    strcpy(ctx.device_path, "temporary-image");
    dis_ntfs_handle_t mount = dis_ntfs_mount(&ctx, 1);
    require_ok(mount != NULL);
    ntfs_inode *ni = dis_ntfs_open_inode(mount, "/probe.bin");
    require_ok(ni && !NInoAttrList(ni) && le16_to_cpu(ni->mrec->link_count) == 1);
    ntfs_volume *vol = ni->vol;
    cluster_bytes = vol->cluster_size;
    require_ok(vol->sector_size == 512 && cluster_bytes >= 1024 && cluster_bytes <= MAX_CLUSTER &&
               vol->nr_clusters > 0 && vol->nr_clusters <= identity.st_size / (s64)cluster_bytes);
    target_inode = ni->mft_no;
    ntfs_attr_search_ctx *search = ntfs_attr_get_search_ctx(ni, NULL);
    require_ok(search && !ntfs_attr_lookup(AT_FILE_NAME, NULL, 0, 0, 0, NULL, 0, search));
    ATTR_RECORD *attr = search->attr;
    size_t at = le16_to_cpu(attr->value_offset), bytes = le32_to_cpu(attr->value_length);
    require_ok(!attr->non_resident && bytes >= sizeof(FILE_NAME_ATTR) &&
               at + bytes <= le32_to_cpu(attr->length));
    FILE_NAME_ATTR *fn = (FILE_NAME_ATTR *)((u8 *)attr + at);
    require_ok(MREF_LE(fn->parent_directory) == FILE_root &&
               sizeof(*fn) + 2u * fn->file_name_length <= bytes);
    ntfs_inode *parent = ntfs_inode_open(vol, le64_to_cpu(fn->parent_directory));
    require_ok(parent != NULL);
    ntfs_index_context *idx = ntfs_index_ctx_get(parent, NTFS_INDEX_I30, 4);
    require_ok(idx && !ntfs_index_lookup(fn, sizeof(*fn), idx) && !idx->is_in_root &&
               idx->ib && idx->ia_na && MREF_LE(idx->entry->indexed_file) == target_inode);
    lengths[0] = vol->lcnbmp_na->allocated_size;
    lengths[1] = vol->mft_record_size;
    lengths[2] = idx->block_size;
    require_ok(lengths[0] >= (size_t)(vol->nr_clusters + 7) / 8 &&
               lengths[0] <= (ranges ? (128u << 20) : MAX_BITMAP) &&
               lengths[1] && lengths[1] <= MAX_CLUSTER && lengths[2] && lengths[2] <= MAX_CLUSTER);
    uint64_t vcn = sle64_to_cpu(idx->ib->index_block_vcn);
    require_ok(idx->vcn_size_bits < 32 && vcn <= ((uint64_t)identity.st_size >> idx->vcn_size_bits)
               && target_inode <= (uint64_t)identity.st_size / lengths[1]);
    regions[0] = physical(vol->lcnbmp_na, 0, lengths[0]);
    regions[1] = physical(vol->mft_na, target_inode * lengths[1], lengths[1]);
    regions[2] = physical(idx->ia_na, vcn << idx->vcn_size_bits, lengths[2]);
    for (int i = 0; i < REGIONS; i++) {
        require_ok(!(regions[i] % 512) && !(lengths[i] % 512) &&
                   regions[i] <= (uint64_t)identity.st_size - lengths[i]);
        for (int j = 0; j < i; j++)
            require_ok(regions[i] + lengths[i] <= regions[j] ||
                       regions[j] + lengths[j] <= regions[i]);
    }
    ntfs_index_ctx_put(idx);
    ntfs_attr_put_search_ctx(search);
    require_ok(!ntfs_inode_close(parent) && !ntfs_inode_close(ni) && !dis_ntfs_umount(mount));
    discovering = 0;
    overlay = NULL;
    overlay_starts = NULL;
    overlay_log = NULL;
}
