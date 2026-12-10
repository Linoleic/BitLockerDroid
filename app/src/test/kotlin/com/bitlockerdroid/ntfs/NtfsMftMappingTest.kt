package com.bitlockerdroid.ntfs

import org.junit.Assert.*
import org.junit.Test

/** Real record/attribute bytes over an in-memory disk; no device or native filesystem code is used. */
class NtfsMftMappingTest {
    private data class Extent(val lowest: Long, val lcn: Long, val clusters: Long)

    private class Disk : NtfsBlockSource {
        val bytes = ByteArray(1024 * 512)
        val reads = ArrayList<Long>()
        override val size: Long get() = bytes.size.toLong()
        override fun read(offset: Long, dst: ByteArray, dstPos: Int, len: Int): Int {
            reads.add(offset)
            if (offset < 0 || offset >= size) return 0
            val count = minOf(len, (size - offset).toInt())
            bytes.copyInto(dst, dstPos, offset.toInt(), offset.toInt() + count)
            return count
        }
        fun write(offset: Long, data: ByteArray) = data.copyInto(bytes, offset.toInt())
    }

    private class Fixture(
        nonresidentList: Boolean = false,
        fragmented: Boolean = false,
        splitList: Boolean = false,
        val firstClusters: Long = 64L,
        firstExtensionVcn: Long = firstClusters,
        firstExtensionRecord: Long = 24L,
        firstExtensionLcn: Long = if (fragmented) 300L else 1L + firstClusters,
        firstExtensionHighest: Long = firstExtensionVcn + 31L
    ) {
        val disk = Disk()
        private val secondVcn = firstExtensionVcn + 32L
        private val extents = listOf(
            Extent(0L, 1L, firstClusters),
            Extent(firstExtensionVcn, firstExtensionLcn, 32L),
            Extent(secondVcn, if (fragmented) 400L else 1L + secondVcn, 256L - secondVcn)
        )
        val boot = NtfsVolume.BootSector(512, 1, 1, 0, 1024, 0)
        val reader = NtfsReader(disk, boot)
        init {
            val list = listEntry(0, 0, if (splitList) 504 else 32) +
                listEntry(firstExtensionRecord, firstExtensionVcn) + listEntry(40, secondVcn)
            val listAttr = if (nonresidentList) {
                val runs = if (splitList) listOf(DataRun(900, 1), DataRun(950, 1)) else listOf(DataRun(900, 1))
                var copied = 0
                for (run in runs) {
                    val count = minOf(list.size - copied, (run.clusterCount * 512).toInt())
                    disk.write(run.clusterOffset * 512, list.copyOfRange(copied, copied + count))
                    copied += count
                }
                nonresident(0x20, 0, runs, list.size.toLong())
            } else resident(0x20, list)
            disk.write(512, record(listAttr, nonresident(0x80, 0, listOf(DataRun(1, firstClusters)), 256L * 512)))
            // The first extension record is in the initial extent. Its list reference can deliberately be unreachable.
            writeRecord(24, record(nonresident(0x80, firstExtensionVcn,
                listOf(DataRun(firstExtensionLcn, 32)), 0, firstExtensionHighest)))
            if (firstExtensionVcn == firstClusters && firstExtensionLcn + 32 <= 1024) {
                writeRecord(40, record(nonresident(0x80, secondVcn,
                    listOf(DataRun(extents[2].lcn, extents[2].clusters)), 0)))
                writeRecord(80, record(resident(0x80, "EXPECTED".toByteArray())))
            }
        }
        fun writeRecord(number: Long, bytes: ByteArray) {
            var logical = number * 1024
            var copied = 0
            while (copied < bytes.size) {
                val vcn = logical / 512
                val extent = extents.first { vcn >= it.lowest && vcn < it.lowest + it.clusters }
                val count = minOf(bytes.size - copied, ((extent.lowest + extent.clusters) * 512 - logical).toInt())
                disk.write((extent.lcn + vcn - extent.lowest) * 512 + logical % 512, bytes.copyOfRange(copied, copied + count))
                copied += count
                logical += count
            }
        }
        fun assertPayload(number: Long = 80L) {
            val out = ByteArray(8)
            assertNotNull(reader.readFileRecord(number))
            assertEquals(8, reader.readFile(number, 0, out, 0, out.size))
            assertArrayEquals("EXPECTED".toByteArray(), out)
        }
    }

