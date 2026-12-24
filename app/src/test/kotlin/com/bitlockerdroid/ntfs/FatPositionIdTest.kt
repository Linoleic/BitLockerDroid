package com.bitlockerdroid.ntfs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FatPositionIdTest {
    private class Disk(private val bytes: ByteArray) : NtfsBlockSource {
        override val size: Long get() = bytes.size.toLong()
        override fun read(offset: Long, dst: ByteArray, dstPos: Int, len: Int): Int {
            if (offset < 0 || offset >= size || len <= 0) return 0
            val count = minOf(len, (size - offset).toInt(), dst.size - dstPos)
            if (count <= 0) return 0
            bytes.copyInto(dst, dstPos, offset.toInt(), offset.toInt() + count)
            return count
        }
    }

    private fun legacy(cluster: Long, offset: Long) =
        0x4000000000000000L or ((cluster and 0xffffffL) shl 24) or offset

    private fun unversioned(cluster: Long, offset: Long) =
        0x4000000000000000L or (cluster shl 30) or offset

    @Test
    fun fat32CollisionAndUnambiguousLegacyOnDisk() {
        val boot = Fat32Volume.BootSector(512, 1, 1, 1, 2, 2)
        val bytes = ByteArray(135 * 512)
        fun put(cluster: Long, name: String, dataCluster: Int) {
            val base = boot.clusterByte(cluster).toInt()
            for (i in 0 until 96 step 32) bytes[base + i] = 0xe5.toByte()
            (name.padEnd(8, ' ') + "BIN").toByteArray().copyInto(bytes, base + 96)
            bytes[base + 96 + 26] = dataCluster.toByte()
            bytes[base + 96 + 28] = 1
            bytes[boot.clusterByte(dataCluster.toLong()).toInt()] = dataCluster.toByte()
        }
        put(2, "TWO", 5)
        put(128, "HIGH", 6)
        put(3, "THREE", 7)
        val reader = Fat32Reader(Disk(bytes), boot)
        val collision = legacy(128, 96)
        assertEquals(collision, unversioned(2, 96))
        assertNull(reader.readEntry(collision))
        assertEquals(0, reader.readFile(collision, 0, ByteArray(1), 0, 1))
        val two = FatPositionId.encode(2, 96)
        val high = FatPositionId.encode(128, 96)
        assertNotEquals(two, high)
        assertEquals("TWO.BIN", reader.readEntry(two)?.fileName)
        assertEquals("HIGH.BIN", reader.readEntry(high)?.fileName)
        assertNull(reader.readEntry(collision)) // warm cache cannot make it safe
        val out = ByteArray(2)
        assertEquals(1, reader.readFile(high, 0, out, 0, 2))
        assertEquals(6, out[0].toInt())
        reader.invalidateCache()
        val old = legacy(3, 96)
        assertEquals("THREE.BIN", reader.readEntry(old)?.fileName)
        assertEquals(1, reader.readFile(old, 0, out, 0, 2))
        assertEquals(7, out[0].toInt())
    }

    @Test
    fun exFatCollisionAndUnambiguousLegacyOnDisk() {
        val boot = ExFatVolume.BootSector(512, 1, 512, 1536, 2)
        val bytes = ByteArray(135 * 512)
        fun put(cluster: Long, name: String, dataCluster: Int) {
            val base = boot.clusterByte(cluster).toInt()
            for (i in 0 until 96 step 32) bytes[base + i] = 0x05
            val p = base + 96
            bytes[p] = 0x85.toByte()
            bytes[p + 1] = 2
            bytes[p + 32] = 0xc0.toByte()
            bytes[p + 35] = name.length.toByte()
            bytes[p + 52] = dataCluster.toByte()
            bytes[p + 56] = 1
            bytes[p + 64] = 0xc1.toByte()
            name.toByteArray(Charsets.UTF_16LE).copyInto(bytes, p + 66)
            bytes[boot.clusterByte(dataCluster.toLong()).toInt()] = dataCluster.toByte()
        }
        put(2, "two", 5)
        put(128, "high", 6)
        put(3, "three", 7)
        val reader = ExFatReader(Disk(bytes), boot)
        val collision = legacy(128, 96)
        assertEquals(collision, unversioned(2, 96))
        assertNull(reader.readEntry(collision))
        assertEquals(0, reader.readFile(collision, 0, ByteArray(1), 0, 1))
        assertEquals("two", reader.readEntry(FatPositionId.encode(2, 96))?.fileName)
        val high = FatPositionId.encode(128, 96)
        assertEquals("high", reader.readEntry(high)?.fileName)
        assertNull(reader.readEntry(collision))
        val out = ByteArray(2)
        assertEquals(1, reader.readFile(high, 0, out, 0, 2))
        assertEquals(6, out[0].toInt())
        reader.invalidateCache()
        val old = legacy(3, 96)
        assertEquals("three", reader.readEntry(old)?.fileName)
        assertEquals(1, reader.readFile(old, 0, out, 0, 2))
        assertEquals(7, out[0].toInt())
    }

    @Test
    fun truncatedLegacyIdsCannotBeRecoveredOnLargeVolumes() {
        val old = legacy(3, 96)
        assertNull(FatPositionId.decode(old, 512, 0x1000001L))
        assertNull(FatPositionId.decode(old, 0x1000001L, 256))
        assertNull(FatPositionId.decode(unversioned(2, 96), 512, 256))
        assertEquals(FatPositionId.Position(0x02000005, 128),
            FatPositionId.decode(FatPositionId.encode(0x02000005, 128), 512, 0x03000000))
    }
}
