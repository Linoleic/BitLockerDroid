/*
 * Cached FatFs write regression tests. All FatFs and block I/O entry points
 * below are fakes; no filesystem image or block device is opened.
 * Build from the repository root on a host with pthreads:
 *   cc -std=c11 -Wall -Wextra -I native/dislocker/include \
 *      -I native/third_party/mbedtls/include -I native/third_party/fatfs \
 *      native/tests/fatfs_sync_test.c -pthread -o fatfs-sync-test
 */
#define _GNU_SOURCE 1
#include <assert.h>
#include <pthread.h>
#include <time.h>
#ifdef _WIN32
static struct tm *localtime_r(const time_t *value, struct tm *result) {
    return localtime_s(result, value) == 0 ? result : NULL;
}
#endif
#include "../dislocker/src/fatfs_device.c"

enum dir_fault { NO_FAULT, OPEN_DIR, READ_DIR, DELETE_CHILD, CLOSE_DIR };
static enum dir_fault dir_fault;
static int dir_closes, dir_reads;
static int close_fails;
static int block_sync_fails;
static FRESULT seek_result;
static FRESULT write_result;
static int short_write;
static int close_calls;
static int open_calls;
static int mutation_calls;
static int block_sync_calls;
static int pending_tail;
static int persisted_tail;
static dis_ctx_t test_ctx;
static fatfs_slot_t test_slot;

static void reset_test(void) {
    memset(&test_ctx, 0, sizeof(test_ctx));
    memset(&test_slot, 0, sizeof(test_slot));
    test_slot.ctx = &test_ctx;
    test_slot.write_fil_open = 1;
    strcpy(test_slot.write_path, "0:/original");
    test_slot.write_fil.obj.fs = &test_slot.fs;
    test_slot.write_fil.buf[0] = 0x5a;
    dir_fault = NO_FAULT;
    dir_closes = dir_reads = 0;
    close_fails = 0;
    block_sync_fails = 0;
    seek_result = FR_OK;
    write_result = FR_OK;
    short_write = 0;
    close_calls = open_calls = mutation_calls = block_sync_calls = 0;
    pending_tail = 1;
    persisted_tail = 0;
}

FRESULT f_sync(FIL *fil) {
    if (close_fails) return FR_DISK_ERR;
    if (pending_tail) {
        persisted_tail = fil->buf[0];
        pending_tail = 0;
    }
    return FR_OK;
}

/* Match f_close's contract: failed f_sync retains the open, dirty FIL. */
FRESULT f_close(FIL *fil) {
    close_calls++;
    FRESULT result = f_sync(fil);
    if (result == FR_OK) fil->obj.fs = NULL;
    return result;
}

int dis_blk_sync(dis_ctx_t *ctx) {
    assert(ctx == &test_ctx);
    block_sync_calls++;
    return block_sync_fails ? -1 : 0;
}

FRESULT f_open(FIL *fil, const TCHAR *path, BYTE mode) {
    (void)path;
    (void)mode;
    open_calls++;
    memset(fil, 0, sizeof(*fil));
    fil->obj.fs = &test_slot.fs;
    return FR_OK;
}

FRESULT f_lseek(FIL *fil, FSIZE_t offset) {
    (void)fil;
    (void)offset;
    return seek_result;
}

FRESULT f_write(FIL *fil, const void *buffer, UINT count, UINT *written) {
    (void)fil;
    (void)buffer;
    *written = short_write && count > 0 ? count - 1 : count;
    return write_result;
}

FRESULT f_unlink(const TCHAR *path) {
    mutation_calls++;
    if (dir_fault && !strcmp(path, "0:/tree") && mutation_calls == 1) return FR_DENIED;
    if (dir_fault == DELETE_CHILD && !strcmp(path, "0:/tree/file")) {
        return FR_DISK_ERR;
    }
    return FR_OK;
}

FRESULT f_rename(const TCHAR *old_path, const TCHAR *new_path) {
    (void)old_path;
    (void)new_path;
    mutation_calls++;
    return FR_OK;
}

FRESULT f_truncate(FIL *fil) {
    (void)fil;
    mutation_calls++;
    return FR_OK;
}

