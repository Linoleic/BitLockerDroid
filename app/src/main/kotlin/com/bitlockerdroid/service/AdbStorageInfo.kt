package com.bitlockerdroid.service

import android.content.Context
import com.bitlockerdroid.ntfs.ExFatReader
import com.bitlockerdroid.ntfs.Fat32Reader
import com.bitlockerdroid.ntfs.NtfsReader
import com.bitlockerdroid.usb.UsbStorageManager
import com.bitlockerdroid.util.DeviceIdentity
import com.bitlockerdroid.util.PreferenceHelper
import org.json.JSONArray
import org.json.JSONObject

/** Read management snapshots without opening a session, probing USB or initializing a reader. */
internal object AdbStorageInfo {
    fun device(
        context: Context,
        target: AdbCommandAccess.DeviceTarget,
        volumes: List<AdbCommandAccess.VolumeTarget>
    ): JSONObject {
        val selected = volumes.filter { it.deviceId == target.id }
        val usbPartition = selected.firstNotNullOfOrNull { UsbStorageManager.getPartitionInfo(it.path) }
        val holder = usbPartition?.let { UsbStorageManager.getActiveHolder(it.deviceId) }
        // Root identity may use a system-wide fallback. Link data is per device.
        val singleAttachment = AdbCommandAccess.current(context)?.connection?.usbDevices?.size == 1
        val identity = if (singleAttachment) {
            selected.firstNotNullOfOrNull { DeviceIdentity.cachedDeviceInfo(it.path) }
        } else null
        val link = selected.firstNotNullOfOrNull { DeviceIdentity.cachedUsbLink(it.path) }
        return JSONObject()
            .put("id", target.id)
            .put("label", target.label)
            .put("vendor", (usbPartition?.vendor ?: identity?.vendor)?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            .put("model", (usbPartition?.model ?: identity?.model)?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            .put("usb_vendor_id", holder?.usbDevice?.vendorId ?: JSONObject.NULL)
            .put("usb_product_id", holder?.usbDevice?.productId ?: JSONObject.NULL)
            .put("transport", link?.transport ?: JSONObject.NULL)
            .put("transport_healthy", holder?.transportHealthy ?: JSONObject.NULL)
            .put("usb_speed_estimate_mbps", link?.speed ?: JSONObject.NULL)
            .put("usb_link_speed_mbps", link?.speed ?: JSONObject.NULL)
            .put("usb_max_speed_mbps", link?.maximum ?: JSONObject.NULL)
            .put("usb_host_max_speed_mbps", link?.hostMaximum ?: JSONObject.NULL)
            .put("usb_speed_limited", link?.limited ?: JSONObject.NULL)
            .put("usb_speed_estimated", link?.estimated ?: JSONObject.NULL)
            .put("volume_count", selected.size)
            .put("unlocked_count", selected.count { it.unlocked })
            .put("volume_ids", JSONArray(selected.map { it.id }))
    }

    fun volume(context: Context, target: AdbCommandAccess.VolumeTarget): JSONObject {
        val core = if (target.unlocked) UnlockManager.get(target.path)?.takeUnless { it.isClosed } else null
        val detected = if (target.unlocked) null else UnlockManager.detectedVolumes.firstOrNull {
            it.devicePath == target.path && it.guid == target.guid
        }
        val partition = DeviceIdentity.cachedPartitionInfo(target.path)
        val usb = UsbStorageManager.getPartitionInfo(target.path)
        val index = usb?.partitionIndex ?: partition?.partitionIndex ?: detected?.partitionIndex
        val name = partition?.partitionNodeName ?: detected?.partitionName
        // sysfs reports 512-byte sectors, while USB LBAs use the physical device's block length.
        val offset = if (usb != null) {
            usb.startLba * usb.sectorSize
        } else {
            partition?.startSector?.takeIf { it > 0 }?.times(512L)
        }
        val partitionSize = if (usb != null) {
            usb.sectorCount * usb.sectorSize
        } else {
            DeviceIdentity.cachedDeviceInfo(target.path)?.sizeBytes ?: detected?.capacity
        }
        val filesystem = when (core?.cachedReader) {
            is NtfsReader -> "NTFS"
            is ExFatReader -> "exFAT"
            is Fat32Reader -> "FAT32"
            else -> null
        }
        val space = core?.cachedSpaceInfo
        val size = space?.first?.takeIf { it > 0 } ?: core?.info?.volumeSize?.takeIf { it > 0 }
        val free = space?.second?.takeIf { size != null && it in 0L..size }
        val used = if (size != null && free != null) size - free else null
        val mount = VirtualStorageMountManager.getMount(target.path)?.takeIf {
            target.guid.isNullOrBlank() || it.volumeGuid.equals(target.guid, ignoreCase = true)
        }
        return JSONObject()
            .put("id", target.id)
            .put("device_id", target.deviceId)
            .put("path", target.path)
            .put("label", target.label)
            .put("guid", target.guid ?: JSONObject.NULL)
            .put("unlocked", target.unlocked)
            .put("read_only", PreferenceHelper.isVolumeReadOnly(context, target.guid, target.path))
            .put("partition_index", index?.takeIf { it > 0 } ?: JSONObject.NULL)
            .put("partition_name", name?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            .put("partition_offset_bytes", offset ?: JSONObject.NULL)
            .put("partition_size_bytes", partitionSize?.takeIf { it > 0 } ?: JSONObject.NULL)
            .put("filesystem", filesystem ?: JSONObject.NULL)
            .put("cipher", core?.info?.algorithmName ?: JSONObject.NULL)
            .put("sector_size_bytes", core?.info?.sectorSize ?: usb?.sectorSize ?: JSONObject.NULL)
            .put("volume_size_bytes", core?.info?.volumeSize?.takeIf { it > 0 } ?: JSONObject.NULL)
            .put("size_bytes", size ?: JSONObject.NULL)
            .put("free_bytes", free ?: JSONObject.NULL)
            .put("used_bytes", used ?: JSONObject.NULL)
            .put("mount_point", mount?.mountPoint ?: JSONObject.NULL)
    }
}
