package com.bitlockerdroid.service

import java.util.concurrent.Executor

/** Both USB and per-partition media receivers report the same physical removal.
 * Keep the gate reserved from the first report through the last pending batch. */
internal class UsbDetachQueue<T>(
    private val gate: SessionTransitionGate,
    private val executor: Executor,
    private val idOf: (T) -> Int,
    private val releaseDevice: (T) -> Unit,
    private val reconcile: (allGone: Boolean) -> Unit,
    private val failed: (Throwable) -> Unit
) {
    private val removed = mutableSetOf<Int>()
    private val pending = mutableListOf<T>()
    private var emptyHandled = false
    private enum class Cleanup { MISSING, ALL }
    private var pendingCleanup: Cleanup? = null

    @Synchronized
    fun connected(ids: Set<Int>) {
        if (ids.isEmpty()) return
        emptyHandled = false
        removed.removeAll(ids)
    }

    @Synchronized
    fun report(remaining: Set<Int>?, device: T?) {
        if (remaining == null) return
        val id = device?.let(idOf)
        connected(remaining)
        if (id != null && id in remaining) return
        val fresh = id != null && removed.add(id)
        if (fresh) pending.add(checkNotNull(device))
        if (remaining.isEmpty() && !emptyHandled) {
            emptyHandled = true
            pendingCleanup = Cleanup.ALL
        } else if (fresh && remaining.isNotEmpty()) {
            if (pendingCleanup == null) pendingCleanup = Cleanup.MISSING
        } else if (!fresh) return

        if (gate.cleaningUsb) return
        gate.beginUsbCleanup()
        try {
            executor.execute {
                try {
                    drain()
                } catch (error: Throwable) {
                    // Even an unexpected native/linkage failure must release waiting scans.
                    synchronized(this) { finish(false) }
                    throw error
                }
            }
        } catch (e: RuntimeException) {
            finish(false)
            failed(e)
        }
    }

    private fun finish(success: Boolean) {
        if (!success) {
            pending.clear()
            pendingCleanup = null
            removed.clear()
            emptyHandled = false
        }
        gate.endUsbCleanup()
    }

    private fun drain() {
        var success = true
        fun attempt(block: () -> Unit) {
            try {
                block()
            } catch (e: Exception) {
                success = false
                failed(e)
            }
        }
        while (true) {
            val devices: List<T>
            val cleanup: Cleanup?
            synchronized(this) {
                if (pendingCleanup == null && pending.isEmpty()) return finish(success)
                devices = pending.toList()
                pending.clear()
                cleanup = pendingCleanup
                pendingCleanup = null
            }
            attempt {
                gate.withAdmissionsPaused {
                    for (device in devices) attempt { releaseDevice(device) }
                    if (cleanup != null) reconcile(cleanup == Cleanup.ALL)
                }
            }
        }
    }
}
