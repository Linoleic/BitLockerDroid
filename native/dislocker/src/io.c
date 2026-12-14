/*
 * io.c -- High-performance block device reading and writing.
 *
 * Provides a 3-tier I/O architecture:
 *  Tier 1: Direct pread/pwrite if SELinux allows opening the block device.
 *  Tier 2: Persistent root helper daemon (`bitlocker_io`) over binary pipes
 *          (~30 microsecond latency, zero fork per sector, zero CPU thrashing).
 *  Tier 3: Fallback to single-invocation `su -c dd` if daemon unavailable.
 *
 * This file is part of BitLockerDroid.
 */
#define _GNU_SOURCE 1
#include "dislocker/dislocker_priv.h"

#include <errno.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <time.h>
#include <signal.h>
#include <sys/wait.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/ioctl.h>
#include <sys/uio.h>
#include <linux/fs.h>
#include <dirent.h>

#ifndef F_SETPIPE_SZ
#define F_SETPIPE_SZ 1031
#endif
#ifndef F_GETPIPE_SZ
#define F_GETPIPE_SZ 1032
#endif

#ifdef __ANDROID__
#include <android/log.h>
#define DLOG(...) __android_log_print(ANDROID_LOG_INFO, "BitLockerIO", __VA_ARGS__)
#define ELOG(...) __android_log_print(ANDROID_LOG_ERROR, "BitLockerIO", __VA_ARGS__)
#else
#define DLOG(...) do { fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#define ELOG(...) do { fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#endif

#define DAEMON_MAGIC 0x4249544C // 'BITL'

#define CMD_EXIT  0
#define CMD_READ  1
#define CMD_WRITE 2
#define CMD_SYNC  3
#define CMD_SIZE  4

/* Keep fd-transport response time bounded while allowing finite USB/SCSI retries. */
#ifndef IO_RESPONSE_TIMEOUT_MS
#define IO_RESPONSE_TIMEOUT_MS 60000
#endif
#define IO_DAEMON_MAX_CHUNK (4 * 1024 * 1024)

typedef struct {
	struct timespec expires;
} io_deadline_t;

static int io_deadline_init(io_deadline_t *deadline, int timeout_ms)
{
	if (clock_gettime(CLOCK_MONOTONIC, &deadline->expires) != 0) return -1;
	deadline->expires.tv_sec += timeout_ms / 1000;
	deadline->expires.tv_nsec += (long)(timeout_ms % 1000) * 1000000L;
	if (deadline->expires.tv_nsec >= 1000000000L) {
		deadline->expires.tv_sec++;
		deadline->expires.tv_nsec -= 1000000000L;
	}
	return 0;
}

/* poll() accepts milliseconds; round up so a sub-ms remainder is not early timeout. */
static int io_deadline_remaining_ms(const io_deadline_t *deadline)
{
	struct timespec now;
	if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return -1;
	int64_t ns = (int64_t)(deadline->expires.tv_sec - now.tv_sec) * 1000000000LL +
		(int64_t)deadline->expires.tv_nsec - now.tv_nsec;
	if (ns <= 0) return 0;
	int64_t ms = (ns + 999999LL) / 1000000LL;
	return ms > INT_MAX ? INT_MAX : (int)ms;
}

static const char *const SU_PATHS[] = {
	"/system/bin/su",
	"/product/bin/su",
	"/system/xbin/su",
	"/sbin/su",
	NULL
};

static const char *const DAEMON_PATHS[] = {
	"/data/user/0/com.bitlockerdroid/files/bitlocker_io",
	"/data/data/com.bitlockerdroid/files/bitlocker_io",
	NULL
};

static void maximize_pipe_size(int fd) {
	static const int sizes[] = { 4 * 1024 * 1024, 2 * 1024 * 1024, 1024 * 1024, 512 * 1024, 256 * 1024 };
	for (size_t i = 0; i < sizeof(sizes) / sizeof(sizes[0]); i++) {
		if (fcntl(fd, F_SETPIPE_SZ, sizes[i]) >= 0) {
			break;
		}
	}
}

/* Helper to read exactly `count` bytes from non-blocking `fd` with speculative read and timeout */
static int pipe_read_exact(int fd, void *buf, size_t count, int timeout_ms)
{
	io_deadline_t deadline;
	if (io_deadline_init(&deadline, timeout_ms) != 0) return -errno;
	size_t got = 0;
	while (got < count) {
		int remaining_ms = io_deadline_remaining_ms(&deadline);
		if (remaining_ms < 0) return -errno;
		if (remaining_ms == 0) return -ETIMEDOUT;
		ssize_t r = read(fd, (char *)buf + got, count - got);
		if (r > 0) {
			got += (size_t)r;
			continue;
		}
		if (r < 0) {
			if (errno == EINTR) continue;
			if (errno == EAGAIN || errno == EWOULDBLOCK) {
				struct pollfd pfd = { .fd = fd, .events = POLLIN };
				int pr = poll(&pfd, 1, remaining_ms);
				if (pr < 0) {
					if (errno == EINTR) continue;
					return -1;
				}
				if (pr == 0) return -ETIMEDOUT;
				if (!(pfd.revents & POLLIN)) return -EIO;
				continue;
			}
			return -errno;
		}
		if (r == 0) {
			// EOF
			return got == 0 ? 0 : -EIO;
		}
	}
	return (int)got;
}

