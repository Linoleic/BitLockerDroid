/*
 * fuse_daemon.c -- High-performance Userspace FUSE Mount Daemon for BitLockerDroid.
 *
 * Mounts a decrypted BitLocker volume (NTFS / exFAT / FAT32) directly to a target
 * mountpoint (e.g. /storage/BitLocker_<Label>) using Linux /dev/fuse.
 *
 * Runs with Root privileges in the PID 1 global mount namespace, allowing all
 * third-party Android applications (e.g. MT Manager, MX Player, Termux) to access
 * the decrypted drive as a real POSIX directory without any kernel filesystem drivers.
 */

#define _GNU_SOURCE 1
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <signal.h>
#include <errno.h>
#include <stdint.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/mount.h>
#include <sys/uio.h>
#include <linux/fuse.h>
#include <time.h>

#ifndef FATTR_SIZE
#define FATTR_SIZE (1 << 3)
#endif

#include <android/log.h>

#include "dislocker/dislocker.h"
#include "dislocker/dislocker_priv.h"
#include "dislocker/fs_session.h"

// ntfs-3g headers
#include "ntfs-3g/types.h"
#include "ntfs-3g/volume.h"
#include "ntfs-3g/dir.h"
#include "ntfs-3g/attrib.h"
#include "ntfs-3g/inode.h"
#include "ntfs-3g/unistr.h"
#include "ntfs-3g/layout.h"

// fatfs headers
#include "ff.h"
#include "fuse_access.h"

#define TAG "BitLockerFUSE"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define FS_TYPE_NTFS  1
#define FS_TYPE_FATFS 2

#ifndef DT_DIR
#define DT_DIR 4
#endif
#ifndef DT_REG
#define DT_REG 8
#endif

static volatile sig_atomic_t g_running = 1;
static int g_failed = 0;
static int g_mounted = 0;
static int g_status_fd = -1;
static int g_fuse_fd = -1;
static char g_mountpoint[512] = {0};

static dis_ctx_t *g_dis_ctx = NULL;
static int g_fs_type = 0;
static dis_fs_session_t g_fs;
static int g_read_only = 0;

/* Set by SIGUSR1: the app's SAF provider changed the volume through its own
 * session, so our FatFs / ntfs-3g caches are stale. Checked at the top of the
 * main FUSE loop (single-threaded dispatch → remount is race-free). */
static volatile sig_atomic_t g_cache_dirty = 0;

/* ---------------- Inode / Path Registry ---------------- */

typedef struct inode_entry {
    uint64_t ino;
    char *path;
    struct inode_entry *next, *by_ino;
} inode_entry_t;

#define INODE_HASH_SIZE 4096
static inode_entry_t *g_inode_table[INODE_HASH_SIZE];
static inode_entry_t *g_by_ino[INODE_HASH_SIZE];
static uint64_t g_next_ino = 2; // Inode 1 is FUSE_ROOT_ID

static uint32_t hash_str(const char *s) {
    uint32_t h = 5381;
    int c;
    while ((c = *s++)) h = ((h << 5) + h) + c;
    return h % INODE_HASH_SIZE;
}

static uint64_t get_or_create_ino(const char *path) {
    if (!path || strcmp(path, "/") == 0 || strcmp(path, "") == 0) {
        return FUSE_ROOT_ID;
    }
    uint32_t bucket = hash_str(path);
    inode_entry_t *curr = g_inode_table[bucket];
    while (curr) {
        if (strcmp(curr->path, path) == 0) return curr->ino;
        curr = curr->next;
    }

    inode_entry_t *entry = malloc(sizeof(*entry));
    if (!entry) return 0;
    entry->path = strdup(path);
    if (!entry->path) {
        free(entry);
        return 0;
    }
    entry->ino = g_next_ino++;
    entry->next = g_inode_table[bucket];
    g_inode_table[bucket] = entry;
    bucket = entry->ino % INODE_HASH_SIZE;
    entry->by_ino = g_by_ino[bucket];
    g_by_ino[bucket] = entry;
    return entry->ino;
}

static const char *get_path_by_ino(uint64_t ino) {
    if (ino == FUSE_ROOT_ID) return "/";
    for (inode_entry_t *e = g_by_ino[ino % INODE_HASH_SIZE]; e; e = e->by_ino)
        if (e->ino == ino) return e->path;
    return NULL;
}

/* Detach from the path index before dropping the reverse mapping. */
static void free_inode_entry(inode_entry_t *e) {
    inode_entry_t **link = &g_by_ino[e->ino % INODE_HASH_SIZE];
    while (*link != e) link = &(*link)->by_ino;
    *link = e->by_ino;
    free(e->path);
    free(e);
}

static void remove_ino(const char *path) {
    inode_entry_t **link = &g_inode_table[hash_str(path)];
    while (*link) {
        inode_entry_t *e = *link;
        if (!strcmp(e->path, path)) {
            *link = e->next;
            free_inode_entry(e);
            return;
        }
        link = &e->next;
    }
}

static void clear_inodes(void) {
    for (size_t i = 0; i < INODE_HASH_SIZE; ++i) {
        while (g_inode_table[i]) {
            inode_entry_t *e = g_inode_table[i];
            g_inode_table[i] = e->next;
            free_inode_entry(e);
        }
    }
}

static void rename_ino(const char *old_path, const char *new_path, int directory) {
    if (!strcmp(old_path, new_path)) return;
    remove_ino(new_path);
    size_t len = strlen(old_path);
    /* Detach first so rehashing cannot revisit a moved child. */
    inode_entry_t *moving = NULL;
    size_t first = directory ? 0 : hash_str(old_path);
    size_t end = directory ? INODE_HASH_SIZE : first + 1;
    for (size_t i = first; i < end; ++i) {
        inode_entry_t **link = &g_inode_table[i];
        while (*link) {
            inode_entry_t *e = *link;
            if (!strncmp(e->path, old_path, len) &&
                (!e->path[len] || (directory && e->path[len] == '/'))) {
                *link = e->next;
                e->next = moving;
                moving = e;
            } else {
                link = &e->next;
            }
        }
    }
    while (moving) {
        inode_entry_t *e = moving;
        moving = e->next;
        const char *suffix = e->path + len;
        char *path = malloc(strlen(new_path) + strlen(suffix) + 1);
        if (!path) {
            /* The disk rename succeeded. Never keep pointing at the old name. */
            free_inode_entry(e);
            continue;
        }
        strcpy(path, new_path);
        strcat(path, suffix);
        remove_ino(path);
        free(e->path);
        e->path = path;
        uint32_t bucket = hash_str(path);
        e->next = g_inode_table[bucket];
        g_inode_table[bucket] = e;
    }
}

/* One entry per successful OPEN/CREATE. The single dispatch thread owns
 * the table. Keep IDs, not pointers into a mutable path registry. */
typedef struct fuse_handle {
    uint64_t id, ino;
    uint32_t flags;
    int directory;
    struct fuse_handle *next;
} fuse_handle_t;

#define HANDLE_BUCKETS 256
static fuse_handle_t *g_handles[HANDLE_BUCKETS];
static uint64_t g_next_handle = 1;

static uint64_t register_handle(fuse_handle_t *h, uint64_t ino, uint32_t flags, int directory) {
    uint64_t id = g_next_handle++;
    fuse_handle_t **head = &g_handles[id % HANDLE_BUCKETS];
    *h = (fuse_handle_t){id, ino, flags, directory, *head};
    *head = h;
    return id;
}

static fuse_handle_t *find_handle(uint64_t id, uint64_t ino, int directory) {
    for (fuse_handle_t *h = g_handles[id % HANDLE_BUCKETS]; h; h = h->next)
        if (h->id == id && h->ino == ino && h->directory == directory) return h;
    return NULL;
}

/* Android's recorder and decoder use fpathconf/fstat on a delegated fd.
 * Some kernels send only the inode, with no FUSE_GETATTR_FH. In that case
 * we can verify a live regular file, not possession of a particular fd.
 * Never extend the exception to lookup, open, directory access or mutation. */
static int media_metadata_request(const struct fuse_in_header *in) {
    enum { ANDROID_MEDIA = 1013, ANDROID_DRM = 1019 };
    if (in->uid != ANDROID_MEDIA && in->uid != ANDROID_DRM) return 0;
    if (in->opcode != FUSE_GETATTR && in->opcode != FUSE_STATFS) return 0;
    if (in->nodeid == FUSE_ROOT_ID) return 0;
    for (size_t i = 0; i < HANDLE_BUCKETS; ++i)
        for (fuse_handle_t *h = g_handles[i]; h; h = h->next)
            if (!h->directory && h->ino == in->nodeid) return 1;
    return 0;
}

