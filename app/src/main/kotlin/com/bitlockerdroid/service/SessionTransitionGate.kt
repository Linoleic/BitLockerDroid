package com.bitlockerdroid.service

import java.util.concurrent.CountDownLatch
import java.util.concurrent.locks.ReentrantReadWriteLock

/** Coordinates session-producing work with exclusive closure and mode transitions. */
internal class SessionTransitionGate(
    private val lock: ReentrantReadWriteLock = ReentrantReadWriteLock(true)
) {
    private val prepareLock = Any()

    @Volatile
    private var admissionClosed = false

    @Volatile
    private var admissionEpoch = 0L

    // Published by the receiver before its worker is scheduled. An attach scan
    // can wait off the main thread; ordinary admissions must remain nonblocking.
    @Volatile
    private var usbCleanup: CountDownLatch? = null

    @Volatile
    var usbGeneration = 0L
        private set

    // One process-wide detach queue serializes these transitions.
    fun beginUsbCleanup() {
        check(usbCleanup == null)
        usbCleanup = CountDownLatch(1)
        usbGeneration++
    }

    fun endUsbCleanup() {
        val done = checkNotNull(usbCleanup)
        usbCleanup = null
        done.countDown()
    }

    val cleaningUsb get() = usbCleanup != null

    fun awaitUsbCleanup() {
        while (true) (usbCleanup ?: return).await()
    }

    sealed class Admission<out T> {
        data class Accepted<T>(val value: T) : Admission<T>()
        object Rejected : Admission<Nothing>()
    }

    fun <T> admit(block: () -> T): Admission<T> {
        val epoch = admissionEpoch
        if (admissionClosed || usbCleanup != null) return Admission.Rejected
        val read = lock.readLock()
        read.lock()
        try {
            // Check again after locking: a transition may have started while this
            // caller was waiting behind the writer.
            if (admissionClosed || usbCleanup != null || epoch != admissionEpoch) return Admission.Rejected
            return Admission.Accepted(block())
        } finally {
            read.unlock()
        }
    }

    /** A queued automatic unlock belongs only to the connection that requested it. */
    fun admitUsbTask(generation: Long, block: () -> Unit) {
        admit { if (generation == usbGeneration) block() }
    }

    /** On success, admissions stay closed for the rest of this process. */
    fun <T> prepare(block: () -> T): T = exclusively(keepClosed = true, block)

    /** Drains admitted work, excludes new sessions, and reopens on success or failure. */
    fun <T> withAdmissionsPaused(block: () -> T): T = exclusively(keepClosed = false, block)

    private fun <T> exclusively(keepClosed: Boolean, block: () -> T): T = synchronized(prepareLock) {
        check(!admissionClosed) { "A mode transition is already prepared" }
        // Publish closure before waiting for current admissions to drain. New
        // callers can now reject immediately instead of joining the drain.
        admissionClosed = true
        admissionEpoch++
        val write = lock.writeLock()
        write.lock()
        var prepared = false
        try {
            block().also { prepared = keepClosed }
        } finally {
            if (!prepared) admissionClosed = false
            write.unlock()
        }
    }
}

internal object ProcessSessionTransition {
    val gate = SessionTransitionGate()
}
