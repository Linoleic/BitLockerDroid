package com.bitlockerdroid.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeReadOnlyTest {
    @Test fun protectionCanBeRemovedAfterRefreshingTheVolume() {
        val writable = UnlockedVolume("/test", 1024, "test", canWrite = true)
        val protected = writable.copy(canWrite = false)
        assertFalse(protected.canWrite)
        assertTrue(protected.canToggleReadOnly(isEjecting = false))
        assertFalse(protected.canToggleReadOnly(isEjecting = true))
        assertFalse(protected.copy(supportsWrite = false).canToggleReadOnly(isEjecting = false))
    }
}
