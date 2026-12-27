/* Exercise the production NTFS adapter and session with a counted block sync.
 * The mount shim models libntfs-3g's unconditional device sync on release. */
#define _GNU_SOURCE 1
#include <assert.h>
#include <stdio.h>
#include "../dislocker/src/ntfs3g_device.c"
#include "dislocker/fs_session.h"

static int sync_calls, sync_failure, mount_failure, invalid_space;

int dis_blk_sync(dis_ctx_t *ctx)
{
	assert(ctx);
	++sync_calls;
	if (sync_failure) { errno = EIO; return -1; }
	return 0;
}

void ntfs_free(void *ptr) { free(ptr); }
void *ntfs_malloc(size_t size) { return calloc(1, size); }

ntfs_volume *ntfs_device_mount(struct ntfs_device *dev, ntfs_mount_flags flags)
{
	if (dev->d_ops->open(dev, flags & NTFS_MNT_RDONLY ? O_RDONLY : O_RDWR))
		return NULL;
	if (mount_failure) {
		/* A failed mount can release an already opened device. */
		dev->d_ops->sync(dev);
		dev->d_ops->close(dev);
		ntfs_device_free(dev);
		return NULL;
	}
	ntfs_volume *vol = calloc(1, sizeof(*vol));
	assert(vol);
	vol->dev = dev;
	vol->cluster_size = 4096;
	vol->nr_clusters = 100;
	vol->free_clusters = invalid_space ? 101 : 25;
	NVolSetFreeSpaceKnown(vol);
	return vol;
}

int ntfs_umount(ntfs_volume *vol, const BOOL force)
{
	(void)force;
	struct ntfs_device *dev = vol->dev;
	int rc = dev->d_ops->sync(dev);
	dev->d_ops->close(dev);
	assert(!ntfs_device_free(dev));
	free(vol);
	return rc;
}

int ntfs_volume_get_free_space(ntfs_volume *vol) { (void)vol; return -1; }
static ntfs_inode file;
static ntfs_attr attr;
static int opens, writes, inode_syncs, inode_failure, short_write;
static int closes, close_failure;

ntfs_inode *ntfs_pathname_to_inode(ntfs_volume *vol, ntfs_inode *parent, const char *path)
{
	assert(vol && !parent && !strcmp(path, "/file"));
	++opens;
	return &file;
}

ntfs_attr *ntfs_attr_open(ntfs_inode *ni, const ATTR_TYPES type, ntfschar *name, u32 length)
{
	assert(ni == &file && type == AT_DATA && name == AT_UNNAMED && length == 0);
	return &attr;
}

s64 ntfs_attr_pwrite(ntfs_attr *na, const s64 offset, s64 count, const void *buf)
{
	assert(na == &attr && buf);
	++writes;
	if (short_write) count /= 2;
	if (count && offset + count > na->data_size) na->data_size = offset + count;
	return count;
}

void ntfs_attr_close(ntfs_attr *na) { assert(na == &attr); }
int ntfs_inode_sync(ntfs_inode *ni)
{
	assert(ni == &file);
	++inode_syncs;
	return inode_failure ? -1 : 0;
}
int ntfs_inode_close(ntfs_inode *ni)
{
	assert(ni == &file);
	++closes;
	if (close_failure) { errno = EIO; return -1; }
	return 0;
}
dis_fatfs_handle_t dis_fatfs_mount(dis_ctx_t *ctx, int ro) { (void)ctx; (void)ro; return NULL; }
int dis_fatfs_umount(dis_fatfs_handle_t h) { (void)h; return 0; }
int dis_fatfs_get_space(dis_fatfs_handle_t h, int64_t *t, int64_t *a)
{ (void)h; (void)t; (void)a; return -1; }

/* A repair can temporarily clear the read-only bit. Use libntfs's actual
 * positioned-write wrapper to set Dirty, then restore the read-only bit. */
int dis_write_encrypted(dis_ctx_t *ctx, const uint8_t *buf, off_t offset, size_t len)
{ (void)ctx; (void)buf; (void)offset; return (int)len; }
int dis_read_decrypted(dis_ctx_t *ctx, uint8_t *buf, off_t offset, size_t len)
{ (void)ctx; (void)buf; (void)offset; return (int)len; }

