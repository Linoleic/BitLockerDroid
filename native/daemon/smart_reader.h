#ifndef BITLOCKER_SMART_READER_H
#define BITLOCKER_SMART_READER_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Queries SMART telemetry using a conservative transport policy. Only the
 * allowlisted Realtek RTL9210 USB bridge receives vendor-specific E4 commands;
 * unknown USB bridges remain unconfirmed. Non-USB devices retain SAT.
 *
 * @param dev_path Device node path (e.g., "/dev/block/sdg", "/dev/block/sdg1", "/dev/block/vold/public:8,101")
 * @param json Destination buffer for JSON output
 * @param json_max Buffer capacity
 * @return 0 on query completion, negative errno on critical failure
 */
int read_smart_json(const char *dev_path, char *json, size_t json_max);

/**
 * Safely flushes caches, spins down, and offlines a physical SCSI/USB block device:
 * 1. Resolves partition device nodes to parent physical disk
 * 2. Validates that the device is external (never internal flash/UFS)
 * 3. Flushes OS buffer cache (sync & BLKFLSBUF)
 * 4. Issues SCSI SYNCHRONIZE CACHE (10) (0x35)
 * 5. Issues SCSI START STOP UNIT (0x1B) with START=0
 * 6. Enables sysfs manage_start_stop and writes 1 to sysfs delete
 *
 * @param dev_path Device node path
 * @return 0 on success, negative errno on failure
 */
int scsi_spindown_device(const char *dev_path);

/* Synchronize a USB disk without stopping or offlining it. */
int scsi_sync_for_handoff(const char *path);

#ifdef SMART_READER_TEST
/* Pure helper hooks used by native/tests/smart_reader_test.c. */
int smart_test_detect_usb_ids(const char *sysfs_path, unsigned int *vendor, unsigned int *product);
void smart_test_build_rtl_e4_cdb(unsigned char cdb[16], unsigned int length,
                                 unsigned char opcode, unsigned int cdw10);
int smart_test_parse_nvme_identity(const unsigned char *id, size_t len,
                                   char *model, size_t model_max,
                                   char *serial, size_t serial_max,
                                   char *firmware, size_t firmware_max);
int smart_test_validate_nvme_smart_log(const unsigned char *page, size_t len);
/* ATA page validator: 0 valid, -1 invalid page, -2 checksum mismatch. */
int smart_test_validate_ata_smart_page(const unsigned char *page, size_t len);
int smart_test_sg_response_ok(int status, int host_status, int driver_status,
                              int resid, int data_len);
int smart_test_format_sata_metrics_json(const unsigned char *page, size_t len,
                                        char *out, size_t out_max);
int smart_test_format_nvme_temperature_json(const unsigned char *page, size_t len,
                                            char *out, size_t out_max);
int smart_test_format_nvme_counter_json(const unsigned char *counter, size_t len,
                                        unsigned int scale, char *out, size_t out_max);
int smart_test_format_nvme_counters_json(const unsigned char *page, size_t len,
                                         char *out, size_t out_max);
const char *smart_test_nvme_status(int critical_warning, int available_spare,
                                   int spare_threshold, int percentage_used);
#endif

#ifdef __cplusplus
}
#endif

#endif // BITLOCKER_SMART_READER_H
