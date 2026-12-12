package com.bitlockerdroid.service

import org.junit.Assert.*
import org.junit.Test

class RootScanRecoveryTest {
    private val state = RootScanRecovery()
    private val a = setOf("A")
    private val epoch = state.generation()
    private fun failed() = checkNotNull(state.finish(epoch, true, a))

    @Test fun lateFailureAfterDetachCannotRestoreWarningOrRetry() {
        val old = failed()
        state.invalidate()
        assertNull(state.finish(epoch, true, a))
        assertFalse(state.incomplete.value)
        assertFalse(state.consume(old, a))
    }

    @Test fun reconnectEvenWithReusedIdsNeedsItsOwnTimer() {
        val old = failed()
        state.invalidate()
        val fresh = checkNotNull(state.finish(state.generation(), true, a))
        assertFalse(state.consume(old, a))
        assertTrue(state.consume(fresh, a))
        assertFalse(state.consume(fresh, a))
    }

    @Test fun missedBroadcastStillRejectsRemovedReplacedOrAdditionalDrives() {
        for (changed in listOf(emptySet(), setOf("B"), setOf("A", "B"))) {
            val tracker = RootScanRecovery()
            val ticket = checkNotNull(tracker.finish(tracker.generation(), true, a))
            assertFalse(tracker.consume(ticket, changed))
            assertFalse(tracker.incomplete.value)
        }
    }

    @Test fun foregroundRefreshReplacesTimerAndBackgroundSuccessClearsIt() {
        val first = failed()
        val second = failed()
        assertFalse(state.consume(first, a))
        state.finish(epoch, false, null)
        assertFalse(state.consume(second, a))
        assertFalse(state.incomplete.value)
    }

    @Test fun backgroundOrAdbFailureCannotArmRetryOrDisplaceUiTimer() {
        assertNull(state.finish(epoch, true, null))
        assertNull(state.finish(epoch, true, emptySet()))
        val ui = failed()
        assertNull(state.finish(epoch, true, null))
        assertTrue(state.consume(ui, a))
    }
}
