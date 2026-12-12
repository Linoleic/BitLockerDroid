package com.bitlockerdroid.service

import org.junit.Assert.*
import org.junit.Test

class RootHeaderScanTest {
    private val disk = "/dev/block/sdg"

    @Test fun firstTimeoutSkipsOnlySiblingsAndNewScanCanRecover() {
        var clock = 0L
        val reads = mutableListOf<String>()
        val accepted = mutableListOf<String>()
        val failures = mutableListOf<String>()
        fun scan() = RootHeaderScan({ node, _, _ ->
            reads += node
            if (reads.size == 1) { clock += 2500; null } else ByteArray(512)
        }, { clock }) { _, stage, ms -> failures += "$stage:$ms" }
        val first = scan()
        val other = "/dev/block/sdh1"
        for (node in listOf(disk + 1, disk + 5, disk + 10, other)) {
            first.probe(node) { accepted += node }
        }
        assertEquals(listOf(disk + 1, other), reads)
        assertEquals(listOf(other), accepted)
        assertTrue(first.incomplete)
        assertEquals(listOf("boot:2500"), failures)
        val next = scan()
        next.probe(disk + 5) { accepted += disk + 5 }
        assertEquals(disk + 5, accepted.last())
        assertFalse(next.incomplete)
    }

    @Test fun shortReadDoesNotInvalidateSessionOrHideReadableSiblings() {
        val scan = RootHeaderScan({ path, _, _ -> ByteArray(if (path.endsWith("1")) 2 else 512) },
            { 0L }) { _, _, _ -> }
        scan.probe(disk + 1) { fail("Short boot read was treated as a valid result") }
        var plain = false
        scan.probe(disk + 2) { plain = it == null }
        assertTrue(plain)
        assertTrue(scan.incomplete)
    }

    @Test fun failedMetadataDoesNotClassifyBitLockerOrToGoAsPlain() {
        for (sig in listOf("-FVE-FS-", "MSWIN4.1")) {
            val boot = ByteArray(512)
            sig.toByteArray().copyInto(boot, 3)
            boot[if (sig == "MSWIN4.1") 0x1b9 else 0xb1] = 16
            var failure = ""
            val scan = RootHeaderScan({ _, offset, _ -> if (offset == 0L) boot else ByteArray(32) },
                { 0L }) { _, stage, _ -> failure = stage }
            scan.probe(disk + 1) { fail("Incomplete metadata was accepted") }
            assertTrue(scan.incomplete)
            assertEquals("metadata", failure)
        }
    }
}
