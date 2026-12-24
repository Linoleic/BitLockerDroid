package com.bitlockerdroid.usb

/** Pure slot selection. The caller holds the session and transport locks while probing. */
internal object UsbLunPolicy {
    /** Initialization probes are read-only. A failed BOT exchange requires reset recovery
     * before another slot may use the shared connection. A normal not-ready response does not. */
    fun <T> discoverReadySlots(
        maxLun: Int,
        healthy: () -> Boolean,
        recover: () -> Boolean,
        initialize: (Int) -> T,
        onFailure: (Int, Exception) -> Unit,
        stopped: Set<Int> = emptySet(),
    ): Map<Int, T> {
        val ready = linkedMapOf<Int, T>()
        for (lun in 0..maxLun) {
            if (lun in stopped) continue
            if (!healthy()) break
            try {
                val slot = initialize(lun)
                if (!healthy()) throw java.io.IOException("BOT channel failed during LUN initialization")
                ready[lun] = slot
            } catch (e: Exception) {
                onFailure(lun, e)
                if (!healthy() && (!recover() || !healthy())) return emptyMap()
            }
        }
        // Never publish slots backed by a failed shared channel.
        return if (healthy()) ready else emptyMap()
    }

    /** Reset is allowed only after all device sessions have drained. */
    fun canRecover(busy: Boolean, healthy: Boolean): Boolean = !busy && !healthy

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
