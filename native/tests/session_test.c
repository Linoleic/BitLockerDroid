/* Exercise the production JNI registry, locking and close path without a JVM.
 * Only the filesystem drivers, block device and metadata teardown are fakes. */
#define _GNU_SOURCE 1
#include <assert.h>
#include <errno.h>
#include <sched.h>
#include <stdio.h>
#include <unistd.h>
#include "../jni/dislocker_jni.c"

static char events[128];
static unsigned count;
static int sync_error, unmount_error, mount_error;

static void event(char c)
{
	assert(count + 1 < sizeof(events));
	events[count++] = c;
	events[count] = 0;
}

static void expect(const char *sequence)
{
	assert(!strcmp(events, sequence));
	count = 0;
	events[0] = 0;
}

static jlong open_session(void)
{
	dis_ctx_t *ctx = calloc(1, sizeof(*ctx));
	assert(ctx);
	jlong h = slot_register(ctx);
	assert(h);
	return h;
}

void dis_io_destroy(dis_ctx_t *ctx) { assert(ctx); event('I'); }
void dis_metadata_free(dis_ctx_t *ctx) { assert(ctx); event('M'); }
int dis_blk_sync(dis_ctx_t *ctx) { assert(ctx); event('B'); return sync_error; }

dis_ntfs_handle_t dis_ntfs_mount(dis_ctx_t *ctx, int ro)
{
	assert(ctx && ro);
	if (mount_error) return NULL;
	return (dis_ntfs_handle_t)ctx;
}

dis_fatfs_handle_t dis_fatfs_mount(dis_ctx_t *ctx, int ro)
{
	assert(ctx);
	if (ro) event('r');
	if (mount_error) return NULL;
	return ctx;
}

int dis_ntfs_sync(dis_ntfs_handle_t vol) { assert(vol); event('n'); return sync_error; }
int dis_fatfs_sync(void *vol) { assert(vol); event('f'); return sync_error; }

int dis_ntfs_umount(dis_ntfs_handle_t vol)
{
	assert(vol);
	event('N');
	return unmount_error;
}

int dis_fatfs_umount(void *vol)
{
	assert(vol);
	event('F');
	return unmount_error;
}

int dis_ntfs_get_space(dis_ntfs_handle_t mount, int64_t *total, int64_t *available)
{
	assert(mount);
	event('t');
	*total = 4096;
	*available = 0;
	return 0;
}

int dis_fatfs_get_space(dis_fatfs_handle_t mount, int64_t *total, int64_t *available)
{
	assert(mount);
	event('a');
	return -EIO;
}

static void test_space(void)
{
	dis_ctx_t ctx = {0};
	dis_fs_session_t fs = {0};
	int64_t total, available;
	assert(!dis_fs_space(&fs, &ctx, 1, &total, &available));
	assert(total == 4096 && !available && !fs.ntfs);
	expect("tN");
	assert(dis_fs_space(&fs, &ctx, 0, &total, &available) == -EIO);
	assert(!fs.fatfs);
	expect("raF");
	assert(!dis_fs_mount_ntfs(&fs, &ctx, 1));
	assert(!dis_fs_space(&fs, &ctx, 1, &total, &available));
	assert(dis_fs_space(&fs, &ctx, 0, &total, &available) == -EINVAL);
	expect("t");
	assert(!dis_fs_unmount_all(&fs));
	expect("N");
}

/* FUSE refreshes the filesystem view while retaining the unlocked volume. */
static void test_mount_owner(void)
{
	dis_ctx_t ctx = {0};
	dis_fs_session_t fs = {0};
	assert(!dis_fs_mount_ntfs(&fs, &ctx, 1));
	assert(dis_fs_mount_ntfs(&fs, &ctx, 1) == -EBUSY);
	assert(!dis_fs_unmount_all(&fs));
	assert(!fs.ntfs && !fs.fatfs);
	assert(!dis_fs_mount_ntfs(&fs, &ctx, 1));
	assert(!dis_fs_mount_fatfs(&fs, &ctx, 0));
	unmount_error = -EIO;
	assert(dis_fs_unmount_all(&fs) == -EIO);
	assert(!fs.ntfs && !fs.fatfs);
	assert(!dis_fs_unmount_all(&fs));
	unmount_error = 0;
	expect("NNF");
}

