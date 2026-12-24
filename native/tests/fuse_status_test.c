/* Exercise status validation and cleanup ordering without root or a device. */
#define main fuse_daemon_main
#define dis_fs_unmount_all fake_unmount
#define dis_fs_mount_ntfs fake_mount_ntfs
#define dis_fs_mount_fatfs fake_mount_fatfs
#define dis_blk_sync fake_sync
#define dis_close_volume fake_close
#include "../daemon/fuse_daemon.c"
#undef main
#include <assert.h>

static int step, fail_unmount, fail_sync, fail_mount, refreshing;
static int status_reader = -1;
static void assert_unmarked(void) {
    struct stat st;
    assert(fstat(status_reader, &st) == 0 && st.st_size == 0);
}
int fake_unmount(dis_fs_session_t *fs) {
    (void)fs;
    if (refreshing) return fail_unmount;
    assert_unmarked();
    assert(step++ == 0);
    return fail_unmount;
}
int fake_sync(dis_ctx_t *ctx) {
    assert(ctx);
    assert_unmarked();
    assert(step++ == 1);
    return fail_sync;
}
void fake_close(dis_ctx_t *ctx) {
    assert(ctx);
    assert_unmarked();
    assert(step++ == 2);
}
int fake_mount_ntfs(dis_fs_session_t *fs, dis_ctx_t *ctx, int ro) {
    (void)fs; (void)ctx; (void)ro;
    return fail_mount;
}
int fake_mount_fatfs(dis_fs_session_t *fs, dis_ctx_t *ctx, int ro) {
    return fake_mount_ntfs(fs, ctx, ro);
}

static void run_finish_case(int unmount_error, int sync_error, int prior_error,
                            const char *expected) {
    char path[] = "/tmp/bld-fuse-status-XXXXXX";
    int fd = mkstemp(path);
    assert(fd >= 0);
    status_reader = fd;
    g_status_fd = open_status_file_at(AT_FDCWD, path, getuid());
    assert(g_status_fd >= 3);
    dis_ctx_t ctx = {0};
    g_dis_ctx = &ctx;
    g_failed = prior_error;
    g_mounted = 0;
    g_fuse_fd = -1;
    step = 0;
    fail_unmount = unmount_error;
    fail_sync = sync_error;
    sigset_t original;
    assert(sigprocmask(SIG_SETMASK, NULL, &original) == 0);
    int rc = finish_daemon(0);
    assert(sigprocmask(SIG_SETMASK, &original, NULL) == 0);
    assert(step == 3 && g_dis_ctx == NULL);
    assert((rc != 0) == (strcmp(expected, "ERROR") == 0));
    char value[8] = {0};
    assert(pread(fd, value, sizeof(value) - 1, 0) == (ssize_t)strlen(expected));
    assert(strcmp(value, expected) == 0);
    close(fd);
    assert(unlink(path) == 0);
}

int main(void) {
    char user[16];
    const char *pkg, *name;
    assert(status_path_parts("/data/user/0/com.bitlockerdroid/no_backup/fuse-status-123.status",
                             user, sizeof(user), &pkg, &name) == 0);
    assert(!strcmp(user, "0") && !strcmp(pkg, "com.bitlockerdroid") && !strcmp(name, "fuse-status-123.status"));
    assert(status_path_parts("/data/user/10/com.bitlockerdroid.debug/no_backup/fuse-status-9.status",
                             user, sizeof(user), &pkg, &name) == 0);
    assert(!strcmp(pkg, "com.bitlockerdroid.debug"));
    const char *bad[] = {
        "/tmp/fuse-status-1.status", "/data/user/0/com.bitlockerdroid/no_backup/../file",
        "/data/user/0/com.bitlockerdroid/no_backup/fuse-status-1.status/evil",
        "/data/user/0/com.bitlockerdroid/no_backup/fuse-status-.status",
        "/data/user/0/com.bitlockerdroid.evil/no_backup/fuse-status-1.status"
    };
    for (size_t i = 0; i < sizeof(bad)/sizeof(bad[0]); i++)
        assert(status_path_parts(bad[i], user, sizeof(user), &pkg, &name) != 0);

    char path[] = "/tmp/bld-status-check-XXXXXX";
    int fd = mkstemp(path);
    assert(fd >= 0);
    char linkname[128];
    snprintf(linkname, sizeof(linkname), "%s-link", path);
    assert(symlink(path, linkname) == 0);
    assert(open_status_file_at(AT_FDCWD, linkname, getuid()) < 0);
    assert(unlink(linkname) == 0);
    assert(link(path, linkname) == 0);
    assert(open_status_file_at(AT_FDCWD, path, getuid()) < 0);
    assert(unlink(linkname) == 0);
    assert(open_status_file_at(AT_FDCWD, path, getuid() + 1) < 0);
    /* A marker modified after startup must never be overwritten with success. */
    int status = open_status_file_at(AT_FDCWD, path, getuid());
    assert(status >= 3);
    assert(write(fd, "x", 1) == 1);
    assert(write_status(status, 0) < 0);
    char original[2] = {0};
    assert(pread(fd, original, sizeof(original), 0) == 1 && original[0] == 'x');
    close(status);
    assert(open_status_file_at(AT_FDCWD, path, getuid()) < 0);
    close(fd);
    assert(unlink(path) == 0);
    run_finish_case(0, 0, 0, "OK");
    run_finish_case(-1, 0, 0, "ERROR");
    run_finish_case(0, -1, 0, "ERROR");
    run_finish_case(0, 0, 1, "ERROR");
    assert(write_status(-1, 0) == 0); /* Legacy invocation. */
    refreshing = 1;
    fail_unmount = -1;
    g_failed = 0;
    g_running = 1;
    remount_fs_caches();
    assert(g_failed && !g_running);
    g_failed = 0;
    g_running = 1;
    fail_mount = -1;
    fail_unmount = 0;
    g_fs_type = FS_TYPE_NTFS;
    remount_fs_caches();
    assert(g_failed && !g_running);
    puts("FUSE exit status: PASS");
    return 0;
}
