/*
 * ntfs3g_device.c -- Custom ntfs_device_operations implementation for libntfs-3g
 * that transparently routes read/write through dislocker's AES-CBC/XTS encryption
 * and enforces the write barrier.
 */
#define _GNU_SOURCE 1
#include "dislocker/ntfs3g_device.h"
#include "dislocker/dislocker_priv.h"

#include <errno.h>
#include <string.h>
#include <stdlib.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <linux/fs.h>
#include <pthread.h>

#include "ntfs-3g/types.h"
#include "ntfs-3g/device.h"
#include "ntfs-3g/volume.h"
#include "ntfs-3g/dir.h"
#include "ntfs-3g/attrib.h"
#include "ntfs-3g/inode.h"
#include "ntfs-3g/unistr.h"
#include "ntfs-3g/layout.h"

#ifdef __ANDROID__
#include <android/log.h>
#define DLOG(...) __android_log_print(ANDROID_LOG_INFO, "BitLockerNtfs3g", __VA_ARGS__)
#else
#define DLOG(...) do { fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#endif

/* Forward declaration */
static struct ntfs_device_operations dislocker_ntfs_ops;

static int dislocker_dev_open(struct ntfs_device *dev, int flags)
{
	if (!dev || !dev->d_private) {
		errno = EINVAL;
		return -1;
	}
	set_ndev_flag(dev, Open);
	if ((flags & O_ACCMODE) == O_RDONLY)
		set_ndev_flag(dev, ReadOnly);
	return 0;
}

static int dislocker_dev_close(struct ntfs_device *dev)
{
	if (!dev) {
		errno = EINVAL;
		return -1;
	}
	clear_ndev_flag(dev, Open);
	return 0;
}

static s64 dislocker_dev_seek(struct ntfs_device *dev, s64 offset, int whence)
{
	if (whence == SEEK_SET)
		return offset;
	return -1;
}

static s64 dislocker_dev_read(struct ntfs_device *dev, void *buf, s64 count)
{
	errno = ENOSYS;
	return -1;
}

static s64 dislocker_dev_write(struct ntfs_device *dev, const void *buf, s64 count)
{
	errno = ENOSYS;
	return -1;
}

static uint64_t dislocker_header_bytes(const dis_ctx_t *ctx)
{
	if (ctx->information && ctx->information->nb_backup_sectors > 0 && ctx->sector_size > 0) {
		return (uint64_t)ctx->information->nb_backup_sectors * ctx->sector_size;
	}
	return 8192ULL;
}

static s64 dislocker_dev_pread(struct ntfs_device *dev, void *buf, s64 count, s64 offset)
{
	if (!dev || !dev->d_private || !buf || count < 0 || offset < 0) {
		errno = EINVAL;
		return -1;
	}
	if (count == 0)
		return 0;

	dis_ctx_t *ctx = (dis_ctx_t *)dev->d_private;
	uint64_t header_bytes = dislocker_header_bytes(ctx);
	uint8_t *out = (uint8_t *)buf;
	s64 total_read = 0;

	if ((uint64_t)offset < header_bytes && ctx->information && ctx->information->boot_sectors_backup > 0) {
		uint64_t avail = header_bytes - (uint64_t)offset;
		size_t first_len = ((uint64_t)count < avail) ? (size_t)count : (size_t)avail;
		off_t target_offset = (off_t)((uint64_t)offset + ctx->information->boot_sectors_backup);
		int ret = dis_read_decrypted(ctx, out, target_offset, first_len);
		if (ret < 0) {
			errno = EIO;
			return -1;
		}
		total_read += ret;
		if ((size_t)ret < first_len || total_read == count)
			return total_read;
	}

	size_t rem = (size_t)(count - total_read);
	off_t rem_offset = (off_t)(offset + total_read);
	int ret = dis_read_decrypted(ctx, out + total_read, rem_offset, rem);
	if (ret < 0) {
		if (total_read > 0)
			return total_read;
		errno = EIO;
		return -1;
	}
	return total_read + ret;
}

