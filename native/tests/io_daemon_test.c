/* Simulate the root helper over real pipes without invoking su or opening a disk. */
#define _GNU_SOURCE 1
#include <assert.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <string.h>

static int fake_stat(const char *path, struct stat *st)
{
	(void)path;
	memset(st, 0, sizeof(*st));
	st->st_mode = S_IFREG | 0700;
	st->st_uid = getuid();
	return 0;
}

static int fake_exec(const char *path, const char *arg, ...);
#define lstat fake_stat
#define access(path, mode) 0
#define execl fake_exec
#include "../dislocker/src/io.c"
#undef execl
#undef access
#undef lstat

void dis_set_error(const char *fmt, ...) { (void)fmt; }

enum scenario { EARLY_EXIT, ALWAYS_EXIT, INVALID_REPLY, EXIT_ON_SYNC, EXIT_ON_WRITE };
static enum scenario scenario;
static struct counters { int starts, syncs, writes; } *counts;

static int fake_exec(const char *path, const char *arg, ...)
{
	(void)path;
	(void)arg;
	++counts->starts;
	if (scenario == ALWAYS_EXIT || (scenario == EARLY_EXIT && counts->starts == 1))
		_exit(1);
	int32_t magic = scenario == INVALID_REPLY ? -EACCES : DAEMON_MAGIC;
	if (write(1, &magic, sizeof(magic)) != sizeof(magic)) _exit(2);
	uint8_t cmd;
	while (read(0, &cmd, 1) == 1) {
		if (cmd == CMD_EXIT) _exit(0);
		if (cmd == CMD_WRITE) {
			++counts->writes;
			_exit(3); /* no acknowledgement: the write outcome is unknown */
		}
		if (cmd != CMD_SYNC) _exit(4);
		++counts->syncs;
		if (scenario == EXIT_ON_SYNC) _exit(5);
		int32_t ok = 0;
		if (write(1, &ok, sizeof(ok)) != sizeof(ok)) _exit(6);
	}
	_exit(0);
}

static void check(enum scenario mode)
{
	memset(counts, 0, sizeof(*counts));
	scenario = mode;
	dis_ctx_t ctx = {0};
	strcpy(ctx.device_path, "/dev/null/not-a-device");
	int rc = dis_io_init(&ctx);
	if (mode == EARLY_EXIT) {
		assert(rc == 0 && ctx.io_pid > 0 && counts->starts == 2);
		assert(dis_blk_sync(&ctx) == 0 && counts->syncs == 1);
	} else if (mode == ALWAYS_EXIT || mode == INVALID_REPLY) {
		assert(rc < 0 && ctx.io_pid < 0 && ctx.io_in_fd < 0 && ctx.io_out_fd < 0);
		assert(counts->starts == (mode == INVALID_REPLY ? 1 : 2));
	} else {
		assert(rc == 0 && ctx.io_pid > 0);
		uint8_t data[512] = {0};
		if (mode == EXIT_ON_WRITE)
			assert(dis_blk_write_raw(&ctx, data, 0, sizeof(data)) < 0);
		assert(dis_blk_sync(&ctx) < 0 && io_is_poisoned(&ctx));
		assert(dis_blk_write_raw(&ctx, data, 0, sizeof(data)) < 0);
		assert(counts->starts == 1 && counts->writes == (mode == EXIT_ON_WRITE));
		assert(counts->syncs == (mode == EXIT_ON_SYNC));
	}
	dis_io_destroy(&ctx);
	assert(waitpid(-1, NULL, WNOHANG) < 0 && errno == ECHILD);
}

int main(void)
{
	alarm(15);
	counts = mmap(NULL, sizeof(*counts), PROT_READ | PROT_WRITE,
		MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	assert(counts != MAP_FAILED);
	check(EXIT_ON_SYNC);
	check(EXIT_ON_WRITE);
	check(EARLY_EXIT);
	check(ALWAYS_EXIT);
	check(INVALID_REPLY);
	munmap(counts, sizeof(*counts));
	puts("Root helper startup, sync and no-replay tests passed");
	return 0;
}