FRESULT f_mount(FATFS *fs, const TCHAR *path, BYTE opt) {
    assert(!fs && !opt); (void)path; return FR_OK;
}
FRESULT f_mkdir(const TCHAR *path) { (void)path; return FR_OK; }
FRESULT f_opendir(DIR *dir, const TCHAR *path) {
    (void)path;
    memset(dir, 0, sizeof(*dir));
    return dir_fault == OPEN_DIR ? FR_DISK_ERR : FR_OK;
}
FRESULT f_closedir(DIR *dir) {
    (void)dir;
    dir_closes++;
    return dir_fault == CLOSE_DIR ? FR_DISK_ERR : FR_OK;
}
FRESULT f_readdir(DIR *dir, FILINFO *info) {
    (void)dir;
    memset(info, 0, sizeof(*info));
    if (dir_fault == DELETE_CHILD && !dir_reads++) strcpy(info->fname, "file");
    return dir_fault == READ_DIR ? FR_DISK_ERR : FR_OK;
}
FRESULT f_getfree(const TCHAR *path, DWORD *clusters, FATFS **fs) {
    (void)path;
    *clusters = 3;
    return FR_OK;
}
int dis_read_decrypted(dis_ctx_t *ctx, uint8_t *buf, off_t offset, size_t size) {
    (void)ctx; (void)buf; (void)offset; (void)size; abort();
}
int dis_write_encrypted(dis_ctx_t *ctx, const uint8_t *buf, off_t offset, size_t size) {
    (void)ctx; (void)buf; (void)offset; (void)size; abort();
}

static void assert_cache_retained(const FIL *original) {
    assert(test_slot.write_fil_open);
    assert(strcmp(test_slot.write_path, "0:/original") == 0);
    assert(memcmp(&test_slot.write_fil, original, sizeof(*original)) == 0);
    assert(pending_tail && !persisted_tail);
}

static void test_failed_sync_can_retry(void) {
    reset_test();
    FIL original = test_slot.write_fil;
    close_fails = 1;
    assert(dis_fatfs_sync(&test_slot) == -EIO);
    assert_cache_retained(&original);
    assert(dis_fatfs_sync(&test_slot) == -EIO);
    assert_cache_retained(&original);
    assert(close_calls == 2 && block_sync_calls == 2);
    close_fails = 0;
    assert(dis_fatfs_sync(&test_slot) == 0);
    assert(close_calls == 3 && block_sync_calls == 3);
    assert(!test_slot.write_fil_open && !test_slot.write_path[0]);
    assert(!pending_tail && persisted_tail == 0x5a);
    assert(dis_fatfs_sync(&test_slot) == 0);
    assert(close_calls == 3 && block_sync_calls == 4);
}

static void test_block_sync_failure_is_reported(void) {
    reset_test();
    block_sync_fails = 1;
    assert(dis_fatfs_sync(&test_slot) == -EIO);
    assert(!test_slot.write_fil_open && persisted_tail == 0x5a);
    block_sync_fails = 0;
    assert(dis_fatfs_sync(&test_slot) == 0);
    assert(close_calls == 1 && block_sync_calls == 2);
}

static void test_failed_close_blocks_cache_replacement(void) {
    reset_test();
    FIL original = test_slot.write_fil;
    close_fails = 1;
    uint8_t byte = 1;
    assert(dis_fatfs_write(&test_slot, "/other", 0, &byte, 1) == -EIO);
    assert_cache_retained(&original);
    assert(!open_calls);
    assert(dis_fatfs_delete(&test_slot, "/original") == -EIO);
    assert_cache_retained(&original);
    assert(dis_fatfs_rename(&test_slot, "/original", "/other") == -EIO);
    assert_cache_retained(&original);
    assert(dis_fatfs_truncate(&test_slot, "/original", 0) == -EIO);
    assert_cache_retained(&original);
    assert(!mutation_calls && !open_calls);
    close_fails = 0;
    assert(dis_fatfs_write(&test_slot, "/other", 0, &byte, 1) == 1);
    assert(open_calls == 1 && persisted_tail == 0x5a);
    assert(strcmp(test_slot.write_path, "0:/other") == 0);
}