static s64 dislocker_dev_pwrite(struct ntfs_device *dev, const void *buf, s64 count, s64 offset)
{
	if (!dev || !dev->d_private || !buf || count < 0 || offset < 0) {
		errno = EINVAL;
		return -1;
	}
	if (NDevReadOnly(dev)) {
		errno = EROFS;
		return -1;
	}
	if (count == 0)
		return 0;

	dis_ctx_t *ctx = (dis_ctx_t *)dev->d_private;
	uint64_t header_bytes = dislocker_header_bytes(ctx);
	const uint8_t *in = (const uint8_t *)buf;
	s64 total_written = 0;

	if ((uint64_t)offset < header_bytes && ctx->information && ctx->information->boot_sectors_backup > 0) {
		uint64_t avail = header_bytes - (uint64_t)offset;
		size_t first_len = ((uint64_t)count < avail) ? (size_t)count : (size_t)avail;
		off_t target_offset = (off_t)((uint64_t)offset + ctx->information->boot_sectors_backup);
		int ret = dis_write_encrypted(ctx, in, target_offset, first_len);
		if (ret < 0) {
			errno = (ret == -EPERM) ? EPERM : EIO;
			return -1;
		}
		total_written += ret;
		if ((size_t)ret < first_len || total_written == count)
			return total_written;
	}

	size_t rem = (size_t)(count - total_written);
	off_t rem_offset = (off_t)(offset + total_written);
	int ret = dis_write_encrypted(ctx, in + total_written, rem_offset, rem);
	if (ret < 0) {
		if (total_written > 0)
			return total_written;
		errno = (ret == -EPERM) ? EPERM : EIO;
		return -1;
	}
	return total_written + ret;
}

static int dislocker_dev_sync(struct ntfs_device *dev)
{
	if (!dev || !dev->d_private)
		return 0;
	/* libntfs-3g calls the device sync operation unconditionally at unmount.
	 * A read-only device with no writes has nothing to flush. Keep the barrier
	 * for writable devices and for a read-only mount temporarily made writable
	 * by repair, whose writes set the device's Dirty flag. */
	if (NDevReadOnly(dev) && !NDevDirty(dev))
		return 0;
	dis_ctx_t *ctx = (dis_ctx_t *)dev->d_private;
	return dis_blk_sync(ctx);
}

static int dislocker_dev_stat(struct ntfs_device *dev, struct stat *sbuf)
{
	if (!dev || !dev->d_private || !sbuf) {
		errno = EINVAL;
		return -1;
	}
	dis_ctx_t *ctx = (dis_ctx_t *)dev->d_private;

	memset(sbuf, 0, sizeof(*sbuf));
	sbuf->st_mode = S_IFBLK | 0600;
	sbuf->st_size = (off_t)ctx->volume_size;
	return 0;
}

static int dislocker_dev_ioctl(struct ntfs_device *dev, unsigned long request, void *argp)
{
	if (!dev || !dev->d_private) {
		errno = EINVAL;
		return -1;
	}
	dis_ctx_t *ctx = (dis_ctx_t *)dev->d_private;

	if (request == BLKSSZGET && argp) {
		*(int *)argp = (int)ctx->sector_size;
		return 0;
	}
	if (request == BLKGETSIZE64 && argp) {
		*(uint64_t *)argp = ctx->volume_size;
		return 0;
	}
	errno = ENOTTY;
	return -1;
}

static struct ntfs_device_operations dislocker_ntfs_ops = {
	.open   = dislocker_dev_open,
	.close  = dislocker_dev_close,
	.seek   = dislocker_dev_seek,
	.read   = dislocker_dev_read,
	.write  = dislocker_dev_write,
	.pread  = dislocker_dev_pread,
	.pwrite = dislocker_dev_pwrite,
	.sync   = dislocker_dev_sync,
	.stat   = dislocker_dev_stat,
	.ioctl  = dislocker_dev_ioctl,
};

/* ---------------- High-Level Bridge APIs ---------------- */

typedef struct {
	char path[1024];
	ntfs_inode *ni;
	ntfs_attr *na;
	int pending_inode_sync;
} ntfs_write_cache_t;

typedef struct dis_ntfs_mount {
	ntfs_volume *vol;
	ntfs_write_cache_t cache;
	pthread_mutex_t write_lock;
} dis_ntfs_mount_t;

static int dis_ntfs_finish_writer_locked(ntfs_write_cache_t *cache, int unmounting)
{
	int result = 0;
	if (cache->na) {
		ntfs_attr_close(cache->na);
		cache->na = NULL;
	}
	if (cache->ni) {
		if (ntfs_inode_sync(cache->ni) != 0) {
			/* A failed FILE_NAME update must survive a normal flush.
			 * With na closed, even same-path writes retry this inode
			 * before opening another writer. Unmount consumes the mount. */
			if (!unmounting && NInoFileNameDirty(cache->ni)) {
				cache->pending_inode_sync = 1;
				return -EIO;
			}
			result = -EIO;
		}
		if (ntfs_inode_close(cache->ni) != 0) result = -EIO;
		cache->ni = NULL;
	}
	cache->pending_inode_sync = 0;
	cache->path[0] = '\0';
	return result;
}

