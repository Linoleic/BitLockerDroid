package com.bitlockerdroid.service

import com.bitlockerdroid.ui.volumes.DeviceGroupBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemDiskInventoryTest {
    private val path = "/dev/block/sdg"
    private val nodes = listOf("sdg1") + (5..13).map { "sdg$it" }
    private val rows = listOf("major minor #blocks name", "8 96 976762584 sdg", "8 97 1 sdg1",
        "8 112 30310400 sdh", "8 117 5052416 sdh5", "8 250 1048576 sdga1") +
        (5..13).map { "8 ${96 + it} 1048576 sdg$it" }
    private val saved = listOf("same", (5..10).joinToString(",") { "sdg$it" }) +
        rows.filter { it.substringAfterLast(' ') in nodes + "sdg" } + "end"
    private val empty = SystemDiskInventory(path, "HIKSEMI P202", 0, emptyList())

    @Test fun kernelRowsExcludeExtendedContainerOtherDisksAndInvalidSizes() {
        val inventory = SystemDiskInventory.parse(path, empty.name,
            (rows + listOf("8 110 -7 sdg14", "8 111 9223372036854775807 sdg15")).asSequence())
        assertEquals(976762584L * 1024, inventory.capacity)
        assertEquals((5..13).toList(), inventory.partitions.map { it.index })
        assertTrue(inventory.partitions.all { it.bytes == 1073741824L && !it.previouslyBitLocker })
    }

    @Test fun priorScanIsOnlyDisplayMetadataAndDoesNotDuplicateMountedVolumes() {
        val inventory = SystemDiskInventory.combine(empty, nodes, "same", saved)
        val volumes = (11..13).map { UnencryptedVolume(id = "m$it", label = "plain",
            blockDevice = "$path$it", partitionIndex = it, systemDisk = inventory) }
        val group = DeviceGroupBuilder.buildGroups(emptyList(), emptyList(), volumes).single()
        assertEquals(9, group.totalVolumeCount)
        assertEquals(976762584L * 1024, group.totalCapacityBytes)
        assertEquals("HIKSEMI P202", group.deviceName)
        assertEquals((5..10).toList(), group.unidentified.map { it.index })
        assertTrue(group.unidentified.all { it.previouslyBitLocker })
        assertFalse(group.hasDetected)
        assertFalse(group.hasUnlocked)
    }

    @Test fun staleOrMissingIdentityCannotCarryEncryptionOrSizeToANewAttachment() {
        for (id in listOf(null, "other")) {
            val inventory = SystemDiskInventory.combine(empty, nodes, id, saved)
            assertEquals(0L, inventory.capacity)
            assertTrue(inventory.partitions.isEmpty())
        }
    }

    @Test fun missingOrPartialSnapshotShowsOnlyMountedVolumesWithoutGuessingDiskSize() {
        for (data in listOf(emptyList(), saved.dropLast(1), saved.dropLast(2) + "end")) {
            val inventory = SystemDiskInventory.combine(empty, nodes, "same", data)
            val volumes = (11..13).map { UnencryptedVolume(id = "m$it", label = "plain",
                totalBytes = 1024L, blockDevice = "$path$it", partitionIndex = it, systemDisk = inventory) }
            val group = DeviceGroupBuilder.buildGroups(emptyList(), emptyList(), volumes).single()
            assertTrue(group.mountedOnly)
            assertEquals(3, group.totalVolumeCount)
            assertEquals(0L, group.totalCapacityBytes)
        }
    }

    @Test fun missingOrExtraKernelNodesInvalidateAnOtherwiseMatchingSnapshot() {
        for (actual in listOf(nodes.drop(1), nodes + "sdg14", emptyList())) {
            assertEquals(empty, SystemDiskInventory.combine(empty, actual, "same", saved))
        }
    }

    @Test fun mountFormatsAreScopedToPartitionAndAttachment() {
        val data = saved.toMutableList()
        data[1] += ",sdg11:NTFS,sdg12:exFAT,sdg13:FAT32"
        val current = SystemDiskInventory.combine(empty, nodes, "same", data)
        assertEquals(listOf("NTFS", "exFAT", "FAT32"), current.partitions.takeLast(3).map { it.fsType })
        assertTrue(current.partitions.takeLast(3).none { it.previouslyBitLocker })
        assertEquals(empty, SystemDiskInventory.combine(empty, nodes, "changed", data))
    }

    @Test fun changedLiveLayoutWinsOverOlderData() {
        val live = SystemDiskInventory.parse(path, empty.name, sequenceOf("8 96 2000 sdg", "8 101 1500 sdg5"))
        assertEquals(live, SystemDiskInventory.combine(live, nodes, "same", saved))
    }
}
