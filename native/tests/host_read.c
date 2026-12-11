// Read-only image backend for the standalone verification tools.
#define _GNU_SOURCE 1
#include "dislocker/dislocker_priv.h"
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#ifdef __linux__
#include <linux/fs.h>
#include <sys/ioctl.h>
#endif

static const char *image_path;

void host_set_image(const char *path)
{
    image_path = path;
}

int dis_io_init(dis_ctx_t *ctx)
{
    ctx->fd = -1;
    if (!image_path) {
        dis_set_error("No image selected");
        return -EINVAL;
    }

    int fd = open(image_path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) {
        int error = errno;
        dis_set_error("Cannot open image: %s", strerror(error));
        return -error;
    }

    struct stat st;
    if (fstat(fd, &st) != 0) {
        int error = errno;
        close(fd);
        dis_set_error("Cannot inspect image: %s", strerror(error));
        return -error;
    }
    if (!S_ISREG(st.st_mode) && !S_ISBLK(st.st_mode)) {
        close(fd);
        dis_set_error("Expected an image file or block device");
        return -EINVAL;
    }
    ctx->fd = fd;
    return 0;
}

void dis_io_destroy(dis_ctx_t *ctx)
{
    if (ctx->fd >= 0) {
        close(ctx->fd);
        ctx->fd = -1;
    }
}

int dis_blk_read(dis_ctx_t *ctx, uint8_t *buf, off_t offset, size_t len)
{
    if (!ctx || ctx->fd < 0 || !buf || offset < 0 || len == 0 || len > INT_MAX) {
        dis_set_error("Invalid image read arguments");
        return -EINVAL;
    }
    ssize_t count;
    do {
        count = pread(ctx->fd, buf, len, offset);
    } while (count < 0 && errno == EINTR);
    if (count < 0) {
        int error = errno;
        dis_set_error("Image read failed: %s", strerror(error));
        return -error;
    }
    if ((size_t)count != len) {
        dis_set_error("Short image read at offset %lld: expected %zu bytes, got %zd",
            (long long)offset, len, count);
        return -EIO;
    }
    return (int)count;
}

uint64_t dis_blk_get_size(dis_ctx_t *ctx)
{
    struct stat st;
    if (!ctx || ctx->fd < 0 || fstat(ctx->fd, &st) != 0)
        return 0;
    if (S_ISREG(st.st_mode))
        return st.st_size >= 0 ? (uint64_t)st.st_size : 0;

#ifdef BLKGETSIZE64
    uint64_t size = 0;
    if (ioctl(ctx->fd, BLKGETSIZE64, &size) == 0)
        return size;
#endif
    return 0;
}

int dis_blk_write(dis_ctx_t *ctx, const uint8_t *buf, off_t offset, size_t len)
{
    (void)ctx;
    (void)buf;
    (void)offset;
    (void)len;
    dis_set_error("Host image backend is read-only");
    return -EROFS;
}

int dis_blk_write_raw(dis_ctx_t *ctx, const uint8_t *buf, off_t offset, size_t len)
{
    return dis_blk_write(ctx, buf, offset, len);
}

int dis_blk_sync(dis_ctx_t *ctx)
{
    return ctx && ctx->fd >= 0 ? 0 : -EBADF;
}

/* The image tools do not link or mount the filesystem drivers. */
int dis_ntfs_umount(void *vol_handle)
{
    (void)vol_handle;
    return -ENOTSUP;
}

int dis_fatfs_umount(void *vol_handle)
{
    (void)vol_handle;
    return -ENOTSUP;
}