/* Helper to write exactly `count` bytes to non-blocking `fd` with speculative write and timeout */
static int pipe_write_exact(int fd, const void *buf, size_t count, int timeout_ms)
{
	io_deadline_t deadline;
	if (io_deadline_init(&deadline, timeout_ms) != 0) return -errno;
	size_t written = 0;
	while (written < count) {
		int remaining_ms = io_deadline_remaining_ms(&deadline);
		if (remaining_ms < 0) return -errno;
		if (remaining_ms == 0) return -ETIMEDOUT;
		ssize_t w = write(fd, (const char *)buf + written, count - written);
		if (w > 0) {
			written += (size_t)w;
			continue;
		}
		if (w < 0) {
			if (errno == EINTR) continue;
			if (errno == EAGAIN || errno == EWOULDBLOCK) {
				struct pollfd pfd = { .fd = fd, .events = POLLOUT };
				int pr = poll(&pfd, 1, remaining_ms);
				if (pr < 0) {
					if (errno == EINTR) continue;
					return -1;
				}
				if (pr == 0) return -ETIMEDOUT;
				if (!(pfd.revents & POLLOUT)) return -EIO;
				continue;
			}
			return -errno;
		}
		if (w == 0) return -EIO;
	}
	return (int)written;
}

/* Helper to write multiple buffers atomically to non-blocking `fd` */
static int pipe_writev_exact(int fd, const struct iovec *iov, int iovcnt, int timeout_ms)
{
	io_deadline_t deadline;
	if (io_deadline_init(&deadline, timeout_ms) != 0) return -errno;
	size_t total = 0;
	for (int i = 0; i < iovcnt; i++) total += iov[i].iov_len;
	size_t written = 0;
	int cur_idx = 0;
	size_t cur_off = 0;

	while (written < total) {
		int remaining_ms = io_deadline_remaining_ms(&deadline);
		if (remaining_ms < 0) return -errno;
		if (remaining_ms == 0) return -ETIMEDOUT;
		struct iovec liov[8];
		int lcnt = 0;
		for (int i = cur_idx; i < iovcnt && lcnt < 8; i++) {
			if (i == cur_idx) {
				liov[lcnt].iov_base = (char *)iov[i].iov_base + cur_off;
				liov[lcnt].iov_len = iov[i].iov_len - cur_off;
			} else {
				liov[lcnt].iov_base = iov[i].iov_base;
				liov[lcnt].iov_len = iov[i].iov_len;
			}
			lcnt++;
		}

		ssize_t w = writev(fd, liov, lcnt);
		if (w > 0) {
			written += (size_t)w;
			size_t rem = (size_t)w;
			while (cur_idx < iovcnt && rem > 0) {
				size_t avail = iov[cur_idx].iov_len - cur_off;
				if (rem >= avail) {
					rem -= avail;
					cur_idx++;
					cur_off = 0;
				} else {
					cur_off += rem;
					rem = 0;
				}
			}
			continue;
		}
		if (w < 0) {
			if (errno == EINTR) continue;
			if (errno == EAGAIN || errno == EWOULDBLOCK) {
				struct pollfd pfd = { .fd = fd, .events = POLLOUT };
				int pr = poll(&pfd, 1, remaining_ms);
				if (pr < 0) {
					if (errno == EINTR) continue;
					return -1;
				}
				if (pr == 0) return -ETIMEDOUT;
				if (!(pfd.revents & POLLOUT)) return -EIO;
				continue;
			}
			return -errno;
		}
		if (w == 0) return -EIO;
	}
	return (int)written;
}

static int is_safe_device_path(const char *path)
{
	if (!path || !*path) return 0;
	for (const char *p = path; *p; p++) {
		char c = *p;
		if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
		      (c >= '0' && c <= '9') || c == '/' || c == '_' ||
		      c == '-' || c == '.' || c == ':' || c == ',')) {
			return 0;
		}
	}
	return 1;
}

/* Find an accessible, non-symlink daemon binary owned by this app or root */
static const char *find_daemon_binary(void)
{
	uid_t self_uid = getuid();
	for (int i = 0; DAEMON_PATHS[i] != NULL; i++) {
		struct stat st;
		if (lstat(DAEMON_PATHS[i], &st) != 0) continue;
		if (!S_ISREG(st.st_mode)) continue;
		if ((st.st_mode & (S_IWGRP | S_IWOTH)) != 0) continue;
		if (st.st_uid != self_uid && st.st_uid != 0) continue;
		if (access(DAEMON_PATHS[i], X_OK) == 0) {
			return DAEMON_PATHS[i];
		}
	}
	return NULL;
}

