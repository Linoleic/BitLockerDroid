package com.bitlockerdroid.service

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ReadOnlyTransitionTest {
    private val writes = VolumeWriteState()
    private val lock = Any()
    private val steps = mutableListOf<String>()

    private fun change(mode: Boolean, fail: Set<String> = emptySet(), mounted: Boolean = true) {
        fun step(label: String) {
            assertThrows(IOException::class.java) { writes.begin("/blocked") }
            if (label != "detach") assertTrue(Thread.holdsLock(lock))
            steps += label
            if (label in fail) throw IOException(label)
        }
        ReadOnlyTransition.change(
            writes, lock, !mode, mode,
            detach = { step("detach") },
            resetWriter = { step("reset") },
            mount = if (mounted) ({ value -> step("mount $value") }) else null,
            publish = { step("publish $it") }
        )
    }

    @Test fun remountsInBothDirectionsBeforePublishing() {
        for (mode in listOf(true, false)) {
            steps.clear()
            change(mode)
            assertEquals(listOf("detach", "reset", "mount $mode", "publish $mode"), steps)
            writes.finish(writes.begin("/after"))
        }
    }

    @Test fun existingWriterIsInvalidatedEvenWithoutVirtualStorage() {
        change(false, mounted = false)
        assertEquals(listOf("detach", "reset", "publish false"), steps)
    }

    @Test fun failureBeforeRemountKeepsPreferencesAndReopensWrites() {
        for (stage in listOf("detach", "reset")) {
            steps.clear()
            assertThrows(IOException::class.java) { change(true, setOf(stage)) }
            assertEquals(stage, steps.last())
            writes.finish(writes.begin("/after"))
        }
    }

    @Test fun failedWritableMountRestoresReadOnlyWithoutPublishing() {
        assertThrows(IOException::class.java) { change(false, setOf("mount false")) }
        assertEquals(listOf("detach", "reset", "mount false", "mount true"), steps)
        writes.finish(writes.begin("/after"))
    }

    @Test fun failedRollbackRetainsBothErrors() {
        val error = assertThrows(IOException::class.java) { change(true, setOf("mount true", "mount false")) }
        assertEquals("mount true", error.message)
        assertEquals("mount false", error.suppressed.single().message)
        assertFalse(steps.any { it.startsWith("publish") })
    }
}