static void test_write_error_cleanup_preserves_failed_close(void) {
    for (int failure = 0; failure < 3; failure++) {
        reset_test();
        FIL original = test_slot.write_fil;
        close_fails = 1;
        if (failure == 0) seek_result = FR_DISK_ERR;
        if (failure == 1) write_result = FR_DISK_ERR;
        if (failure == 2) short_write = 1;
        uint8_t byte = 1;
        assert(dis_fatfs_write(&test_slot, "/original", 0, &byte, 1) == -EIO);
        assert_cache_retained(&original);
        close_fails = 0;
        if (failure < 2) assert(dis_fatfs_sync(&test_slot) == -EIO);
        assert(dis_fatfs_sync(&test_slot) == 0);
        assert(!pending_tail && persisted_tail == 0x5a);
    }
    reset_test();
    short_write = 1;
    uint8_t byte = 1;
    assert(dis_fatfs_write(&test_slot, "/original", 0, &byte, 1) == -ENOSPC);
    assert(!test_slot.write_fil_open && persisted_tail == 0x5a);
}

static void test_metadata_close_retry(void) {
    for (int op = 0; op < 3; ++op) {
        reset_test();
        test_slot.write_fil_open = 0;
        close_fails = 1;
        int64_t result = op == 0 ? dis_fatfs_create(&test_slot, "/", "new", 0)
            : dis_fatfs_truncate(&test_slot, "/original", op == 1 ? 0 : 10);
        assert(result == -EIO && test_slot.write_fil_open && test_slot.close_pending);
        assert(dis_fatfs_create(&test_slot, "/", "other", 0) == -EIO);
        uint8_t byte = 1;
        assert(dis_fatfs_write(&test_slot, "/original", 0, &byte, 1) == -EIO);
        assert(open_calls == 1);
        close_fails = 0;
        assert(dis_fatfs_sync(&test_slot) == 0);
        assert(!test_slot.write_fil_open && !test_slot.close_pending);
    }
}

static void test_umount_reports_outstanding_error(void) {
    reset_test();
    test_slot.in_use = 1;
    write_result = FR_DISK_ERR;
    uint8_t byte = 1;
    assert(dis_fatfs_write(&test_slot, "/original", 0, &byte, 1) == -EIO);
    assert(dis_fatfs_umount(&test_slot) == -EIO);
    assert(!test_slot.in_use && !test_slot.ctx);
}

static void test_data_failure_survives_cleanup(void) {
    reset_test();
    write_result = FR_DISK_ERR;
    uint8_t byte = 1;
    assert(dis_fatfs_write(&test_slot, "/original", 0, &byte, 1) == -EIO);
    assert(!test_slot.write_fil_open);
    block_sync_fails = 1;
    assert(dis_fatfs_sync(&test_slot) == -EIO);
    block_sync_fails = 0;
    assert(dis_fatfs_sync(&test_slot) == -EIO);
    assert(dis_fatfs_sync(&test_slot) == 0);
}

static void test_directory_errors(void) {
    for (int fault = OPEN_DIR; fault <= CLOSE_DIR; ++fault) {
        reset_test();
        dir_fault = fault;
        assert(dis_fatfs_delete(&test_slot, "/tree") == -EIO);
        assert(mutation_calls == (fault == DELETE_CHILD ? 2 : 1));
        assert(dir_closes == (fault == OPEN_DIR ? 0 : 1));
        if (fault == OPEN_DIR || fault == CLOSE_DIR)
            assert(dis_fatfs_create(&test_slot, "/", "tree", 1) == -EIO);
    }
}

int main(void) {
    test_directory_errors();
    test_metadata_close_retry();
    test_data_failure_survives_cleanup();
    test_umount_reports_outstanding_error();
    int64_t total, available;
    test_slot.fs.csize = 8;
#if FF_MAX_SS != FF_MIN_SS
    test_slot.fs.ssize = 512;
#endif
    test_slot.fs.n_fatent = 12;
    assert(dis_fatfs_get_space(&test_slot, &total, &available) == 0);
    assert(available > 0 && total * 3 == available * 10);
    test_slot.fs.n_fatent = 4;
    assert(dis_fatfs_get_space(&test_slot, &total, &available) != 0);
    test_failed_sync_can_retry();
    test_block_sync_failure_is_reported();
    test_failed_close_blocks_cache_replacement();
    test_write_error_cleanup_preserves_failed_close();
    puts("fatfs_sync_test: all tests passed");
    return 0;
}