static void drop_handle(uint64_t id) {
    fuse_handle_t **link = &g_handles[id % HANDLE_BUCKETS];
    while (*link) {
        fuse_handle_t *h = *link;
        if (h->id == id) {
            *link = h->next;
            free(h);
            return;
        }
        link = &h->next;
    }
}

static void clear_handles(void) {
    for (size_t i = 0; i < HANDLE_BUCKETS; ++i)
        while (g_handles[i]) drop_handle(g_handles[i]->id);
}

static int handle_path(uint64_t id, uint64_t ino, int directory, int write_access,
                       const char **path) {
    fuse_handle_t *h = find_handle(id, ino, directory);
    if (!h) return -EBADF;
    int mode = h->flags & O_ACCMODE;
    if (write_access ? mode == O_RDONLY : mode == O_WRONLY) return -EBADF;
    *path = get_path_by_ino(h->ino);
    return *path ? 0 : -ESTALE;
}

/* ---------------- Filesystem Helpers ---------------- */

typedef struct {
    uint64_t size;
    uint64_t ntfs_record;
    int is_dir;
    uint32_t mode;
    uint64_t mtime;
} file_meta_t;

static int g_write_dirty = 0;

static int flush_fuse_writes(int force_blk_sync) {
    if (g_read_only) return 0;
    if (!force_blk_sync && !g_write_dirty) return 0;
    int ret = 0;
    if (g_fs_type == FS_TYPE_NTFS && g_fs.ntfs) {
        ret = dis_ntfs_sync(g_fs.ntfs);
    } else if (g_fs_type == FS_TYPE_FATFS && g_fs.fatfs) {
        ret = dis_fatfs_sync(g_fs.fatfs);
    }
    if (ret == 0) {
        g_write_dirty = 0;
        return 0;
    }
    return -EIO;
}

static int finish_handle(uint32_t opcode, uint64_t fh, uint64_t ino) {
    int directory = opcode == FUSE_RELEASEDIR || opcode == FUSE_FSYNCDIR;
    if (!find_handle(fh, ino, directory)) return -EBADF;
    int force = opcode == FUSE_FSYNC || opcode == FUSE_FSYNCDIR;
    int err = opcode == FUSE_RELEASEDIR ? 0 : flush_fuse_writes(force);
    /* FLUSH may be repeated for duplicated descriptors. Only RELEASE is final,
     * even if syncing failed. The dirty flag then remains set for retry. */
    if (opcode == FUSE_RELEASE || opcode == FUSE_RELEASEDIR) drop_handle(fh);
    return err;
}

static int query_file_meta(const char *path, file_meta_t *meta) {
    if (!meta) return -EINVAL;
    memset(meta, 0, sizeof(*meta));

    if (!path || strcmp(path, "/") == 0 || strcmp(path, "") == 0) {
        meta->is_dir = 1;
        meta->mode = S_IFDIR | 0777;
        meta->size = 4096;
        meta->mtime = 1700000000;
        return 0;
    }

    flush_fuse_writes(0);

    if (g_fs_type == FS_TYPE_NTFS) {
        ntfs_inode *ni = dis_ntfs_open_inode(g_fs.ntfs, path);
        if (!ni) return errno ? -errno : -EIO;

        meta->is_dir = (ni->mrec && (ni->mrec->flags & MFT_RECORD_IS_DIRECTORY)) ? 1 : 0;
        meta->ntfs_record = ni->mft_no;
        meta->size = (uint64_t)ni->data_size;
        meta->mode = meta->is_dir ? (S_IFDIR | 0777) : (S_IFREG | 0666);
        meta->mtime = (uint64_t)(ni->last_data_change_time / 10000000 - 11644473600ULL);

        ntfs_inode_close(ni);
        return 0;
    } else if (g_fs_type == FS_TYPE_FATFS) {
        char ff_path[1024];
        dis_fatfs_make_path(g_fs.fatfs, path, ff_path, sizeof(ff_path));
        FILINFO fno;
        FRESULT fr = f_stat(ff_path, &fno);
        if (fr != FR_OK) return fr == FR_NO_FILE || fr == FR_NO_PATH ? -ENOENT : -EIO;

        meta->is_dir = (fno.fattrib & AM_DIR) ? 1 : 0;
        meta->size = (uint64_t)fno.fsize;
        meta->mode = meta->is_dir ? (S_IFDIR | 0777) : (S_IFREG | 0666);
        if (fno.fdate == 0) {
            meta->mtime = (uint64_t)time(NULL);
        } else {
            struct tm t;
            memset(&t, 0, sizeof(t));
            int mon = ((fno.fdate >> 5) & 0x0F) - 1;
            int mday = (fno.fdate & 0x1F);
            t.tm_year = ((fno.fdate >> 9) & 0x7F) + 80;
            t.tm_mon = (mon >= 0 && mon <= 11) ? mon : 0;
            t.tm_mday = (mday >= 1 && mday <= 31) ? mday : 1;
            t.tm_hour = (fno.ftime >> 11) & 0x1F;
            t.tm_min = (fno.ftime >> 5) & 0x3F;
            t.tm_sec = (fno.ftime & 0x1F) * 2;
            t.tm_isdst = -1;
            time_t t_val = mktime(&t);
            meta->mtime = (t_val > 0) ? (uint64_t)t_val : 1700000000ULL;
        }
        return 0;
    }

    return -EIO;
}

/* ---------------- FUSE Protocol Responses ---------------- */

static int send_fuse_reply(int fd, uint64_t unique, int error, const void *payload, size_t payload_len) {
    struct fuse_out_header out;
    out.len = (uint32_t)(sizeof(struct fuse_out_header) + payload_len);
    out.error = error;
    out.unique = unique;

    ssize_t res;
    if (payload && payload_len > 0) {
        struct iovec iov[2];
        iov[0].iov_base = &out;
        iov[0].iov_len = sizeof(out);
        iov[1].iov_base = (void *)payload;
        iov[1].iov_len = payload_len;
        res = writev(fd, iov, 2);
    } else {
        res = write(fd, &out, sizeof(out));
    }
    if (res < 0) {
        LOGE("send_fuse_reply unique=%llu error=%d failed: res=%zd errno=%d (%s)",
             (unsigned long long)unique, error, res, errno, strerror(errno));
    } else {
        LOGI("send_fuse_reply unique=%llu error=%d wrote %zd bytes",
             (unsigned long long)unique, error, res);
    }
    return res == (ssize_t)out.len;
}

#define FUSE_BUFFER_SIZE (256 * 1024)
#define FUSE_MAX_WRITE   (128 * 1024)

static void handle_fuse_init(int fd, struct fuse_in_header *in, void *data) {
    struct fuse_init_in *init_in = (struct fuse_init_in *)data;
    LOGI("handle_fuse_init: kernel major=%u minor=%u max_readahead=%u flags=0x%x",
         init_in->major, init_in->minor, init_in->max_readahead, init_in->flags);

    struct fuse_init_out init_out;
    memset(&init_out, 0, sizeof(init_out));

    init_out.major = FUSE_KERNEL_VERSION;
    init_out.minor = FUSE_KERNEL_MINOR_VERSION;
    init_out.max_readahead = init_in->max_readahead;
    init_out.flags = init_in->flags & (FUSE_ASYNC_READ | FUSE_BIG_WRITES | FUSE_AUTO_INVAL_DATA);
    init_out.max_background = 16;
    init_out.congestion_threshold = 12;
    init_out.max_write = FUSE_MAX_WRITE;
    init_out.time_gran = 1;

    send_fuse_reply(fd, in->unique, 0, &init_out, sizeof(init_out));
    LOGI("FUSE_INIT reply sent (proto %u.%u, max_write=%u)", init_out.major, init_out.minor, init_out.max_write);
}

static void fill_fuse_attr(uint64_t ino, const file_meta_t *meta, struct fuse_attr *attr) {
    memset(attr, 0, sizeof(*attr));
    attr->ino = ino;
    attr->size = meta->size;
    attr->blocks = (meta->size + 511) / 512;
    attr->atime = meta->mtime;
    attr->mtime = meta->mtime;
    attr->ctime = meta->mtime;
    attr->mode = meta->mode;
    attr->nlink = meta->is_dir ? 2 : 1;
    attr->uid = 1023; // media_rw
    attr->gid = 1023; // media_rw
    attr->blksize = 4096;
}

