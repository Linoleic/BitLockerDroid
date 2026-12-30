#define _POSIX_C_SOURCE 200809L
#include "../daemon/fuse_access.h"
#include <assert.h>
#include <stdio.h>
#include <sys/wait.h>

static void test_lease(void) {
    FILE *file = tmpfile();
    assert(file);
    int fd = fileno(file);
    struct flock lock = {.l_type = F_WRLCK, .l_whence = SEEK_SET, .l_len = 1};
    assert(fuse_lease_owner(-1) < 0);
    assert(fcntl(fd, F_SETLK, &lock) == 0);
    int release[2], ready[2];
    assert(pipe(release) == 0 && pipe(ready) == 0);
    pid_t child = fork();
    assert(child >= 0);
    if (!child) {
        close(release[1]);
        close(ready[0]);
        fuse_policy_t policy = {0};
        assert(!parse_fuse_policy(&policy, "10001:rw"));
        policy.lease_fd = fd;
        policy.owner = getppid();
        struct fuse_in_header in = {.uid = 10001, .opcode = FUSE_LOOKUP};
        char c;
        assert(fuse_lease_owner(fd) == getppid());
        assert(!fuse_path_access(&policy, &in, NULL));
        assert(write(ready[1], "x", 1) == 1);
        assert(read(release[0], &c, 1) == 1);
        assert(fuse_lease_owner(fd) == -1);
        assert(fuse_path_access(&policy, &in, NULL) == -EACCES);
        in.opcode = FUSE_FSYNC;
        assert(!fuse_path_access(&policy, &in, NULL));
        _exit(0);
    }
    close(ready[1]);
    close(release[0]);
    char c;
    assert(read(ready[0], &c, 1) == 1);
    close(ready[0]);
    fclose(file);
    assert(write(release[1], "x", 1) == 1);
    close(release[1]);
    int status;
    assert(waitpid(child, &status, 0) == child && WIFEXITED(status) && WEXITSTATUS(status) == 0);
}

static void test_parser(void) {
    const char *invalid[] = {
        "", "0:rw", "1013:rw", "09999:rw", "20000:ro", "101013:rw",
        "-10000:rw", "10000:rw,", "10000:rw,10000:ro", "10001:ro,10000:rw",
        "10000:r", "10000:rx", "10000:ro ", "10000:rw;id", "4294977296:rw"
    };
    fuse_policy_t p = {0};
    for (size_t i = 0; i < sizeof(invalid) / sizeof(*invalid); ++i)
        assert(parse_fuse_policy(&p, invalid[i]) == -EINVAL && !p.count);
    char full[1024] = {0};
    for (unsigned i = 0; i < FUSE_MAX_GRANTS; ++i)
        sprintf(full + strlen(full), "%s%u:ro", i ? "," : "", 10000 + i);
    assert(!parse_fuse_policy(&p, full));
    assert(fuse_grant_for(&p, 10000 + FUSE_MAX_GRANTS - 1) == GRANT_READ);
    assert(parse_fuse_policy(&p, "10000:rw") == -EINVAL);
    p = (fuse_policy_t){0};
    assert(parse_fuse_policy(&p, strcat(full, ",19999:rw")) == -EINVAL);
}

int main(void) {
    test_lease();
    test_parser();
    fuse_policy_t p = {0};
    struct fuse_in_header in = {.uid = 10003, .opcode = FUSE_CREATE};
    assert(!fuse_path_access(&p, &in, NULL));
    assert(!parse_fuse_policy(&p, "10001:ro,10002:rw,110003:ro"));
    assert(fuse_grant_for(&p, 110003) == GRANT_READ);
    assert(fuse_grant_for(&p, 10003) == GRANT_NONE);
    assert(fuse_grant_for(&p, 0) == GRANT_WRITE);
    assert(fuse_grant_for(&p, 1013) == GRANT_NONE);
    const unsigned ops[] = {FUSE_LOOKUP, FUSE_OPENDIR, FUSE_STATFS, FUSE_CREATE,
        FUSE_MKDIR, FUSE_UNLINK, FUSE_RMDIR, FUSE_RENAME, FUSE_RENAME2};
    for (size_t i = 0; i < sizeof(ops) / sizeof(*ops); ++i) {
        in.opcode = ops[i];
        in.uid = 10003;
        assert(fuse_path_access(&p, &in, NULL) == -EACCES);
        in.uid = 10002;
        assert(!fuse_path_access(&p, &in, NULL));
        in.uid = 10001;
        assert(fuse_path_access(&p, &in, NULL) == (i < 3 ? 0 : -EACCES));
    }
    in.opcode = FUSE_ACCESS;
    struct fuse_access_in access = {.mask = R_OK};
    assert(!fuse_path_access(&p, &in, &access));
    access.mask |= W_OK;
    assert(fuse_path_access(&p, &in, &access) == -EACCES);
    in.opcode = FUSE_OPEN;
    struct fuse_open_in open = {.flags = O_RDONLY};
    assert(!fuse_path_access(&p, &in, &open));
    const unsigned writes[] = {O_WRONLY, O_RDWR, O_RDONLY | O_TRUNC, O_CREAT};
    for (size_t i = 0; i < sizeof(writes) / sizeof(*writes); ++i) {
        open.flags = writes[i];
        assert(fuse_path_access(&p, &in, &open) == -EACCES);
    }
    in.uid = 1013;
    open.flags = O_RDONLY;
    assert(fuse_path_access(&p, &in, &open) == -EACCES);
    in.opcode = FUSE_SETATTR;
    struct fuse_setattr_in setattr = {.valid = FATTR_SIZE};
    assert(fuse_path_access(&p, &in, &setattr) == -EACCES);
    setattr.valid |= FATTR_FH;
    assert(!fuse_path_access(&p, &in, &setattr));
    in.opcode = FUSE_GETATTR;
    struct fuse_getattr_in getattr = {0};
    assert(fuse_path_access(&p, &in, &getattr) == -EACCES);
    getattr.getattr_flags = FUSE_GETATTR_FH;
    assert(!fuse_path_access(&p, &in, &getattr));
    const unsigned handled[] = {FUSE_INIT, FUSE_READ, FUSE_WRITE, FUSE_READDIR,
        FUSE_FLUSH, FUSE_FSYNC, FUSE_RELEASE, FUSE_RELEASEDIR, FUSE_FORGET, FUSE_DESTROY};
    for (size_t i = 0; i < sizeof(handled) / sizeof(*handled); ++i) {
        in.opcode = handled[i];
        assert(!fuse_path_access(&p, &in, NULL));
    }
    puts("FUSE mount policy and descriptor delegation: PASS");
}
