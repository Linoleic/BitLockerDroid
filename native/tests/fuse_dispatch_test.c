/* Exercise the production FUSE file-request dispatcher with wire-format
 * requests and socket replies. Filesystem calls terminate at small NTFS fakes. */
#define main fuse_daemon_main
#include "../daemon/fuse_daemon.c"
#undef main
#include <assert.h>
#include <sys/socket.h>

static ntfs_inode inode;
static ntfs_attr attr;
static int sync_calls, rename_calls, write_calls, close_calls;
static char current_path[64] = "/file";

ntfs_inode *dis_ntfs_open_inode(dis_ntfs_handle_t h, const char *path) {
    assert(h == g_fs.ntfs);
    if (!strcmp(path, current_path)) return &inode;
    errno = ENOENT;
    return NULL;
}
int ntfs_inode_close(ntfs_inode *ni) { assert(ni == &inode); close_calls++; return 0; }
ntfs_attr *ntfs_attr_open(ntfs_inode *ni, ATTR_TYPES type, ntfschar *name, u32 len) {
    assert(ni == &inode && type == AT_DATA && !name && !len); return &attr;
}
void ntfs_attr_close(ntfs_attr *na) { assert(na == &attr); }
s64 ntfs_attr_pread(ntfs_attr *na, s64 off, s64 count, void *buf) {
    assert(na == &attr && off == 2 && count >= 3); memcpy(buf, "xyz", 3); return 3;
}
int64_t dis_ntfs_write(dis_ntfs_handle_t h, const char *path, int64_t off,
                       const uint8_t *buf, int64_t count) {
    assert(h == g_fs.ntfs && !strcmp(path, current_path) && off == 4);
    assert(count == 3 && !memcmp(buf, "abc", 3)); write_calls++; return count;
}
int dis_ntfs_rename(dis_ntfs_handle_t h, const char *old_path, const char *new_path) {
    assert(h == g_fs.ntfs && !strcmp(old_path, current_path));
    snprintf(current_path, sizeof(current_path), "%s", new_path); rename_calls++; return 0;
}
int dis_ntfs_delete(dis_ntfs_handle_t h, const char *path) { (void)h; (void)path; abort(); }
int64_t dis_ntfs_truncate(dis_ntfs_handle_t h, const char *path, int64_t size) {
    (void)h; (void)path; (void)size; abort();
}
int dis_ntfs_sync(dis_ntfs_handle_t h) { assert(h == g_fs.ntfs); sync_calls++; return 0; }
int dis_fatfs_sync(dis_fatfs_handle_t h) { (void)h; abort(); }
void dis_fatfs_make_path(dis_fatfs_handle_t h, const char *p, char *out, size_t n) {
    (void)h; (void)p; (void)out; (void)n; abort();
}
int dis_fatfs_rename(dis_fatfs_handle_t h, const char *a, const char *b) {
    (void)h; (void)a; (void)b; abort();
}
int64_t dis_fatfs_write(dis_fatfs_handle_t h, const char *p, int64_t o,
                        const uint8_t *b, int64_t n) {
    (void)h; (void)p; (void)o; (void)b; (void)n; abort();
}
int64_t dis_fatfs_truncate(dis_fatfs_handle_t h, const char *p, int64_t n) {
    (void)h; (void)p; (void)n; abort();
}
FRESULT f_stat(const TCHAR *p, FILINFO *f) { (void)p; (void)f; abort(); }
FRESULT f_open(FIL *f, const TCHAR *p, BYTE m) { (void)f; (void)p; (void)m; abort(); }
FRESULT f_close(FIL *f) { (void)f; abort(); }
FRESULT f_read(FIL *f, void *b, UINT n, UINT *r) { (void)f; (void)b; (void)n; (void)r; abort(); }
FRESULT f_lseek(FIL *f, FSIZE_t o) { (void)f; (void)o; abort(); }
FRESULT f_unlink(const TCHAR *p) { (void)p; abort(); }
FRESULT f_opendir(DIR *d, const TCHAR *p) { (void)d; (void)p; abort(); }
FRESULT f_readdir(DIR *d, FILINFO *f) { (void)d; (void)f; abort(); }
FRESULT f_closedir(DIR *d) { (void)d; abort(); }
int ntfs_check_empty_dir(ntfs_inode *ni) { (void)ni; abort(); }

