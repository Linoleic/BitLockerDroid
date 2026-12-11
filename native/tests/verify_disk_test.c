/* Check the CLI exit status without opening an image or decrypting anything. */
#include <assert.h>
#include <errno.h>

#define main verify_disk_main
#include "verify_disk.c"
#undef main

struct _dis_ctx {
    int unused;
};

static dis_ctx_t session;
static int open_ok;
static int read_result;
static int ntfs;
static int closed;

void host_set_image(const char *path)
{
    assert(strcmp(path, "mock-image") == 0);
}

dis_ctx_t *dis_open_volume(const char *path, off_t offset, const uint8_t *password,
    size_t length, dis_session_info_t *info)
{
    assert(strcmp(path, "mock-image") == 0 && offset == 0);
    assert(password && length == 0);
    if (!open_ok)
        return NULL;
    *info = (dis_session_info_t){.sector_size = 512, .data_offset = 4096};
    return &session;
}

int dis_read_decrypted(dis_ctx_t *ctx, uint8_t *buffer, off_t offset, size_t size)
{
    assert(ctx == &session && offset == 4096 && size == 512);
    if (read_result > 0) {
        memset(buffer, 0, (size_t)read_result);
        if (ntfs)
            memcpy(buffer + 3, "NTFS    ", 8);
    }
    return read_result;
}

const char *dis_get_last_error(void)
{
    return "simulated I/O failure";
}

void dis_close_volume(dis_ctx_t *ctx)
{
    assert(ctx == &session);
    ++closed;
}

static void check_case(int open_success, int count, int signature_ok, int expected)
{
    char *args[] = {"verify_disk", "mock-image", "", NULL};
    open_ok = open_success;
    read_result = count;
    ntfs = signature_ok;
    closed = 0;
    int result = verify_disk_main(3, args);
    assert(result == expected);
    assert(closed == open_success);
}

int main(void)
{
    char *args[] = {"verify_disk", NULL};
    assert(verify_disk_main(1, args) == 2);
    check_case(0, 0, 0, EXIT_FAILURE);
    check_case(1, -EIO, 0, EXIT_FAILURE);
    check_case(1, 32, 1, EXIT_FAILURE);
    check_case(1, 512, 0, EXIT_FAILURE);
    check_case(1, 512, 1, EXIT_SUCCESS);
    puts("verify_disk exit status tests passed");
    return 0;
}
