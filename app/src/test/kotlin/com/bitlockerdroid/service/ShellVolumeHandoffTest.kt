package com.bitlockerdroid.service

import org.junit.Assert.*
import org.junit.Test

class ShellVolumeHandoffTest {
    private val first = "public:8,1"
    private val second = "public:8,2"
    private val expected = linkedMapOf(first to "AAAA-1111", second to "BBBB-2222")

    private inner class Rig : ShellHandoffBackend {
        var inode = 123L
        var portCount = 1
        var missing = false
        var failUnmount: String? = null
        var failMount: String? = null
        var failAfterUnmount = false
        var sourceLag = false
        val states = expected.mapValues { "mounted" }.toMutableMap()
        val uuids = expected.toMutableMap()
        val events = mutableListOf<String>()
        var global: Map<String, ShellVolumeRecord>? = null

        override fun inspect(): SystemVolumeSnapshot {
            check(!missing)
            val mounted = uuids.filterKeys { states[it] in setOf("mounted", "mounted_ro") }
            val busy = states.filterValues { it == "checking" }.keys
            val observed = uuids.filterKeys { it !in busy }
            return SystemVolumeSnapshot("usb", inode, states.keys.toSet(), states.toMap(), mounted,
                if (sourceLag) emptyMap() else mounted, busy, observed, portCount)
        }

        override fun listVolumes() = global ?: states.mapValues { (id, state) ->
            ShellVolumeRecord(state, uuids[id])
        }

        override fun sync() { events += "sync" }
        override fun unmount(id: String, diskInode: Long) { error("unguarded unmount") }
        override fun mount(id: String, diskInode: Long) { error("unguarded mount") }

        override fun unmountVerified(id: String, diskInode: Long, uuid: String) {
            check(inode == diskInode && uuids[id] == uuid && states[id] == "mounted")
            events += "unmount $id"
            if (failUnmount == id && !failAfterUnmount) error("unmount failed")
            states[id] = "unmounted"
            if (failUnmount == id) error("confirmation failed")
        }

        override fun mountVerified(id: String, diskInode: Long, uuid: String) {
            check(inode == diskInode && uuids[id] == uuid && states[id] == "unmounted")
            events += "mount $id"
            if (failMount == id) error("mount failed")
            states[id] = "mounted"
        }

        fun handoff() = ShellVolumeHandoff(this) { error("unexpected wait") }
    }

    @Test fun releasesAndRestoresOnlyOriginalVolumes() {
        val rig = Rig()
        rig.handoff().release(123, expected)
        assertEquals(listOf("sync", "unmount $first", "unmount $second"), rig.events)
        rig.handoff().restore(123, expected)
        rig.handoff().restore(123, expected)
        assertEquals(listOf("sync", "unmount $first", "unmount $second", "mount $first", "mount $second"), rig.events)
    }

    @Test fun releaseFailureRecoversEvenWhenUnmountSucceededBeforeError() {
        for (after in listOf(false, true)) {
            val rig = Rig().apply { failUnmount = second; failAfterUnmount = after }
            assertThrows(IllegalStateException::class.java) { rig.handoff().release(123, expected) }
            assertEquals(expected.mapValues { "mounted" }, rig.states)
            assertEquals(if (after) listOf("mount $first", "mount $second") else listOf("mount $first"),
                rig.events.filter { it.startsWith("mount ") })
        }
    }

    @Test fun replacementOrMissingDiskOnlyConfirmsGloballyMountedOriginalUuids() {
        for (missing in listOf(false, true)) {
            val rig = Rig().apply {
                inode = 999
                this.missing = missing
                global = mapOf("public:9,1" to ShellVolumeRecord("mounted", expected.getValue(first)),
                    "public:9,2" to ShellVolumeRecord("mounted", expected.getValue(second)))
            }
            rig.handoff().restore(123, expected)
            rig.global = mapOf(first to ShellVolumeRecord("mounted", "NEW"))
            assertThrows(IllegalStateException::class.java) { rig.handoff().restore(123, expected) }
            assertTrue(rig.events.isEmpty())
        }
    }

    @Test fun refusesReadOnlyAndMultipleDisksBeforeRelease() {
        for (rig in listOf(Rig().apply { states[first] = "mounted_ro" }, Rig().apply { portCount = 2 })) {
            assertThrows(IllegalStateException::class.java) { rig.handoff().release(123, expected) }
            assertTrue(rig.events.isEmpty())
        }
    }

    @Test fun partialRestoreContinuesButNeverMountsChangedOrUnknownUuid() {
        val rig = Rig()
        rig.handoff().release(123, expected)
        rig.events.clear()
        rig.uuids[first] = "OTHER"
        assertThrows(IllegalStateException::class.java) { rig.handoff().restore(123, expected) }
        assertEquals(listOf("mount $second"), rig.events)
        rig.events.clear()
        rig.uuids.remove(first)
        assertThrows(IllegalStateException::class.java) { rig.handoff().restore(123, expected) }
        assertTrue(rig.events.isEmpty())
    }

    @Test fun mountFailureDoesNotPreventRestoringOtherVolumes() {
        val rig = Rig()
        rig.handoff().release(123, expected)
        rig.events.clear()
        rig.failMount = first
        assertThrows(IllegalStateException::class.java) { rig.handoff().restore(123, expected) }
        assertEquals(listOf("mount $first", "mount $second"), rig.events)
        assertEquals("unmounted", rig.states[first])
        assertEquals("mounted", rig.states[second])
    }

    @Test fun waitsForCheckingAndKernelMountConfirmation() {
        val rig = Rig()
        rig.handoff().release(123, expected)
        val backend = object : ShellHandoffBackend by rig {
            override fun mountVerified(id: String, diskInode: Long, uuid: String) {
                rig.mountVerified(id, diskInode, uuid)
                if (id == first) rig.states[id] = "checking"
            }
        }
        var waits = 0
        ShellVolumeHandoff(backend) {
            waits++
            if (waits == 1) {
                rig.states[first] = "mounted"
                rig.sourceLag = true
            } else {
                rig.sourceLag = false
            }
        }.restore(123, expected)
        assertEquals(2, waits)
        assertEquals(expected.mapValues { "mounted" }, rig.states)
    }

    @Test fun refusesReadOnlyRecoveryAndAmbiguousGlobalUuids() {
        val rig = Rig().apply { states[first] = "mounted_ro" }
        assertThrows(IllegalStateException::class.java) { rig.handoff().restore(123, expected) }
        rig.inode = 999
        rig.global = mapOf(first to ShellVolumeRecord("mounted", expected.getValue(first)),
            second to ShellVolumeRecord("mounted", expected.getValue(first)),
            "public:8,3" to ShellVolumeRecord("mounted", expected.getValue(second)))
        assertThrows(IllegalStateException::class.java) { rig.handoff().restore(123, expected) }
        assertTrue(rig.events.isEmpty())
    }
}
