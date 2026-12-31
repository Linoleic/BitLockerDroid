package com.bitlockerdroid.service

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One instance belongs to one decrypted session, so paths never alias across volumes. */
class VolumeWriteState {
    class Ticket internal constructor(val path: String)
    data class Snapshot(val activeCount: Int = 0, val syncingCount: Int = 0, val failure: String? = null)

    private val monitor = Object()
    private val paths = ReentrantReadWriteLock(true)
    private val active = mutableMapOf<String, Ticket>()
    private val failures = mutableMapOf<String, Throwable>()
    private var paused = false
    private var mutations = 0

    /** Covers metadata changes and the gap between obtaining a writer and handing off a pipe. */
    internal fun <T> withMutation(block: () -> T): T = mutate(false, block)

    /** Resolve names, check tickets and update the namespace in one exclusive section.
     * Descriptor I/O and finish() never need the path lock. */
    internal fun <T> withPathMutation(block: () -> T): T = mutate(true, block)

    private fun <T> mutate(exclusive: Boolean, block: () -> T): T {
        synchronized(monitor) {
            if (paused) throw IOException("Volume is closing; new writes are blocked")
            mutations++
        }
        try {
            val pathLock = if (exclusive) paths.writeLock() else paths.readLock()
            return pathLock.withLock(block)
        } finally {
            synchronized(monitor) {
                mutations--
                monitor.notifyAll()
            }
        }
    }

    /** Serialized by the session transition gate. A manual unmount keeps the session open. */
    internal fun withWritesDrained(timeoutMs: Long = 8000, block: () -> Unit) {
        try {
            pauseAndDrain(timeoutMs)
            block()
        } finally {
            resume()
        }
    }
    private val syncing = mutableSetOf<Ticket>()
    private val mutableState = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = mutableState.asStateFlow()

    private fun publish() {
        mutableState.value = Snapshot(active.size, syncing.size, failures.values.firstOrNull()?.let {
            it.message ?: it.javaClass.simpleName
        })
    }

    private fun writing(path: String) = active.keys.any { it.equals(path, ignoreCase = true) }

    internal fun checkPathsIdle(vararg paths: String) = synchronized(monitor) {
        for (path in paths) {
            val base = path.trimEnd('/')
            if (active.keys.any { it.equals(base, true) || it.startsWith("$base/", true) }) {
                throw IOException("A file transfer is still running under $path")
            }
        }
    }

    fun begin(path: String, timeoutMs: Long = 3000): Ticket = paths.readLock().withLock {
        synchronized(monitor) {
            await(timeoutMs) { !writing(path) || paused }
            if (paused) throw IOException("Volume is being ejected; new writes are blocked")
            Ticket(path).also { active[path] = it; publish() }
        }
    }

    fun syncing(ticket: Ticket) = synchronized(monitor) {
        if (active[ticket.path] === ticket) { syncing.add(ticket); publish() }
    }

    fun finish(ticket: Ticket, failure: Throwable? = null) = synchronized(monitor) {
        if (active[ticket.path] !== ticket) return@synchronized
        if (failure == null) failures.remove(ticket.path) else failures[ticket.path] = failure
        active.remove(ticket.path)
        syncing.remove(ticket)
        publish()
        monitor.notifyAll()
    }

    fun awaitPath(path: String, timeoutMs: Long = 3000) = synchronized(monitor) {
        await(timeoutMs) { !writing(path) }
    }

    /** On failure the caller must resume admissions; active tickets are never discarded. */
    fun pauseAndDrain(timeoutMs: Long = 8000) = synchronized(monitor) {
        paused = true
        monitor.notifyAll()
        await(timeoutMs) { active.isEmpty() && mutations == 0 }
        if (failures.isNotEmpty()) {
            val (path, cause) = failures.entries.first()
            // Report failed transfers before ejecting. An explicit retry may flush and close
            // the volume after the user has been told that a file transfer was incomplete.
            failures.clear()
            publish()
            throw IOException("A file transfer failed ($path); check the file before retrying eject", cause)
        }
    }

    fun resume() = synchronized(monitor) {
        paused = false
        monitor.notifyAll()
    }

    private fun await(timeoutMs: Long, ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!ready()) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw IOException("File transfer is still running; wait for it to finish and try again")
            try {
                TimeUnit.NANOSECONDS.timedWait(monitor, remaining)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while waiting for file transfer", e)
            }
        }
    }
}
