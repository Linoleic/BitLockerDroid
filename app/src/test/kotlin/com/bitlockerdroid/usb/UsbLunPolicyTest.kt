package com.bitlockerdroid.usb

import org.junit.Assert.assertEquals
import org.junit.Test

class UsbLunPolicyTest {
    @Test fun notReadySlotDoesNotResetTheSharedChannel() {
        var resets = 0
        val slots = UsbLunPolicy.discoverReadySlots(2, { true }, { resets++; true },
            { lun -> if (lun == 1) throw java.io.IOException("no media") else lun }, { _, _ -> })
        assertEquals(mapOf(0 to 0, 2 to 2), slots)
        assertEquals(0, resets)
    }

    @Test fun failedRecoveryDoesNotPublishEarlierSlotsOnBrokenChannel() {
        var healthy = true
        val probes = mutableListOf<Int>()
        val slots = UsbLunPolicy.discoverReadySlots(2, { healthy }, { false }, { lun ->
            probes += lun
            if (lun == 1) { healthy = false; throw java.io.IOException("transport failed") }
            lun
        }, { _, _ -> })
        assertEquals(emptyMap<Int, Int>(), slots)
        assertEquals(listOf(0, 1), probes)
    }

    @Test fun recoveryRequiresAnIdleFailedChannel() {
        assertEquals(false, UsbLunPolicy.canRecover(busy = true, healthy = false))
        assertEquals(false, UsbLunPolicy.canRecover(busy = false, healthy = true))
        assertEquals(true, UsbLunPolicy.canRecover(busy = false, healthy = false))
    }

    @Test fun reopeningNeverProbesAnExplicitlyStoppedSlot() {
        val probes = mutableListOf<Int>()
        val slots = UsbLunPolicy.discoverReadySlots(2, { true }, { true }, { lun ->
            probes += lun
            lun
        }, { _, _ -> }, stopped = setOf(0, 2))
        assertEquals(listOf(1), probes)
        assertEquals(mapOf(1 to 1), slots)
    }

    @Test fun ejectingTheOnlyReadySlotKeepsOtherSlotsAvailableForManualRefresh() {
        val stopped = setOf(0)
        assertEquals(false, UsbLunPolicy.allSlotsStopped(2, stopped))
        assertEquals(listOf(1, 2), UsbLunPolicy.refreshTargets(2, setOf(0), stopped, false, true))
        assertEquals(true, UsbLunPolicy.allSlotsStopped(0, stopped))
        assertEquals(true, UsbLunPolicy.allSlotsStopped(2, setOf(0, 1, 2)))
    }

    @Test fun lateSlotAppearsWithoutReprobingItsSibling() {
        val published = mutableSetOf(0)
        val calls = mutableListOf<Int>()
        fun scan(busy: Boolean, ready: Set<Int>) {
            for (lun in UsbLunPolicy.refreshTargets(2, published, setOf(2), busy, healthy = true)) {
                calls += lun
                if (lun in ready) published += lun
            }
        }
        scan(false, setOf(0))
        scan(true, setOf(0, 1))
        assertEquals(listOf(1), calls)
        scan(false, setOf(0, 1))
        scan(false, setOf(0, 1))
        assertEquals(listOf(1, 1), calls)
        assertEquals(setOf(0, 1), published)
    }

    @Test fun singleLunAndUnhealthyTransportsAreNeverReinitialized() {
        assertEquals(emptyList<Int>(), UsbLunPolicy.refreshTargets(0, emptySet(), emptySet(), false, true))
        assertEquals(emptyList<Int>(), UsbLunPolicy.refreshTargets(1, setOf(1), emptySet(), false, false))
        assertEquals(listOf(0), UsbLunPolicy.refreshTargets(1, setOf(1), emptySet(), false, true))
    }

    @Test fun handoffOnlySyncsReadySlotsThatHaveNotBeenStopped() {
        assertEquals(listOf(0, 3), UsbLunPolicy.handoffTargets(setOf(3, 1, 0), setOf(1, 2)))
        assertEquals(emptyList<Int>(), UsbLunPolicy.handoffTargets(setOf(1), setOf(1)))
        assertEquals(listOf(0), UsbLunPolicy.handoffTargets(setOf(0), emptySet()))
    }
}
