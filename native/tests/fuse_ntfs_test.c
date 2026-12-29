/* Exercise the daemon's metadata lookup with a real adapter and fake ntfs-3g
 * boundary. No mount privileges, encrypted device or filesystem image needed. */
#include "../dislocker/src/ntfs3g_device.c"
#include <assert.h>

#define main fuse_daemon_main
#define dis_ntfs_sync unused_ntfs_sync
int unused_ntfs_sync(dis_ntfs_handle_t handle);
#include "../daemon/fuse_daemon.c"
#undef dis_ntfs_sync
#undef main

static ntfs_volume volume;
static ntfs_inode inode;
static int closes;

ntfs_inode *ntfs_inode_open(ntfs_volume *vol, MFT_REF ref)
{
    assert(vol == &volume && ref == FILE_root);
    return &inode;
}

ntfs_inode *ntfs_pathname_to_inode(ntfs_volume *vol, ntfs_inode *parent, const char *path)
{
    assert(vol == &volume && !parent);
    if (!strcmp(path, "/folder/file.bin"))
        return &inode;
    errno = ENOENT;
    return NULL;
}

int ntfs_inode_close(ntfs_inode *ni)
{
    assert(ni == &inode);
    closes++;
    return 0;
}

static int sync_calls, sync_error;
int unused_ntfs_sync(dis_ntfs_handle_t handle)
{
    assert(handle == g_fs.ntfs);
    sync_calls++;
    return sync_error;
}
int dis_fatfs_sync(dis_fatfs_handle_t handle) { abort(); }
void dis_fatfs_make_path(dis_fatfs_handle_t h, const char *p, char *out, size_t len) { abort(); }
FRESULT f_stat(const TCHAR *path, FILINFO *info) { abort(); }

int ntfs_volume_get_free_space(ntfs_volume *vol)
{
    assert(vol == &volume);
    return -1;
}

static uint64_t open_test_handle(uint64_t ino, int flags, int directory)
{
    fuse_handle_t *h = malloc(sizeof(*h));
    assert(h);
    return register_handle(h, ino, flags, directory);
}

static void test_handle_lifetime(void)
{
    uint64_t ino = get_or_create_ino("/dir/file");
    uint64_t reader = open_test_handle(ino, O_RDONLY, 0);
    uint64_t writer = open_test_handle(ino, O_WRONLY, 0);
    uint64_t dir = open_test_handle(FUSE_ROOT_ID, O_RDONLY, 1);
    struct fuse_in_header request = {.uid = 1013, .nodeid = ino, .opcode = FUSE_GETATTR};
    assert(media_metadata_request(&request));
    request.opcode = FUSE_STATFS;
    assert(media_metadata_request(&request));
    request.opcode = FUSE_OPEN;
    assert(!media_metadata_request(&request));
    request.opcode = FUSE_SETATTR;
    assert(!media_metadata_request(&request));
    request.opcode = FUSE_GETATTR;
    request.uid = 10003;
    assert(!media_metadata_request(&request));
    request.uid = 1019;
    request.nodeid = FUSE_ROOT_ID;
    assert(!media_metadata_request(&request));
    request.nodeid = ino + 1;
    assert(!media_metadata_request(&request));
    request.nodeid = ino;
    assert(media_metadata_request(&request));
    const char *path;
    assert(reader != writer);
    assert(handle_path(reader, ino, 0, 1, &path) == -EBADF);
    assert(handle_path(writer, ino, 0, 0, &path) == -EBADF);
    assert(handle_path(writer, ino, 0, 1, &path) == 0);
    assert(handle_path(dir, FUSE_ROOT_ID, 0, 0, &path) == -EBADF);
    assert(handle_path(dir, FUSE_ROOT_ID, 1, 0, &path) == 0);
    assert(finish_handle(FUSE_RELEASE, reader, ino + 1) == -EBADF);
    rename_ino("/dir", "/new", 1);
    assert(!handle_path(reader, ino, 0, 0, &path) && !strcmp(path, "/new/file"));

    g_write_dirty = 1;
    sync_error = -1;
    assert(finish_handle(FUSE_FLUSH, writer, ino) == -EIO && g_write_dirty);
    sync_error = 0;
    assert(!finish_handle(FUSE_FLUSH, writer, ino) && !g_write_dirty);
    assert(!finish_handle(FUSE_FLUSH, writer, ino) && sync_calls == 2);
    assert(!finish_handle(FUSE_FSYNC, writer, ino) && sync_calls == 3);
    g_write_dirty = 1;
    sync_error = -1;
    assert(finish_handle(FUSE_RELEASE, writer, ino) == -EIO && g_write_dirty);
    assert(finish_handle(FUSE_RELEASE, writer, ino) == -EBADF);
    assert(handle_path(writer, ino, 0, 1, &path) == -EBADF);
    sync_error = 0;
    assert(!finish_handle(FUSE_FSYNCDIR, dir, FUSE_ROOT_ID) && !g_write_dirty);
    assert(!finish_handle(FUSE_RELEASEDIR, dir, FUSE_ROOT_ID));
    remove_ino("/new/file");
    uint64_t replacement = get_or_create_ino("/new/file");
    assert(handle_path(reader, ino, 0, 0, &path) == -ESTALE);
    assert(handle_path(reader, replacement, 0, 0, &path) == -EBADF);
    assert(!finish_handle(FUSE_RELEASE, reader, ino));
    assert(!media_metadata_request(&request));
    for (int i = 0; i < HANDLE_BUCKETS * 2; i++) {
        uint64_t id = open_test_handle(replacement, O_RDWR, 0);
        assert(!handle_path(id, replacement, 0, i % 2, &path));
    }
    clear_handles();
    for (int i = 0; i < HANDLE_BUCKETS; i++) assert(!g_handles[i]);
    clear_inodes();
}