static int dis_ntfs_flush_write_cache_locked(ntfs_write_cache_t *cache)
{
	return dis_ntfs_finish_writer_locked(cache, 0);
}

dis_ntfs_handle_t dis_ntfs_mount(dis_ctx_t *ctx, int read_only)
{
	if (!ctx)
		return NULL;

	struct ntfs_device *dev = ntfs_device_alloc(ctx->device_path, 0, &dislocker_ntfs_ops, ctx);
	if (!dev) {
		DLOG("ntfs_device_alloc failed");
		return NULL;
	}

	ntfs_mount_flags flags = NTFS_MNT_RECOVER | NTFS_MNT_IGNORE_HIBERFILE;
	if (read_only)
		flags |= NTFS_MNT_RDONLY;

	ntfs_volume *vol = ntfs_device_mount(dev, flags);
	if (!vol) {
		DLOG("ntfs_device_mount failed");
		return NULL;
	}
	dis_ntfs_mount_t *m = calloc(1, sizeof(*m));
	if (!m) {
		ntfs_umount(vol, FALSE);
		return NULL;
	}
	m->vol = vol;
	pthread_mutex_init(&m->write_lock, NULL);
	return m;
}

ntfs_inode *dis_ntfs_open_inode(dis_ntfs_handle_t mount, const char *path)
{
	if (!mount || !mount->vol || !path) {
		errno = EINVAL;
		return NULL;
	}
	if (!strcmp(path, "/"))
		return ntfs_inode_open(mount->vol, FILE_root);
	return ntfs_pathname_to_inode(mount->vol, NULL, path);
}

int dis_ntfs_umount(dis_ntfs_handle_t vol_handle)
{
	if (!vol_handle)
		return 0;
	dis_ntfs_mount_t *m = vol_handle;
	pthread_mutex_lock(&m->write_lock);
	int flush_result = dis_ntfs_finish_writer_locked(&m->cache, 1);
	pthread_mutex_unlock(&m->write_lock);

	int result = ntfs_umount(m->vol, FALSE);
	pthread_mutex_destroy(&m->write_lock);
	free(m);
	return flush_result != 0 ? flush_result : result;
}

static int sync_volume_metadata(ntfs_volume *vol)
{
	if (!vol) return -EINVAL;
	int result = 0;
	if (vol->lcnbmp_ni && NInoDirty(vol->lcnbmp_ni))
		if (ntfs_inode_sync(vol->lcnbmp_ni) != 0) result = -EIO;
	if (vol->mft_ni && NInoDirty(vol->mft_ni))
		if (ntfs_inode_sync(vol->mft_ni) != 0) result = -EIO;
	if (vol->mftmirr_ni && NInoDirty(vol->mftmirr_ni))
		if (ntfs_inode_sync(vol->mftmirr_ni) != 0) result = -EIO;
	if (vol->dev)
		if (ntfs_device_sync(vol->dev) != 0) result = -EIO;
	return result;
}

