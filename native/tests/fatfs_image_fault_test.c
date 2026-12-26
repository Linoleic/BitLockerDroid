/* Exercise the actual vendored FatFs against a disposable, unmounted image.
 * No direct device access. The runner supplies a fresh image per case. */
#define _POSIX_C_SOURCE 200809L
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include "ff.c"

static FILE *image;
static LBA_t target;
static int read_fault, armed, injected, writes, barriers;

DWORD get_fattime(void) { return 0x5a210000; }
void *ff_memalloc(UINT n) { return malloc(n); }
void ff_memfree(void *p) { free(p); }
int ff_mutex_create(int v) { return 1; }
void ff_mutex_delete(int v) {}
int ff_mutex_take(int v) { return 1; }
void ff_mutex_give(int v) {}
DSTATUS disk_initialize(BYTE drive) { return 0; }
DSTATUS disk_status(BYTE drive) { return 0; }

DRESULT disk_read(BYTE drive, BYTE *buf, LBA_t sector, UINT count) {
    if (read_fault && armed && sector == target) {
        armed = 0;
        injected++;
        return RES_ERROR;
    }
    assert(!fseeko(image, sector * 512, SEEK_SET));
    assert(fread(buf, 512, count, image) == count);
    return RES_OK;
}

DRESULT disk_write(BYTE drive, const BYTE *buf, LBA_t sector, UINT count) {
    if (sector == target) {
        writes++;
        if (armed) {
            armed = 0;
            injected++;
            return RES_ERROR;
        }
    }
    assert(!fseeko(image, sector * 512, SEEK_SET));
    assert(fwrite(buf, 512, count, image) == count);
    return RES_OK;
}

DRESULT disk_ioctl(BYTE drive, BYTE cmd, void *buf) {
    if (cmd == GET_SECTOR_SIZE) {
        *(WORD *)buf = 512;
    } else if (cmd == CTRL_SYNC) {
        barriers++;
        assert(!fflush(image));
        if (armed && target == (LBA_t)-1) {
            armed = 0;
            injected++;
            return RES_ERROR;
        }
    } else return RES_PARERR;
    return RES_OK;
}

static void fail_once(LBA_t sector) {
    target = sector;
    barriers = writes = 0;
    armed = 1;
}

static int metadata(FATFS *fs, int mirror) {
    assert(fs->fs_type == FS_FAT32 && fs->n_fats == 2);
    if (mirror) {
        fs->winsect = fs->fatbase;
        assert(disk_read(0, fs->win, fs->winsect, 1) == RES_OK);
        /* Change an unused entry in this disposable image so readback proves replication. */
        st_32(fs->win + 400, 0x0FFFFFFF);
        fs->wflag = 1;
        fail_once(fs->fatbase + fs->fsize);
    } else {
        fs->free_clst = 1234;
        fs->fsi_flag = 1;
        fail_once(fs->volbase + 1);
    }
    FRESULT first = sync_fs(fs);
    assert(injected == 1);
    int dirty = mirror ? fs->wflag : fs->fsi_flag;
    assert(sync_fs(fs) == FR_OK);
    if (mirror) {
        BYTE copy[512];
        assert(first == FR_DISK_ERR && dirty && !fs->wflag && writes == 2);
        assert(disk_read(0, copy, target, 1) == RES_OK);
        assert(ld_32(copy + 400) == 0x0FFFFFFF);
        puts("PASS FAT32 mirror write retry");
        return 0;
    }
    BYTE info[512];
    assert(first == FR_DISK_ERR && dirty && !fs->fsi_flag && writes == 2);
    assert(disk_read(0, info, target, 1) == RES_OK && ld_32(info + FSI_Free_Count) == 1234);
    puts("PASS FAT32 FSInfo retry");
    return 0;
}