static void handle_fuse_getattr(int fd, struct fuse_in_header *in, const struct fuse_getattr_in *attr) {
    if ((attr->getattr_flags & FUSE_GETATTR_FH) &&
        !find_handle(attr->fh, in->nodeid, 0) && !find_handle(attr->fh, in->nodeid, 1)) {
        send_fuse_reply(fd, in->unique, -EBADF, NULL, 0);
        return;
    }
    const char *path = get_path_by_ino(in->nodeid);
    if (!path) {
        send_fuse_reply(fd, in->unique, -ENOENT, NULL, 0);
        return;
    }

    file_meta_t meta;
    int ret = query_file_meta(path, &meta);
    if (ret != 0) {
        send_fuse_reply(fd, in->unique, ret, NULL, 0);
        return;
    }

    struct fuse_attr_out out;
    memset(&out, 0, sizeof(out));
    out.attr_valid = 0;
    fill_fuse_attr(in->nodeid, &meta, &out.attr);

    send_fuse_reply(fd, in->unique, 0, &out, sizeof(out));
}

static void handle_fuse_lookup(int fd, struct fuse_in_header *in, void *data) {
    const char *parent_path = get_path_by_ino(in->nodeid);
    const char *child_name = (const char *)data;

    if (!parent_path || !child_name) {
        send_fuse_reply(fd, in->unique, -ENOENT, NULL, 0);
        return;
    }

    if (strcmp(child_name, ".") == 0) {
        file_meta_t meta;
        int ret = query_file_meta(parent_path, &meta);
        if (ret == 0) {
            struct fuse_entry_out entry;
            memset(&entry, 0, sizeof(entry));
            entry.nodeid = in->nodeid;
            entry.generation = 1;
            entry.entry_valid = 0;
            entry.attr_valid = 0;
            fill_fuse_attr(in->nodeid, &meta, &entry.attr);
            send_fuse_reply(fd, in->unique, 0, &entry, sizeof(entry));
            return;
        }
    }

    char full_path[1024];
    if (strcmp(parent_path, "/") == 0) {
        snprintf(full_path, sizeof(full_path), "/%s", child_name);
    } else {
        snprintf(full_path, sizeof(full_path), "%s/%s", parent_path, child_name);
    }

    file_meta_t meta;
    int ret = query_file_meta(full_path, &meta);
    if (ret != 0) {
        send_fuse_reply(fd, in->unique, ret, NULL, 0);
        return;
    }

    uint64_t child_ino = get_or_create_ino(full_path);
    if (!child_ino) {
        send_fuse_reply(fd, in->unique, -ENOMEM, NULL, 0);
        return;
    }

    struct fuse_entry_out entry;
    memset(&entry, 0, sizeof(entry));
    entry.nodeid = child_ino;
    entry.generation = 1;
    entry.entry_valid = 0;
    entry.attr_valid = 0;
    fill_fuse_attr(child_ino, &meta, &entry.attr);

    send_fuse_reply(fd, in->unique, 0, &entry, sizeof(entry));
}

/* ---------------- Directory Reading ---------------- */

struct readdir_ctx {
    char *buf;
    size_t size;
    size_t filled;
    uint64_t offset;
    uint64_t current_idx;
    const char *parent_path;
    int error;
};

static int readdir_add_entry(struct readdir_ctx *ctx, uint64_t ino, const char *name, int is_dir) {
    if (!ino) {
        ctx->error = -ENOMEM;
        return 1;
    }
    ctx->current_idx++;
    if (ctx->current_idx <= ctx->offset) {
        return 0; // Skip already emitted entries
    }

    size_t namelen = strlen(name);
    size_t entlen = FUSE_DIRENT_ALIGN(FUSE_NAME_OFFSET + namelen);

    if (ctx->filled + entlen > ctx->size) {
        return 1; // Buffer full
    }

    struct fuse_dirent *d = (struct fuse_dirent *)(ctx->buf + ctx->filled);
    d->ino = ino;
    d->off = ctx->current_idx;
    d->namelen = (uint32_t)namelen;
    d->type = is_dir ? DT_DIR : DT_REG;
    memcpy(d->name, name, namelen);

    ctx->filled += entlen;
    return 0;
}

static int ntfs_filldir_cb(void *dirent_ctx, const ntfschar *name, const int name_len,
                           const int name_type, const s64 pos, const MFT_REF mref,
                           const unsigned dt_type) {
    struct readdir_ctx *ctx = (struct readdir_ctx *)dirent_ctx;
    if (name_type == 2) return 0; // Skip DOS 8.3 names

    char *mbs = NULL;
    int len = ntfs_ucstombs(name, name_len, &mbs, 0);
    if (len <= 0 || !mbs) {
        return 0;
    }

    // Skip "." and ".." as they are already emitted in handle_fuse_readdir
    if (strcmp(mbs, ".") == 0 || strcmp(mbs, "..") == 0) {
        free(mbs);
        return 0;
    }

    // Skip special NTFS metadata hidden files ($MFT, $LogFile, etc.)
    if (mbs[0] == '$' && strcmp(mbs, "$RECYCLE.BIN") != 0) {
        free(mbs);
        return 0;
    }

    char child_path[1024];
    if (strcmp(ctx->parent_path, "/") == 0) {
        snprintf(child_path, sizeof(child_path), "/%s", mbs);
    } else {
        snprintf(child_path, sizeof(child_path), "%s/%s", ctx->parent_path, mbs);
    }
    uint64_t child_ino = get_or_create_ino(child_path);

    int ret = readdir_add_entry(ctx, child_ino, mbs, dt_type == NTFS_DT_DIR);
    free(mbs);
    return ret;
}

static void handle_fuse_readdir(int fd, struct fuse_in_header *in, void *data) {
    struct fuse_read_in *rin = (struct fuse_read_in *)data;
    const char *path;
    int access_err = handle_path(rin->fh, in->nodeid, 1, 0, &path);
    if (access_err) {
        send_fuse_reply(fd, in->unique, access_err, NULL, 0);
        return;
    }

    char *buf = (char *)calloc(1, rin->size);
    if (!buf) {
        send_fuse_reply(fd, in->unique, -ENOMEM, NULL, 0);
        return;
    }

    struct readdir_ctx ctx = {0};
    ctx.buf = buf;
    ctx.size = rin->size;
    ctx.filled = 0;
    ctx.offset = rin->offset;
    ctx.current_idx = 0;
    ctx.parent_path = path;

    // Always include "." and ".."
    readdir_add_entry(&ctx, in->nodeid, ".", 1);
    readdir_add_entry(&ctx, in->nodeid == FUSE_ROOT_ID ? FUSE_ROOT_ID : 1, "..", 1);

    flush_fuse_writes(0);

    if (g_fs_type == FS_TYPE_NTFS) {
        ntfs_inode *dir_ni = dis_ntfs_open_inode(g_fs.ntfs, path);
        if (dir_ni) {
            s64 pos = 0;
            ntfs_readdir(dir_ni, &pos, &ctx, ntfs_filldir_cb);
            ntfs_inode_close(dir_ni);
        }
    } else if (g_fs_type == FS_TYPE_FATFS) {
        char ff_path[1024];
        dis_fatfs_make_path(g_fs.fatfs, path, ff_path, sizeof(ff_path));
        DIR dir;
        FRESULT fr = f_opendir(&dir, ff_path);
        if (fr == FR_OK) {
            FILINFO fno;
            while (f_readdir(&dir, &fno) == FR_OK && fno.fname[0] != 0) {
                if (strcmp(fno.fname, ".") == 0 || strcmp(fno.fname, "..") == 0) continue;
                int is_dir = (fno.fattrib & AM_DIR) ? 1 : 0;
                char child_path[1024];
                if (strcmp(path, "/") == 0) snprintf(child_path, sizeof(child_path), "/%s", fno.fname);
                else snprintf(child_path, sizeof(child_path), "%s/%s", path, fno.fname);
                uint64_t child_ino = get_or_create_ino(child_path);

                if (readdir_add_entry(&ctx, child_ino, fno.fname, is_dir) != 0) break;
            }
            f_closedir(&dir);
        }
    }

    send_fuse_reply(fd, in->unique, ctx.error, ctx.buf, ctx.error ? 0 : ctx.filled);
    free(buf);
}