static struct fuse_out_header receive_reply(int fd, void *payload, size_t capacity) {
    unsigned char bytes[sizeof(struct fuse_out_header) + 256];
    ssize_t n = read(fd, bytes, sizeof(bytes));
    assert(n >= (ssize_t)sizeof(struct fuse_out_header));
    struct fuse_out_header out;
    memcpy(&out, bytes, sizeof(out));
    assert(out.len == (uint32_t)n);
    size_t body = (size_t)n - sizeof(out);
    assert(body <= capacity);
    if (body) memcpy(payload, bytes + sizeof(out), body);
    return out;
}

static struct fuse_out_header send_request(int peer, int daemon_fd, uint32_t opcode,
                                            uint64_t ino, uint64_t unique,
                                            void *body, size_t body_size,
                                            void *reply, size_t reply_size) {
    struct fuse_in_header in = {.len = sizeof(in) + body_size, .opcode = opcode,
                                .unique = unique, .nodeid = ino};
    assert(dispatch_file_request(daemon_fd, &in, body));
    struct fuse_out_header out = receive_reply(peer, reply, reply_size);
    assert(out.unique == unique);
    return out;
}

int main(void) {
    int sv[2]; assert(socketpair(AF_UNIX, SOCK_SEQPACKET, 0, sv) == 0);
    dis_ntfs_handle_t mount = (dis_ntfs_handle_t)&inode;
    g_fs_type = FS_TYPE_NTFS; g_fs.ntfs = mount; g_read_only = 0;
    inode.data_size = 3; inode.mft_no = 7;
    uint64_t ino = get_or_create_ino("/file");
    struct fuse_open_in open_in = {.flags = O_RDWR};
    struct fuse_open_out open_out;
    struct fuse_out_header out = send_request(sv[1], sv[0], FUSE_OPEN, ino, 11,
        &open_in, sizeof(open_in), &open_out, sizeof(open_out));
    assert(out.error == 0 && out.len == sizeof(out) + sizeof(open_out) && open_out.fh);

    unsigned char write_data[sizeof(struct fuse_write_in) + 3] = {0};
    struct fuse_write_in *win = (struct fuse_write_in *)write_data;
    win->fh = open_out.fh; win->offset = 4; win->size = 3;
    memcpy(write_data + sizeof(*win), "abc", 3);
    struct fuse_write_out write_out;
    out = send_request(sv[1], sv[0], FUSE_WRITE, ino, 12, write_data,
                       sizeof(write_data), &write_out, sizeof(write_out));
    assert(out.error == 0 && write_out.size == 3 && write_calls == 1 && g_write_dirty);

    struct { struct fuse_rename_in in; char names[16]; } rename_in = {0};
    rename_in.in.newdir = FUSE_ROOT_ID;
    memcpy(rename_in.names, "file\0moved\0", 11);
    out = send_request(sv[1], sv[0], FUSE_RENAME, FUSE_ROOT_ID, 13, &rename_in,
                       sizeof(rename_in.in) + 11, NULL, 0);
    assert(out.error == 0 && rename_calls == 1 && !strcmp(get_path_by_ino(ino), "/moved"));

    struct fuse_read_in read_in = {.fh = open_out.fh, .offset = 2, .size = 8};
    char read_data[8] = {0};
    out = send_request(sv[1], sv[0], FUSE_READ, ino, 14, &read_in,
                       sizeof(read_in), read_data, sizeof(read_data));
    assert(out.error == 0 && out.len == sizeof(out) + 3 && !memcmp(read_data, "xyz", 3));

    uint64_t fh = open_out.fh;
    out = send_request(sv[1], sv[0], FUSE_RELEASE, ino, 15, &fh, sizeof(fh), NULL, 0);
    assert(out.error == 0 && finish_handle(FUSE_RELEASE, fh, ino) == -EBADF);
    assert(sync_calls >= 1);

    /* Failed OPEN reply must reclaim the just-registered handle. */
    int failed[2]; assert(socketpair(AF_UNIX, SOCK_SEQPACKET, 0, failed) == 0);
    close(failed[1]);
    struct fuse_in_header failed_open = {.opcode = FUSE_OPEN, .unique = 16, .nodeid = ino};
    assert(dispatch_file_request(failed[0], &failed_open, &open_in));
    for (size_t i = 0; i < HANDLE_BUCKETS; ++i) assert(g_handles[i] == NULL);
    close(failed[0]);

    clear_handles(); clear_inodes(); close(sv[0]); close(sv[1]);
    puts("FUSE request dispatch: PASS");
    return 0;
}