static void exfat_usage(FATFS *fs, int fail_read) {
    BYTE boot[512];
    assert(fs->fs_type == FS_EXFAT);
    assert(disk_read(0, boot, fs->volbase, 1) == RES_OK);
    assert(boot[BPB_PercInUseEx] != 100);
    fs->free_clst = 0;
    fs->fsi_flag = 1;
    read_fault = fail_read;
    fail_once(fs->volbase);
    assert(sync_fs(fs) == FR_DISK_ERR && injected == 1);
    assert(fs->fsi_flag == 1 && fs->winsect == (LBA_t)-1);
    assert(sync_fs(fs) == FR_OK && !fs->fsi_flag && writes == (fail_read ? 1 : 2));
    assert(disk_read(0, boot, fs->volbase, 1) == RES_OK && boot[BPB_PercInUseEx] == 100);
    puts(fail_read ? "PASS VBR read retry" : "PASS VBR write retry");
}

static int append(FATFS *fs, const char *fault) {
    FIL file = {0};
    BYTE data[1024], actual[1024];
    UINT n;
    memset(data, 0x5a, 512);
    memset(data + 512, 0xa5, 512);
    assert(f_open(&file, "0:/test.bin", FA_CREATE_ALWAYS | FA_WRITE) == FR_OK);
    assert(f_write(&file, data, 512, &n) == FR_OK && n == 512);
    assert(f_sync(&file) == FR_OK);
    LBA_t dir = fs->fs_type == FS_EXFAT ? clst2sect(fs, fs->dirbase) : file.dir_sect;
    assert(f_write(&file, data + 512, 512, &n) == FR_OK && n == 512);
    int directory = !strcmp(fault, "directory");
    int barrier = !strcmp(fault, "barrier");
    if (directory || barrier) fail_once(directory ? dir : (LBA_t)-1);
    else assert(!strcmp(fault, "control"));
    FRESULT first = f_sync(&file);
    assert(injected == (directory || barrier));
    assert(first == (injected ? FR_DISK_ERR : FR_OK));
    if (injected) {
        assert(file.flag & FA_MODIFIED);
        if (barrier) {
            assert(f_sync(&file) == FR_OK);
            assert(!(file.flag & FA_MODIFIED));
        }
    }
    assert(f_close(&file) == FR_OK);
    int dirty = fs->wflag;
    assert(f_mount(NULL, "0:", 0) == FR_OK);
    FATFS fresh = {0};
    assert(f_mount(&fresh, "0:", 1) == FR_OK);
    assert(f_open(&file, "0:/test.bin", FA_READ) == FR_OK);
    assert(f_read(&file, actual, sizeof actual, &n) == FR_OK);
    assert(n == f_size(&file) && !memcmp(data, actual, n));
    assert(f_close(&file) == FR_OK && f_mount(NULL, "0:", 0) == FR_OK);
    printf("bytes=%u barriers=%d ", n, barriers);
    assert(!dirty && n == sizeof data);
    if (barrier) assert(barriers == 2);
    if (directory) assert(writes == 2);
    printf("PASS %s\n", fault);
    return 0;
}

int main(int argc, char **argv) {
    assert(argc == 4);
    struct stat st;
    assert(!lstat(argv[1], &st) && S_ISREG(st.st_mode));
    image = fopen(argv[1], "r+b");
    assert(image);
    FATFS fs = {0};
    assert(f_mount(&fs, "0:", 1) == FR_OK);
    assert(fs.fs_type == (!strcmp(argv[2], "fat32") ? FS_FAT32 : FS_EXFAT));
    printf("%s ", argv[2]);
    int rc;
    if (!strcmp(argv[3], "mirror") || !strcmp(argv[3], "fsinfo")) {
        rc = metadata(&fs, !strcmp(argv[3], "mirror"));
        assert(f_mount(NULL, "0:", 0) == FR_OK);
    } else if (!strcmp(argv[3], "vbr-read") || !strcmp(argv[3], "vbr-write")) {
        exfat_usage(&fs, !strcmp(argv[3], "vbr-read"));
        assert(f_mount(NULL, "0:", 0) == FR_OK);
        rc = 0;
    } else rc = append(&fs, argv[3]);
    assert(!fclose(image));
    return rc;
}
