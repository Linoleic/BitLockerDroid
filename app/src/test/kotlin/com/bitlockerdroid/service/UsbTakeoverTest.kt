package com.bitlockerdroid.service

import com.bitlockerdroid.service.UsbTakeover.Phase
import com.bitlockerdroid.service.UsbTakeover.State
import org.junit.Assert.*
import org.junit.Test
import com.bitlockerdroid.usb.UsbMountSnapshot

class UsbTakeoverTest {
    @Test fun onlyOneDiskCanBeRequestedAndOnlyActiveOrRecoveryCanReturn() {
        val request = State(error = true).request("P202")
        assertEquals(State("P202", Phase.REQUESTING), request)
        for (phase in Phase.values()) {
            val state = State("P202", phase, true)
            if (phase != Phase.IDLE) assertNull(state.request("other"))
            if (phase == Phase.ACTIVE || phase == Phase.RECOVERY)
                assertEquals(State("P202", Phase.RETURNING), state.returning())
            else assertNull(state.returning())
        }
    }

    @Test fun closeOrCacheSyncFailureStopsBeforeAnyRemount() {
        for (failure in listOf("close", "sync")) {
            val events = mutableListOf<String>()
            fun step(name: String) {
                events += name
                check(name != failure)
            }
            assertThrows(IllegalStateException::class.java) {
                UsbTakeover.handBack({ step("close") }, { step("sync"); step("release") },
                    { step("verify"); false }, { step("mount") })
            }
            assertEquals(if (failure == "close") listOf("close") else listOf("close", "sync"), events)
        }
    }

    @Test fun automaticRemountDoesNotNeedShellAndFallbackRequiresConfirmation() {
        for (successAt in 1..3) {
            val events = mutableListOf<String>()
            var checks = 0
            val result = runCatching {
                UsbTakeover.handBack({ events += "close" }, { events += "release" },
                    { events += "verify"; ++checks == successAt }, { events += "restore" })
            }
            assertEquals(successAt <= 2, result.isSuccess)
            assertEquals(listOf("close", "release", "verify") +
                if (successAt == 1) emptyList() else listOf("restore", "verify"), events)
        }
    }

    @Test fun requireAllOriginalVolumesWithoutUnknownOrDuplicateIdentities() {
        val ids = listOf("NP", "EP", "FP")
        assertTrue(UsbTakeover.restored(ids, ids.reversed()))
        for (bad in listOf(ids.drop(1), ids + "other", listOf("NP", null, "FP"),
            listOf("NP", "NP", "FP"), listOf("NP", "EP", "other"))) {
            assertFalse(UsbTakeover.restored(ids, bad))
        }
        assertFalse(UsbTakeover.restored(emptyList(), emptyList()))
        assertFalse(UsbTakeover.restored(listOf("NP", "NP"), listOf("NP", "NP")))
    }

    @Test fun interruptedReturnNeverTakesOverAnExistingOrUncertainMount() {
        for (ownership in UsbMountSnapshot.State.values()) {
            assertFalse(UsbTakeover.needsInterfaceRecovery(ownership, originalNodePresent = true))
            assertEquals(ownership == UsbMountSnapshot.State.FREE,
                UsbTakeover.needsInterfaceRecovery(ownership, originalNodePresent = false))
        }
    }
}