static void test_inode_index(void)
{
    uint64_t dir = get_or_create_ino("/dir");
    uint64_t file = get_or_create_ino("/dir/sub/file");
    uint64_t other = get_or_create_ino("/dir2/file");
    uint64_t replaced = get_or_create_ino("/target");
    char path[64];
    for (int i = 0; i < INODE_HASH_SIZE + 2; i++) {
        snprintf(path, sizeof(path), "/extra/%d", i);
        uint64_t ino = get_or_create_ino(path);
        assert(!strcmp(path, get_path_by_ino(ino)));
    }
    rename_ino("/dir", "/moved", 1);
    assert(get_or_create_ino("/moved") == dir);
    assert(get_or_create_ino("/moved/sub/file") == file);
    assert(!strcmp(get_path_by_ino(other), "/dir2/file"));
    rename_ino("/moved/sub/file", "/target", 0);
    assert(!get_path_by_ino(replaced));
    assert(get_or_create_ino("/target") == file);
    remove_ino("/target");
    assert(!get_path_by_ino(file));
    assert(get_or_create_ino("/target") != file);
    clear_inodes();
    for (int i = 0; i < INODE_HASH_SIZE; i++)
        assert(!g_inode_table[i] && !g_by_ino[i]);
}

int main(void)
{
    test_inode_index();
    dis_ntfs_mount_t mount = { .vol = &volume };
    int64_t total, available;
    volume.nr_clusters = 100;
    volume.cluster_size = 4096;
    assert(dis_ntfs_get_space(&mount, &total, &available) != 0);
    NVolSetFreeSpaceKnown(&volume);
    assert(dis_ntfs_get_space(&mount, &total, &available) == 0);
    assert(total == 409600 && available == 0);
    volume.free_clusters = 101;
    assert(dis_ntfs_get_space(&mount, &total, &available) != 0);
    volume.nr_clusters = INT64_MAX;
    assert(dis_ntfs_get_space(&mount, &total, &available) != 0);
    g_fs_type = FS_TYPE_NTFS;
    g_fs.ntfs = &mount;
    test_handle_lifetime();
    inode.data_size = 67108877;
    inode.mft_no = 43;
    file_meta_t meta;
    assert(query_file_meta("/folder/file.bin", &meta) == 0);
    assert(meta.size == 67108877 && meta.ntfs_record == 43 && closes == 1);
    assert(query_file_meta("/missing", &meta) == -ENOENT && closes == 1);
    ntfs_inode *root = dis_ntfs_open_inode(g_fs.ntfs, "/");
    assert(root == &inode);
    ntfs_inode_close(root);
    g_fs.ntfs = NULL;
    assert(query_file_meta("/folder/file.bin", &meta) == -EINVAL && closes == 2);
    puts("FUSE NTFS mount adapter: PASS");
    return 0;
}