static int is_fd_transport(const dis_ctx_t *ctx)
{
	return ctx && strncmp(ctx->device_path, "fd:", 3) == 0;
}

static int io_is_poisoned(const dis_ctx_t *ctx)
{
	return __atomic_load_n(&ctx->io_poisoned, __ATOMIC_ACQUIRE) != 0;
}

/* Caller holds io_lock after initialization. Closes active transport endpoints
 * (either fd: socketpair or Tier-2 io_daemon pipes) and marks the channel
 * poisoned so desynchronized pipes/sockets are never reused. */
static void poison_io_transport_locked(dis_ctx_t *ctx)
{
	if (!ctx) return;
	__atomic_store_n(&ctx->io_poisoned, 1, __ATOMIC_RELEASE);
	if (ctx->io_in_fd >= 0) close(ctx->io_in_fd);
	if (ctx->io_out_fd >= 0 && ctx->io_out_fd != ctx->io_in_fd) close(ctx->io_out_fd);
	ctx->io_in_fd = -1;
	ctx->io_out_fd = -1;
	if (!is_fd_transport(ctx) && ctx->io_pid > 0) {
		kill(ctx->io_pid, SIGKILL);
	}
}

static int set_nonblocking(int fd)
{
	int flags = fcntl(fd, F_GETFL, 0);
	return flags >= 0 && fcntl(fd, F_SETFL, flags | O_NONBLOCK) == 0 ? 0 : -1;
}

static int start_root_daemon(dis_ctx_t *ctx, const char *cmd);

int dis_io_init(dis_ctx_t *ctx)
{
	if (!ctx) return -1;

	/* Writing to the daemon pipe after it died must surface as EPIPE, not
	 * terminate the whole app with SIGPIPE. Process-wide and idempotent. */
	signal(SIGPIPE, SIG_IGN);

	pthread_mutex_init(&ctx->io_lock, NULL);
	ctx->fd = -1;
	ctx->io_in_fd = -1;
	ctx->io_out_fd = -1;
	ctx->io_poisoned = 0;
	ctx->io_pid = -1;

	if (!is_safe_device_path(ctx->device_path)) {
		dis_set_error("Security error: unsafe device path %s", ctx->device_path);
		return -1;
	}

	// 0. In-process fd / socketpair support (e.g. "fd:<in_fd>:<out_fd>" or "fd:<fd>")
	if (strncmp(ctx->device_path, "fd:", 3) == 0) {
		int in_fd = -1, out_fd = -1;
		if (sscanf(ctx->device_path + 3, "%d:%d", &in_fd, &out_fd) == 2) {
			ctx->io_in_fd = in_fd;
			ctx->io_out_fd = out_fd;
		} else if (sscanf(ctx->device_path + 3, "%d", &in_fd) == 1) {
			ctx->io_in_fd = in_fd;
			ctx->io_out_fd = in_fd;
		}
		if (ctx->io_in_fd >= 0 && ctx->io_out_fd >= 0) {
			if (set_nonblocking(ctx->io_in_fd) != 0 ||
				(ctx->io_out_fd != ctx->io_in_fd && set_nonblocking(ctx->io_out_fd) != 0)) {
				dis_set_error("Could not enable nonblocking I/O on fd transport");
				pthread_mutex_lock(&ctx->io_lock);
				poison_io_transport_locked(ctx);
				pthread_mutex_unlock(&ctx->io_lock);
				return -1;
			}
			int32_t magic = 0;
			int r = pipe_read_exact(ctx->io_out_fd, &magic, sizeof(magic), 5000);
			if (r == sizeof(magic) && magic == DAEMON_MAGIC) {
				DLOG("Connected to in-process I/O fd: in=%d, out=%d", ctx->io_in_fd, ctx->io_out_fd);
				return 0;
			}
			ELOG("Handshake failed on in-process fd (ret=%d, magic=0x%08x)", r, (unsigned int)magic);
			dis_set_error("In-process I/O handshake failed on %s", ctx->device_path);
			pthread_mutex_lock(&ctx->io_lock);
			poison_io_transport_locked(ctx);
			pthread_mutex_unlock(&ctx->io_lock);
			return -1;
		}
		dis_set_error("Invalid fd path %s", ctx->device_path);
		return -1;
	}

	// 1. Try direct open
	ctx->fd = open(ctx->device_path, O_RDWR | O_LARGEFILE | O_CLOEXEC);
	if (ctx->fd < 0) {
		ctx->fd = open(ctx->device_path, O_RDONLY | O_LARGEFILE | O_CLOEXEC);
	}
	if (ctx->fd >= 0) {
		DLOG("Direct block access OK: %s (fd=%d)", ctx->device_path, ctx->fd);
		return 0;
	}

	// 2. Spawn persistent root I/O daemon
	const char *daemon_bin = find_daemon_binary();
	if (!daemon_bin) {
		DLOG("No trusted bitlocker_io daemon binary found; falling back");
		return 0;
	}
	char cmd[1024];
	int cmd_len = snprintf(cmd, sizeof(cmd), "%s '%s'", daemon_bin, ctx->device_path);
	if (cmd_len <= 0 || cmd_len >= (int)sizeof(cmd)) {
		dis_set_error("Daemon command path too long");
		return -1;
	}

	/* Only a broken startup pipe is retryable. No block command has been
	 * sent yet. Never reconnect an established session or replay writes. */
	int rc = start_root_daemon(ctx, cmd);
	if (rc == -EPIPE) {
		usleep(100000);
		rc = start_root_daemon(ctx, cmd);
	}
	return rc;
}