int64_t dis_ntfs_create(dis_ntfs_handle_t vol_handle, const char *parent_path, const char *name, int is_dir)
{
	if (!vol_handle || !name || strlen(name) == 0)
		return -EINVAL;
	dis_ntfs_mount_t *m = vol_handle;
	pthread_mutex_lock(&m->write_lock);
	if (dis_ntfs_flush_write_cache_locked(&m->cache) != 0) {
		pthread_mutex_unlock(&m->write_lock);
		return -EIO;
	}
	pthread_mutex_unlock(&m->write_lock);

	ntfs_volume *vol = m->vol;

	ntfs_inode *dir_ni = NULL;
	if (!parent_path || strcmp(parent_path, "/") == 0 || strcmp(parent_path, "") == 0) {
		dir_ni = ntfs_inode_open(vol, FILE_root);
	} else {
		dir_ni = ntfs_pathname_to_inode(vol, NULL, parent_path);
	}
	if (!dir_ni) {
		DLOG("ntfs_create: failed to open parent directory: %s", parent_path ? parent_path : "/");
		return -ENOENT;
	}

	ntfschar *uname = NULL;
	int uname_len = ntfs_mbstoucs(name, &uname);
	if (uname_len < 0) {
		ntfs_inode_close(dir_ni);
		return -EINVAL;
	}

	mode_t type = is_dir ? S_IFDIR : S_IFREG;
	ntfs_inode *new_ni = ntfs_create(dir_ni, 0, uname, (u8)uname_len, type);
	free(uname);

	if (!new_ni) {
		int err = errno ? errno : EIO;
		DLOG("ntfs_create: failed to create %s in %s (errno=%d)", name, parent_path, err);
		ntfs_inode_close(dir_ni);
		return -err;
	}

	uint64_t mft_no = new_ni->mft_no;
	/* Finish both inodes and the volume even after a failure. A successful
	 * later flush cannot establish that an earlier update reached disk.
	 * The caching close path may consume the inode even on error. */
	int result = 0;
	if (ntfs_inode_sync(new_ni) != 0) result = -EIO;
	if (ntfs_inode_close(new_ni) != 0) result = -EIO;
	if (ntfs_inode_sync(dir_ni) != 0) result = -EIO;
	if (ntfs_inode_close(dir_ni) != 0) result = -EIO;
	if (sync_volume_metadata(vol) != 0) result = -EIO;
	if (result) return result;

	DLOG("ntfs_create succeeded for '%s' in '%s' -> mft=%llu", name, parent_path ? parent_path : "/", (unsigned long long)mft_no);
	return (int64_t)mft_no;
}

int dis_ntfs_delete(dis_ntfs_handle_t vol_handle, const char *path)
{
	if (!vol_handle || !path)
		return -EINVAL;
	dis_ntfs_mount_t *m = vol_handle;
	pthread_mutex_lock(&m->write_lock);
	if (dis_ntfs_flush_write_cache_locked(&m->cache) != 0) {
		pthread_mutex_unlock(&m->write_lock);
		return -EIO;
	}
	pthread_mutex_unlock(&m->write_lock);

	ntfs_volume *vol = m->vol;

	/* Find parent directory and name */
	char parent[1024];
	const char *name = NULL;
	const char *last_slash = strrchr(path, '/');
	if (!last_slash) {
		strcpy(parent, "/");
		name = path;
	} else if (last_slash == path) {
		strcpy(parent, "/");
		name = last_slash + 1;
	} else {
		size_t plen = last_slash - path;
		if (plen >= sizeof(parent)) plen = sizeof(parent) - 1;
		memcpy(parent, path, plen);
		parent[plen] = '\0';
		name = last_slash + 1;
	}

	if (!name || strlen(name) == 0) {
		DLOG("dis_ntfs_delete: invalid path '%s'", path);
		return -EINVAL;
	}

	ntfs_inode *dir_ni = NULL;
	if (strcmp(parent, "/") == 0 || strcmp(parent, "") == 0) {
		dir_ni = ntfs_inode_open(vol, FILE_root);
	} else {
		dir_ni = ntfs_pathname_to_inode(vol, NULL, parent);
	}
	if (!dir_ni) {
		DLOG("dis_ntfs_delete: failed to open parent directory '%s' for '%s'", parent, path);
		return -ENOENT;
	}

	ntfschar *uname = NULL;
	int uname_len = ntfs_mbstoucs(name, &uname);
	if (uname_len < 0) {
		ntfs_inode_close(dir_ni);
		return -EINVAL;
	}

	ntfs_inode *ni = ntfs_pathname_to_inode(vol, NULL, path);
	if (!ni) {
		DLOG("dis_ntfs_delete: failed to open target inode for '%s' (errno=%d)", path, errno);
		free(uname);
		ntfs_inode_close(dir_ni);
		return -ENOENT;
	}

	/*
	 * ntfs_delete unlinks and frees the inode if link count reaches 0.
	 * IMPORTANT: ntfs_delete automatically closes BOTH ni and dir_ni on success AND on failure.
	 */
	int ret = ntfs_delete(vol, path, ni, dir_ni, uname, (u8)uname_len);
	free(uname);

	if (ret < 0) {
		int err = errno;
		DLOG("ntfs_delete failed for %s (ret=%d, errno=%d)", path, ret, err);
		return -err;
	}

	if (sync_volume_metadata(vol) != 0) return -EIO;
	DLOG("dis_ntfs_delete succeeded for '%s'", path);
	return 0;
}

