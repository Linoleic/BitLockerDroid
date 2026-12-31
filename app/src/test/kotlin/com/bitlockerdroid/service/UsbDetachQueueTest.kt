package com.bitlockerdroid.service

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class UsbDetachQueueTest {
    private val gate = SessionTransitionGate()
    private val jobs = ArrayDeque<Runnable>()
    private val released = mutableListOf<Int>()
    private val cleanups = mutableListOf<Boolean>()
    private val errors = mutableListOf<Throwable>()
    private fun queue(
        executor: Executor = Executor { jobs.add(it) },
        release: (Int) -> Unit = { released.add(it) },
        reconcile: (Boolean) -> Unit = { cleanups.add(it) }
    ) = UsbDetachQueue(gate, executor, { it }, release, reconcile, { errors.add(it) })

    @Test fun twoReceiversAndPartitionBurstsRunOneFullCleanup() {
        val q = queue()
        repeat(2) { q.report(setOf(2), 1) }
        repeat(2) { q.report(emptySet(), 2) }
        repeat(15) { q.report(emptySet(), null) }
        assertEquals(1, jobs.size)
        jobs.removeFirst().run()
        repeat(5) { q.report(emptySet(), null) }
        q.report(emptySet(), 1)
        assertTrue(jobs.isEmpty())
        assertEquals(listOf(1, 2), released)
        assertEquals(listOf(true), cleanups)
        assertFalse(gate.cleaningUsb)
    }

    @Test fun mediaFirstStillReleasesEachLateDeviceOnce() {
        val q = queue()
        q.report(emptySet(), null)
        jobs.removeFirst().run()
        repeat(2) { q.report(emptySet(), 1); q.report(emptySet(), 2) }
        jobs.removeFirst().run()
        assertEquals(listOf(1, 2), released)
        assertEquals(listOf(true), cleanups)
        assertTrue(jobs.isEmpty())
    }

    @Test fun partialDetachDoesNotClearOtherDiskAndReusedIdCanDetachAgain() {
        val q = queue()
        q.report(setOf(2), 1)
        jobs.removeFirst().run()
        q.report(setOf(2), 1)
        q.report(setOf(2), null)
        assertTrue(jobs.isEmpty())
        q.connected(setOf(1, 2))
        q.report(setOf(2), 1)
        jobs.removeFirst().run()
        assertEquals(listOf(false, false), cleanups)
        assertEquals(listOf(1, 1), released)
    }

    @Test fun staleOrMissingInventoryNeverClosesLiveSessions() {
        val q = queue()
        q.report(null, null)
        q.report(null, 1)
        q.report(setOf(1), 1)
        q.report(setOf(1), null)
        assertTrue(jobs.isEmpty())
        assertEquals(0L, gate.usbGeneration)
    }

    @Test fun reconnectCannotOvertakeDelayedCleanupOrReuseOldUnlockTask() {
        val q = queue()
        val previous = gate.usbGeneration
        q.report(emptySet(), 1)
        q.connected(setOf(1))
        assertEquals(SessionTransitionGate.Admission.Rejected, gate.admit { fail() })
        jobs.removeFirst().run()
        gate.admitUsbTask(previous) { fail("old task used a new session") }
        var mounted = false
        gate.admitUsbTask(gate.usbGeneration) { mounted = true }
        assertTrue(mounted)
        q.report(setOf(1), 1)
        assertTrue(jobs.isEmpty())
        q.report(emptySet(), 1)
        jobs.removeFirst().run()
        assertEquals(listOf(true, true), cleanups)
    }

    @Test fun runningCleanupDrainsOldWorkAndHoldsReconnectUntilLastDeviceIsReleased() {
        val pool = Executors.newFixedThreadPool(3)
        val old = CountDownLatch(1)
        val endOld = CountDownLatch(1)
        val cleaning = CountDownLatch(1)
        val finish = CountDownLatch(1)
        try {
            val prior = pool.submit {
                gate.admit {
                    old.countDown()
                    check(endOld.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(old.await(5, TimeUnit.SECONDS))
            val q = queue(pool, reconcile = {
                cleaning.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                cleanups.add(it)
            })
            q.report(emptySet(), 1)
            assertEquals(1L, cleaning.count)
            endOld.countDown()
            prior.get(5, TimeUnit.SECONDS)
            assertTrue(cleaning.await(5, TimeUnit.SECONDS))
            repeat(10) { q.report(emptySet(), null) }
            q.report(emptySet(), 2)
            q.connected(setOf(1, 2))
            val scan = pool.submit(Callable {
                gate.awaitUsbCleanup()
                gate.admit { released.toList() }
            })
            assertFalse(scan.isDone)
            finish.countDown()
            assertEquals(SessionTransitionGate.Admission.Accepted(listOf(1, 2)), scan.get(5, TimeUnit.SECONDS))
            assertEquals(listOf(true), cleanups)
            assertTrue(errors.isEmpty())
        } finally {
            endOld.countDown()
            finish.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun failedDeviceDoesNotStrandGateOrSuppressRetry() {
        var first = true
        val q = queue(release = {
            if (it == 1 && first) {
                first = false
                error("failed close")
            }
            released.add(it)
        })
        q.report(emptySet(), 1)
        q.report(emptySet(), 2)
        jobs.removeFirst().run()
        assertEquals(1, errors.size)
        assertEquals(listOf(2), released)
        assertEquals(listOf(true), cleanups)
        assertFalse(gate.cleaningUsb)
        q.report(emptySet(), null)
        jobs.removeFirst().run()
        assertEquals(listOf(true), cleanups)
        assertEquals(listOf(2, 1), released)
    }

    @Test fun failedInventoryRetriesWithoutReleasingDeviceTwice() {
        var attempts = 0
        val q = queue(reconcile = {
            if (++attempts == 1) error("incomplete inventory")
            cleanups.add(it)
        })
        repeat(2) {
            q.report(setOf(2), 1)
            jobs.removeFirst().run()
        }
        assertEquals(listOf(1), released)
        assertEquals(listOf(false), cleanups)
        q.report(setOf(2), 1)
        assertTrue(jobs.isEmpty())
    }

    @Test fun reconnectCancelsRetryOfReusedDevice() {
        val q = queue(release = { error("failed") })
        q.report(emptySet(), 1)
        jobs.removeFirst().run()
        q.connected(setOf(1))
        q.report(setOf(1), null)
        assertTrue(jobs.isEmpty())
        assertEquals(1, errors.size)
    }

    @Test fun disconnectAgainDuringCleanupStaysBehindTheSameBarrier() {
        lateinit var q: UsbDetachQueue<Int>
        q = queue(reconcile = {
            cleanups.add(it)
            if (!it) {
                q.report(emptySet(), 2)
                q.report(emptySet(), null)
                assertTrue(gate.cleaningUsb)
            }
        })
        q.report(setOf(2), 1)
        jobs.removeFirst().run()
        assertTrue(jobs.isEmpty())
        assertEquals(listOf(false, true), cleanups)
        assertEquals(listOf(1, 2), released)
        assertFalse(gate.cleaningUsb)
    }

    @Test fun rejectedDispatchAndFailedReconcileAllowRetry() {
        var reject = true
        val q = queue(Executor {
            if (reject) throw java.util.concurrent.RejectedExecutionException()
            jobs.add(it)
        }, reconcile = { error("inventory failed") })
        q.report(emptySet(), null)
        assertFalse(gate.cleaningUsb)
        reject = false
        q.report(emptySet(), null)
        jobs.removeFirst().run()
        assertFalse(gate.cleaningUsb)
        assertEquals(2, errors.size)
        assertTrue(gate.admit { Unit } is SessionTransitionGate.Admission.Accepted)
    }
}
