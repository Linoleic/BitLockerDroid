/* Fault injection for the production NTFS create adapter. No device is used.
 * Build with the same headers and section GC flags as ntfs_sync_test.
 * BLD_STRICT_WRITE_FAULTS=1 makes known failures fail the test as well. */
#define _GNU_SOURCE 1
#include <stdio.h>
#include "../dislocker/src/ntfs3g_device.c"

enum fault {
	NEW_SYNC = 1, NEW_CLOSE = 2, DIR_SYNC = 4, DIR_CLOSE = 8,
	DEVICE_SYNC = 16, LCN_SYNC = 32, MFT_SYNC = 64, MIRROR_SYNC = 128
};

static ntfs_inode new_inode, dir_inode, lcn_inode, mft_inode, mirror_inode;
static unsigned faults, seen;
static int failures, xfails, strict;

static int operation(unsigned bit)
{
	seen |= bit;
	if (faults & bit) { errno = EIO; return -1; }
	return 0;
}

ntfs_inode *ntfs_inode_open(ntfs_volume *vol, const MFT_REF ref)
{
	(void)vol;
	return ref == FILE_root ? &dir_inode : NULL;
}

ntfs_inode *ntfs_pathname_to_inode(ntfs_volume *vol, ntfs_inode *parent,
		const char *path)
{
	(void)vol; (void)parent;
	return !strcmp(path, "/parent") ? &dir_inode : NULL;
}

int ntfs_mbstoucs(const char *name, ntfschar **out)
{
	(void)name;
	*out = calloc(2, sizeof(**out));
	return *out ? 1 : -1;
}

ntfs_inode *ntfs_create(ntfs_inode *dir, le32 security, const ntfschar *name,
		u8 length, mode_t type)
{
	(void)security; (void)name; (void)length;
	if (dir != &dir_inode || (type != S_IFREG && type != S_IFDIR))
		return NULL;
	return &new_inode;
}

void ntfs_attr_close(ntfs_attr *na) { (void)na; abort(); }

int ntfs_inode_sync(ntfs_inode *ni)
{
	if (ni == &new_inode) return operation(NEW_SYNC);
	if (ni == &dir_inode) return operation(DIR_SYNC);
	if (ni == &lcn_inode) return operation(LCN_SYNC);
	if (ni == &mft_inode) return operation(MFT_SYNC);
	if (ni == &mirror_inode) return operation(MIRROR_SYNC);
	fprintf(stderr, "Unexpected inode sync\n");
	++failures;
	return -1;
}

int ntfs_inode_close(ntfs_inode *ni)
{
	if (ni == &new_inode) return operation(NEW_CLOSE);
	if (ni == &dir_inode) return operation(DIR_CLOSE);
	fprintf(stderr, "Unexpected inode close\n");
	++failures;
	return -1;
}

int ntfs_device_sync(struct ntfs_device *dev)
{
	(void)dev;
	return operation(DEVICE_SYNC);
}

static void run_case(const char *label, unsigned injected, const char *parent,
		int is_dir, int known)
{
	ntfs_volume vol = {0};
	struct ntfs_device dev = {0};
	dis_ntfs_mount_t mount = {0};
	vol.dev = &dev;
	vol.lcnbmp_ni = &lcn_inode;
	vol.mft_ni = &mft_inode;
	vol.mftmirr_ni = &mirror_inode;
	NInoSetDirty(&lcn_inode);
	NInoSetDirty(&mft_inode);
	NInoSetDirty(&mirror_inode);
	new_inode.mft_no = 42;
	mount.vol = &vol;
	if (pthread_mutex_init(&mount.write_lock, NULL)) {
		fprintf(stderr, "FAIL %s mutex initialization\n", label);
		++failures;
		return;
	}
	faults = injected;
	seen = 0;
	int64_t result = dis_ntfs_create(&mount, parent, "test", is_dir);
	pthread_mutex_destroy(&mount.write_lock);
	const unsigned all = NEW_SYNC | NEW_CLOSE | DIR_SYNC | DIR_CLOSE |
		DEVICE_SYNC | LCN_SYNC | MFT_SYNC | MIRROR_SYNC;
	if (seen != all) {
		fprintf(stderr, "FAIL %s incomplete operations seen=0x%x expected=0x%x\n",
			label, seen, all);
		++failures;
		return;
	}
	int64_t expected = injected ? -EIO : 42;
	if (result == expected) {
		printf("PASS %s\n", label);
	} else if (known && result == 42) {
		/* The current create path discards the four inode return values. */
		printf("XFAIL %s expected=%lld actual=%lld\n", label,
			(long long)expected, (long long)result);
		++xfails;
	} else {
		fprintf(stderr, "FAIL %s expected=%lld actual=%lld\n", label,
			(long long)expected, (long long)result);
		++failures;
	}
}

int main(void)
{
	const char *env = getenv("BLD_STRICT_WRITE_FAULTS");
	strict = env && !strcmp(env, "1");
	for (int is_dir = 0; is_dir <= 1; ++is_dir) {
		const char *kind = is_dir ? "directory" : "file";
		const char *parent = is_dir ? "/parent" : "/";
		char label[96];
		for (unsigned mask = 0; mask < 16; ++mask) {
			snprintf(label, sizeof(label), "%s new-sync=%d new-close=%d dir-sync=%d dir-close=%d",
				kind, !!(mask & NEW_SYNC), !!(mask & NEW_CLOSE),
				!!(mask & DIR_SYNC), !!(mask & DIR_CLOSE));
			run_case(label, mask, parent, is_dir, mask != 0);
		}
		const unsigned volume_faults[] = { DEVICE_SYNC, LCN_SYNC, MFT_SYNC,
			MIRROR_SYNC, DEVICE_SYNC | NEW_SYNC | DIR_CLOSE };
		for (size_t i = 0; i < sizeof(volume_faults) / sizeof(volume_faults[0]); ++i) {
			snprintf(label, sizeof(label), "%s volume-faults=0x%x", kind, volume_faults[i]);
			run_case(label, volume_faults[i], parent, is_dir, 0);
		}
	}
	printf("NTFS create fault test: %d unexpected failures, %d XFAIL\n", failures, xfails);
	return failures || (strict && xfails) ? 1 : 0;
}
