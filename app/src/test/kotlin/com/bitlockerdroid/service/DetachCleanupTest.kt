package com.bitlockerdroid.service

import org.junit.Assert.*
import org.junit.Test

class DetachCleanupTest {
    @Test fun transientFailureRetriesOnlyTheAffectedResource() {
        val steps = DetachCleanup()
        val events = mutableListOf<String>()
        steps.step { events.add("core") }
        steps.step {
            events.add("mount")
            if (events.size == 2) error("busy")
        }
        steps.step { events.add("share") }
        steps.finish()
        assertEquals(listOf("core", "mount", "mount", "share"), events)
    }

    @Test fun failedMountDoesNotSkipOtherMountsOrHideFailureFromQueue() {
        val steps = DetachCleanup()
        var attempts = 0
        var completed = false
        steps.step { attempts++; error("offline") }
        steps.step { completed = true }
        assertTrue(completed)
        assertEquals(2, attempts)
        assertThrows(IllegalStateException::class.java) { steps.finish() }
    }
}
