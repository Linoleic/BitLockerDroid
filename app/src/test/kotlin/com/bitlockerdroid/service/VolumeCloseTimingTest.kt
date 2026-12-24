package com.bitlockerdroid.service

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class VolumeCloseTimingTest {
    @Test fun separatesSlowSyncFromSessionRelease() {
        val logs = mutableListOf<String>()
        var now = 0L
        VolumeCloseTiming({ now }) { logs.add(it) }.record { timing ->
            timing.stage("filesystem_sync") { now += 1_000_000 }
            timing.stage("device_sync") { now += 10_000_000_000 }
            timing.stage("writer_close") { now += 2_000_000 }
            timing.stage("final_device_sync") { now += 10_000_000_000 }
            timing.stage("native_close") { now += 3_000_000 }
        }
        assertEquals("total_ms=20006 completed=true filesystem_sync_ms=1 device_sync_ms=10000 " +
            "writer_close_ms=2 final_device_sync_ms=10000 native_close_ms=3 " +
            "slowest=device_sync slowest_ms=10000", logs.single())
    }

    @Test fun failedPreflightKeepsOriginalCausePrivateAndStopsBeforeClose() {
        val logs = mutableListOf<String>()
        val failure = IOException("sensitive volume data")
        var now = 0L
        val actual = assertThrows(IOException::class.java) {
            VolumeCloseTiming({ now }) { logs.add(it) }.record { timing ->
                timing.stage("device_sync") {
                    now += 12_000_000
                    throw failure
                }
                fail("must not continue on failed sync")
            }
        }
        assertSame(failure, actual)
        assertEquals("total_ms=12 completed=false device_sync_ms=12(failed) " +
            "slowest=device_sync slowest_ms=12 failed_stages=1 first_failure=device_sync:io operation_failure=io", logs.single())
    }

    @Test fun bestEffortCleanupRecordsCaughtFailureAndContinues() {
        val logs = mutableListOf<String>()
        VolumeCloseTiming({ 0L }) { logs.add(it) }.record { timing ->
            runCatching { timing.stage("writer_close") { throw IOException() } }
            timing.stage("native_close") {}
        }
        assertEquals("total_ms=0 completed=true writer_close_ms=0(failed) native_close_ms=0 " +
            "slowest=writer_close slowest_ms=0 failed_stages=1 first_failure=writer_close:io", logs.single())
    }

    @Test fun recordsRepeatedStagesAndUnstagedFailureWithoutMessages() {
        val logs = mutableListOf<String>()
        var now = 0L
        assertThrows(IllegalStateException::class.java) {
            VolumeCloseTiming({ now }) { logs.add(it) }.record { timing ->
                runCatching { timing.stage("device_sync") { now += 1_000_000; throw IOException("secret") } }
                timing.stage("device_sync") { now += 2_000_000 }
                throw IllegalStateException("private")
            }
        }
        assertEquals("total_ms=3 completed=false device_sync_ms=1(failed) device_sync_ms=2 " +
            "slowest=device_sync slowest_ms=2 failed_stages=1 first_failure=device_sync:io operation_failure=runtime", logs.single())
    }

    @Test fun loggingCannotChangeTheOutcome() {
        val failure = IOException()
        VolumeCloseTiming { error("logging unavailable") }.record {}
        assertSame(failure, assertThrows(IOException::class.java) {
            VolumeCloseTiming { error("logging unavailable") }.record { throw failure }
        })
    }
}
