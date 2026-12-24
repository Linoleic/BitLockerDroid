/* Filesystem mounts borrow a decrypted volume. Closing a mount never closes
 * the volume, which also permits a FUSE cache refresh without re-unlocking. */
#include "dislocker/fs_session.h"
#include <errno.h>

int dis_fs_mount_ntfs(dis_fs_session_t *fs, dis_ctx_t *ctx, int read_only)
{
	if (fs->ntfs)
		return -EBUSY;
	fs->ntfs = dis_ntfs_mount(ctx, read_only);
	return fs->ntfs ? 0 : -EIO;
}

int dis_fs_mount_fatfs(dis_fs_session_t *fs, dis_ctx_t *ctx, int read_only)
{
	if (fs->fatfs)
		return -EBUSY;
	fs->fatfs = dis_fatfs_mount(ctx, read_only);
	return fs->fatfs ? 0 : -EIO;
}

/* Both adapters consume the handle even if the final flush fails. */
int dis_fs_unmount_ntfs(dis_fs_session_t *fs)
{
	dis_ntfs_handle_t mount = fs->ntfs;
	fs->ntfs = NULL;
	return mount ? dis_ntfs_umount(mount) : 0;
}

int dis_fs_unmount_fatfs(dis_fs_session_t *fs)
{
	dis_fatfs_handle_t mount = fs->fatfs;
	fs->fatfs = NULL;
	return mount ? dis_fatfs_umount(mount) : 0;
}

int dis_fs_unmount_all(dis_fs_session_t *fs)
{
	int ntfs_error = dis_fs_unmount_ntfs(fs);
	int fatfs_error = dis_fs_unmount_fatfs(fs);
	return ntfs_error ? ntfs_error : fatfs_error;
}

int dis_fs_space(dis_fs_session_t *fs, dis_ctx_t *ctx, int ntfs, int64_t *total, int64_t *available)
{
	if (ntfs && fs->ntfs)
		return dis_ntfs_get_space(fs->ntfs, total, available);
	if (!ntfs && fs->fatfs)
		return dis_fatfs_get_space(fs->fatfs, total, available);
	if (fs->ntfs || fs->fatfs)
		return -EINVAL;

	dis_fs_session_t temp = {0};
	int rc = ntfs ? dis_fs_mount_ntfs(&temp, ctx, 1) : dis_fs_mount_fatfs(&temp, ctx, 1);
	if (rc) return rc;
	rc = ntfs ? dis_ntfs_get_space(temp.ntfs, total, available)
	          : dis_fatfs_get_space(temp.fatfs, total, available);
	int unmount = dis_fs_unmount_all(&temp);
	return rc ? rc : unmount;
}
