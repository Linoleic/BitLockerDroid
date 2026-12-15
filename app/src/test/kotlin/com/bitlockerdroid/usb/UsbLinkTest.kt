package com.bitlockerdroid.usb

import org.junit.Assert.*
import org.junit.Test

class UsbLinkTest {
    private val bos = byteArrayOf(5, 15, 22, 0, 2, 7, 16, 2, 2, 0, 0, 0,
        10, 16, 3, 0, 14, 0, 1, 0, 0, 0)

    @Test fun sameDriveAtTwoRates() {
        val high = UsbLink.fromHost(3, 512, bos)
        assertEquals(480, high.speed)
        assertEquals(5000, high.maximum)
        assertEquals(true, high.limited)
        assertEquals(false, UsbLink.fromHost(5, 1024, bos).limited)
        assertNull(UsbLink.fromHost(3, 512, null).limited)
    }

    @Test fun rejectCorruptAndUnsupportedCapabilities() {
        for (n in 0 until bos.size) assertNull(UsbBos.maximum(bos.copyOf(n), 480))
        for (i in listOf(0, 1, 2, 4, 5, 12, 13, 14, 16)) {
            assertNull(UsbBos.maximum(bos.clone().also { it[i] = 0 }, 480))
        }
        assertNull(UsbBos.maximum(bos, 10000))
    }

    @Test fun plusRequiresSymmetricRatesAndAnUnambiguousCurrentLink() {
        val plus = bos + byteArrayOf(20, 16, 10, 0, 1, 0, 0, 0, 0, 17, 0, 0,
            49, 64, 10, 0, -79, 64, 10, 0)
        plus[2] = 42
        plus[4] = 3
        assertEquals(10000, UsbBos.maximum(plus, 5000))
        assertTrue(UsbLink.fromHost(5, 1024, plus).limited == true)
        val fallback = UsbLink.fromHost(-1, 1024, plus)
        assertTrue(fallback.estimated)
        assertNull(fallback.limited)
        assertNull(UsbLink.fromHost(6, 1024, plus).limited)
        plus[40] = 5
        assertNull(UsbBos.maximum(plus, 5000))
    }

    @Test fun boundedDescriptorTransfer() {
        val requests = mutableListOf<Int>()
        val bytes = UsbBos.read { buf ->
            requests += buf.size
            bos.copyInto(buf, endIndex = buf.size)
            buf.size
        }
        assertArrayEquals(bos, bytes)
        assertEquals(listOf(5, 22), requests)
        assertNull(UsbBos.read { -1 })
        assertNull(UsbBos.read { buf ->
            assertEquals(5, buf.size)
            byteArrayOf(5,15,-1,-1,1).copyInto(buf)
            5
        })
    }

    @Test fun hostMaximumCapsWarningWithoutHidingDeviceCapability() {
        val plus = bos + byteArrayOf(20, 16, 10, 0, 1, 0, 0, 0, 0, 17, 0, 0,
            49, 64, 10, 0, -79, 64, 10, 0)
        plus[2] = 42
        plus[4] = 3

        // 5 Gbps host + 10 Gbps drive connected at 5 Gbps -> not limited, hostCapped = true
        val atHostMax = UsbLink.fromHost(5, 1024, plus, hostMaximum = 5000)
        assertEquals(10000, atHostMax.maximum)
        assertEquals(5000, atHostMax.hostMaximum)
        assertEquals(5000, atHostMax.effectiveMaximum)
        assertEquals(false, atHostMax.limited)
        assertTrue(atHostMax.hostCapped)

        // 5 Gbps host + 10 Gbps drive connected at 480 Mbps -> limited to 5 Gbps
        val slowCable = UsbLink.fromHost(3, 512, plus, hostMaximum = 5000)
        assertEquals(true, slowCable.limited)
        assertFalse(slowCable.hostCapped)

        // USB 2.0 host at 480 Mbps -> not limited, hostCapped = true
        val usb2Host = UsbLink.fromHost(3, 512, plus, hostMaximum = 480)
        assertEquals(false, usb2Host.limited)
        assertTrue(usb2Host.hostCapped)
    }

    @Test fun sixteenBitLsmAndTwentyGbpsSspAreSupported() {
        // LSE = 2 (Mbps, bits 5..4 = 2 => 0x20), LSM = 10000 (0x2710 => 0x10, 0x27)
        val mbpsPlus = bos + byteArrayOf(20, 16, 10, 0, 1, 0, 0, 0, 0, 17, 0, 0,
            0x21, 0x40, 0x10, 0x27, 0xA1.toByte(), 0x40, 0x10, 0x27)
        mbpsPlus[2] = 42
        mbpsPlus[4] = 3
        assertEquals(10000, UsbBos.maximum(mbpsPlus, 5000))

        // 20 Gbps SSP (LSE = 3 => Gbps, LSM = 20 = 0x14)
        val ssp20 = bos + byteArrayOf(20, 16, 10, 0, 1, 0, 0, 0, 0, 17, 0, 0,
            0x31, 0x40, 20, 0, 0xB1.toByte(), 0x40, 20, 0)
        ssp20[2] = 42
        ssp20[4] = 3
        assertEquals(20000, UsbBos.maximum(ssp20, 10000))
    }

    @Test fun deviceTreeMaximumSpeedParsing() {
        assertEquals(5000, UsbLink.parseDtMaximumSpeed("super-speed\u0000\n"))
        assertEquals(480, UsbLink.parseDtMaximumSpeed("high-speed\u0000"))
        assertEquals(10000, UsbLink.parseDtMaximumSpeed("super-speed-plus\u0000"))
        assertEquals(20000, UsbLink.parseDtMaximumSpeed("super-speed-plus-gen2x2\u0000"))
        assertNull(UsbLink.parseDtMaximumSpeed("unknown-speed"))
    }

    @Test fun readHostMaximumFromBusDirCapsByAncestorDeviceTreeAndFallsBackToDirectBusSpeed() {
        val tempRoot = java.nio.file.Files.createTempDirectory("usblink-dt-test").toFile()
        try {
            val dwc3 = java.io.File(tempRoot, "a600000.dwc3").apply { mkdirs() }
            java.io.File(dwc3, "of_node").apply { mkdirs() }.let {
                java.io.File(it, "maximum-speed").writeText("super-speed\u0000")
            }
            val xhci = java.io.File(dwc3, "xhci-hcd.2.auto").apply { mkdirs() }
            val usb1 = java.io.File(xhci, "usb1").apply { mkdirs() }
            val usb2 = java.io.File(xhci, "usb2").apply { mkdirs() }
            java.io.File(usb1, "speed").writeText("480\n")
            java.io.File(usb2, "speed").writeText("10000\n")

            assertEquals(5000, UsbLink.readHostMaximumFromBusDir(usb2, usb2))

            // Fallback when parent has no usb* sibling directories (or readdir unavailable).
            val isolatedRoot = java.io.File(tempRoot, "isolated").apply { mkdirs() }
            val busLink = java.io.File(isolatedRoot, "bus_node").apply { mkdirs() }
            java.io.File(busLink, "speed").writeText("5000\n")
            assertEquals(5000, UsbLink.readHostMaximumFromBusDir(busLink, busLink))
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
