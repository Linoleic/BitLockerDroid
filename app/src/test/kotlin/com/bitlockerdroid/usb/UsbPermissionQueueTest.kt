package com.bitlockerdroid.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbPermissionQueueTest {
    @Test
    fun simultaneousDrivesArePromptedOneAtATimeInSortedOrder() {
        var now = 1000L
        val queue = UsbPermissionQueue(inFlightTimeoutMs = 30_000L, clockMs = { now })

        // First scan finds two ungranted drives on a dock: only the lowest ID is prompted.
        assertEquals(10, queue.enqueueAndPoll(listOf(20, 10)))
        // Second scan while first dialog is still open must not clobber it.
        now += 500L
        assertNull(queue.enqueueAndPoll(listOf(20, 10)))

        // Granting 10 clears in-flight; next scan prompts 20.
        assertNull(queue.onResult(10, emptyList(), dispatchNext = false))
        assertEquals(20, queue.enqueueAndPoll(listOf(20)))
    }

    @Test
    fun denialAdvancesImmediatelyToNextEligibleDrive() {
        val queue = UsbPermissionQueue(inFlightTimeoutMs = 30_000L, clockMs = { 1000L })

        assertEquals(10, queue.enqueueAndPoll(listOf(10, 20)))
        assertEquals(20, queue.onResult(10, listOf(20), dispatchNext = true))
        assertNull(queue.onResult(20, emptyList(), dispatchNext = true))
    }

    @Test
    fun timeoutUnlocksQueueWhenDialogIsDismissedWithoutResult() {
        var now = 1000L
        val queue = UsbPermissionQueue(inFlightTimeoutMs = 30_000L, clockMs = { now })

        assertEquals(10, queue.enqueueAndPoll(listOf(10, 20)))
        now += 29_999L
        assertNull(queue.enqueueAndPoll(listOf(10, 20)))

        now += 1L
        assertEquals(20, queue.enqueueAndPoll(listOf(10, 20)))
    }

    @Test
    fun detachOfInFlightDeviceClearsInFlightAndAllowsNextDevice() {
        val queue = UsbPermissionQueue(inFlightTimeoutMs = 30_000L, clockMs = { 1000L })

        assertEquals(10, queue.enqueueAndPoll(listOf(10, 20)))
        queue.onDeviceDetached(10)
        assertEquals(20, queue.enqueueAndPoll(listOf(20)))
    }

    @Test
    fun requestExplicitPrefersUndeniedDrivesAndLiftsDenialOnlyAsFallback() {
        val queue = UsbPermissionQueue(inFlightTimeoutMs = 30_000L, clockMs = { 1000L })

        val (first, liftedFirst) = queue.requestExplicit(listOf(10, 20), deniedIds = setOf(10))
        assertEquals(20, first)
        assertFalse(liftedFirst)

        val (fallback, liftedFallback) = queue.requestExplicit(listOf(10, 20), deniedIds = setOf(10, 20))
        assertEquals(10, fallback)
        assertTrue(liftedFallback)
    }
}