/* ---------------- File Reading ---------------- */

static void handle_fuse_read(int fd, struct fuse_in_header *in, void *data) {
    struct fuse_read_in *rin = (struct fuse_read_in *)data;
    const char *path;
    int access_err = handle_path(rin->fh, in->nodeid, 0, 0, &path);
    if (access_err) {
        send_fuse_reply(fd, in->unique, access_err, NULL, 0);
        return;
    }

    char *buf = (char *)calloc(1, rin->size);
    if (!buf) {
        send_fuse_reply(fd, in->unique, -ENOMEM, NULL, 0);
        return;
    }

    ssize_t bytes_read = 0;
    int read_err = 0;

    flush_fuse_writes(0);

    if (g_fs_type == FS_TYPE_NTFS) {
        ntfs_inode *ni = dis_ntfs_open_inode(g_fs.ntfs, path);
        if (!ni) {
            read_err = -ENOENT;
        } else {
            ntfs_attr *na = ntfs_attr_open(ni, AT_DATA, NULL, 0);
            if (!na) {
                read_err = -EIO;
            } else {
                bytes_read = (ssize_t)ntfs_attr_pread(na, rin->offset, rin->size, buf);
                if (bytes_read < 0) {
                    read_err = errno ? -errno : -EIO;
                }
                ntfs_attr_close(na);
            }
            ntfs_inode_close(ni);
        }
    } else if (g_fs_type == FS_TYPE_FATFS) {
        char ff_path[1024];
        dis_fatfs_make_path(g_fs.fatfs, path, ff_path, sizeof(ff_path));
        FIL fil;
        FRESULT fr = f_open(&fil, ff_path, FA_READ);
        if (fr != FR_OK) {
            read_err = (fr == FR_NO_FILE || fr == FR_NO_PATH) ? -ENOENT : -EIO;
        } else {
            if (f_lseek(&fil, rin->offset) != FR_OK) {
                read_err = -EIO;
            } else {
                UINT br = 0;
                if (f_read(&fil, buf, rin->size, &br) != FR_OK) {
                    read_err = -EIO;
                } else {
                    bytes_read = (ssize_t)br;
                }
            }
            f_close(&fil);
        }
    } else {
        read_err = -ENOSYS;
    }

    if (read_err < 0) {
        send_fuse_reply(fd, in->unique, read_err, NULL, 0);
    } else {
        send_fuse_reply(fd, in->unique, 0, buf, (size_t)bytes_read);
    }
    free(buf);
}

/* ---------------- File & Directory Modification ---------------- */

static void handle_fuse_create(int fd, struct fuse_in_header *in, void *data) {
    if (g_read_only) {
        send_fuse_reply(fd, in->unique, -EROFS, NULL, 0);
        return;
    }

    struct fuse_create_in *cin = (struct fuse_create_in *)data;
    const char *name = (const char *)data + sizeof(struct fuse_create_in);
    const char *parent_path = get_path_by_ino(in->nodeid);

    if (!parent_path || !name || strlen(name) == 0) {
        send_fuse_reply(fd, in->unique, -EINVAL, NULL, 0);
        return;
    }

    char full_path[1024];
    if (strcmp(parent_path, "/") == 0) {
        snprintf(full_path, sizeof(full_path), "/%s", name);
    } else {
        snprintf(full_path, sizeof(full_path), "%s/%s", parent_path, name);
    }

    fuse_handle_t *h = malloc(sizeof(*h));
    if (!h) {
        send_fuse_reply(fd, in->unique, -ENOMEM, NULL, 0);
        return;
    }
    int64_t ret = 0;
    if (g_fs_type == FS_TYPE_NTFS) {
        ret = dis_ntfs_create(g_fs.ntfs, parent_path, name, 0);
    } else if (g_fs_type == FS_TYPE_FATFS) {
        ret = dis_fatfs_create(g_fs.fatfs, parent_path, name, 0);
    } else {
        ret = -ENOSYS;
    }

    if (ret == -EEXIST && !(cin->flags & O_EXCL)) {
        ret = 0;
        if (cin->flags & O_TRUNC)
            ret = g_fs_type == FS_TYPE_NTFS ? dis_ntfs_truncate(g_fs.ntfs, full_path, 0)
                                            : dis_fatfs_truncate(g_fs.fatfs, full_path, 0);
    }
    if (ret < 0) {
        free(h);
        send_fuse_reply(fd, in->unique, (int)ret, NULL, 0);
        return;
    }

    g_write_dirty = 1;
    uint64_t child_ino = get_or_create_ino(full_path);
    if (!child_ino) {
        free(h);
        send_fuse_reply(fd, in->unique, -ENOMEM, NULL, 0);
        return;
    }
    file_meta_t meta;
    if (query_file_meta(full_path, &meta) != 0) {
        meta.is_dir = 0;
        meta.size = 0;
        meta.mode = S_IFREG | 0666;
        meta.mtime = (uint64_t)time(NULL);
    }

    struct {
        struct fuse_entry_out entry;
        struct fuse_open_out open;
    } reply;
    memset(&reply, 0, sizeof(reply));

    reply.entry.nodeid = child_ino;
    reply.entry.generation = 1;
    reply.entry.entry_valid = 0;
    reply.entry.attr_valid = 0;
    fill_fuse_attr(child_ino, &meta, &reply.entry.attr);

    reply.open.fh = register_handle(h, child_ino, cin->flags, 0);
    reply.open.open_flags = 0;

    if (!send_fuse_reply(fd, in->unique, 0, &reply, sizeof(reply))) drop_handle(reply.open.fh);
}

static void handle_fuse_write(int fd, struct fuse_in_header *in, void *data) {
    if (g_read_only) {
        send_fuse_reply(fd, in->unique, -EROFS, NULL, 0);
        return;
    }

    struct fuse_write_in *win = (struct fuse_write_in *)data;
    const char *path;
    int access_err = handle_path(win->fh, in->nodeid, 0, 1, &path);
    if (access_err) {
        send_fuse_reply(fd, in->unique, access_err, NULL, 0);
        return;
    }

    const uint8_t *buf = (const uint8_t *)data + sizeof(struct fuse_write_in);
    int64_t written = 0;

    if (g_fs_type == FS_TYPE_NTFS) {
        written = dis_ntfs_write(g_fs.ntfs, path, (int64_t)win->offset, buf, (int64_t)win->size);
    } else if (g_fs_type == FS_TYPE_FATFS) {
        written = dis_fatfs_write(g_fs.fatfs, path, (int64_t)win->offset, buf, (int64_t)win->size);
    } else {
        written = -ENOSYS;
    }

    if (written < 0) {
        LOGE("handle_fuse_write failed for %s (off=%lld, size=%u): %lld",
             path, (long long)win->offset, win->size, (long long)written);
        send_fuse_reply(fd, in->unique, (int)written, NULL, 0);
        return;
    }

    g_write_dirty = 1;
    struct fuse_write_out out;
    memset(&out, 0, sizeof(out));
    out.size = (uint32_t)written;
    send_fuse_reply(fd, in->unique, 0, &out, sizeof(out));
}

static void handle_fuse_setattr(int fd, struct fuse_in_header *in, void *data) {
    struct fuse_setattr_in *sin = (struct fuse_setattr_in *)data;
    const char *path = get_path_by_ino(in->nodeid);
    if (sin->valid & FATTR_FH) {
        fuse_handle_t *h = find_handle(sin->fh, in->nodeid, 0);
        if (!h || ((sin->valid & FATTR_SIZE) && (h->flags & O_ACCMODE) == O_RDONLY)) {
            send_fuse_reply(fd, in->unique, -EBADF, NULL, 0);
            return;
        }
    }
    if (!path) {
        send_fuse_reply(fd, in->unique, -ENOENT, NULL, 0);
        return;
    }

    if (sin->valid & FATTR_SIZE) {
        if (g_read_only) {
            send_fuse_reply(fd, in->unique, -EROFS, NULL, 0);
            return;
        }
        int64_t ret = 0;
        if (g_fs_type == FS_TYPE_NTFS) {
            ret = dis_ntfs_truncate(g_fs.ntfs, path, (int64_t)sin->size);
        } else if (g_fs_type == FS_TYPE_FATFS) {
            ret = dis_fatfs_truncate(g_fs.fatfs, path, (int64_t)sin->size);
        }
        if (ret < 0) {
            LOGE("truncate failed for %s to %llu: %lld", path, (unsigned long long)sin->size, (long long)ret);
            send_fuse_reply(fd, in->unique, (int)ret, NULL, 0);
            return;
        }
        g_write_dirty = 1;
    }

    file_meta_t meta;
    int ret = query_file_meta(path, &meta);
    if (ret != 0) {
        send_fuse_reply(fd, in->unique, ret, NULL, 0);
        return;
    }

    struct fuse_attr_out out;
    memset(&out, 0, sizeof(out));
    out.attr_valid = 0;
    fill_fuse_attr(in->nodeid, &meta, &out.attr);
    send_fuse_reply(fd, in->unique, 0, &out, sizeof(out));
}

