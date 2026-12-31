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
    private val retryDevices = mutableMapOf<Int, T>()
    private var retryMissing = false
    private var emptyHandled = false
    private enum class Cleanup { MISSING, ALL }
    private var pendingCleanup: Cleanup? = null

    @Synchronized
    fun connected(ids: Set<Int>) {
        if (ids.isEmpty()) return
        emptyHandled = false
        removed.removeAll(ids)
        retryDevices.keys.removeAll(ids)
    }

    @Synchronized
    fun report(remaining: Set<Int>?, device: T?) {
        if (remaining == null) return
        val id = device?.let(idOf)
        connected(remaining)
        if (id != null && id in remaining) return
        pending.addAll(retryDevices.values)
        retryDevices.clear()
        val fresh = id != null && removed.add(id)
        if (fresh) pending.add(checkNotNull(device))
        if (remaining.isEmpty() && !emptyHandled) {
            emptyHandled = true
            pendingCleanup = Cleanup.ALL
        } else if ((fresh || retryMissing) && remaining.isNotEmpty()) {
            if (pendingCleanup == null) pendingCleanup = Cleanup.MISSING
        } else if (pending.isEmpty() && pendingCleanup == null) return
        retryMissing = false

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
            retryDevices.clear()
            retryMissing = false
            removed.clear()
            emptyHandled = false
        }
        gate.endUsbCleanup()
    }

    private fun drain() {
        while (true) {
            val devices: List<T>
            val cleanup: Cleanup?
            synchronized(this) {
                if (pendingCleanup == null && pending.isEmpty()) return finish(true)
                devices = pending.toList()
                pending.clear()
                cleanup = pendingCleanup
                pendingCleanup = null
            }
            val outstanding = devices.toMutableList()
            try {
                gate.withAdmissionsPaused {
                    for (device in devices) {
                        try {
                            releaseDevice(device)
                            outstanding.remove(device)
                        } catch (e: Exception) {
                            failed(e)
                        }
                    }
                    if (cleanup != null) reconcile(cleanup == Cleanup.ALL)
                }
            } catch (e: Exception) {
                synchronized(this) {
                    when (cleanup) {
                        Cleanup.ALL -> emptyHandled = false
                        Cleanup.MISSING -> retryMissing = true
                        null -> Unit
                    }
                }
                failed(e)
            }
            synchronized(this) {
                for (device in outstanding) {
                    val id = idOf(device)
                    // A fresh attachment can reuse a device ID during this batch.
                    if (id in removed && pending.none { idOf(it) == id }) retryDevices[id] = device
                }
            }
        }
    }
}
