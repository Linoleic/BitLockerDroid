package com.bitlockerdroid.service

import com.bitlockerdroid.service.AdbConfiguration.Key
import com.bitlockerdroid.util.BenchmarkEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbConfigurationTest {
    @Test fun onlyLegacySwitchRestartsWhenTheModeIsUnchanged() {
        for (root in listOf(true, false)) {
            assertFalse(AdbConfiguration.shouldRestart(root, root, forceRestart = false))
            assertTrue(AdbConfiguration.shouldRestart(root, root, forceRestart = true))
            assertTrue(AdbConfiguration.shouldRestart(root, !root, forceRestart = false))
            assertTrue(AdbConfiguration.shouldRestart(root, !root, forceRestart = true))
        }
    }

    @Test fun modeAcceptsOnlyExplicitAccessModeNames() {
        assertTrue(Key.from("mode").parse("root"))
        assertFalse(Key.MODE.parse("non-root"))
        for (value in listOf("", "off", "on", "false", "true", "ROOT", "non-root ")) {
            assertThrows(IllegalArgumentException::class.java) { Key.MODE.parse(value) }
        }
    }

    @Test fun hardwareTogglesDoNotCoerceInvalidValuesToOff() {
        for (key in listOf(Key.from("hardware-aes"), Key.from("hardware-sha"))) {
            assertTrue(key.parse("on"))
            assertFalse(key.parse("off"))
            for (value in listOf("", "root", "non-root", "true", "ON", "0")) {
                assertThrows(IllegalArgumentException::class.java) { key.parse(value) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) { Key.from("hardware") }
    }

    @Test fun stretchingRejectsInvalidWorkBeforeCallingNativeCode() {
        for (rounds in listOf(-1, 0, 1_048_577, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { AdbConfiguration.stretch(rounds) }
        }
        assertEquals(1_048_576, AdbConfiguration.STRETCH_ROUNDS)
        assertEquals(1.125, AdbConfiguration.StretchResult(1, 1125L, true).ms, 0.0001)
    }

    @Test fun cryptoCannotOverlapStorageBenchmarkAndTheLockIsReleasedOnFailure() {
        assertThrows(IllegalStateException::class.java) {
            BenchmarkEngine.whileIdle { AdbConfiguration.stretch(1) }
        }
        assertTrue(BenchmarkEngine.whileIdle { true })
    }
}