static void handle_fuse_mkdir(int fd, struct fuse_in_header *in, void *data) {
    if (g_read_only) {
        send_fuse_reply(fd, in->unique, -EROFS, NULL, 0);
        return;
    }

    const char *name = (const char *)data + sizeof(struct fuse_mkdir_in);
    const char *parent_path = get_path_by_ino(in->nodeid);

    if (!parent_path || !name || strlen(name) == 0) {
        send_fuse_reply(fd, in->unique, -EINVAL, NULL, 0);
        return;
    }

    char full_path[1024];
    if (strcmp(parent_path, "/") == 0) {
        snprintf(full_path, sizeof(full_path), "/%s", name);
    } else {
        snprintf(full_path, sizeof(full_path), "%s/%s", parent_path, name);
    }

    int64_t ret = 0;
    if (g_fs_type == FS_TYPE_NTFS) {
        ret = dis_ntfs_create(g_fs.ntfs, parent_path, name, 1);
    } else if (g_fs_type == FS_TYPE_FATFS) {
        ret = dis_fatfs_create(g_fs.fatfs, parent_path, name, 1);
    } else {
        ret = -ENOSYS;
    }

    if (ret < 0) {
        LOGE("handle_fuse_mkdir failed for %s: %lld", full_path, (long long)ret);
        send_fuse_reply(fd, in->unique, (int)ret, NULL, 0);
        return;
    }

    g_write_dirty = 1;
    uint64_t child_ino = get_or_create_ino(full_path);
    if (!child_ino) {
        send_fuse_reply(fd, in->unique, -ENOMEM, NULL, 0);
        return;
    }
    file_meta_t meta;
    if (query_file_meta(full_path, &meta) != 0) {
        meta.is_dir = 1;
        meta.size = 4096;
        meta.mode = S_IFDIR | 0777;
        meta.mtime = (uint64_t)time(NULL);
    }

    struct fuse_entry_out entry;
    memset(&entry, 0, sizeof(entry));
    entry.nodeid = child_ino;
    entry.generation = 1;
    entry.entry_valid = 0;
    entry.attr_valid = 0;
    fill_fuse_attr(child_ino, &meta, &entry.attr);

    send_fuse_reply(fd, in->unique, 0, &entry, sizeof(entry));
}

static void handle_fuse_unlink(int fd, struct fuse_in_header *in, void *data, int is_dir) {
    if (g_read_only) {
        send_fuse_reply(fd, in->unique, -EROFS, NULL, 0);
        return;
    }

    const char *name = (const char *)data;
    const char *parent_path = get_path_by_ino(in->nodeid);

    if (!parent_path || !name || strlen(name) == 0) {
        send_fuse_reply(fd, in->unique, -EINVAL, NULL, 0);
        return;
    }

    char full_path[1024];
    if (strcmp(parent_path, "/") == 0) {
        snprintf(full_path, sizeof(full_path), "/%s", name);
    } else {
        snprintf(full_path, sizeof(full_path), "%s/%s", parent_path, name);
    }

    int ret = 0;
    if (g_fs_type == FS_TYPE_NTFS) {
        ret = dis_ntfs_delete(g_fs.ntfs, full_path);
    } else if (g_fs_type == FS_TYPE_FATFS) {
        ret = dis_fatfs_delete(g_fs.fatfs, full_path);
    } else {
        ret = -ENOSYS;
    }

    if (ret != 0) {
        LOGE("handle_fuse_unlink failed for %s: %d", full_path, ret);
        send_fuse_reply(fd, in->unique, ret, NULL, 0);
        return;
    }

    g_write_dirty = 1;
    remove_ino(full_path);
    send_fuse_reply(fd, in->unique, 0, NULL, 0);
}

#ifndef RENAME_NOREPLACE
#define RENAME_NOREPLACE (1 << 0)
#endif
static int rename_path(const char *old_path, const char *new_path) {
    if (g_fs_type == FS_TYPE_NTFS) {
        return dis_ntfs_rename(g_fs.ntfs, old_path, new_path);
    }
    if (g_fs_type == FS_TYPE_FATFS) {
        return dis_fatfs_rename(g_fs.fatfs, old_path, new_path);
    }
    return -ENOSYS;
}

static int check_empty_rename_target(const char *path) {
    if (g_fs_type == FS_TYPE_NTFS) {
        ntfs_inode *inode = dis_ntfs_open_inode(g_fs.ntfs, path);
        if (!inode) return errno ? -errno : -EIO;
        int result = ntfs_check_empty_dir(inode) ? (errno ? -errno : -EIO) : 0;
        ntfs_inode_close(inode);
        return result;
    }
    char ff_path[1024];
    dis_fatfs_make_path(g_fs.fatfs, path, ff_path, sizeof(ff_path));
    DIR dir;
    if (f_opendir(&dir, ff_path) != FR_OK) return -EIO;
    FILINFO entry;
    FRESULT result = f_readdir(&dir, &entry);
    if (f_closedir(&dir) != FR_OK || result != FR_OK) return -EIO;
    return entry.fname[0] ? -ENOTEMPTY : 0;
}

static int remove_rename_backup(const char *path) {
    if (g_fs_type == FS_TYPE_NTFS) {
        return dis_ntfs_delete(g_fs.ntfs, path);
    }
    char ff_path[1024];
    dis_fatfs_make_path(g_fs.fatfs, path, ff_path, sizeof(ff_path));
    /* A directory may only be removed if it is still empty. */
    return f_unlink(ff_path) == FR_OK ? 0 : -EIO;
}

static int replace_rename_target(const char *old_path, const char *new_path,
                                 const char *new_parent, uint64_t request_id, int directory) {
    char backup[1024];
    for (unsigned i = 0; i < 32; i++) {
        int length = snprintf(backup, sizeof(backup), "%s%s.bitlocker-rename-%llx-%u.bak",
                              new_parent, strcmp(new_parent, "/") == 0 ? "" : "/",
                              (unsigned long long)request_id, i);
        if (length < 0 || (size_t)length >= sizeof(backup)) return -ENAMETOOLONG;
        int result = rename_path(new_path, backup);
        if (result == -EEXIST) continue;
        if (result != 0) return result;
        g_write_dirty = 1;

        result = flush_fuse_writes(1);
        if (result == 0) result = rename_path(old_path, new_path);
        if (result != 0) {
            /* The lower layer can fail after creating the new name. Never unlink
             * that entry to make room for rollback: keep the backup if occupied. */
            if (rename_path(backup, new_path) != 0) {
                remove_ino(new_path);
                LOGE("Rename rollback failed; original target retained at %s", backup);
            }
            g_write_dirty = 1;
            return result;
        }

        rename_ino(old_path, new_path, directory);
        g_write_dirty = 1;
        if (flush_fuse_writes(1) != 0) {
            LOGE("Rename sync failed; original target retained at %s", backup);
            return -EIO;
        }
        if (remove_rename_backup(backup) != 0) {
            LOGW("Rename completed; could not remove backup %s", backup);
        }
        g_write_dirty = 1;
        return 0;
    }
    return -EEXIST;
}

