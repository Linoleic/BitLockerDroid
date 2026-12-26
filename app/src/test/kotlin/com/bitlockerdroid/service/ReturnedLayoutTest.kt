package com.bitlockerdroid.service

import com.bitlockerdroid.usb.UsbDiskLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReturnedLayoutTest {
    private val disk = "sdi"
    private val nodes = listOf("${disk}1") + (5..13).map { "$disk$it" }
    private val original = (11..13).associateWith { "uuid-$it" }
    private val mounted = (11..13).map {
        UnencryptedVolume(id = "mount-$it", label = "Volume $it", fsType = "NTFS",
            uuid = "uuid-$it", blockDevice = "/dev/block/$disk$it",
            partitionIndex = it, partitionName = "$disk$it")
    }
    private val layout = UsbDiskLayout(
        blocks = 1_953_525_168L, sectorSize = 512, extendedIndex = 1,
        entries =
            (5..13).map {
                UsbDiskLayout.Entry(it, 4096L + (it - 5) * 2_099_200L, 2_097_152L, it <= 10)
            }
    )

    private fun snapshot(
        candidate: UsbDiskLayout = layout,
        volumes: List<UnencryptedVolume> = mounted,
        previous: Map<Int, String> = original,
        actualNodes: List<String> = nodes,
        identity: String? = "same"
    ) = SystemDiskInventory.returnedSnapshot(disk, candidate, volumes, previous, actualNodes, identity)

    @Test fun renamedExtendedDiskCombinesWithoutContainerOrDuplicateVolumes() {
        val saved = snapshot()
        assertNotNull(saved)
        val empty = SystemDiskInventory("/dev/block/$disk", "HIKSEMI P202", 0, emptyList())
        val inventory = SystemDiskInventory.combine(empty, nodes, "same", saved!!)
        assertEquals(1_953_525_168L * 512, inventory.capacity)
        assertEquals((5..13).toList(), inventory.partitions.map { it.index })
        assertTrue(inventory.partitions.all { it.bytes == 1_073_741_824L })
        assertEquals((5..10).toList(), inventory.partitions.filter { it.previouslyBitLocker }.map { it.index })
        assertEquals(listOf("NTFS", "NTFS", "NTFS"), inventory.partitions.takeLast(3).map { it.fsType })
        assertEquals(empty, SystemDiskInventory.combine(empty, nodes, "old", saved))
    }

    @Test fun gptWithFourKiBSectorsHasNoExtendedContainer() {
        val gpt = UsbDiskLayout(100_000L, 4096, listOf(
            UsbDiskLayout.Entry(1, 256L, 4096L, true),
            UsbDiskLayout.Entry(2, 8192L, 4096L, false)
        ))
        val volume = mounted.first().copy(partitionIndex = 2, partitionName = "${disk}2",
            blockDevice = "/dev/block/${disk}2")
        val actualNodes = listOf("${disk}1", "${disk}2")
        val saved = snapshot(gpt, listOf(volume), mapOf(2 to "uuid-11"), actualNodes)
        assertNotNull(saved)
        val empty = SystemDiskInventory("/dev/block/$disk", "GPT", 0, emptyList())
        val inventory = SystemDiskInventory.combine(empty, actualNodes, "same", saved!!)
        assertEquals(100_000L * 4096, inventory.capacity)
        assertEquals(listOf(1, 2), inventory.partitions.map { it.index })
        assertEquals(listOf(16_777_216L, 16_777_216L), inventory.partitions.map { it.bytes })
        assertEquals(listOf(true, false), inventory.partitions.map { it.previouslyBitLocker })
    }

    @Test fun rejectsInvalidIdentityNodesAndMountAssociations() {
        assertNull(snapshot(identity = null))
        assertNull(snapshot(identity = ""))
        assertNull(snapshot(actualNodes = nodes + nodes.last()))
        assertNull(snapshot(actualNodes = nodes.dropLast(1)))
        assertNull(snapshot(actualNodes = nodes + "${disk}14"))
        assertNull(snapshot(actualNodes = nodes.map { it.replace("sdi", "sdg") }))
        assertNull(snapshot(previous = original + (11 to "different")))
        assertNull(snapshot(previous = original + (11 to "")))
        assertNull(snapshot(volumes = mounted + mounted.first()))
        assertNull(snapshot(volumes = mounted.map { if (it.partitionIndex == 11) it.copy(partitionName = "${disk}12") else it }))
        assertNull(snapshot(volumes = mounted.map { if (it.partitionIndex == 11) it.copy(uuid = null) else it }))
        assertNull(snapshot(volumes = mounted + mounted.first().copy(
            partitionIndex = 5, partitionName = "${disk}5", blockDevice = "/dev/block/${disk}5")))
    }

    @Test fun rejectsInvalidRangesAndArithmeticOverflow() {
        val first = layout.entries[0]
        fun withFirst(entry: UsbDiskLayout.Entry) = layout.copy(
            entries = layout.entries.toMutableList().also { it[0] = entry })
        assertNull(snapshot(withFirst(first.copy(startLba = -1))))
        assertNull(snapshot(withFirst(first.copy(sectorCount = 0))))
        assertNull(snapshot(withFirst(first.copy(startLba = layout.blocks - 1))))
        assertNull(snapshot(withFirst(first.copy(startLba = layout.entries[1].startLba))))
        assertNull(snapshot(withFirst(first.copy(startLba = Long.MAX_VALUE - 1, sectorCount = 100))))
        assertNull(snapshot(layout.copy(blocks = Long.MAX_VALUE)))
        assertNull(snapshot(layout.copy(sectorSize = 0)))
        assertNull(snapshot(layout.copy(entries = layout.entries + first)))
    }

    @Test fun libaumsLastLbaIsUnsignedAndTheCapacitySentinelIsNotARealSize() {
        assertEquals(1_953_525_168L, UsbDiskLayout.blockCount(1_953_525_167L))
        assertEquals(2_147_483_649L, UsbDiskLayout.blockCount(Int.MIN_VALUE.toLong()))
        assertEquals(0L, UsbDiskLayout.blockCount(-1))
        assertEquals(0L, UsbDiskLayout.blockCount(Long.MAX_VALUE))
    }

    @Test fun bootFormatsOnlySupplementMountedDriversForMatchingPartitions() {
        val formats = mapOf(11 to "NTFS", 12 to "exFAT", 13 to "FAT32")
        val fresh = layout.copy(entries = layout.entries.map { it.copy(fsType = formats[it.index]) })
        val volumes = mounted.zip(listOf("fuseblk", "exfat", "FAT")) { v, driver -> v.copy(fsType = driver) }
        val saved = requireNotNull(snapshot(fresh, volumes))
        val diskView = SystemDiskInventory("/dev/block/$disk", "P202", 0, emptyList())
        val view = SystemDiskInventory.combine(diskView, nodes, "same", saved)
        assertEquals(formats.values.toList(), view.partitions.takeLast(3).map { it.fsType })
        assertNull(snapshot(fresh, volumes.map { it.copy(readOnly = true) }))
        assertNull(snapshot(fresh.copy(extendedIndex = 5)))
        val conflict = fresh.copy(entries = fresh.entries.map { if (it.index == 11) it.copy(bitLocker = true) else it })
        assertNull(snapshot(conflict, volumes))
    }
}
