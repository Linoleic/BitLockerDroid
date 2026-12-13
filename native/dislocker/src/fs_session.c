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
