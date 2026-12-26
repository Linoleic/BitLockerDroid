package com.bitlockerdroid.usb

/** Display metadata only. No USB handles, credentials or paths survive the handoff. */
internal data class UsbDiskLayout(
    val blocks: Long,
    val sectorSize: Int,
    val entries: List<Entry>,
    val extendedIndex: Int? = null
) {
    data class Entry(
        val index: Int, val startLba: Long, val sectorCount: Long,
        val bitLocker: Boolean, val fsType: String? = null
    )

    companion object {
        // libaums 0.10 exposes the signed READ CAPACITY(10) last LBA as blocks.
        // 0xffffffff requires READ CAPACITY(16), so leave capacity unknown.
        fun blockCount(lastLba: Long): Long {
            if (lastLba !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() || lastLba == -1L) return 0
            return (lastLba and 0xffffffffL) + 1
        }
    }
}
