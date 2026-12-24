package com.bitlockerdroid.usb

/** Pure slot selection. The caller holds the session and transport locks while probing. */
internal object UsbLunPolicy {
    /** An unavailable slot is not an ejected slot and may receive media later. */
    fun allSlotsStopped(maxLun: Int, stopped: Set<Int>): Boolean =
        maxLun in 0..15 && (0..maxLun).all { it in stopped }

    fun refreshTargets(
        maxLun: Int,
        cached: Set<Int>,
        ejected: Set<Int>,
        busy: Boolean,
        healthy: Boolean,
    ): List<Int> {
        if (maxLun !in 1..15 || busy || !healthy) return emptyList()
        return (0..maxLun).filter { it !in cached && it !in ejected }
    }

    fun handoffTargets(ready: Set<Int>, ejected: Set<Int>): List<Int> =
        (ready - ejected).sorted()
}
