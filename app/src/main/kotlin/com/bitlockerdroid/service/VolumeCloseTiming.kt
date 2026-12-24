package com.bitlockerdroid.service

/** One diagnostic per operation. Stage names are fixed, never paths or exception messages. */
internal class VolumeCloseTiming(
    private val nanoTime: () -> Long = System::nanoTime,
    private val emit: (String) -> Unit
) {
    private val stages = StringBuilder()
    private var slowestName: String? = null
    private var slowestNs = -1L
    private var failedStages = 0
    private var firstFailure: String? = null

    // Never include exception messages, paths, device identifiers or arbitrary class names.
    private fun failureKind(error: Throwable): String = when (error) {
        is java.io.IOException -> "io"
        is SecurityException -> "security"
        is Error -> "error"
        is RuntimeException -> "runtime"
        else -> "other"
    }

    fun stage(name: String, action: () -> Unit) {
        val start = nanoTime()
        var failed = false
        try {
            action()
        } catch (error: Throwable) {
            failed = true
            failedStages++
            if (firstFailure == null) firstFailure = "$name:${failureKind(error)}"
            throw error
        } finally {
            val elapsed = nanoTime() - start
            val ms = elapsed / 1_000_000
            if (elapsed > slowestNs) {
                slowestNs = elapsed
                slowestName = name
            }
            stages.append(" ").append(name).append("_ms=").append(ms)
            if (failed) stages.append("(failed)")
        }
    }

    fun record(action: (VolumeCloseTiming) -> Unit) {
        val start = nanoTime()
        var completed = false
        var operationFailure: String? = null
        try {
            action(this)
            completed = true
        } catch (error: Throwable) {
            operationFailure = failureKind(error)
            throw error
        } finally {
            val ms = (nanoTime() - start) / 1_000_000
            val detail = buildString {
                slowestName?.let { append(" slowest=").append(it).append(" slowest_ms=").append(slowestNs / 1_000_000) }
                if (failedStages > 0) append(" failed_stages=").append(failedStages).append(" first_failure=").append(firstFailure)
                operationFailure?.let { append(" operation_failure=").append(it) }
            }
            // A logging failure must never mask a flush error or cause a retry after close.
            runCatching { emit("total_ms=$ms completed=$completed$stages$detail") }
        }
    }
}
