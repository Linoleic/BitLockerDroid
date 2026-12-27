package com.bitlockerdroid.provider

import android.app.ActivityManager
import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

internal object UsbNtfsWriteBatch {
    const val DEFAULT = 512 * 1024
    private const val MIB = 1024 * 1024
    private val inUse = AtomicBoolean()

    fun capacity(context: Context): Int {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return DEFAULT
        val memory = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memory)
        val runtime = Runtime.getRuntime()
        return select(
            manager.isLowRamDevice || memory.lowMemory,
            runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory()),
            memory.availMem - memory.threshold
        )
    }

    // Two SAF buffers plus JNI, encryption and USB worker storage can overlap.
    // Leave headroom for short-write copies and unrelated application work.
    fun select(lowMemory: Boolean, heapFree: Long, systemHeadroom: Long): Int = when {
        lowMemory -> DEFAULT
        heapFree >= 32 * MIB && systemHeadroom >= 64 * MIB -> 4 * MIB
        heapFree >= 16 * MIB && systemHeadroom >= 32 * MIB -> 2 * MIB
        else -> DEFAULT
    }

    // One large transfer across all volumes. Never queue a second writer behind it.
    fun <T> withCapacity(choose: () -> Int, transfer: (Int) -> T): T {
        if (!inUse.compareAndSet(false, true)) return transfer(DEFAULT)
        try {
            return transfer(choose())
        } finally {
            inUse.set(false)
        }
    }
}