static int start_root_daemon(dis_ctx_t *ctx, const char *cmd)
{
	int p_to_child[2];
	int p_from_child[2];
	if (pipe(p_to_child) != 0) {
		dis_set_error("Failed to create daemon pipes: %s", strerror(errno));
		return -1;
	}
	if (pipe(p_from_child) != 0) {
		close(p_to_child[0]);
		close(p_to_child[1]);
		dis_set_error("Failed to create daemon pipes: %s", strerror(errno));
		return -1;
	}

	maximize_pipe_size(p_to_child[0]);
	maximize_pipe_size(p_to_child[1]);
	maximize_pipe_size(p_from_child[0]);
	maximize_pipe_size(p_from_child[1]);

	pid_t pid = fork();
	if (pid < 0) {
		close(p_to_child[0]); close(p_to_child[1]);
		close(p_from_child[0]); close(p_from_child[1]);
		dis_set_error("Fork daemon failed: %s", strerror(errno));
		return -1;
	}

	if (pid == 0) {
		// Child
		close(p_to_child[1]);
		close(p_from_child[0]);

		dup2(p_to_child[0], STDIN_FILENO);
		dup2(p_from_child[1], STDOUT_FILENO);

		close(p_to_child[0]);
		close(p_from_child[1]);

		// Close all inherited file descriptors (>= 3) so child daemons never leak
		// pipes opened by concurrent Runtime.exec / ProcessBuilder in ART.
#if defined(__NR_close_range)
		if (syscall(__NR_close_range, 3, ~0U, 0) != 0)
#endif
		{
			DIR *d = opendir("/proc/self/fd");
			if (d) {
				int dfd = dirfd(d);
				struct dirent *de;
				while ((de = readdir(d)) != NULL) {
					int fd = atoi(de->d_name);
					if (fd > 2 && fd != dfd) {
						close(fd);
					}
				}
				closedir(d);
			} else {
				int max_fd = (int)sysconf(_SC_OPEN_MAX);
				if (max_fd < 0 || max_fd > 4096) max_fd = 4096;
				for (int fd = 3; fd < max_fd; fd++) {
					close(fd);
				}
			}
		}

		for (int i = 0; SU_PATHS[i] != NULL; i++) {
			execl(SU_PATHS[i], "su", "-c", cmd, (char *)NULL);
		}
		_exit(127);
	}

	// Parent
	close(p_to_child[0]);
	close(p_from_child[1]);

	// Set non-blocking on parent pipe fds for speculative zero-poll I/O
	int fl = fcntl(p_to_child[1], F_GETFL, 0);
	if (fl >= 0) fcntl(p_to_child[1], F_SETFL, fl | O_NONBLOCK);
	fl = fcntl(p_from_child[0], F_GETFL, 0);
	if (fl >= 0) fcntl(p_from_child[0], F_SETFL, fl | O_NONBLOCK);

	// Read handshake from daemon (wait up to 3000 ms)
	int32_t magic = 0;
	int r = pipe_read_exact(p_from_child[0], &magic, sizeof(magic), 3000);
	if (r == sizeof(magic) && magic == DAEMON_MAGIC) {
		ctx->io_in_fd = p_to_child[1];
		ctx->io_out_fd = p_from_child[0];
		ctx->io_pid = pid;
		DLOG("Connected to persistent root I/O daemon for %s (pid=%d)", ctx->device_path, (int)pid);
		return 0;
	}

	ELOG("Failed to handshake with daemon (ret=%d, magic=0x%08x), killing helper", r, (unsigned int)magic);
	close(p_to_child[1]);
	close(p_from_child[0]);
	kill(pid, SIGKILL);
	while (waitpid(pid, NULL, 0) < 0 && errno == EINTR) {}

	/* A failed handshake cannot silently become a dd session: it has no
	 * persistent handle for CMD_SYNC when the user closes the volume. */
	dis_set_error("Root I/O handshake failed for %s (result=%d, reply=%d)",
		ctx->device_path, r, (int)magic);
	return (r == 0 || r == -EIO) ? -EPIPE : -1;
}

