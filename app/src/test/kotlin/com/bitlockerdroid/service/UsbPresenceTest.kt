package com.bitlockerdroid.service

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class UsbPresenceTest {
    private val address = "/dev/bus/usb/002/003"
    private val parent = "/dev/block/sdg"
    private val header = "disk $parent $address"
    private val tracked = listOf("/dev/block/sdg5", "/dev/block/sdh6")

    @Test fun onlyConfirmedEmptyCanDropEverything() {
        val empty = UsbPresence.parse(0 to "END")
        assertTrue(empty.confirmedNodes(emptySet(), tracked).isEmpty())
        assertThrows(IOException::class.java) { empty.confirmedNodes(setOf(address), tracked) }
        for (result in listOf(null, 1 to "END", 0 to "", 0 to header, 0 to "$header\nEND",
            0 to "node /dev/block/sdg5 8:101\nEND", 0 to "permission denied\nEND")) {
            assertThrows(IOException::class.java) { UsbPresence.parse(result) }
        }
    }

    @Test fun unavailableBusAddressStillAllowsProbingButNeverPruning() {
        val inventory = UsbPresence.parse(0 to "disk $parent unknown\nnode /dev/block/sdg5 8:101\nEND")
        assertEquals(listOf(tracked.first()), inventory.nodes)
        assertThrows(IOException::class.java) { inventory.confirmedNodes(emptySet(), tracked) }
    }

    @Test fun partialPartitionsKeepSiblingOnOnlineDiskOnly() {
        val inventory = UsbPresence.parse(0 to "$header\nnode /dev/block/sdg6 8:102\nEND")
        val paths = inventory.confirmedNodes(setOf(address), tracked)
        assertTrue(tracked.first() in paths)
        assertFalse(tracked.last() in paths)
        assertThrows(IOException::class.java) {
            inventory.confirmedNodes(setOf("/dev/bus/usb/002/004"), tracked)
        }
    }

    @Test fun multiLunAndVoldAliasesAreNotExtraDevices() {
        val inventory = UsbPresence.parse(0 to """
            /dev/block/vold/public:8,101
            $header
            node /dev/block/sdg5 8:101
            disk /dev/block/sdh $address
            node /dev/block/sdh 8:112
            END
        """.trimIndent())
        assertEquals(listOf("/dev/block/sdg5", "/dev/block/sdh"),
            inventory.confirmedNodes(setOf(address), emptyList()))
    }

    @Test fun missingHostPartitionCacheDoesNotCloseConnectedLuns() {
        val paths = listOf("usb://12/p1", "usb://12/l2/p5", "usb://123/p1")
        assertEquals(paths.take(2), UsbPresence.hostNodes(emptyList(), setOf(12), paths))
    }
}
