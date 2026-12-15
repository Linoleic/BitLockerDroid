package com.bitlockerdroid.usb

/**
 * Serializes non-Root USB permission requests across multiple attached Mass Storage devices
 * so simultaneous dock/hub insertions never overwrite each other's system prompt.
 */
internal class UsbPermissionQueue(
    private val inFlightTimeoutMs: Long = 30_000L,
    private val clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private var inFlightDeviceId: Int? = null
    private var inFlightSinceMs: Long = 0L
    private val pendingDeviceIds = LinkedHashSet<Int>()

    @Synchronized
    fun enqueueAndPoll(candidateDeviceIds: Collection<Int>): Int? {
        val candidateSet = candidateDeviceIds.toSet()
        pendingDeviceIds.retainAll(candidateSet)
        pendingDeviceIds.addAll(candidateDeviceIds.sorted())

        val activeId = inFlightDeviceId
        if (activeId != null && activeId in candidateSet && (clockMs() - inFlightSinceMs) < inFlightTimeoutMs) {
            return null
        }

        inFlightDeviceId = null
        val nextId = pendingDeviceIds.firstOrNull() ?: return null
        pendingDeviceIds.remove(nextId)
        inFlightDeviceId = nextId
        inFlightSinceMs = clockMs()
        return nextId
    }

    @Synchronized
    fun requestExplicit(ungrantedIds: Collection<Int>, deniedIds: Set<Int>): Pair<Int?, Boolean> {
        val ids = ungrantedIds.distinct().sorted()
        if (ids.isEmpty()) {
            inFlightDeviceId = null
            pendingDeviceIds.clear()
            return null to false
        }

        val undenied = ids.filter { it !in deniedIds }
        val (nextId, liftedDenial, remaining) = if (undenied.isNotEmpty()) {
            Triple(undenied.first(), false, undenied.drop(1))
        } else {
            Triple(ids.first(), true, ids.drop(1))
        }

        pendingDeviceIds.clear()
        pendingDeviceIds.addAll(remaining)
        inFlightDeviceId = nextId
        inFlightSinceMs = clockMs()
        return nextId to liftedDenial
    }

    @Synchronized
    fun onResult(deviceId: Int?, nextEligibleIds: Collection<Int>, dispatchNext: Boolean): Int? {
        if (deviceId == null || inFlightDeviceId == deviceId) {
            inFlightDeviceId = null
        }
        if (deviceId != null) {
            pendingDeviceIds.remove(deviceId)
        }
        val eligibleSet = nextEligibleIds.toSet()
        pendingDeviceIds.retainAll(eligibleSet)

        if (!dispatchNext) {
            return null
        }

        pendingDeviceIds.addAll(nextEligibleIds.sorted())
        if (inFlightDeviceId != null) {
            return null
        }

        val nextId = pendingDeviceIds.firstOrNull() ?: return null
        pendingDeviceIds.remove(nextId)
        inFlightDeviceId = nextId
        inFlightSinceMs = clockMs()
        return nextId
    }

    @Synchronized
    fun onDeviceDetached(deviceId: Int) {
        pendingDeviceIds.remove(deviceId)
        if (inFlightDeviceId == deviceId) {
            inFlightDeviceId = null
        }
    }

    @Synchronized
    fun retainAttached(attachedIds: Set<Int>) {
        pendingDeviceIds.retainAll(attachedIds)
        val activeId = inFlightDeviceId
        if (activeId != null && activeId !in attachedIds) {
            inFlightDeviceId = null
        }
    }

    @Synchronized
    fun clearInFlight() {
        inFlightDeviceId = null
    }
}