    @Test fun nonresidentAttributeListRestoresRecordsBeyondBaseExtent() {
        Fixture(nonresidentList = true).assertPayload()
    }

    @Test fun laterExtensionUsesAccumulatedRunsOnFragmentedMft() {
        Fixture(fragmented = true).assertPayload()
    }

    @Test fun fragmentedNonresidentListCanHaveAnEntryAcrossRunBoundary() {
        Fixture(nonresidentList = true, fragmented = true, splitList = true).assertPayload()
    }

    @Test fun aRecordCanSpanTwoNoncontiguousMftRuns() {
        val fixture = Fixture(fragmented = true, firstClusters = 63)
        fixture.writeRecord(31, record(resident(0x80, "EXPECTED".toByteArray())))
        fixture.assertPayload(31)
    }

    @Test fun unresolvedExtensionsNeverFallBackToGuessedPhysicalRecords() {
        val fixture = Fixture(firstExtensionRecord = 300)
        // This perfectly valid record sits at the address the old contiguous guess would use.
        fixture.disk.write(512L + 80L * 1024, record(resident(0x80, "DECOY!!!".toByteArray())))
        val out = ByteArray(8)
        assertNull(fixture.reader.readFileRecord(80))
        assertEquals(0, fixture.reader.readFile(80, 0, out, 0, out.size))
    }

    @Test fun unresolvedVcnAndEndOfMftAreNotReadable() {
        val fixture = Fixture(firstExtensionRecord = 300)
        fixture.writeRecord(20, record(resident(0x80, "EXPECTED".toByteArray())))
        fixture.assertPayload(20)
        fixture.disk.reads.clear()
        assertNull(fixture.reader.readFileRecord(80))
        assertFalse(fixture.disk.reads.contains(512L + 80L * 1024))
        assertNull(fixture.reader.readFileRecord(128))
        assertNull(fixture.reader.readFileRecord(Long.MAX_VALUE))
    }

    @Test fun vcnGapDoesNotShiftFollowingExtentIntoTheGap() {
        val fixture = Fixture(firstExtensionVcn = 65)
        assertNull(fixture.reader.readFileRecord(32))
        assertNull(fixture.reader.readFileRecord(80))
    }

    @Test fun overlappingOrMismatchedExtentIsRejected() {
        assertNull(Fixture(firstExtensionVcn = 63).reader.readFileRecord(80))
        assertNull(Fixture(firstExtensionHighest = 96).reader.readFileRecord(80))
    }

    @Test fun physicalExtentOutsideDiskIsRejected() {
        assertNull(Fixture(firstExtensionLcn = 1010).reader.readFileRecord(80))
    }

    @Test fun invalidAttributeListNameDoesNotBecomeAnUnnamedDataEntry() {
        val entry = listEntry(24, 64)
        entry[6] = 1; entry[7] = 31
        assertNull(NtfsFileRecordParser.parseAttributeList(entry, 0, entry.size))
    }

    @Test fun ordinaryFileListUsesVcnAndInstanceInsteadOfRepeatingFirstChildAttribute() {
        val fixture = Fixture(fragmented = true)
        val list = listEntry(90, 0) + listEntry(100, 2, instance = 4) + listEntry(100, 1, instance = 3)
        fixture.disk.write(850L * 512, list)
        fixture.writeRecord(90, record(
            nonresident(0x20, 0, listOf(DataRun(850, 1)), list.size.toLong()),
            nonresident(0x80, 0, listOf(DataRun(700, 1)), 1536)))
        fixture.writeRecord(100, record(
            nonresident(0x80, 1, listOf(DataRun(710, 1)), 0, instance = 3),
            nonresident(0x80, 2, listOf(DataRun(720, 1)), 0, instance = 4)))
        fixture.disk.write(700L * 512, ByteArray(512) { 1 })
        fixture.disk.write(710L * 512, ByteArray(512) { 2 })
        fixture.disk.write(720L * 512, ByteArray(512) { 3 })
        val out = ByteArray(1536)
        assertEquals(out.size, fixture.reader.readFile(90, 0, out, 0, out.size))
        assertArrayEquals(ByteArray(512) { 1 } + ByteArray(512) { 2 } + ByteArray(512) { 3 }, out)
    }

