package com.bitlockerdroid.service

/** Display snapshots never start filesystem scans or wait for a scan already running. */
internal class VolumeSpaceCache(private val now: () -> Long = System::nanoTime) {
    private var pending = false
    private var lastAttempt: Long? = null
    private var generation = 0L
    private var cached: Pair<Long, Long>? = null

    @Synchronized fun peek(): Pair<Long, Long>? = cached

    @Synchronized fun invalidate() {
        generation++
        lastAttempt = null
        cached = null
    }

    /** Coalesce repeated DocumentsUI requests, including retries on unreadable media. */
    fun refresh(
        executor: java.util.concurrent.Executor,
        load: () -> Pair<Long, Long>?,
        changed: () -> Unit
    ) {
        val before = synchronized(this) {
            if (pending || lastAttempt?.let { now() - it < 30_000_000_000L } == true) return
            pending = true
            generation
        }
        executor.execute {
            val previous = peek()
            try {
                if (synchronized(this) { generation == before }) query(load)
            } finally {
                val notify = synchronized(this) {
                    pending = false
                    if (generation == before) lastAttempt = now()
                    generation == before && cached != previous
                }
                if (notify) changed()
            }
        }
    }

    fun query(load: () -> Pair<Long, Long>?): Pair<Long, Long>? {
        val before = synchronized(this) { generation }
        val result = load()?.takeIf { it.first > 0 && it.second in 0..it.first }
        synchronized(this) {
            // A mutation racing a slow query must not republish stale free space.
            if (generation == before) cached = result
        }
        return result
    }
}