int dis_ntfs_rename(dis_ntfs_handle_t vol_handle, const char *old_path, const char *new_path)
{
	if (!vol_handle || !old_path || !new_path)
		return -EINVAL;
	dis_ntfs_mount_t *m = vol_handle;
	pthread_mutex_lock(&m->write_lock);
	if (dis_ntfs_flush_write_cache_locked(&m->cache) != 0) {
		pthread_mutex_unlock(&m->write_lock);
		return -EIO;
	}
	pthread_mutex_unlock(&m->write_lock);

	ntfs_volume *vol = m->vol;

	ntfs_inode *ni = ntfs_pathname_to_inode(vol, NULL, old_path);
	if (!ni)
		return -ENOENT;

	/* Find parent path and target name for new_path */
	const char *last_slash = strrchr(new_path, '/');
	char parent[1024];
	const char *target_name = NULL;
	if (!last_slash || last_slash == new_path) {
		strcpy(parent, "/");
		target_name = last_slash ? (last_slash + 1) : new_path;
	} else {
		size_t plen = last_slash - new_path;
		if (plen >= sizeof(parent)) plen = sizeof(parent) - 1;
		strncpy(parent, new_path, plen);
		parent[plen] = '\0';
		target_name = last_slash + 1;
	}

	ntfs_inode *new_dir_ni = NULL;
	if (strcmp(parent, "/") == 0) {
		new_dir_ni = ntfs_inode_open(vol, FILE_root);
	} else {
		new_dir_ni = ntfs_pathname_to_inode(vol, NULL, parent);
	}

	if (!new_dir_ni) {
		ntfs_inode_close(ni);
		return -ENOENT;
	}

	ntfschar *uname = NULL;
	int uname_len = ntfs_mbstoucs(target_name, &uname);
	if (uname_len < 0) {
		ntfs_inode_close(new_dir_ni);
		ntfs_inode_close(ni);
		return -EINVAL;
	}

	int ret = ntfs_link(ni, new_dir_ni, uname, (u8)uname_len);
	int error = ret < 0 ? (errno ? errno : EIO) : 0;
	free(uname);
	if (ntfs_inode_sync(ni) < 0 && !error) error = errno ? errno : EIO;
	if (ntfs_inode_close(ni) < 0 && !error) error = errno ? errno : EIO;
	if (ntfs_inode_sync(new_dir_ni) < 0 && !error) error = errno ? errno : EIO;
	if (ntfs_inode_close(new_dir_ni) < 0 && !error) error = errno ? errno : EIO;

	if (error) {
		DLOG("ntfs_rename: failed to link or sync %s -> %s (errno=%d)", old_path, new_path, error);
		return -error;
	}

	/* Unlink old name */
	ret = dis_ntfs_delete(vol_handle, old_path);
	if (sync_volume_metadata(vol) != 0) return -EIO;
	return ret;
}

int64_t dis_ntfs_write(dis_ntfs_handle_t vol_handle, const char *path, int64_t offset, const uint8_t *buf, int64_t count)
{
	if (!vol_handle || !path || !buf || count < 0 || offset < 0)
		return -EINVAL;
	dis_ntfs_mount_t *m = vol_handle;
	ntfs_volume *vol = m->vol;

	pthread_mutex_lock(&m->write_lock);

	if (strcmp(m->cache.path, path) != 0 || !m->cache.na) {
		if (dis_ntfs_flush_write_cache_locked(&m->cache) != 0) {
			pthread_mutex_unlock(&m->write_lock);
			return -EIO;
		}

		ntfs_inode *ni = ntfs_pathname_to_inode(vol, NULL, path);
		if (!ni) {
			pthread_mutex_unlock(&m->write_lock);
			return -ENOENT;
		}

		ntfs_attr *na = ntfs_attr_open(ni, AT_DATA, AT_UNNAMED, 0);
		if (!na) {
			ntfs_inode_close(ni);
			pthread_mutex_unlock(&m->write_lock);
			return -EIO;
		}

		strncpy(m->cache.path, path, sizeof(m->cache.path) - 1);
		m->cache.path[sizeof(m->cache.path) - 1] = '\0';
		m->cache.ni = ni;
		m->cache.na = na;
	}

	/* Do not extend a second time over a failed mapping update. */
	if (m->cache.pending_inode_sync) {
		if (ntfs_inode_sync(m->cache.ni) != 0) {
			pthread_mutex_unlock(&m->write_lock);
			return -EIO;
		}
		m->cache.pending_inode_sync = 0;
	}

	/* libntfs-3g can publish the new length before the updated runlist.
	 * Write back the inode before acknowledging growth, including a short
	 * write. Keep the handles open and leave the device barrier to sync. */
	s64 old_size = m->cache.na->data_size;
	s64 written = ntfs_attr_pwrite(m->cache.na, (s64)offset, (s64)count, buf);
	if (written > 0 && m->cache.na->data_size > old_size &&
			ntfs_inode_sync(m->cache.ni) != 0) {
		m->cache.pending_inode_sync = 1;
		written = -EIO;
	}
	pthread_mutex_unlock(&m->write_lock);

	return (int64_t)written;
}