static void test_growth_sync(dis_ctx_t *ctx)
{
	dis_ntfs_handle_t m = dis_ntfs_mount(ctx, 0);
	assert(m);
	uint8_t bytes[16] = {0};
	assert(dis_ntfs_write(m, "/file", 0, bytes, 16) == 16);
	assert(inode_syncs == 1 && opens == 1 && m->cache.na == &attr);
	assert(dis_ntfs_write(m, "/file", 4, bytes, 12) == 12);
	assert(dis_ntfs_write(m, "/file", 64, bytes, 0) == 0);
	assert(inode_syncs == 1);
	short_write = 1;
	assert(dis_ntfs_write(m, "/file", 12, bytes, 16) == 8);
	assert(inode_syncs == 2 && attr.data_size == 20);
	short_write = 0;
	inode_failure = 1;
	assert(dis_ntfs_write(m, "/file", 20, bytes, 1) == -EIO);
	assert(inode_syncs == 3 && writes == 5);
	assert(dis_ntfs_write(m, "/file", 21, bytes, 1) == -EIO);
	assert(inode_syncs == 4 && writes == 5);
	inode_failure = 0;
	assert(dis_ntfs_write(m, "/file", 21, bytes, 1) == 1);
	assert(inode_syncs == 6 && writes == 6 && opens == 1 && !sync_calls);
	inode_failure = 1;
	assert(dis_ntfs_write(m, "/file", 22, bytes, 1) == -EIO);
	assert(dis_ntfs_sync(m) == -EIO);
	assert(!m->cache.na && !m->cache.ni && !m->cache.pending_inode_sync);
	inode_failure = 0;
	assert(!dis_ntfs_umount(m));
	assert(sync_calls == 1);
	sync_calls = 0;
}

/* Simulate an error reported after close consumed the writer. Never close it
 * again, and still issue the final device barrier even if close failed. */
static void test_close_error(dis_ctx_t *ctx)
{
	uint8_t byte = 1;
	for (int terminal = 0; terminal <= 1; ++terminal) {
		dis_ntfs_handle_t m = dis_ntfs_mount(ctx, 0);
		assert(m && dis_ntfs_write(m, "/file", 0, &byte, 1) == 1);
		NDevSetDirty(m->vol->dev); /* The stub pwrite bypasses ntfs_pwrite. */
		int before = closes;
		close_failure = 1;
		if (terminal) {
			assert(dis_ntfs_umount(m) == -EIO);
			assert(sync_calls == 1);
		} else {
			assert(dis_ntfs_sync(m) == -EIO);
			assert(!m->cache.na && !m->cache.ni && !m->cache.pending_inode_sync);
			assert(sync_calls == 1);
			assert(!dis_ntfs_umount(m) && sync_calls == 2);
		}
		assert(closes == before + 1);
		close_failure = sync_calls = 0;
	}
}

int main(void)
{
	dis_ctx_t ctx = {0};
	strcpy(ctx.device_path, "memory");
	test_growth_sync(&ctx);
	test_close_error(&ctx);
	dis_fs_session_t fs = {0};
	int64_t total, avail;
	sync_failure = 1;
	assert(!dis_fs_space(&fs, &ctx, 1, &total, &avail));
	assert(total == 409600 && avail == 102400 && !fs.ntfs && !sync_calls);
	/* Query errors still release the temporary mount without a hardware sync. */
	invalid_space = 1;
	assert(dis_fs_space(&fs, &ctx, 1, &total, &avail) == -1);
	assert(!fs.ntfs && !sync_calls);
	invalid_space = 0;
	/* A writable unmount must still report a failed hardware barrier. */
	assert(!dis_fs_mount_ntfs(&fs, &ctx, 0));
	assert(dis_fs_unmount_ntfs(&fs) == -1 && !fs.ntfs && sync_calls == 1);
	sync_failure = 0;
	assert(!dis_fs_mount_ntfs(&fs, &ctx, 0));
	assert(!dis_fs_unmount_ntfs(&fs) && sync_calls == 2);
	assert(!dis_fs_mount_ntfs(&fs, &ctx, 1));
	struct ntfs_device *dev = fs.ntfs->vol->dev;
	char byte = 0;
	assert(dislocker_dev_pwrite(dev, &byte, 1, 8192) == -1 && errno == EROFS);
	NDevClearReadOnly(dev);
	assert(ntfs_pwrite(dev, 8192, 1, &byte) == 1 && NDevDirty(dev));
	NDevSetReadOnly(dev);
	sync_failure = 1;
	assert(dis_fs_unmount_ntfs(&fs) == -1 && sync_calls == 3);
	mount_failure = 1;
	assert(dis_fs_space(&fs, &ctx, 1, &total, &avail) == -EIO);
	assert(!fs.ntfs && sync_calls == 3);
	puts("NTFS sync: PASS");
	return 0;
}
