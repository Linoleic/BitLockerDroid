package com.bitlockerdroid.ui.volumes

import com.bitlockerdroid.service.BitLockerDetector
import com.bitlockerdroid.service.DetectedVolume
import com.bitlockerdroid.service.UnencryptedVolume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceGroupBuilderTest {

    @Test
    fun parseUnencryptedMountsPrefersBlockDevicesOverFuse() {
        val lines = sequenceOf(
            "/dev/fuse /storage/AAAA-1111 fuse rw 0 0",
            "/dev/block/vold/public:8,1 /mnt/media_rw/AAAA-1111 exfat rw 0 0",
            "/dev/fuse /storage/BBBB-2222 fuse rw 0 0",
            "/dev/block/vold/public:8,17 /mnt/media_rw/BBBB-2222 vfat rw 0 0"
        )
        val (fsMap, devMap) = BitLockerDetector.parseUnencryptedMounts(lines)
        assertEquals("exfat", fsMap["/storage/AAAA-1111"])
        assertEquals("/dev/block/vold/public:8,1", devMap["/storage/AAAA-1111"])
        assertEquals("vfat", fsMap["/storage/BBBB-2222"])
        assertEquals("/dev/block/vold/public:8,17", devMap["/storage/BBBB-2222"])

        val fuseOnly = BitLockerDetector.parseUnencryptedMounts(
            sequenceOf("/dev/fuse /storage/CCCC-3333 fuse rw 0 0")
        )
        assertEquals("fuse", fuseOnly.first["/storage/CCCC-3333"])
        assertNull(fuseOnly.second["/storage/CCCC-3333"])
    }

    @Test
    fun buildGroupsKeepsSeparateUnencryptedDrivesAndUnrelatedDetectedDiskApart() {
        val detected = listOf(
            DetectedVolume(
                devicePath = "/dev/block/sda1",
                deviceName = "BitLocker Drive",
                capacity = 100_000_000L,
                guid = "11111111-1111-1111-1111-111111111111"
            )
        )
        val unencrypted = listOf(
            UnencryptedVolume(
                id = "AAAA-1111",
                label = "Plain Disk A",
                fsType = "EXFAT",
                mountPath = "/storage/AAAA-1111",
                totalBytes = 64_000_000L,
                freeBytes = 32_000_000L,
                uuid = "AAAA-1111",
                blockDevice = "/dev/fuse"
            ),
            UnencryptedVolume(
                id = "BBBB-2222",
                label = "Plain Disk B",
                fsType = "VFAT",
                mountPath = "/storage/BBBB-2222",
                totalBytes = 32_000_000L,
                freeBytes = 16_000_000L,
                uuid = "BBBB-2222",
                blockDevice = "/dev/block/sdb1"
            )
        )

        val groups = DeviceGroupBuilder.buildGroups(
            unlockedVolumes = emptyList(),
            detectedVolumes = detected,
            unencryptedVolumes = unencrypted
        )

        assertEquals(3, groups.size)
        assertEquals(setOf("/dev/block/sda", "storage:AAAA-1111", "/dev/block/sdb"),
            groups.map { it.physicalDiskPath }.toSet())
    }

    @Test
    fun buildGroupsSeparatesMultiLunUsbPartitionsIntoDistinctCards() {
        val detected = listOf(
            DetectedVolume(
                devicePath = "usb://2003/p1",
                deviceName = "Dual Card Reader",
                capacity = 64_000_000_000L,
                guid = "11111111-1111-1111-1111-111111111111"
            ),
            DetectedVolume(
                devicePath = "usb://2003/l1/p1",
                deviceName = "Dual Card Reader (LUN 1)",
                capacity = 128_000_000_000L,
                guid = "22222222-2222-2222-2222-222222222222"
            )
        )

        val groups = DeviceGroupBuilder.buildGroups(
            unlockedVolumes = emptyList(),
            detectedVolumes = detected,
            unencryptedVolumes = emptyList()
        )

        assertEquals(2, groups.size)
        assertEquals(listOf("usb://2003", "usb://2003/l1"), groups.map { it.physicalDiskPath })
        assertEquals(listOf(2003, 2003), groups.map { it.usbDeviceId })
    }
}
