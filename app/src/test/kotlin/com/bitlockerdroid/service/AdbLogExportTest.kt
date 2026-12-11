package com.bitlockerdroid.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AdbLogExportTest {
    @Test fun `pages preserve Unicode and are bound to the original authorization and snapshot`() {
        val report = "a".repeat(24 * 1024 - 1) + "🔐日志"
        val first = AdbLogExport.page("owner", null, 0) { report }
        val offset = requireNotNull(first.nextOffset)
        assertEquals("🔐日志", report.substring(offset))
        assertThrows(IllegalArgumentException::class.java) {
            AdbLogExport.page("other", first.id, offset)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AdbLogExport.page("owner", "stale", offset)
        }
        val last = AdbLogExport.page("owner", first.id, offset)
        assertNull(last.nextOffset)
        assertEquals(report, first.text + last.text)
        assertThrows(IllegalArgumentException::class.java) {
            AdbLogExport.page("owner", first.id, offset)
        }
    }
}