    @Test fun volumeInformationUsesMftRunsRatherThanPhysicalContiguity() {
        val disk = Disk()
        disk.write(512, record(nonresident(0x80, 0, listOf(DataRun(1, 2), DataRun(200, 62)), 64L * 512)))
        disk.write(204L * 512, record(resident(0x60, "Actual label".toByteArray(Charsets.UTF_16LE))))
        disk.write(7L * 512, record(resident(0x60, "Decoy label".toByteArray(Charsets.UTF_16LE))))
        assertEquals("Actual label", NtfsReader(disk, NtfsVolume.BootSector(512, 1, 1, 0, 1024, 0)).volumeLabel())
    }

    @Test fun malformedNonresidentListOnlyLeavesTheValidatedBasePrefixReadable() {
        val fixture = Fixture(nonresidentList = true)
        put(fixture.disk.bytes, 900 * 512 + 4, 2, 25)
        fixture.writeRecord(20, record(resident(0x80, "EXPECTED".toByteArray())))
        fixture.assertPayload(20)
        assertNull(fixture.reader.readFileRecord(80))
    }

    @Test fun malformedMappingPairsDoNotProducePartialExtents() {
        assertTrue(NtfsFileRecordParser.parseDataRuns(byteArrayOf(0x11, 1, 2), 0, 3).isEmpty())
        assertTrue(NtfsFileRecordParser.parseDataRuns(byteArrayOf(0x19, 1, 2, 0), 0, 4).isEmpty())
        assertTrue(NtfsFileRecordParser.parseDataRuns(byteArrayOf(0x11, 0, 2, 0), 0, 4).isEmpty())
    }

    companion object {
        private fun put(bytes: ByteArray, offset: Int, width: Int, value: Long) {
            for (i in 0 until width) bytes[offset + i] = (value ushr (i * 8)).toByte()
        }
        private fun listEntry(number: Long, lowest: Long, length: Int = 32, instance: Long = 0): ByteArray = ByteArray(length).also {
            put(it, 0, 4, 0x80); put(it, 4, 2, length.toLong())
            put(it, 8, 8, lowest); put(it, 16, 8, number)
            put(it, 24, 2, instance)
        }
        private fun resident(type: Int, value: ByteArray): ByteArray = ByteArray((24 + value.size + 7) / 8 * 8).also {
            put(it, 0, 4, type.toLong()); put(it, 4, 4, it.size.toLong())
            put(it, 16, 4, value.size.toLong()); put(it, 20, 2, 24)
            value.copyInto(it, 24)
        }
        private fun nonresident(type: Int, lowest: Long, runs: List<DataRun>, size: Long,
                                highest: Long = lowest + runs.sumOf { it.clusterCount } - 1, instance: Long = 0): ByteArray {
            // Two-byte unsigned lengths and signed relative LCNs keep fixtures readable.
            val bytes = ByteArray((64 + runs.size * 5 + 1 + 7) / 8 * 8)
            put(bytes, 0, 4, type.toLong()); put(bytes, 4, 4, bytes.size.toLong()); bytes[8] = 1
            put(bytes, 14, 2, instance)
            put(bytes, 16, 8, lowest); put(bytes, 24, 8, highest); put(bytes, 32, 2, 64)
            put(bytes, 40, 8, maxOf(size, runs.sumOf { it.clusterCount } * 512))
            put(bytes, 48, 8, size); put(bytes, 56, 8, size)
            var previous = 0L
            for ((index, run) in runs.withIndex()) {
                val offset = 64 + index * 5
                bytes[offset] = 0x22
                put(bytes, offset + 1, 2, run.clusterCount)
                put(bytes, offset + 3, 2, run.clusterOffset - previous)
                previous = run.clusterOffset
            }
            return bytes
        }
        private fun record(vararg attrs: ByteArray): ByteArray = ByteArray(1024).also {
            put(it, 0, 4, 0x454c4946); put(it, 4, 2, 48); put(it, 6, 2, 3)
            put(it, 16, 2, 1); put(it, 20, 2, 56); put(it, 22, 2, 1)
            put(it, 28, 4, 1024)
            var pos = 56
            for (attr in attrs) { attr.copyInto(it, pos); pos += attr.size }
            put(it, pos, 4, 0xffffffff); put(it, 24, 4, (pos + 4).toLong())
            put(it, 48, 2, 0x1234)
            for (sector in 1..2) {
                put(it, 48 + sector * 2, 2, NtfsVolume.le16(it, sector * 512 - 2).toLong())
                put(it, sector * 512 - 2, 2, 0x1234)
            }
        }
    }
}
