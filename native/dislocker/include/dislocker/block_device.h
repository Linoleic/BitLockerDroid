#ifndef DISLOCKER_BLOCK_DEVICE_H
#define DISLOCKER_BLOCK_DEVICE_H

#include <stdint.h>
#include <stddef.h>
#include <sys/types.h>

typedef struct dis_device dis_device_t;

/* Owns the transport, including accepted fd: endpoints. Close only after all
 * users have returned. Sync is explicit and must succeed before safe removal.
 * Offsets are absolute bytes. Transfers return the full count or a negative
 * error, size returns zero if unknown, sync returns zero on success. */
dis_device_t *dis_device_open(const char *path);
void dis_device_close(dis_device_t *device);
int dis_device_read(dis_device_t *device, uint8_t *buf, off_t offset, size_t len);
int dis_device_write(dis_device_t *device, const uint8_t *buf, off_t offset, size_t len);
uint64_t dis_device_size(dis_device_t *device);
int dis_device_sync(dis_device_t *device);
/* A failed framed operation must never be retried sector by sector. */
int dis_device_allows_salvage(const dis_device_t *device);

#endif
