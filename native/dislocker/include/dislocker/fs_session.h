#ifndef BLD_FS_SESSION_H
#define BLD_FS_SESSION_H

#include "dislocker/ntfs3g_device.h"
#include "dislocker/fatfs_device.h"

/* Zero-initialize one owner per JNI slot or FUSE worker. The caller serializes
 * access and keeps the borrowed volume alive until all mounts are closed. */
typedef struct {
	dis_ntfs_handle_t ntfs;
	dis_fatfs_handle_t fatfs;
} dis_fs_session_t;

int dis_fs_mount_ntfs(dis_fs_session_t *fs, dis_ctx_t *ctx, int read_only);
int dis_fs_mount_fatfs(dis_fs_session_t *fs, dis_ctx_t *ctx, int read_only);
/* Borrow an active mount or perform a transient read-only query. */
int dis_fs_space(dis_fs_session_t *fs, dis_ctx_t *ctx, int ntfs, int64_t *total, int64_t *available);
int dis_fs_unmount_ntfs(dis_fs_session_t *fs);
int dis_fs_unmount_fatfs(dis_fs_session_t *fs);
int dis_fs_unmount_all(dis_fs_session_t *fs);

#endif
