package com.bitlockerdroid.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock

class SessionTransitionGateTest {
    @Test
    fun queuedUnlockFromBeforeClosureCannotReopenTheDeviceAfterward() {
        val readWaiting = CountDownLatch(1)
        val continueRead = CountDownLatch(1)
        val intercept = AtomicBoolean(true)
        val rw = object : ReentrantReadWriteLock(true) {
            private val observedRead = object : ReadLock(this) {
                override fun lock() {
                    if (intercept.compareAndSet(true, false)) {
                        readWaiting.countDown()
                        check(continueRead.await(5, TimeUnit.SECONDS))
                    }
                    super.lock()
                }
            }
            override fun readLock(): ReadLock = observedRead
        }
        val gate = SessionTransitionGate(rw)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val queued = executor.submit(Callable {
                gate.admit { throw AssertionError("stale unlock must not reopen the device") }
            })
            assertTrue(readWaiting.await(5, TimeUnit.SECONDS))
            gate.withAdmissionsPaused { Unit }
            continueRead.countDown()
            assertTrue(queued.get(5, TimeUnit.SECONDS) is SessionTransitionGate.Admission.Rejected)
            assertTrue(gate.admit { "new manual unlock" } is SessionTransitionGate.Admission.Accepted)
        } finally {
            continueRead.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun temporaryClosureDrainsExistingWorkAndReopensForManualUnlock() {
        val gate = SessionTransitionGate()
        val executor = Executors.newFixedThreadPool(2)
        val admitted = CountDownLatch(1)
        val finishAdmission = CountDownLatch(1)
        val closureStarted = CountDownLatch(1)
        val closureEntered = CountDownLatch(1)
        val finishClosure = CountDownLatch(1)
        try {
            val active = executor.submit(Callable {
                gate.admit {
                    admitted.countDown()
                    check(finishAdmission.await(5, TimeUnit.SECONDS))
                }
            })
            assertTrue(admitted.await(5, TimeUnit.SECONDS))
            val closure = executor.submit(Callable {
                closureStarted.countDown()
                gate.withAdmissionsPaused {
                    closureEntered.countDown()
                    check(finishClosure.await(5, TimeUnit.SECONDS))
                    2
                }
            })
            assertTrue(closureStarted.await(5, TimeUnit.SECONDS))
            assertFalse(closureEntered.await(100, TimeUnit.MILLISECONDS))
            finishAdmission.countDown()
            active.get(5, TimeUnit.SECONDS)
            assertTrue(closureEntered.await(5, TimeUnit.SECONDS))
            assertTrue(gate.admit { "automatic unlock" } is SessionTransitionGate.Admission.Rejected)
            finishClosure.countDown()
            assertEquals(2, closure.get(5, TimeUnit.SECONDS))
            assertEquals("manual unlock", (gate.admit { "manual unlock" } as SessionTransitionGate.Admission.Accepted).value)
            assertEquals(0, gate.withAdmissionsPaused { 0 })
        } finally {
            finishAdmission.countDown()
            finishClosure.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun failedTemporaryClosureRestoresAdmissionAndAllowsRetry() {
        val gate = SessionTransitionGate()
        try {
            gate.withAdmissionsPaused<Unit> { throw IOException("write still active") }
            throw AssertionError("closure should fail")
        } catch (_: IOException) {
            assertTrue(gate.admit { Unit } is SessionTransitionGate.Admission.Accepted)
        }
        gate.withAdmissionsPaused {
            assertTrue(gate.admit { Unit } is SessionTransitionGate.Admission.Rejected)
        }
        assertTrue(gate.admit { Unit } is SessionTransitionGate.Admission.Accepted)
    }

    @Test
    fun temporaryClosureCannotReopenAPreparedModeTransition() {
        val gate = SessionTransitionGate()
        gate.prepare { Unit }
        try {
            gate.withAdmissionsPaused { throw AssertionError("must not run after mode preparation") }
            throw AssertionError("prepared transition should reject closure")
        } catch (_: IllegalStateException) {
            assertTrue(gate.admit { Unit } is SessionTransitionGate.Admission.Rejected)
        }
    }

    @Test
    fun prepareClosesAdmissionImmediatelyAndWaitsForExistingWork() {
        val writeAttempted = CountDownLatch(1)
        val rw = object : ReentrantReadWriteLock(true) {
            private val observedWrite = object : WriteLock(this) {
                override fun lock() {
                    // The gate publishes closure before attempting the write lock.
                    writeAttempted.countDown()
                    super.lock()
                }
            }
            override fun writeLock(): WriteLock = observedWrite
        }
        val gate = SessionTransitionGate(rw)
        val executor = Executors.newFixedThreadPool(2)
        val admissionEntered = CountDownLatch(1)
        val releaseAdmission = CountDownLatch(1)
        val prepareEntered = CountDownLatch(1)
        val releasePrepare = CountDownLatch(1)
        try {
            val activeAdmission = executor.submit(Callable {
                gate.admit {
                    admissionEntered.countDown()
                    check(releaseAdmission.await(5, TimeUnit.SECONDS))
                    "finished"
                }
            })
            assertTrue(admissionEntered.await(5, TimeUnit.SECONDS))

            val preparation = executor.submit(Callable {
                gate.prepare {
                    prepareEntered.countDown()
                    check(releasePrepare.await(5, TimeUnit.SECONDS))
                    "prepared"
                }
            })
            // Wait for closure to be published without racing a blocking read lock.
            assertTrue("transition did not attempt the write lock", writeAttempted.await(5, TimeUnit.SECONDS))
            assertTrue(gate.admit { Unit } is SessionTransitionGate.Admission.Rejected)
            assertFalse("prepare ran before active admission finished", prepareEntered.await(100, TimeUnit.MILLISECONDS))

            releaseAdmission.countDown()
            assertEquals("finished", (activeAdmission.get(5, TimeUnit.SECONDS) as SessionTransitionGate.Admission.Accepted).value)
            assertTrue(prepareEntered.await(5, TimeUnit.SECONDS))
            assertTrue(gate.admit { "during" } is SessionTransitionGate.Admission.Rejected)
            releasePrepare.countDown()
            assertEquals("prepared", preparation.get(5, TimeUnit.SECONDS))
            assertTrue(gate.admit { "after" } is SessionTransitionGate.Admission.Rejected)
        } finally {
            releaseAdmission.countDown()
            releasePrepare.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun failedPreparationRestoresAdmission() {
        val gate = SessionTransitionGate()
        try {
            gate.prepare { throw IOException("flush failed") }
            throw AssertionError("preparation should fail")
        } catch (expected: IOException) {
            assertEquals("flush failed", expected.message)
        }

        val admission = gate.admit { 42 }
        assertTrue(admission is SessionTransitionGate.Admission.Accepted)
        assertEquals(42, (admission as SessionTransitionGate.Admission.Accepted).value)
    }

    @Test
    fun admissionExceptionReleasesReadLock() {
        val gate = SessionTransitionGate()
        try {
            gate.admit<Int> { throw IllegalArgumentException("unlock failed") }
            throw AssertionError("admission should fail")
        } catch (expected: IllegalArgumentException) {
            assertEquals("unlock failed", expected.message)
        }

        assertEquals("prepared", gate.prepare { "prepared" })
        assertTrue(gate.admit { Unit } is SessionTransitionGate.Admission.Rejected)
    }
}