void dis_io_destroy(dis_ctx_t *ctx)
{
	if (!ctx) return;

	if (ctx->io_in_fd >= 0) {
		pthread_mutex_lock(&ctx->io_lock);
		uint8_t exit_cmd = CMD_EXIT;
		/* Daemon may already be gone; EPIPE here is expected and harmless
		 * now that SIGPIPE is ignored. */
		ssize_t wr = write(ctx->io_in_fd, &exit_cmd, 1);
		(void)wr;
		close(ctx->io_in_fd);
		if (ctx->io_out_fd != ctx->io_in_fd && ctx->io_out_fd >= 0) {
			close(ctx->io_out_fd);
		}
		ctx->io_in_fd = -1;
		ctx->io_out_fd = -1;
		__atomic_store_n(&ctx->io_poisoned, 1, __ATOMIC_RELEASE);
		pthread_mutex_unlock(&ctx->io_lock);
	}

	if (ctx->io_pid > 0) {
		/* Give the daemon a moment to exit on its own, then force-kill
		 * so no zombie or orphan is left holding the pipe. */
		int rc = 0;
		for (int i = 0; i < 50; i++) {
			rc = waitpid(ctx->io_pid, NULL, WNOHANG);
			if (rc == ctx->io_pid || rc < 0) break;
			usleep(10000);
		}
		if (rc <= 0) {
			kill(ctx->io_pid, SIGKILL);
			waitpid(ctx->io_pid, NULL, 0);
		}
		ctx->io_pid = -1;
	}

	if (ctx->fd >= 0) {
		close(ctx->fd);
		ctx->fd = -1;
	}

	pthread_mutex_destroy(&ctx->io_lock);
}

/* Fallback: single su -c dd read */
static int dis_blk_read_dd(dis_ctx_t *ctx, uint8_t *buf, off_t offset, size_t len)
{
	int pipefd[2];
	if (pipe(pipefd) != 0) return -1;

	pid_t pid = fork();
	if (pid < 0) {
		close(pipefd[0]); close(pipefd[1]);
		return -1;
	}

	if (pid == 0) {
		close(pipefd[0]);
		dup2(pipefd[1], STDOUT_FILENO);
		close(pipefd[1]);

		char offset_s[32], count_s[32];
		snprintf(offset_s, sizeof(offset_s), "%lld", (long long)(ctx->offset + offset));
		snprintf(count_s, sizeof(count_s), "%zu", len);

		char ddcmd[1024];
		snprintf(ddcmd, sizeof(ddcmd),
			"dd if='%s' bs=1 skip=%s count=%s 2>/dev/null",
			ctx->device_path, offset_s, count_s);

		for (int i = 0; SU_PATHS[i] != NULL; i++) {
			execl(SU_PATHS[i], "su", "-c", ddcmd, (char *)NULL);
		}
		_exit(127);
	}

	close(pipefd[1]);
	size_t got = 0;
	while (got < len) {
		ssize_t r = read(pipefd[0], buf + got, len - got);
		if (r < 0) {
			if (errno == EINTR) continue;
			break;
		}
		if (r == 0) break;
		got += (size_t)r;
	}
	close(pipefd[0]);

	int status = 0;
	waitpid(pid, &status, 0);

	return (got == len) ? (int)got : -1;
}

/* Fallback: single su -c dd write */
static int dis_blk_write_dd(dis_ctx_t *ctx, const uint8_t *buf, off_t offset, size_t len)
{
	int pipefd[2];
	if (pipe(pipefd) != 0) return -1;

	pid_t pid = fork();
	if (pid < 0) {
		close(pipefd[0]); close(pipefd[1]);
		return -1;
	}

	if (pid == 0) {
		close(pipefd[1]);
		dup2(pipefd[0], STDIN_FILENO);
		close(pipefd[0]);

		char seek_s[32], count_s[32];
		snprintf(seek_s, sizeof(seek_s), "%lld", (long long)(ctx->offset + offset));
		snprintf(count_s, sizeof(count_s), "%zu", len);

		char ddcmd[1024];
		snprintf(ddcmd, sizeof(ddcmd),
			"dd of='%s' bs=1 seek=%s count=%s conv=notrunc 2>/dev/null",
			ctx->device_path, seek_s, count_s);

		for (int i = 0; SU_PATHS[i] != NULL; i++) {
			execl(SU_PATHS[i], "su", "-c", ddcmd, (char *)NULL);
		}
		_exit(127);
	}

	close(pipefd[0]);
	size_t written = 0;
	while (written < len) {
		ssize_t w = write(pipefd[1], buf + written, len - written);
		if (w < 0) {
			if (errno == EINTR) continue;
			break;
		}
		if (w == 0) break;
		written += (size_t)w;
	}
	close(pipefd[1]);

	int status = 0;
	waitpid(pid, &status, 0);

	return (written == len && WIFEXITED(status) && WEXITSTATUS(status) == 0) ? (int)written : -1;
}

