#ifndef BLD_FUSE_ACCESS_H
#define BLD_FUSE_ACCESS_H

#include <errno.h>
#include <fcntl.h>
#include <linux/fuse.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>

/* Immutable for one mount. Full Android UIDs include the user/profile.
 * An absent option is global sharing. Invalid options must abort the mount. */
#define FUSE_MAX_GRANTS 64
enum fuse_grant { GRANT_NONE, GRANT_READ, GRANT_WRITE };
typedef struct {
    unsigned count;
    int lease_fd;
    pid_t owner;
    struct { uint32_t uid; enum fuse_grant grant; } entries[FUSE_MAX_GRANTS];
} fuse_policy_t;

/* The app owns a POSIX write lock on byte zero of this mount's private
 * status file. Closing it or losing the process ends admission automatically.
 * This does not write the status marker or interrupt outstanding file I/O. */
static pid_t fuse_lease_owner(int fd) {
    struct flock lock = {.l_type = F_WRLCK, .l_whence = SEEK_SET, .l_len = 1};
    if (fd < 0 || fcntl(fd, F_GETLK, &lock) < 0 || lock.l_type != F_WRLCK) return -1;
    return lock.l_pid;
}

/* Strictly increasing decimal UID:ro or UID:rw pairs. */
static int parse_fuse_policy(fuse_policy_t *policy, const char *p) {
    if (policy->count) return -EINVAL;
    fuse_policy_t parsed = {0};
    for (;;) {
        if (parsed.count == FUSE_MAX_GRANTS || *p < '1' || *p > '9') return -EINVAL;
        uint32_t uid = 0;
        while (*p >= '0' && *p <= '9') {
            uint32_t digit = (uint32_t)(*p++ - '0');
            if (uid > (INT32_MAX - digit) / 10) return -EINVAL;
            uid = uid * 10 + digit;
        }
        if (uid % 100000 < 10000 || uid % 100000 >= 20000 ||
            (parsed.count && uid <= parsed.entries[parsed.count - 1].uid)) return -EINVAL;
        if (*p++ != ':' || *p++ != 'r' || (*p != 'o' && *p != 'w')) return -EINVAL;
        parsed.entries[parsed.count].uid = uid;
        parsed.entries[parsed.count++].grant = *p++ == 'w' ? GRANT_WRITE : GRANT_READ;
        if (!*p) break;
        if (*p++ != ',') return -EINVAL;
    }
    *policy = parsed;
    return 0;
}

static enum fuse_grant fuse_grant_for(const fuse_policy_t *policy, uint32_t uid) {
    /* Root administers the mount. Never grant access to an entire media UID. */
    if (!uid || !policy->count) return GRANT_WRITE;
    unsigned lo = 0, hi = policy->count;
    while (lo < hi) {
        unsigned mid = lo + (hi - lo) / 2;
        if (policy->entries[mid].uid == uid) return policy->entries[mid].grant;
        if (policy->entries[mid].uid < uid) lo = mid + 1;
        else hi = mid;
    }
    return GRANT_NONE;
}

/* Called before namespace access or mutation, including O_TRUNC. The kernel
 * can pass an open file to a different process for recording or playback.
 * Descriptor operations use the existing handle checks in fuse_daemon.c. */
static int fuse_path_access(const fuse_policy_t *policy, const struct fuse_in_header *in,
                            const void *data) {
    if (!policy->count) return 0;
    int write = 0;
    switch (in->opcode) {
    case FUSE_LOOKUP:
    case FUSE_OPENDIR:
    case FUSE_STATFS:
        break;
    case FUSE_GETATTR:
        if (((const struct fuse_getattr_in *)data)->getattr_flags & FUSE_GETATTR_FH) return 0;
        break;
    case FUSE_SETATTR:
        if (((const struct fuse_setattr_in *)data)->valid & FATTR_FH) return 0;
        write = 1;
        break;
    case FUSE_OPEN: {
        uint32_t flags = ((const struct fuse_open_in *)data)->flags;
        write = flags & (O_ACCMODE | O_TRUNC | O_CREAT);
        break;
    }
    case FUSE_ACCESS:
        write = ((const struct fuse_access_in *)data)->mask & W_OK;
        break;
    case FUSE_CREATE:
    case FUSE_MKDIR:
    case FUSE_UNLINK:
    case FUSE_RMDIR:
    case FUSE_RENAME:
    case FUSE_RENAME2:
        write = 1;
        break;
    default:
        /* No path operation here. Unimplemented requests return ENOSYS. */
        return 0;
    }
    enum fuse_grant grant = fuse_grant_for(policy, in->uid);
    if (grant < (write ? GRANT_WRITE : GRANT_READ)) return -EACCES;
    if (in->uid && policy->owner && fuse_lease_owner(policy->lease_fd) != policy->owner)
        return -EACCES;
    return 0;
}

#endif