static void handle_fuse_rename(int fd, struct fuse_in_header *in, void *data, int is_rename2) {
    if (g_read_only) {
        send_fuse_reply(fd, in->unique, -EROFS, NULL, 0);
        return;
    }

    uint64_t newdir = 0;
    uint32_t rflags = 0;
    const char *oldname = NULL;
    if (is_rename2) {
        struct fuse_rename2_in *r2 = (struct fuse_rename2_in *)data;
        newdir = r2->newdir;
        rflags = r2->flags;
        oldname = (const char *)data + sizeof(struct fuse_rename2_in);
    } else {
        struct fuse_rename_in *r = (struct fuse_rename_in *)data;
        newdir = r->newdir;
        oldname = (const char *)data + sizeof(struct fuse_rename_in);
    }
    if ((rflags & ~RENAME_NOREPLACE) != 0) {
        send_fuse_reply(fd, in->unique, -EINVAL, NULL, 0);
        return;
    }
    const char *newname = oldname + strlen(oldname) + 1;

    const char *old_parent = get_path_by_ino(in->nodeid);
    const char *new_parent = get_path_by_ino(newdir);

    if (!old_parent || !new_parent || !oldname || !newname) {
        send_fuse_reply(fd, in->unique, -EINVAL, NULL, 0);
        return;
    }

    char old_path[1024], new_path[1024];
    int old_length = snprintf(old_path, sizeof(old_path), "%s%s%s", old_parent,
                              strcmp(old_parent, "/") == 0 ? "" : "/", oldname);
    int new_length = snprintf(new_path, sizeof(new_path), "%s%s%s", new_parent,
                              strcmp(new_parent, "/") == 0 ? "" : "/", newname);
    if (old_length < 0 || (size_t)old_length >= sizeof(old_path) ||
        new_length < 0 || (size_t)new_length >= sizeof(new_path)) {
        send_fuse_reply(fd, in->unique, -ENAMETOOLONG, NULL, 0);
        return;
    }

    int ret = flush_fuse_writes(0);
    file_meta_t src_meta, dst_meta;
    if (ret == 0) ret = query_file_meta(old_path, &src_meta);
    if (ret == 0) {
        ret = query_file_meta(new_path, &dst_meta);
        if (ret == -ENOENT) {
            ret = rename_path(old_path, new_path);
        } else if (ret == 0) {
            if (rflags & RENAME_NOREPLACE) {
                ret = -EEXIST;
            } else if (strcmp(old_path, new_path) == 0 ||
                       (g_fs_type == FS_TYPE_NTFS && src_meta.ntfs_record == dst_meta.ntfs_record)) {
                send_fuse_reply(fd, in->unique, 0, NULL, 0);
                return;
            } else if (g_fs_type == FS_TYPE_FATFS && strcasecmp(old_path, new_path) == 0) {
                ret = rename_path(old_path, new_path);
            } else if (src_meta.is_dir != dst_meta.is_dir) {
                ret = dst_meta.is_dir ? -EISDIR : -ENOTDIR;
            } else {
                if (dst_meta.is_dir) ret = check_empty_rename_target(new_path);
                if (ret == 0) {
                    ret = replace_rename_target(old_path, new_path, new_parent, in->unique, src_meta.is_dir);
                    send_fuse_reply(fd, in->unique, ret, NULL, 0);
                    return;
                }
            }
        }
    }

    if (ret != 0) {
        LOGE("handle_fuse_rename failed %s -> %s: %d", old_path, new_path, ret);
        send_fuse_reply(fd, in->unique, ret, NULL, 0);
        return;
    }

    g_write_dirty = 1;
    rename_ino(old_path, new_path, src_meta.is_dir);
    send_fuse_reply(fd, in->unique, 0, NULL, 0);
}

static void handle_fuse_statfs(int fd, struct fuse_in_header *in) {
    int64_t total = 0, free_bytes = 0;
    int rc = -1;
    if (g_fs_type == FS_TYPE_NTFS && g_fs.ntfs) {
        rc = dis_ntfs_get_space(g_fs.ntfs, &total, &free_bytes);
    } else if (g_fs_type == FS_TYPE_FATFS && g_fs.fatfs) {
        rc = dis_fatfs_get_space(g_fs.fatfs, &total, &free_bytes);
    }
    if (rc != 0 || total <= 0 || free_bytes < 0 || free_bytes > total) {
        LOGE("statfs: filesystem space query failed (rc=%d)", rc);
        send_fuse_reply(fd, in->unique, -EIO, NULL, 0);
        return;
    }

    struct fuse_statfs_out out;
    memset(&out, 0, sizeof(out));
    out.st.bsize = 4096;
    out.st.frsize = 4096;
    out.st.blocks = (uint64_t)total / out.st.frsize;
    out.st.bfree = (uint64_t)free_bytes / out.st.frsize;
    out.st.bavail = out.st.bfree;
    /* The adapters do not expose a file-count limit. Leave files and ffree unknown. */
    out.st.namelen = 255;
    send_fuse_reply(fd, in->unique, 0, &out, sizeof(out));
}

/* ---------------- Signal & Cleanup ---------------- */

static void sig_handler(int sig) {
    (void)sig;
    g_running = 0;
}

static void sigusr1_handler(int sig) {
    (void)sig;
    /* async-signal-safe: only set a flag; the main loop does the work. */
    g_cache_dirty = 1;
}

/* The app creates an empty file in no_backup before starting us. Never
 * create or truncate a pathname as root. Open every component without
 * following symlinks and retain only the validated file descriptor. */
static int status_path_parts(const char *path, char *user, size_t user_size,
                             const char **package, const char **name) {
    const char prefix[] = "/data/user/";
    if (!path || strncmp(path, prefix, sizeof(prefix) - 1)) return -1;
    const char *p = path + sizeof(prefix) - 1;
    size_t n = 0;
    while (p[n] >= '0' && p[n] <= '9') n++;
    if (!n || n >= user_size) return -1;
    memcpy(user, p, n);
    user[n] = '\0';
    p += n;
    const char release[] = "/com.bitlockerdroid/no_backup/";
    const char debug[] = "/com.bitlockerdroid.debug/no_backup/";
    if (!strncmp(p, release, sizeof(release) - 1)) {
        *package = "com.bitlockerdroid";
        p += sizeof(release) - 1;
    } else if (!strncmp(p, debug, sizeof(debug) - 1)) {
        *package = "com.bitlockerdroid.debug";
        p += sizeof(debug) - 1;
    } else return -1;
    const char file_prefix[] = "fuse-status-";
    if (strncmp(p, file_prefix, sizeof(file_prefix) - 1)) return -1;
    const char *tail = p + sizeof(file_prefix) - 1;
    size_t digits = 0;
    while (tail[digits] >= '0' && tail[digits] <= '9') digits++;
    if (!digits || digits > 32 || strcmp(tail + digits, ".status")) return -1;
    *name = p;
    return 0;
}