static void test_lifetime(void)
{
	jlong h = open_session();
	mount_error = 1;
	assert(!native_ntfsMount(NULL, NULL, h, 1));
	assert(!native_fatfsMount(NULL, NULL, h, 0));
	mount_error = 0;
	jlong n = native_ntfsMount(NULL, NULL, h, 1);
	jlong f = native_fatfsMount(NULL, NULL, h, 0);
	assert(n && f && n != f && h != n && h != f);
	assert(!slot_acquire(n) && !slot_acquire(f));
	assert(!native_ntfsMount(NULL, NULL, h, 1));
	assert(!native_fatfsMount(NULL, NULL, h, 0));
	assert(native_ntfsSync(NULL, NULL, f) < 0);
	assert(native_fatfsSync(NULL, NULL, n) < 0);

	sync_error = -EIO;
	assert(native_ntfsSync(NULL, NULL, n) == -EIO);
	assert(native_fatfsSync(NULL, NULL, f) == -EIO);
	assert(native_sync(NULL, NULL, h) < 0);
	sync_error = 0;
	assert(!native_ntfsSync(NULL, NULL, n));
	assert(!native_fatfsSync(NULL, NULL, f));
	assert(!native_sync(NULL, NULL, h));
	expect("nfBnfB");

	unmount_error = -EIO;
	assert(native_ntfsUmount(NULL, NULL, n) == -EIO);
	assert(native_fatfsUmount(NULL, NULL, f) == -EIO);
	assert(!native_ntfsUmount(NULL, NULL, n));
	assert(!native_fatfsUmount(NULL, NULL, f));
	expect("NF");
	unmount_error = 0;
	jlong next_n = native_ntfsMount(NULL, NULL, h, 1);
	jlong next_f = native_fatfsMount(NULL, NULL, h, 0);
	assert(next_n && next_n != n && next_f && next_f != f);
	assert(native_ntfsSync(NULL, NULL, n) < 0);
	assert(native_fatfsSync(NULL, NULL, f) < 0);
	assert(!native_fatfsUmount(NULL, NULL, next_f));
	native_close(NULL, NULL, h);
	native_close(NULL, NULL, h);
	assert(!slot_acquire(h));
	assert(native_ntfsSync(NULL, NULL, next_n) < 0);
	assert(native_fatfsSync(NULL, NULL, next_f) < 0);
	expect("FNIM");

	h = open_session();
	assert(native_ntfsMount(NULL, NULL, h, 1));
	assert(native_fatfsMount(NULL, NULL, h, 0));
	unmount_error = -EIO;
	native_close(NULL, NULL, h);
	unmount_error = 0;
	expect("NFIM"); /* even a failed unmount consumes its handle */
}

/* Re-register the exact same address to model an allocator reusing a freed
 * volume. Detach without freeing so the test never accesses freed memory. */
static void test_reused_address(void)
{
	dis_ctx_t ctx = {0};
	jlong stale = slot_register(&ctx);
	assert(stale && slot_take(stale) == &ctx);
	jlong current = slot_register(&ctx);
	assert(current && current != stale);
	assert(!slot_acquire(stale));
	assert(!slot_take(stale));
	jni_slot_t *held = slot_acquire(current);
	assert(held && held->ctx == &ctx);
	slot_release(held);
	assert(slot_take(current) == &ctx);
}

static void *close_thread(void *arg)
{
	native_close(NULL, NULL, *(jlong *)arg);
	return NULL;
}

static void test_concurrent_close(void)
{
	jlong h = open_session(), other = open_session();
	jlong token = native_fatfsMount(NULL, NULL, h, 0);
	dis_fatfs_handle_t vol = NULL;
	jni_slot_t *held = slot_acquire_fatfs(token, &vol);
	assert(held && vol);
	pthread_t thread;
	assert(!pthread_create(&thread, NULL, close_thread, &h));
	/* Wait for the close barrier, not for an arbitrary sleep interval. */
	for (;;) {
		pthread_mutex_lock(&g_sessions_lock);
		int closing = held->closing;
		pthread_mutex_unlock(&g_sessions_lock);
		if (closing) break;
		sched_yield();
	}
	assert(!slot_acquire(h));
	assert(native_fatfsSync(NULL, NULL, token) < 0);
	native_close(NULL, NULL, h);
	assert(!native_sync(NULL, NULL, other));
	expect("B");
	slot_release(held);
	assert(!pthread_join(thread, NULL));
	expect("FIM");
	native_close(NULL, NULL, other);
	expect("IM");
}

int main(void)
{
	alarm(15);
	for (int i = 0; i < JNI_MAX_SESSIONS; ++i)
		assert(!pthread_mutex_init(&g_sessions[i].lock, NULL));
	test_space();
	test_mount_owner();
	test_lifetime();
	test_reused_address();
	test_concurrent_close();
	for (int i = 0; i < JNI_MAX_SESSIONS; ++i)
		assert(!pthread_mutex_destroy(&g_sessions[i].lock));
	puts("Session lifetime, sync failures and concurrent close passed");
	return 0;
}
