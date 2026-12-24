package com.bitlockerdroid.ntfs

/** Position IDs identify a directory cluster and a 32-byte slot within it. */
internal object FatPositionId {
    private const val POSITION = 0x4000000000000000L
    // Directory entries are 32-byte aligned, leaving bit 0 free for a version.
    private const val VERSION = 1L
    private const val OFFSET_MASK = 0x3fffffffL

    fun isPosition(ref: Long): Boolean = (ref and POSITION) != 0L

    fun encode(cluster: Long, offset: Long): Long =
        POSITION or ((cluster and 0xffffffffL) shl 30) or (offset and OFFSET_MASK) or VERSION

    data class Position(val cluster: Long, val offset: Long) {
        val id: Long get() = encode(cluster, offset)
    }

    /**
     * Old IDs used either 24 or 30 offset bits with the same marker. Decode
     * only when the geometry rules out the other interpretation. The old
     * format also truncated clusters and offsets to 24 bits, so it can only
     * be recovered on volumes whose entire FAT and cluster fit those limits.
     * [clusterLimit] is an exclusive upper bound derived from FAT capacity.
     */
    fun decode(ref: Long, clusterSize: Long, clusterLimit: Long): Position? {
        if (!isPosition(ref) || clusterSize < 32 || clusterLimit <= 2) return null
        fun valid(p: Position) = p.cluster in 2 until clusterLimit &&
            p.offset >= 0 && p.offset < clusterSize && p.offset % 32 == 0L
        val modern = Position((ref ushr 30) and 0xffffffffL, (ref and OFFSET_MASK) and VERSION.inv())
        if ((ref and VERSION) != 0L) return modern.takeIf(::valid)
        val legacy = Position((ref ushr 24) and 0xffffffL, ref and 0xffffffL)
        // A v1 ID has no bits in positions 48..61. Even when the volume
        // is large, a truncated v1 ID may look like a valid v2 ID.
        val couldBeLegacy = (ref and 0x3fff000000000000L) == 0L
        val legacyPlausible = couldBeLegacy && valid(legacy)
        val modernPlausible = valid(modern)
        if (legacyPlausible && modernPlausible) return null
        if (modernPlausible) return modern
        if (legacyPlausible && clusterLimit <= 0x1000000L && clusterSize <= 0x1000000L)
            return legacy
        return null
    }
}