static int open_status_file_at(int dirfd, const char *name, uid_t owner) {
    int fd = openat(dirfd, name, O_WRONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return -1;
    struct stat st;
    if (fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_uid != owner ||
        st.st_nlink != 1 || st.st_size != 0) {
        close(fd);
        return -1;
    }
    /* Daemonization replaces standard descriptors with /dev/null. */
    if (fd <= STDERR_FILENO) {
        int moved = fcntl(fd, F_DUPFD_CLOEXEC, 3);
        close(fd);
        return moved;
    }
    return fd;
}

static int open_status_file(const char *path) {
    char user[16];
    const char *package, *name;
    if (status_path_parts(path, user, sizeof(user), &package, &name)) return -1;
    const char *parts[] = { "data", "user", user, package, "no_backup" };
    int dir = open("/", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir < 0) return -1;
    for (size_t i = 0; i < sizeof(parts) / sizeof(parts[0]); i++) {
        int next = openat(dir, parts[i], O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        close(dir);
        if (next < 0) return -1;
        dir = next;
    }
    struct stat st;
    int fd = -1;
    /* Android application UIDs are 10000..19999 within each user. */
    if (!fstat(dir, &st) && st.st_uid % 100000 >= 10000 &&
        st.st_uid % 100000 < 20000 && st.st_uid / 100000 == strtoul(user, NULL, 10))
        fd = open_status_file_at(dir, name, st.st_uid);
    close(dir);
    return fd;
}

static int write_status(int fd, int failed) {
    if (fd < 0) return 0; /* Legacy invocation. */
    struct stat st;
    if (fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_nlink != 1 || st.st_size != 0)
        return -1;
    const char *value = failed ? "ERROR" : "OK";
    size_t len = strlen(value);
    ssize_t written;
    do { written = pwrite(fd, value, len, 0); } while (written < 0 && errno == EINTR);
    return written == (ssize_t)len ? 0 : -1;
}

/*
 * Tears down and re-mounts the filesystem layer (FatFs or ntfs-3g) so that
 * metadata caches no longer hide changes made outside this daemon. The
 * BitLocker session (g_dis_ctx) is kept alive — only the FS view is rebuilt.
 * Must run on the main FUSE thread between requests.
 */
static void remount_fs_caches(void) {
    int rc = dis_fs_unmount_all(&g_fs);
    if (rc) {
        LOGE("SIGUSR1: filesystem unmount failed (%d), stopping", rc);
        g_failed = 1;
        g_running = 0;
        return;
    }
    rc = g_fs_type == FS_TYPE_NTFS
        ? dis_fs_mount_ntfs(&g_fs, g_dis_ctx, g_read_only)
        : dis_fs_mount_fatfs(&g_fs, g_dis_ctx, g_read_only);
    if (rc) {
        LOGE("SIGUSR1: filesystem remount failed (%d), stopping", rc);
        g_failed = 1;
        g_running = 0;
    } else {
        LOGI("SIGUSR1: filesystem caches rebuilt");
    }
}

static int cleanup_mount(void) {
    int failed = 0;
    LOGI("Cleaning up FUSE mount at %s...", g_mountpoint);
    if (g_mounted) {
        if (umount2(g_mountpoint, MNT_DETACH) && errno != EINVAL && errno != ENOENT) {
            LOGE("FUSE detach failed: %s", strerror(errno));
            failed = 1;
        }
        if (rmdir(g_mountpoint) && errno != ENOENT) {
            LOGE("Mountpoint removal failed: %s", strerror(errno));
            failed = 1;
        }
        g_mounted = 0;
    }
    if (g_fuse_fd >= 0) {
        close(g_fuse_fd);
        g_fuse_fd = -1;
    }
    clear_handles();
    clear_inodes();
    int rc = dis_fs_unmount_all(&g_fs);
    if (rc) {
        LOGE("Filesystem teardown failed during cleanup: %d", rc);
        failed = 1;
    }
    if (g_dis_ctx) {
        /* Unmount can itself write metadata. Sync the device afterwards,
         * while the volume and its I/O channel still exist. */
        if (dis_blk_sync(g_dis_ctx)) {
            LOGE("Final device sync failed");
            failed = 1;
        }
        dis_close_volume(g_dis_ctx);
        g_dis_ctx = NULL;
    }
    LOGI("Cleanup complete.");
    return failed;
}

static int finish_daemon(int code) {
    /* Further stop/refresh signals must not interrupt teardown or status I/O. */
    sigset_t blocked;
    sigemptyset(&blocked);
    sigaddset(&blocked, SIGTERM);
    sigaddset(&blocked, SIGINT);
    sigaddset(&blocked, SIGUSR1);
    if (sigprocmask(SIG_BLOCK, &blocked, NULL)) g_failed = 1;
    if (cleanup_mount()) g_failed = 1;
    if (code || g_failed) code = code ? code : 1;
    if (write_status(g_status_fd, code != 0)) {
        LOGE("Could not write exit status");
        if (!code) code = 1;
    }
    if (g_status_fd >= 0) close(g_status_fd);
    return code;
}

/* ---------------- Main Entry Point ---------------- */

/* Dead-store elimination-proof memory wipe for key material. */
static void secure_zero(void *p, size_t n) {
    volatile unsigned char *v = (volatile unsigned char *)p;
    while (n--) {
        *v++ = 0;
    }
}

int main(int argc, char **argv) {
    struct sigaction sa_term;
    memset(&sa_term, 0, sizeof(sa_term));
    sa_term.sa_handler = sig_handler;
    sigemptyset(&sa_term.sa_mask);
    sa_term.sa_flags = 0; /* Do not set SA_RESTART so read(/dev/fuse) wakes on SIGTERM/SIGINT */
    sigaction(SIGTERM, &sa_term, NULL);
    sigaction(SIGINT, &sa_term, NULL);

    struct sigaction sa_usr1;
    memset(&sa_usr1, 0, sizeof(sa_usr1));
    sa_usr1.sa_handler = sigusr1_handler;
    sigemptyset(&sa_usr1.sa_mask);
    sa_usr1.sa_flags = 0;
    sigaction(SIGUSR1, &sa_usr1, NULL);

    signal(SIGHUP, SIG_IGN);
    signal(SIGPIPE, SIG_IGN);

    if (argc < 6) {
        fprintf(stderr, "Usage: %s <dev_path> <offset> <key_type: 1=pass,2=rec> <key> <mountpoint> [rw|ro] [-f] [--status=/absolute/path] [--access=UID:ro,UID:rw]\n", argv[0]);
        return 1;
    }

    fuse_policy_t policy = {0};
    for (int i = 6; i < argc; i++) {
        if (!strncmp(argv[i], "--access=", 9) && !parse_fuse_policy(&policy, argv[i] + 9)) continue;
        if (!strncmp(argv[i], "--status=", 9)) {
            if (g_status_fd >= 0 || (g_status_fd = open_status_file(argv[i] + 9)) < 0) {
                LOGE("Invalid or inaccessible status file");
                if (g_status_fd >= 0) close(g_status_fd);
                return 1;
            }
        } else if (strcmp(argv[i], "-f") && strcmp(argv[i], "ro") && strcmp(argv[i], "-ro") &&
                   strcmp(argv[i], "rw") && strcmp(argv[i], "-rw")) {
            LOGE("Invalid FUSE mount option");
            if (g_status_fd >= 0) close(g_status_fd);
            return 1;
        }
    }

    if (policy.count) {
        policy.lease_fd = g_status_fd;
        policy.owner = fuse_lease_owner(g_status_fd);
        if (policy.owner <= 0) {
            LOGE("Restricted mount requires a live authorization owner");
            return finish_daemon(1);
        }
    }

    const char *dev_path = argv[1];
    off_t offset = (off_t)atoll(argv[2]);
    int key_type = atoi(argv[3]);
    const char *key = argv[4];
    char key_buf[256];
    if (strcmp(key, "-") == 0) {
        if (fgets(key_buf, sizeof(key_buf), stdin)) {
            size_t l = strlen(key_buf);
            while (l > 0 && (key_buf[l - 1] == '\r' || key_buf[l - 1] == '\n')) {
                key_buf[--l] = '\0';
            }
            key = key_buf;
        } else {
            LOGE("Failed to read key from stdin");
            return finish_daemon(1);
        }
    }
    strncpy(g_mountpoint, argv[5], sizeof(g_mountpoint) - 1);

    int foreground = 0;
    for (int i = 6; i < argc; i++) {
        if (strcmp(argv[i], "-f") == 0) foreground = 1;
        else if (strcmp(argv[i], "ro") == 0 || strcmp(argv[i], "-ro") == 0) g_read_only = 1;
        else if (strcmp(argv[i], "rw") == 0 || strcmp(argv[i], "-rw") == 0) g_read_only = 0;
    }

    LOGI("Starting BitLocker FUSE mount: dev=%s offset=%lld key_type=%d mnt=%s ro=%d",
         dev_path, (long long)offset, key_type, g_mountpoint, g_read_only);

    // 1. Open BitLocker Volume
    dis_session_info_t info;
    if (key_type == 2) {
        g_dis_ctx = dis_open_volume_recovery(dev_path, offset, (const uint8_t *)key, strlen(key), &info);
    } else {
        g_dis_ctx = dis_open_volume(dev_path, offset, (const uint8_t *)key, strlen(key), &info);
    }

    /* The plaintext key is no longer needed once the VMK/FVEK has been derived.
     * Wipe both the stdin buffer and the argv copy right away so every exit
     * path below (unlock failure, mount failure, SIGTERM during the event
     * loop) leaves no key material behind in memory. */
    secure_zero(key_buf, sizeof(key_buf));
    if (argv[4][0] != '\0') {
        secure_zero((void *)argv[4], strlen(argv[4]));
    }

    if (!g_dis_ctx) {
        LOGE("Failed to unlock BitLocker volume: %s", dis_get_last_error());
        return finish_daemon(2);
    }
    LOGI("Dislocker volume unlocked: size=%llu bytes", (unsigned long long)info.volume_size);

    // 2. Identify filesystem by reading decrypted boot sector
    uint8_t boot[512];
    if (dis_read_decrypted(g_dis_ctx, boot, info.data_offset, 512) < 512) {
        LOGE("Failed to read decrypted boot sector");
        return finish_daemon(3);
    }

    if (memcmp(boot + 3, "NTFS    ", 8) == 0) {
        LOGI("Detected filesystem: NTFS (read_only=%d)", g_read_only);
        g_fs_type = FS_TYPE_NTFS;
        if (dis_fs_mount_ntfs(&g_fs, g_dis_ctx, g_read_only) != 0) {
            LOGE("dis_ntfs_mount failed");
            return finish_daemon(4);
        }
    } else {
        LOGI("Detected filesystem: FAT32/exFAT (read_only=%d)", g_read_only);
        g_fs_type = FS_TYPE_FATFS;
        if (dis_fs_mount_fatfs(&g_fs, g_dis_ctx, g_read_only) != 0) {
            LOGE("dis_fatfs_mount failed");
            return finish_daemon(4);
        }
    }

    // 3. Open /dev/fuse and Mount
    g_fuse_fd = open("/dev/fuse", O_RDWR | O_CLOEXEC);
    if (g_fuse_fd < 0) {
        LOGE("open /dev/fuse failed: %s", strerror(errno));
        return finish_daemon(5);
    }

    chmod("/storage", 0755);
    mkdir(g_mountpoint, 0755);
    char opts[256];
    snprintf(opts, sizeof(opts), "fd=%d,rootmode=0040755,user_id=1023,group_id=1023,allow_other", g_fuse_fd);

    unsigned long mntflags = MS_NOSUID | MS_NODEV | (g_read_only ? MS_RDONLY : 0);
    if (mount("bitlocker", g_mountpoint, "fuse", mntflags, opts) < 0) {
        LOGE("mount FUSE to %s failed: %s", g_mountpoint, strerror(errno));
        return finish_daemon(6);
    }
    g_mounted = 1;
    LOGI("FUSE successfully mounted to %s with fd=%d!", g_mountpoint, g_fuse_fd);

    if (!foreground) {
        pid_t pid = fork();
        if (pid < 0) {
            LOGE("fork failed: %s", strerror(errno));
            return finish_daemon(8);
        }
        if (pid > 0) {
            printf("MOUNTED_PID=%d\n", (int)pid);
            fflush(stdout);
            _exit(0);
        }
        setsid();
        signal(SIGHUP, SIG_IGN);
        close(0);
        close(1);
        close(2);
        open("/dev/null", O_RDONLY);
        open("/dev/null", O_WRONLY);
        open("/dev/null", O_WRONLY);
    } else {
        printf("MOUNTED_PID=%d\n", (int)getpid());
        fflush(stdout);
    }

    // 4. Main FUSE Event Loop
    uint8_t *in_buf = (uint8_t *)malloc(FUSE_BUFFER_SIZE);
    if (!in_buf) {
        return finish_daemon(7);
    }

    while (g_running) {
        if (g_cache_dirty) {
            g_cache_dirty = 0;
            remount_fs_caches();
            if (!g_running) break;
        }

        ssize_t n = read(g_fuse_fd, in_buf, FUSE_BUFFER_SIZE);
        if (n < (ssize_t)sizeof(struct fuse_in_header)) {
            LOGW("read from fuse_fd returned %zd, errno=%d (%s), g_running=%d",
                 n, errno, strerror(errno), g_running);
            if (n < 0 && (errno == EINTR || errno == EAGAIN)) {
                if (!g_running) break;
                continue;
            }
            /* A normal kernel unmount disconnects /dev/fuse with ENODEV. */
            if (n < 0 && errno == ENODEV) {
                g_mounted = 0; /* The caller already unmounted it. */
            } else if (g_running) {
                g_failed = 1;
            }
            break;
        }

        if (g_cache_dirty) {
            g_cache_dirty = 0;
            remount_fs_caches();
            if (!g_running) break;
        }

        struct fuse_in_header *in = (struct fuse_in_header *)in_buf;
        void *data = in_buf + sizeof(struct fuse_in_header);

        int denied = fuse_path_access(&policy, in, data);
        if (denied && !media_metadata_request(in)) {
            send_fuse_reply(g_fuse_fd, in->unique, denied, NULL, 0);
            continue;
        }

        switch (in->opcode) {
            case FUSE_DESTROY:
                /* The kernel is tearing down the connection. */
                send_fuse_reply(g_fuse_fd, in->unique, 0, NULL, 0);
                g_mounted = 0;
                g_running = 0;
                break;
            case FUSE_INIT:
                handle_fuse_init(g_fuse_fd, in, data);
                break;
            case FUSE_GETATTR:
                handle_fuse_getattr(g_fuse_fd, in, data);
                break;
            case FUSE_SETATTR:
                handle_fuse_setattr(g_fuse_fd, in, data);
                break;
            case FUSE_LOOKUP:
                handle_fuse_lookup(g_fuse_fd, in, data);
                break;
            case FUSE_CREATE:
                handle_fuse_create(g_fuse_fd, in, data);
                break;
            case FUSE_OPEN:
            case FUSE_OPENDIR: {
                struct fuse_open_in *oin = data;
                int directory = in->opcode == FUSE_OPENDIR;
                const char *path = get_path_by_ino(in->nodeid);
                if (!path) {
                    send_fuse_reply(g_fuse_fd, in->unique, -ENOENT, NULL, 0);
                    break;
                }
                if (!directory && g_read_only && (oin->flags & (O_TRUNC | O_ACCMODE))) {
                    send_fuse_reply(g_fuse_fd, in->unique, -EROFS, NULL, 0);
                    break;
                }
                fuse_handle_t *h = malloc(sizeof(*h));
                if (!h) {
                    send_fuse_reply(g_fuse_fd, in->unique, -ENOMEM, NULL, 0);
                    break;
                }
                if (!directory && (oin->flags & O_TRUNC)) {
                    int64_t ret = g_fs_type == FS_TYPE_NTFS
                        ? dis_ntfs_truncate(g_fs.ntfs, path, 0)
                        : dis_fatfs_truncate(g_fs.fatfs, path, 0);
                    if (ret < 0) {
                        free(h);
                        send_fuse_reply(g_fuse_fd, in->unique, (int)ret, NULL, 0);
                        break;
                    }
                    g_write_dirty = 1;
                }
                struct fuse_open_out o = {0};
                o.fh = register_handle(h, in->nodeid, oin->flags, directory);
                if (!send_fuse_reply(g_fuse_fd, in->unique, 0, &o, sizeof(o))) drop_handle(o.fh);
                break;
            }
            case FUSE_READ:
                handle_fuse_read(g_fuse_fd, in, data);
                break;
            case FUSE_WRITE:
                handle_fuse_write(g_fuse_fd, in, data);
                break;
            case FUSE_MKDIR:
                handle_fuse_mkdir(g_fuse_fd, in, data);
                break;
            case FUSE_UNLINK:
                handle_fuse_unlink(g_fuse_fd, in, data, 0);
                break;
            case FUSE_RMDIR:
                handle_fuse_unlink(g_fuse_fd, in, data, 1);
                break;
            case FUSE_RENAME:
                handle_fuse_rename(g_fuse_fd, in, data, 0);
                break;
            case FUSE_RENAME2:
                handle_fuse_rename(g_fuse_fd, in, data, 1);
                break;
            case FUSE_READDIR:
                handle_fuse_readdir(g_fuse_fd, in, data);
                break;
            case 44: // FUSE_READDIRPLUS (reject with ENOSYS so kernel falls back to FUSE_READDIR)
                send_fuse_reply(g_fuse_fd, in->unique, -ENOSYS, NULL, 0);
                break;
            case FUSE_RELEASEDIR:
            case FUSE_RELEASE:
            case FUSE_FLUSH:
            case FUSE_FSYNC:
            case FUSE_FSYNCDIR: {
                /* All five requests start with the 64-bit file handle. */
                uint64_t fh;
                memcpy(&fh, data, sizeof(fh));
                int err = finish_handle(in->opcode, fh, in->nodeid);
                send_fuse_reply(g_fuse_fd, in->unique, err, NULL, 0);
                break;
            }
            case FUSE_ACCESS:
                send_fuse_reply(g_fuse_fd, in->unique, 0, NULL, 0);
                break;
            case FUSE_STATFS:
                handle_fuse_statfs(g_fuse_fd, in);
                break;
            case FUSE_FALLOCATE:
                send_fuse_reply(g_fuse_fd, in->unique, -EOPNOTSUPP, NULL, 0);
                break;
            case FUSE_FORGET:
            case FUSE_BATCH_FORGET:
                // No reply required for forget
                break;
            default:
                LOGW("unhandled fuse opcode %u, unique=%llu", in->opcode, (unsigned long long)in->unique);
                send_fuse_reply(g_fuse_fd, in->unique, -ENOSYS, NULL, 0);
                break;
        }
    }

    free(in_buf);
    return finish_daemon(0);
}
