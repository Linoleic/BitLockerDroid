/* Linux host only. The runner exclusively owns a private temporary directory.
 * A process exit may leave an unreferenced candidate there. Only the original
 * journal name is opened on restart; the runner removes the entire fixture. */
#include <fcntl.h>
#include <limits.h>

static uint8_t *candidate;
static size_t capacity;

static void publication_cut(const char *step)
{
    char phase[64];
    snprintf(phase, sizeof(phase), "publish-%s-%s",
             staged ? "batch" : !page_count ? "initial" : page_count == 1 ? "first" : "later", step);
    if (group_cut(phase)) _exit(77);
}

static void publish(void)
{
    char link[64], path[PATH_MAX], tmp[PATH_MAX];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", journal);
    ssize_t n = readlink(link, path, sizeof(path));
    require_ok(n > 0 && (size_t)n < sizeof(path));
    path[n] = 0;
    char *name = strrchr(path, '/');
    require_ok(name && name != path);
    *name++ = 0;
    int dir = open(path, O_DIRECTORY | O_RDONLY | O_CLOEXEC);
    struct stat live, target;
    require_ok(dir >= 0 && !fstat(journal, &live) &&
               !fstatat(dir, name, &target, AT_SYMLINK_NOFOLLOW) &&
               live.st_dev == target.st_dev && live.st_ino == target.st_ino);
    snprintf(tmp, sizeof(tmp), "/proc/self/fd/%d/.bld-log-XXXXXX", dir);
    int next = mkstemp(tmp);
    require_ok(next >= 0);
    uint64_t declared = used;
    memcpy(candidate, &declared, sizeof(declared));
    size_t split = used - 1;
    require_ok(write(next, candidate, split) == (ssize_t)split);
    publication_cut("partial");
    require_ok(write(next, candidate + split, 1) == 1);
    publication_cut("complete");
    require_ok(!fsync(next));
    publication_cut("synced");
    require_ok(!renameat(dir, strrchr(tmp, '/') + 1, dir, name));
    publication_cut("renamed");
    require_ok(!fsync(dir));
    publication_cut("durable");
    extra_syncs += 2;
    require_ok(!close(dir) && !close(journal));
    journal = next;
}