static int dis_blk_read_internal(dis_ctx_t *ctx, uint8_t *buf, off_t offset, size_t len)
{
	if (io_is_poisoned(ctx)) {
		dis_set_error("I/O channel is poisoned after a previous protocol failure");
		return -1;
	}

	// 1. Direct fd
	if (ctx->fd >= 0) {
		ssize_t n = pread(ctx->fd, buf, len, (off_t)(ctx->offset + offset));
		if (n == (ssize_t)len) return (int)len;
		dis_set_error("Direct pread failed: %s", strerror(errno));
		return -1;
	}

	// 2. Persistent daemon
	if (is_fd_transport(ctx) || ctx->io_in_fd >= 0) {
		pthread_mutex_lock(&ctx->io_lock);
		if (io_is_poisoned(ctx) || ctx->io_in_fd < 0 || ctx->io_out_fd < 0) {
			pthread_mutex_unlock(&ctx->io_lock);
			return -1;
		}

		size_t done = 0;
		while (done < len) {
			size_t chunk = len - done;
			if (chunk > IO_DAEMON_MAX_CHUNK) chunk = IO_DAEMON_MAX_CHUNK;

			uint8_t req[13];
			req[0] = CMD_READ;
			uint64_t disk_off = (uint64_t)(ctx->offset + offset + (off_t)done);
			uint32_t req_len = (uint32_t)chunk;
			memcpy(req + 1, &disk_off, 8);
			memcpy(req + 9, &req_len, 4);

			int wr = pipe_write_exact(ctx->io_in_fd, req, sizeof(req), IO_RESPONSE_TIMEOUT_MS);
			if (wr != sizeof(req)) {
				ELOG("dis_blk_read: write req failed wr=%d (expected %zu), errno=%d (%s)", wr, sizeof(req), errno, strerror(errno));
				poison_io_transport_locked(ctx);
				pthread_mutex_unlock(&ctx->io_lock);
				dis_set_error(wr == -ETIMEDOUT ? "Daemon read request write timed out" : "Daemon read request write failed (%d)", wr);
				return -1;
			}

			int32_t status = 0;
			int rr = pipe_read_exact(ctx->io_out_fd, &status, sizeof(status), IO_RESPONSE_TIMEOUT_MS);
			if (rr != sizeof(status) || status != (int32_t)chunk) {
				ELOG("dis_blk_read: read status failed rr=%d, status=%d (expected %zu), errno=%d (%s)", rr, status, chunk, errno, strerror(errno));
				poison_io_transport_locked(ctx);
				pthread_mutex_unlock(&ctx->io_lock);
				dis_set_error(rr == -ETIMEDOUT ? "Daemon read status timed out" : "Daemon read status failed (result=%d, status=%d, expected=%zu)", rr, (int)status, chunk);
				return -1;
			}

			int pr = pipe_read_exact(ctx->io_out_fd, buf + done, chunk, IO_RESPONSE_TIMEOUT_MS);
			if (pr != (int)chunk) {
				ELOG("dis_blk_read: read payload failed pr=%d (expected %zu), errno=%d (%s)", pr, chunk, errno, strerror(errno));
				poison_io_transport_locked(ctx);
				pthread_mutex_unlock(&ctx->io_lock);
				dis_set_error(pr == -ETIMEDOUT ? "Daemon read payload timed out" : "Daemon read payload truncated (result=%d, expected=%zu)", pr, chunk);
				return -1;
			}
			done += chunk;
		}

		pthread_mutex_unlock(&ctx->io_lock);
		return (int)len;
	}

	// An fd: transport is a framed socket, not a device path for dd.
	if (is_fd_transport(ctx) || io_is_poisoned(ctx)) {
		dis_set_error("fd transport is unavailable");
		return -1;
	}

	// 3. Fallback to su -c dd
	return dis_blk_read_dd(ctx, buf, offset, len);
}

