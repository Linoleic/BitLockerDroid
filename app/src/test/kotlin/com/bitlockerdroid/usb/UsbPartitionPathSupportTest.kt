package com.bitlockerdroid.usb

import org.junit.Assert.assertEquals
import org.junit.Test

class UsbPartitionPathSupportTest {
    @Test
    fun parsesUsbPartitionNumberWithoutInventingItsStartSector() {
        data class Case(
            val path: String,
            val expected: UsbPartitionPathInfo?,
        )

        val cases = listOf(
            Case("usb://2003/p5", UsbPartitionPathInfo("2003", 5, 0L, 0)),
            Case("usb://2003/p10", UsbPartitionPathInfo("2003", 10, 0L, 0)),
            Case("usb://2003/l1/p5", UsbPartitionPathInfo("2003", 5, 0L, 1)),
            Case("usb://2003/l0/p5", null),
            Case("usb://2003/l16/p5", null),
            Case("usb://0bda:9210/1/5", UsbPartitionPathInfo("0bda:9210", 5, 0L, 0)),
            Case("usb://2003/p0", null),
            Case("usb://2003/not-a-partition", null),
            Case("/dev/block/sda5", null),
        )

        for ((path, expected) in cases) {
            assertEquals("path=$path", expected, UsbPartitionPathSupport.parse(path))
        }
    }

    @Test
    fun usesDiscoveredLbaAndFormatsCanonicalPartitionPaths() {
        assertEquals(
            UsbPartitionPathInfo("2003", 5, 8192L, 0),
            UsbPartitionPathSupport.parse("usb://2003/p5", discoveredStartLba = 8192L),
        )
        assertEquals("usb://2003/p5", UsbPartitionPathSupport.format(2003, 5))
        assertEquals("usb://2003/l2/p5", UsbPartitionPathSupport.format(2003, 5, lun = 2))
        assertEquals(0, UsbPartitionPathSupport.parseLun("usb://2003/p5"))
        assertEquals(2, UsbPartitionPathSupport.parseLun("usb://2003/l2/p5"))
        assertEquals("usb://2003", UsbPartitionPathSupport.parentDiskNode("usb://2003/p5"))
        assertEquals("usb://2003/l2", UsbPartitionPathSupport.parentDiskNode("usb://2003/l2/p5"))
        assertEquals("usb://2003/l2", UsbPartitionPathSupport.parentDiskNode("usb://2003/l2"))
    }

    @Test
    fun parsesGetMaxLunRepliesSafely() {
        assertEquals(0, UsbLunSupport.parseMaxLun(-1, 2))
        assertEquals(0, UsbLunSupport.parseMaxLun(0, 2))
        assertEquals(0, UsbLunSupport.parseMaxLun(1, 0))
        assertEquals(1, UsbLunSupport.parseMaxLun(1, 1))
        assertEquals(15, UsbLunSupport.parseMaxLun(1, 15))
        assertEquals(0, UsbLunSupport.parseMaxLun(1, 0xFF.toByte()))
    }

    @Test
    fun onlyACompletedZeroPartitionScanConfirmsAnUnencryptedDevice() {
        data class Case(
            val completed: Boolean,
            val partitionCount: Int,
            val expectedEmpty: Boolean,
        )

        val cases = listOf(
            Case(completed = true, partitionCount = 0, expectedEmpty = true),
            Case(completed = false, partitionCount = 0, expectedEmpty = false),
            Case(completed = true, partitionCount = 1, expectedEmpty = false),
            Case(completed = false, partitionCount = 2, expectedEmpty = false),
        )

        for ((completed, partitionCount, expectedEmpty) in cases) {
            assertEquals(
                "completed=$completed, partitionCount=$partitionCount",
                expectedEmpty,
                UsbPartitionScanPolicy.isConfirmedEmpty(completed, partitionCount),
            )
        }
    }
}
