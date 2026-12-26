package com.bitlockerdroid.service

import org.junit.Assert.*
import org.junit.Test

class MountedFileSystemTest {
    private fun boot(id: String) = ByteArray(512).apply {
        id.toByteArray().copyInto(this, 3)
        this[510] = 0x55
        this[511] = 0xaa.toByte()
    }

    @Test fun rootProbeReusesTheSingleBootReadWithoutRegisteringBitLocker() {
        val fat = boot("MSDOS5.0")
        "FAT32   ".toByteArray().copyInto(fat, 82)
        val sectors = mapOf("/dev/block/sdg11" to boot("NTFS    "),
            "/dev/block/sdg12" to boot("EXFAT   "), "/dev/block/sdg13" to fat)
        var reads = 0
        val scan = RootHeaderScan({ path, _, _ -> reads++; sectors[path] }, { 0L }, { _, _, _ -> fail() })
        sectors.keys.forEach { path -> scan.probe(path) { assertNull(it) } }
        assertEquals(3, reads)
        assertEquals(listOf("NTFS", "exFAT", "FAT32"), sectors.keys.map { scan.fileSystems[it] })
    }

    @Test fun genericMountDriversDoNotProveTheFileSystem() {
        assertEquals("", MountedFileSystem.display("fuseblk", null))
        assertEquals("FAT", MountedFileSystem.display("vfat", null))
        assertEquals("NTFS", MountedFileSystem.display("fuseblk", "NTFS"))
        assertEquals("FAT32", MountedFileSystem.display("vfat", "FAT32"))
        assertEquals("exFAT", MountedFileSystem.display("exfat", "NTFS"))
        assertEquals("FAT", MountedFileSystem.display("vfat", "NTFS"))
    }

    @Test fun invalidBootOrConflictingFatLayoutDoesNotSupplyHints() {
        assertNull(MountedFileSystem.bootType(ByteArray(511)))
        assertNull(MountedFileSystem.bootType(boot("NTFS    ").apply { this[510] = 0 }))
        val fat = boot("MSDOS5.0")
        "FAT32   ".toByteArray().copyInto(fat, 82)
        fat[22] = 1
        assertNull(MountedFileSystem.bootType(fat))
    }
}
