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
}
