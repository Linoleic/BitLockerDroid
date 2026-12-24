/* Exercise FUSE_STATFS replies without mounting or opening a device. */
#define main fuse_daemon_main
#include "../daemon/fuse_daemon.c"
#undef main
#include <assert.h>

static int query_result, ntfs_calls, fatfs_calls;
static int64_t query_total, query_free;
static char ntfs_handle, fatfs_handle;

int dis_ntfs_get_space(dis_ntfs_handle_t handle, int64_t *total, int64_t *free_bytes) {
    assert(handle == (dis_ntfs_handle_t)&ntfs_handle);
    ntfs_calls++;
    *total = query_total;
    *free_bytes = query_free;
    return query_result;
}

int dis_fatfs_get_space(dis_fatfs_handle_t handle, int64_t *total, int64_t *free_bytes) {
    assert(handle == &fatfs_handle);
    fatfs_calls++;
    *total = query_total;
    *free_bytes = query_free;
    return query_result;
}

static void check_reply(int expected_error, uint64_t blocks, uint64_t free_blocks) {
    int fds[2];
    assert(pipe(fds) == 0);
    struct fuse_in_header request = { .unique = 1234 };
    handle_fuse_statfs(fds[1], &request);
    close(fds[1]);
    struct fuse_out_header header;
    assert(read(fds[0], &header, sizeof(header)) == sizeof(header));
    assert(header.unique == request.unique && header.error == expected_error);
    if (expected_error) {
        assert(header.len == sizeof(header));
    } else {
        struct fuse_statfs_out out;
        assert(header.len == sizeof(header) + sizeof(out));
        assert(read(fds[0], &out, sizeof(out)) == sizeof(out));
        assert(out.st.bsize == 4096 && out.st.frsize == 4096);
        assert(out.st.blocks == blocks && out.st.bfree == free_blocks);
        assert(out.st.bavail == free_blocks && out.st.namelen == 255);
        assert(out.st.files == 0 && out.st.ffree == 0);
    }
    char extra;
    assert(read(fds[0], &extra, 1) == 0);
    close(fds[0]);
}

int main(void) {
    g_fs_type = FS_TYPE_NTFS;
    g_fs.ntfs = (dis_ntfs_handle_t)&ntfs_handle;
    query_total = 4096 * 100 + 512;
    query_free = 4096 * 73 + 512;
    check_reply(0, 100, 73);
    assert(ntfs_calls == 1 && fatfs_calls == 0);

    g_fs_type = FS_TYPE_FATFS;
    g_fs.fatfs = &fatfs_handle;
    query_total = INT64_MAX;
    query_free = 0;
    check_reply(0, (uint64_t)INT64_MAX / 4096, 0);
    assert(ntfs_calls == 1 && fatfs_calls == 1);

    query_result = -1;
    check_reply(-EIO, 0, 0);
    query_result = 0;
    query_total = 4096;
    query_free = 4097;
    check_reply(-EIO, 0, 0);
    query_free = -1;
    check_reply(-EIO, 0, 0);
    query_total = 0;
    query_free = 0;
    check_reply(-EIO, 0, 0);
    g_fs.fatfs = NULL;
    check_reply(-EIO, 0, 0);
    g_fs_type = 0;
    check_reply(-EIO, 0, 0);
    puts("FUSE statfs: PASS");
    return 0;
}