int dis_blk_read(dis_ctx_t *ctx, uint8_t *buf, off_t offset, size_t len)
{
	if (!ctx || !buf || len == 0 || offset < 0 || !ctx->device_path[0])
		return -1;

	if (!is_safe_device_path(ctx->device_path)) {
		dis_set_error("Security error: unsafe device path %s", ctx->device_path);
		return -1;
	}

	int ret = dis_blk_read_internal(ctx, buf, offset, len);
	if (ret >= 0) return ret;
	// Never recover a failed framed fd: request/response alignment may be lost,
	// and zero-filling sectors would falsely report corrupted data as a read.
	if (is_fd_transport(ctx) || io_is_poisoned(ctx)) return -1;

	// Resilient fallback for bad sectors on larger reads
	if (len > 512) {
		size_t sec_sz = (ctx->sector_size > 0) ? ctx->sector_size : 512;
		size_t done = 0;
		int has_salvaged = 0;
		while (done < len) {
			size_t chunk = (len - done >= sec_sz) ? sec_sz : (len - done);
			int sr = dis_blk_read_internal(ctx, buf + done, offset + done, chunk);
			if (sr >= 0) {
				has_salvaged = 1;
			} else {
				// Zero-fill damaged sector to prevent crash
				memset(buf + done, 0, chunk);
			}
			done += chunk;
		}
		if (has_salvaged) {
			DLOG("dis_blk_read: salvaged bad sectors with zero-fill at offset %lld len %zu",
				(long long)offset, len);
			return (int)len;
		}
	}

	return -1;
}

static int dis_blk_write_internal(dis_ctx_t *ctx, const uint8_t *buf, off_t offset, size_t len, int check_barrier)
{
	if (!ctx || !buf || len == 0 || offset < 0 || !ctx->device_path[0])
		return -1;
	if (io_is_poisoned(ctx)) {
		dis_set_error("I/O channel is poisoned after a previous protocol failure");
		return -1;
	}

	if (check_barrier) {
		/* Write barrier: protect BitLocker volume header (sectors 0..15) and metadata blocks */
		size_t header_bytes = 8192;
		if (ctx->information && ctx->information->nb_backup_sectors > 0) {
			header_bytes = (size_t)ctx->information->nb_backup_sectors * ctx->sector_size;
		}
		off_t abs_off = ctx->offset + offset;
		if (abs_off < (off_t)header_bytes) {
			dis_set_error("Write barrier violation: offset %lld is in protected BitLocker header area",
				(long long)abs_off);
			return -1;
		}
		if (ctx->information) {
			for (int i = 0; i < 3; i++) {
				off_t info_off = (off_t)ctx->information->information_off[i];
				if (info_off != 0 && abs_off >= info_off && abs_off < info_off + 0x10000) {
					dis_set_error("Write barrier violation: offset %lld is in protected FVE metadata block %d",
						(long long)abs_off, i);
					return -1;
				}
			}
		}
	}

	if (!is_safe_device_path(ctx->device_path)) {
		dis_set_error("Security error: unsafe device path %s", ctx->device_path);
		return -1;
	}

	// 1. Direct fd
	if (ctx->fd >= 0) {
		ssize_t n = pwrite(ctx->fd, buf, len, (off_t)(ctx->offset + offset));
		if (n == (ssize_t)len) return (int)len;
		dis_set_error("Direct pwrite failed: %s", strerror(errno));
		return -1;
	}

	// 2. Persistent daemon
	if (is_fd_transport(ctx) || ctx->io_in_fd >= 0) {
		pthread_mutex_lock(&ctx->io_lock);
		if (io_is_poisoned(ctx) || ctx->io_in_fd < 0 || ctx->io_out_fd < 0) {
			pthread_mutex_unlock(&ctx->io_lock);
			return -1;
		}

		size_t done = 0;
		while (done < len) {
			size_t chunk = len - done;
			if (chunk > IO_DAEMON_MAX_CHUNK) chunk = IO_DAEMON_MAX_CHUNK;

			uint8_t req[13];
			req[0] = CMD_WRITE;
			uint64_t disk_off = (uint64_t)(ctx->offset + offset + (off_t)done);
			uint32_t req_len = (uint32_t)chunk;
			memcpy(req + 1, &disk_off, 8);
			memcpy(req + 9, &req_len, 4);

			struct iovec iov[2];
			iov[0].iov_base = req;
			iov[0].iov_len = sizeof(req);
			iov[1].iov_base = (void *)(buf + done);
			iov[1].iov_len = chunk;

			int wr = pipe_writev_exact(ctx->io_in_fd, iov, 2, IO_RESPONSE_TIMEOUT_MS);
			if (wr != (int)(sizeof(req) + chunk)) {
				poison_io_transport_locked(ctx);
				pthread_mutex_unlock(&ctx->io_lock);
				dis_set_error(wr == -ETIMEDOUT ? "Daemon write request/payload timed out" : "Daemon write request/payload failed (%d)", wr);
				return -1;
			}

			int32_t status = 0;
			int rr = pipe_read_exact(ctx->io_out_fd, &status, sizeof(status), IO_RESPONSE_TIMEOUT_MS);
			if (rr != sizeof(status) || status != (int32_t)chunk) {
				poison_io_transport_locked(ctx);
				pthread_mutex_unlock(&ctx->io_lock);
				dis_set_error(rr == -ETIMEDOUT ? "Daemon write completion status timed out" : "Daemon write completion failed (result=%d, status=%d, expected=%zu)", rr, (int)status, chunk);
				return -1;
			}
			done += chunk;
		}

		pthread_mutex_unlock(&ctx->io_lock);
		return (int)len;
	}

	if (is_fd_transport(ctx) || io_is_poisoned(ctx)) {
		dis_set_error("fd transport is unavailable");
		return -1;
	}

	// 3. Fallback to su -c dd
	return dis_blk_write_dd(ctx, buf, offset, len);
}

