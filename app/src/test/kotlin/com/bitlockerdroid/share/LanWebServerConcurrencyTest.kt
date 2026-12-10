package com.bitlockerdroid.share

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class LanWebServerConcurrencyTest {

    @Test
    fun ordinaryRequestRunsWhileFourTransfersAreBlocked() {
        val executor = LanWebServer.newWorkerExecutor()
        val transfersStarted = CountDownLatch(4)
        val releaseTransfers = CountDownLatch(1)
        val requestServed = CountDownLatch(1)
        try {
            repeat(4) {
                executor.execute {
                    transfersStarted.countDown()
                    releaseTransfers.await()
                }
            }
            assertTrue("Transfers did not start", transfersStarted.await(5, TimeUnit.SECONDS))

            executor.execute { requestServed.countDown() }

            assertTrue(
                "An ordinary request must run before the existing transfers finish",
                requestServed.await(5, TimeUnit.SECONDS)
            )
        } finally {
            releaseTransfers.countDown()
            executor.shutdownNow()
            assertTrue("Workers did not stop", executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun workerAndQueueLimitsStillRejectExcessRequests() {
        val executor = LanWebServer.newWorkerExecutor()
        val workersStarted = CountDownLatch(32)
        val releaseWorkers = CountDownLatch(1)
        try {
            repeat(32) {
                executor.execute {
                    workersStarted.countDown()
                    releaseWorkers.await()
                }
            }
            assertTrue("Workers did not start", workersStarted.await(5, TimeUnit.SECONDS))

            repeat(64) { executor.execute { } }
            try {
                executor.execute { }
                fail("Requests beyond the 32 workers and 64 queued requests must be rejected")
            } catch (_: RejectedExecutionException) {
                // The accept loop translates this rejection into HTTP 503.
            }
        } finally {
            releaseWorkers.countDown()
            executor.shutdownNow()
            assertTrue("Workers did not stop", executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}
