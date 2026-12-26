package com.bitlockerdroid.service

/** Display hints only. A mount driver name by itself does not prove a disk format. */
internal object MountedFileSystem {
    fun bootType(boot: ByteArray): String? {
        if (boot.size < 512 || boot[510] != 0x55.toByte() || boot[511] != 0xaa.toByte()) return null
        return when (String(boot, 3, 8, Charsets.US_ASCII)) {
            "NTFS    " -> "NTFS"
            "EXFAT   " -> "exFAT"
            "-FVE-FS-" -> null
            else -> if (boot[17].toInt() == 0 && boot[18].toInt() == 0 &&
                boot[22].toInt() == 0 && boot[23].toInt() == 0 &&
                String(boot, 82, 8, Charsets.US_ASCII) == "FAT32   ") "FAT32" else null
        }
    }

    fun display(driver: String, hint: String?): String = when (driver.lowercase()) {
        "ntfs", "ntfs3", "ntfs-3g" -> "NTFS"
        "exfat", "texfat" -> "exFAT"
        "vfat", "fat" -> if (hint == "FAT32") "FAT32" else "FAT"
        "fuseblk", "fuse", "sdcardfs", "" -> when (hint) {
            "NTFS", "exFAT", "FAT32" -> hint
            else -> ""
        }
        else -> driver.uppercase()
    }
}
