/* Read USB link information without opening the block device or claiming an interface. */
#define _GNU_SOURCE 1
#include "usb_link.h"
#include <dirent.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/usb/ch9.h>
#include <linux/usbdevice_fs.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <unistd.h>

#define BOS_LIMIT 1024

static int attribute(int dir, const char *name, int base) {
    int fd = openat(dir, name, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return -1;
    char buf[32];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return -1;
    buf[n] = '\0';
    char *end;
    long value = strtol(buf, &end, base);
    if (end == buf || (*end != '\n' && *end != '\0') || value < 0 || value > INT_MAX)
        return -1;
    return (int)value;
}

static const char *interface_transport(int dir) {
    char driver[PATH_MAX];
    ssize_t n = readlinkat(dir, "driver", driver, sizeof(driver) - 1);
    if (n <= 0 || n == sizeof(driver) - 1) return NULL;
    driver[n] = '\0';
    const char *base = strrchr(driver, '/');
    base = base ? base + 1 : driver;
    if (!strcmp(base, "uas")) return "UAS";
    // usb-storage can also drive older CBI interfaces. Only 0x50 is BOT.
    if (!strcmp(base, "usb-storage") && attribute(dir, "bInterfaceProtocol", 16) == 0x50)
        return "BOT";
    return NULL;
}

/* Walk only the ancestors of this block node. Stop at the first USB interface:
 * its immediate parent, never a hub higher up the tree, owns the speed/BOS. */
static int usb_parent(const char *path, const char **transport) {
    struct stat st;
    if (!path || stat(path, &st) != 0 || !S_ISBLK(st.st_mode)) return -1;
    char sys[64];
    snprintf(sys, sizeof(sys), "/sys/dev/block/%u:%u",
             (unsigned)major(st.st_rdev), (unsigned)minor(st.st_rdev));
    int dir = open(sys, O_DIRECTORY | O_RDONLY | O_CLOEXEC);
    for (int depth = 0; dir >= 0 && depth < 16; ++depth) {
        int cls = attribute(dir, "bInterfaceClass", 16);
        if (cls >= 0 && cls != USB_CLASS_MASS_STORAGE) break;
        int parent = openat(dir, "..", O_DIRECTORY | O_RDONLY | O_CLOEXEC);
        if (cls == USB_CLASS_MASS_STORAGE) {
            *transport = interface_transport(dir);
            close(dir);
            return parent;
        }
        close(dir);
        dir = parent;
    }
    if (dir >= 0) close(dir);
    return -1;
}

static unsigned le16(const uint8_t *p) {
    return (unsigned)p[0] | ((unsigned)p[1] << 8);
}

static int get_bos(int fd, uint8_t *bytes, unsigned size) {
    struct usbdevfs_ctrltransfer request = {
        .bRequestType = USB_DIR_IN | USB_TYPE_STANDARD | USB_RECIP_DEVICE,
        .bRequest = USB_REQ_GET_DESCRIPTOR,
        .wValue = USB_DT_BOS << 8,
        .wLength = size,
        .timeout = 180,
        .data = bytes
    };
    return ioctl(fd, USBDEVFS_CONTROL, &request) == (int)size &&
           bytes[0] == USB_DT_BOS_SIZE && bytes[1] == USB_DT_BOS;
}

static unsigned read_bos(int dir, uint8_t *bytes) {
    int bus = attribute(dir, "busnum", 10), dev = attribute(dir, "devnum", 10);
    int vid = attribute(dir, "idVendor", 16), pid = attribute(dir, "idProduct", 16);
    if (bus < 1 || bus > 999 || dev < 1 || dev > 127 || vid < 0 || pid < 0) return 0;
    char node[64];
    snprintf(node, sizeof(node), "/dev/bus/usb/%03d/%03d", bus, dev);
    /* usbfs requires a writable fd for USBDEVFS_CONTROL, even for a standard IN.
     * Check the cached device descriptor and live attachment before any transfer. */
    int fd = open(node, O_RDWR | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return 0;
    unsigned size = 0;
    uint8_t desc[USB_DT_DEVICE_SIZE];
    struct stat st;
    if (fstat(fd, &st) == 0 && S_ISCHR(st.st_mode) && major(st.st_rdev) == 189 &&
        minor(st.st_rdev) == (unsigned)((bus - 1) * 128 + dev - 1) &&
        read(fd, desc, sizeof(desc)) == sizeof(desc) &&
        desc[0] == USB_DT_DEVICE_SIZE && desc[1] == USB_DT_DEVICE &&
        le16(desc + 2) >= 0x0201 && le16(desc + 8) == (unsigned)vid &&
        le16(desc + 10) == (unsigned)pid && attribute(dir, "devnum", 10) == dev &&
        get_bos(fd, bytes, USB_DT_BOS_SIZE)) {
        unsigned length = le16(bytes + 2);
        if (length >= USB_DT_BOS_SIZE && length <= BOS_LIMIT &&
            get_bos(fd, bytes, length) && le16(bytes + 2) == length)
            size = length;
    }
    close(fd);
    return size;
}

static int is_usb_root_name(const char *name) {
    if (!name || strncmp(name, "usb", 3) != 0 || name[3] < '0' || name[3] > '9') return 0;
    for (const char *p = name + 4; *p; ++p) {
        if (*p < '0' || *p > '9') return 0;
    }
    return 1;
}

static int parse_dt_max_speed(const char *s) {
    if (!s) return -1;
    char buf[64];
    size_t len = strlen(s);
    if (len >= sizeof(buf)) len = sizeof(buf) - 1;
    memcpy(buf, s, len);
    buf[len] = '\0';
    while (len > 0 && (buf[len - 1] == '\n' || buf[len - 1] == '\r' ||
                       buf[len - 1] == ' ' || buf[len - 1] == '\t')) {
        buf[--len] = '\0';
    }
    if (!strcmp(buf, "low-speed")) return 1;
    if (!strcmp(buf, "full-speed")) return 12;
    if (!strcmp(buf, "high-speed")) return 480;
    if (!strcmp(buf, "super-speed")) return 5000;
    if (!strcmp(buf, "super-speed-plus") ||
        !strcmp(buf, "super-speed-plus-gen2x1") ||
        !strcmp(buf, "super-speed-plus-gen1x2")) return 10000;
    if (!strcmp(buf, "super-speed-plus-gen2x2")) return 20000;
    return -1;
}

static int read_dt_max_speed(int xhci_dir_fd) {
    int cap = -1;
    int cur = dup(xhci_dir_fd);
    for (int depth = 0; cur >= 0 && depth < 3; ++depth) {
        int fd = openat(cur, "of_node/maximum-speed", O_RDONLY | O_CLOEXEC);
        if (fd >= 0) {
            char buf[64];
            ssize_t n = read(fd, buf, sizeof(buf) - 1);
            close(fd);
            if (n > 0) {
                buf[n] = '\0';
                int parsed = parse_dt_max_speed(buf);
                if (parsed > 0 && (cap < 0 || parsed < cap)) cap = parsed;
            }
        }
        int parent = openat(cur, "..", O_DIRECTORY | O_RDONLY | O_CLOEXEC);
        close(cur);
        cur = parent;
    }
    if (cur >= 0) close(cur);
    return cap;
}

static int host_max_speed(int dev_dir) {
    int bus = attribute(dev_dir, "busnum", 10);
    if (bus < 1 || bus > 999) return -1;
    char root_parent[64];
    snprintf(root_parent, sizeof(root_parent), "/sys/bus/usb/devices/usb%d/..", bus);
    int dir_fd = open(root_parent, O_DIRECTORY | O_RDONLY | O_CLOEXEC);
    if (dir_fd < 0) return -1;
    DIR *d = fdopendir(dir_fd);
    if (!d) {
        close(dir_fd);
        return -1;
    }
    int max_speed = -1;
    struct dirent *ent;
    while ((ent = readdir(d)) != NULL) {
        if (!is_usb_root_name(ent->d_name)) continue;
        int sub = openat(dir_fd, ent->d_name, O_DIRECTORY | O_RDONLY | O_CLOEXEC);
        if (sub < 0) continue;
        int s = attribute(sub, "speed", 10);
        close(sub);
        if (s > max_speed) max_speed = s;
    }
    int dt_cap = read_dt_max_speed(dir_fd);
    closedir(d);
    if (dt_cap > 0 && (max_speed <= 0 || dt_cap < max_speed)) {
        max_speed = dt_cap;
    }
    return max_speed;
}

void print_usb_link(const char *block_path) {
    const char *transport = NULL;
    int dir = usb_parent(block_path, &transport);
    int speed = dir >= 0 ? attribute(dir, "speed", 10) : -1;
    int host_max = dir >= 0 ? host_max_speed(dir) : -1;
    uint8_t bos[BOS_LIMIT];
    unsigned size = dir >= 0 ? read_bos(dir, bos) : 0;
    if (dir >= 0) close(dir);
    printf("{\"speed\":");
    if (speed > 0) printf("%d", speed); else printf("null");
    printf(",\"host_max\":");
    if (host_max > 0) printf("%d", host_max); else printf("null");
    printf(",\"transport\":");
    if (transport) printf("\"%s\"", transport); else printf("null");
    printf(",\"bos\":");
    if (size) {
        putchar('"');
        for (unsigned i = 0; i < size; ++i) printf("%02x", bos[i]);
        putchar('"');
    } else {
        printf("null");
    }
    puts("}");
}
