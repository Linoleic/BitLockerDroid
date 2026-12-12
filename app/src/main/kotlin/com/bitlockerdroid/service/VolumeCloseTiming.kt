package com.bitlockerdroid.service

/** One diagnostic per operation. Stage names are fixed, never paths or exception messages. */
internal class VolumeCloseTiming(
    private val nanoTime: () -> Long = System::nanoTime,
    private val emit: (String) -> Unit
) {
    private val stages = StringBuilder()

    fun stage(name: String, action: () -> Unit) {
        val start = nanoTime()
        var succeeded = false
        try {
            action()
            succeeded = true
        } finally {
            val ms = (nanoTime() - start) / 1_000_000
            stages.append(" ").append(name).append("_ms=").append(ms)
            if (!succeeded) stages.append("(failed)")
        }
    }

    fun record(action: (VolumeCloseTiming) -> Unit) {
        val start = nanoTime()
        var completed = false
        try {
            action(this)
            completed = true
        } finally {
            val ms = (nanoTime() - start) / 1_000_000
            // A logging failure must never mask a flush error or cause a retry after close.
            runCatching { emit("total_ms=$ms completed=$completed$stages") }
        }
    }
}