int dis_blk_write(dis_ctx_t *ctx, const uint8_t *buf, off_t offset, size_t len)
{
	return dis_blk_write_internal(ctx, buf, offset, len, 1);
}

int dis_blk_write_raw(dis_ctx_t *ctx, const uint8_t *buf, off_t offset, size_t len)
{
	return dis_blk_write_internal(ctx, buf, offset, len, 0);
}

uint64_t dis_blk_get_size(dis_ctx_t *ctx)
{
	if (!ctx || !ctx->device_path[0]) return 0;
	if (io_is_poisoned(ctx)) return 0;

	// 1. Direct fd
	if (ctx->fd >= 0) {
		uint64_t size = 0;
#ifdef BLKGETSIZE64
		if (ioctl(ctx->fd, BLKGETSIZE64, &size) == 0 && size > 0)
			return size;
#endif
		off_t end = lseek(ctx->fd, 0, SEEK_END);
		if (end > 0) return (uint64_t)end;
	}

	// 2. Persistent daemon
	if (is_fd_transport(ctx) || ctx->io_in_fd >= 0) {
		pthread_mutex_lock(&ctx->io_lock);
		if (io_is_poisoned(ctx) || ctx->io_in_fd < 0 || ctx->io_out_fd < 0) {
			pthread_mutex_unlock(&ctx->io_lock);
			return 0;
		}
		uint8_t cmd = CMD_SIZE;
		int wr = pipe_write_exact(ctx->io_in_fd, &cmd, 1, IO_RESPONSE_TIMEOUT_MS);
		if (wr != 1) {
			poison_io_transport_locked(ctx);
			pthread_mutex_unlock(&ctx->io_lock);
			dis_set_error(wr == -ETIMEDOUT ? "Daemon size request timed out" : "Daemon size request failed (%d)", wr);
			return 0;
		}
		uint64_t size = 0;
		int rr = pipe_read_exact(ctx->io_out_fd, &size, sizeof(size), IO_RESPONSE_TIMEOUT_MS);
		if (rr != sizeof(size)) {
			poison_io_transport_locked(ctx);
			pthread_mutex_unlock(&ctx->io_lock);
			dis_set_error(rr == -ETIMEDOUT ? "Daemon size response timed out" : "Daemon size response failed (%d)", rr);
			return 0;
		}
		pthread_mutex_unlock(&ctx->io_lock);
		return size;
	}

	return 0;
}

int dis_blk_sync(dis_ctx_t *ctx)
{
	if (!ctx) return -1;
	if (io_is_poisoned(ctx)) {
		dis_set_error("I/O channel is poisoned after a previous protocol failure");
		return -1;
	}

	if (ctx->fd >= 0) {
		return fdatasync(ctx->fd) == 0 ? 0 : -1;
	}

	if (is_fd_transport(ctx) || ctx->io_in_fd >= 0) {
		pthread_mutex_lock(&ctx->io_lock);
		if (io_is_poisoned(ctx) || ctx->io_in_fd < 0 || ctx->io_out_fd < 0) {
			pthread_mutex_unlock(&ctx->io_lock);
			return -1;
		}
		uint8_t cmd = CMD_SYNC;
		int wr = pipe_write_exact(ctx->io_in_fd, &cmd, 1, IO_RESPONSE_TIMEOUT_MS);
		if (wr != 1) {
			poison_io_transport_locked(ctx);
			pthread_mutex_unlock(&ctx->io_lock);
			dis_set_error(wr == -ETIMEDOUT ? "Daemon sync request timed out" : "Daemon sync request failed (%d)", wr);
			return -1;
		}
		int32_t status = 0;
		int rr = pipe_read_exact(ctx->io_out_fd, &status, sizeof(status), IO_RESPONSE_TIMEOUT_MS);
		if (rr != sizeof(status)) {
			poison_io_transport_locked(ctx);
			pthread_mutex_unlock(&ctx->io_lock);
			dis_set_error(rr == -ETIMEDOUT ? "Daemon sync status timed out" : "Daemon sync status read failed (%d)", rr);
			return -1;
		}
		if (status != 0) {
			poison_io_transport_locked(ctx);
			pthread_mutex_unlock(&ctx->io_lock);
			return -1;
		}
		pthread_mutex_unlock(&ctx->io_lock);
		return 0;
	}

	dis_set_error("No active I/O channel available for cache synchronization");
	return -1;
}
