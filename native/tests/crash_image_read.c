/* Read-only filesystem verification for the host crash-image tests. */
#define _GNU_SOURCE 1
#include <errno.h>
#include <limits.h>
#include <stdint.h>
#include <string.h>

#include "dislocker/ntfs3g_device.h"
#include "dislocker/fatfs_device.h"
#include "ntfs-3g/attrib.h"
#include "ntfs-3g/inode.h"
#include "ntfs-3g/layout.h"
#include "ff.h"

/* Return the full file length, or a negative errno. Never return a prefix. */
int crash_read_file(dis_ctx_t *ctx, int ntfs, const char *path,
                    uint8_t *buf, size_t capacity)
{
    int result = -EIO;
    if (!ctx || !path || path[0] != '/' || (!buf && capacity))
        return -EINVAL;

    if (ntfs) {
        dis_ntfs_handle_t mount = dis_ntfs_mount(ctx, 1);
        ntfs_inode *inode = NULL;
        ntfs_attr *attr = NULL;
        size_t done = 0;
        if (!mount) return -EIO;
        inode = dis_ntfs_open_inode(mount, path);
        if (!inode) {
            result = errno == ENOENT ? -ENOENT : -EIO;
            goto ntfs_out;
        }
        attr = ntfs_attr_open(inode, AT_DATA, NULL, 0);
        if (!attr) goto ntfs_out;
        if (attr->data_size < 0) goto ntfs_out;
        if ((uint64_t)attr->data_size > capacity || attr->data_size > INT_MAX) {
            result = -EFBIG;
            goto ntfs_out;
        }
        while (done < (size_t)attr->data_size) {
            size_t count = (size_t)attr->data_size - done;
            if (count > 65536) count = 65536;
            s64 n = ntfs_attr_pread(attr, (s64)done, (s64)count, buf + done);
            if (n <= 0 || (uint64_t)n > count) goto ntfs_out;
            done += (size_t)n;
        }
        result = (int)done;
ntfs_out:
        if (attr) ntfs_attr_close(attr);
        if (inode && ntfs_inode_close(inode) != 0) result = -EIO;
        if (dis_ntfs_umount(mount) != 0) result = -EIO;
    } else {
        dis_fatfs_handle_t mount = dis_fatfs_mount(ctx, 1);
        char ff_path[1024];
        FIL file;
        FRESULT fr;
        size_t done = 0;
        if (!mount) return -EIO;
        /* Reserve space for the logical drive prefix and terminating NUL. */
        if (strlen(path) > sizeof(ff_path) - 3) {
            result = -ENAMETOOLONG;
            goto fat_out;
        }
        dis_fatfs_make_path(mount, path, ff_path, sizeof(ff_path));
        fr = f_open(&file, ff_path, FA_READ);
        if (fr != FR_OK) {
            result = (fr == FR_NO_FILE || fr == FR_NO_PATH) ? -ENOENT : -EIO;
            goto fat_out;
        }
        if ((uint64_t)f_size(&file) > capacity || (uint64_t)f_size(&file) > INT_MAX) {
            result = -EFBIG;
            goto fat_close;
        }
        while (done < (size_t)f_size(&file)) {
            size_t count = (size_t)f_size(&file) - done;
            UINT got = 0;
            if (count > 65536) count = 65536;
            if (f_read(&file, buf + done, (UINT)count, &got) != FR_OK ||
                !got || got > count) goto fat_close;
            done += got;
        }
        result = (int)done;
fat_close:
        if (f_close(&file) != FR_OK) result = -EIO;
fat_out:
        if (dis_fatfs_umount(mount) != 0) result = -EIO;
    }
    return result;
}