int64_t dis_ntfs_truncate(dis_ntfs_handle_t vol_handle, const char *path, int64_t new_size)
{
	if (!vol_handle || !path || new_size < 0)
		return -EINVAL;
	dis_ntfs_mount_t *m = vol_handle;
	ntfs_volume *vol = m->vol;

	pthread_mutex_lock(&m->write_lock);
	if (dis_ntfs_flush_write_cache_locked(&m->cache) != 0) {
		pthread_mutex_unlock(&m->write_lock);
		return -EIO;
	}
	pthread_mutex_unlock(&m->write_lock);

	ntfs_inode *ni = ntfs_pathname_to_inode(vol, NULL, path);
	if (!ni)
		return -ENOENT;

	ntfs_attr *na = ntfs_attr_open(ni, AT_DATA, AT_UNNAMED, 0);
	if (!na) {
		ntfs_inode_close(ni);
		return -EIO;
	}

	int ret = ntfs_attr_truncate(na, (s64)new_size);
	ntfs_attr_close(na);
	if (ntfs_inode_sync(ni) != 0) ret = -1;
	if (ntfs_inode_close(ni) != 0) ret = -1;
	if (sync_volume_metadata(vol) != 0) return -EIO;

	return ret < 0 ? -EIO : 0;
}

int dis_ntfs_get_space(dis_ntfs_handle_t vol_handle, int64_t *total_bytes, int64_t *free_bytes)
{
	if (!vol_handle || !total_bytes || !free_bytes)
		return -1;
	ntfs_volume *vol = vol_handle->vol;

	if (!vol || !vol->cluster_size || vol->nr_clusters <= 0 ||
	    vol->nr_clusters > INT64_MAX / vol->cluster_size)
		return -1;
	if ((!NVolFreeSpaceKnown(vol) || vol->free_clusters < 0) &&
	    ntfs_volume_get_free_space(vol) != 0)
		return -1;
	if (vol->free_clusters < 0 || vol->free_clusters > vol->nr_clusters)
		return -1;

	*total_bytes = vol->nr_clusters * (int64_t)vol->cluster_size;
	*free_bytes = vol->free_clusters * (int64_t)vol->cluster_size;
	return 0;
}

int dis_ntfs_repair_dirty(dis_ntfs_handle_t vol_handle)
{
	if (!vol_handle)
		return -EINVAL;
	ntfs_volume *vol = vol_handle->vol;

	BOOL was_ro = NVolReadOnly(vol);
	if (was_ro) {
		vol->state &= ~NV_ReadOnly;
		if (vol->dev)
			NDevClearReadOnly(vol->dev);
	}

	le16 clean_flags = cpu_to_le16(le16_to_cpu(vol->flags) & ~(VOLUME_IS_DIRTY | VOLUME_CHKDSK_UNDERWAY));
	int ret = ntfs_volume_write_flags(vol, clean_flags);
	if (ret < 0) {
		DLOG("ntfs_volume_write_flags failed: errno=%d", errno);
	}
	if (sync_volume_metadata(vol) != 0) return -EIO;

	if (was_ro) {
		vol->state |= NV_ReadOnly;
		if (vol->dev)
			NDevSetReadOnly(vol->dev);
	}
	return ret < 0 ? -errno : 0;
}

int dis_ntfs_sync(dis_ntfs_handle_t vol_handle)
{
	if (!vol_handle)
		return -EINVAL;
	dis_ntfs_mount_t *m = vol_handle;
	ntfs_volume *vol = m->vol;

	pthread_mutex_lock(&m->write_lock);
	int result = dis_ntfs_flush_write_cache_locked(&m->cache);
	pthread_mutex_unlock(&m->write_lock);

	int metadata_result = sync_volume_metadata(vol);
	return result != 0 ? result : metadata_result;
}
