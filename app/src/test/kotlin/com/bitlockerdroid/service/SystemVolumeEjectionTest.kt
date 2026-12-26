package com.bitlockerdroid.service

import org.junit.Assert.*
import org.junit.Test

class SystemVolumeEjectionTest {
    private val disk = "/dev/block/sdg"
    private val ids = (107..109).map { "public:8,$it" }
    private val inspect = RootSystemVolumeBackend.inspectCommand(disk)

    private inner class Rig {
        val events = mutableListOf<String>()
        val released = mutableListOf<String>()
        val states = ids.associateWith { "mounted" }.toMutableMap().apply { put(ids.last(), "mounted_ro") }
        val mounted = ids.toMutableSet()
        var inode = 123
        var extra = ""
        var uuidPrefix = "UUID"
        var timeout: String? = null
        var failure: String? = null
        var waitCount = 0
        var onWait: () -> Unit = {}
        var mount: (String) -> Unit = { states[it] = "mounted"; mounted.add(it) }
        var unmount: (String) -> Unit = { states[it] = "unmounted"; mounted.remove(it) }

        fun snapshot() = buildString {
            appendLine("/sys/devices/platform/usb2/2-1/host1/block/sdg")
            appendLine(inode)
            appendLine("8:96")
            for (i in 101..109) appendLine("8:$i")
            appendLine("VOLUMES")
            for (i in 101..106) appendLine("public:8,$i unmountable 0000-0000")
            for ((id, state) in states) appendLine("$id $state ${uuidPrefix}${id.takeLast(3)}")
            appendLine("public:8,117 mounted OTHER")
            appendLine("MOUNTS")
            for (id in mounted) appendLine("/dev/block/vold/$id /mnt/media_rw/${uuidPrefix}${id.takeLast(3)} fuseblk rw 0 0")
            appendLine("/dev/block/vold/public:8,117 /mnt/media_rw/OTHER exfat rw 0 0")
            append(extra)
            append("END")
        }

        fun plan() = SystemVolumeManager(RootSystemVolumeBackend(disk) { command, _ ->
            val cmd = command.substringAfter(" && ")
            if (cmd.startsWith("sm ")) {
                assertTrue(command.startsWith("""[ "$(stat -c %i /sys/block/sdg)" = "123" ] && """))
            }
            if (cmd != inspect) events += cmd
            when (cmd) {
                timeout -> null
                failure -> 1 to "denied"
                inspect -> 0 to snapshot()
                "sync" -> 0 to ""
                else -> {
                    if (cmd.startsWith("sm mount ")) mount(cmd.removePrefix("sm mount "))
                    else {
                        require(cmd.startsWith("sm unmount "))
                        unmount(cmd.removePrefix("sm unmount "))
                    }
                    0 to ""
                }
            }
        }) { waitCount++; onWait() }

        fun eject(failClose: Boolean = false) {
            val plan = plan()
            DeviceEjection.eject(disk, listOf("sdg5", "sdg6"), listOf("sdg5", "sdg6"), { disk },
                { events += "close $it"; check(!failClose) },
                { plan.release { id, _ -> released += id }; events += "STOP" })
        }
    }

    @Test fun closesSessionsThenUnmountsOnlyTheThreePublicSiblingsBeforeStop() {
        val rig = Rig()
        rig.eject()
        assertEquals(listOf("close sdg5", "close sdg6", "sync") + ids.map { "sm unmount $it" } + "STOP", rig.events)
    }

    @Test fun closeFailureDoesNotTouchAndroidVolumes() {
        val rig = Rig()
        assertThrows(IllegalStateException::class.java) { rig.eject(true) }
        assertEquals(listOf("close sdg5"), rig.events)
    }

    @Test fun failureOrTimeoutNeverStopsOrContinuesToTheNextVolume() {
        for (cmd in listOf(inspect, "sync", "sm unmount ${ids[1]}")) {
            for (timeout in listOf(true, false)) {
                val rig = Rig()
                if (timeout) rig.timeout = cmd else rig.failure = cmd
                assertThrows(IllegalStateException::class.java) { rig.eject() }
                assertFalse("STOP" in rig.events)
                assertFalse("sm unmount ${ids.last()}" in rig.events)
                if (cmd == inspect) assertTrue(rig.events.isEmpty())
                if (cmd == "sync") assertEquals("sync", rig.events.last())
            }
        }
    }

    @Test fun waitsForBothAndroidAndKernelAndAllowsRetryAfterPartialUnmount() {
        val rig = Rig()
        val release = rig.unmount
        rig.unmount = { if (it == ids[1]) rig.states[it] = "unmounted" else release(it) }
        assertThrows(IllegalStateException::class.java) { rig.eject() }
        assertEquals(10, rig.waitCount)
        assertEquals(listOf(ids.first()), rig.released)
        assertFalse("STOP" in rig.events)
        release(ids[1])
        rig.unmount = { id -> rig.states[id] = "ejecting"; rig.onWait = { release(id) } }
        rig.plan().release()
        assertEquals(11, rig.waitCount)
        assertEquals(ids.map { "sm unmount $it" }, rig.events.filter { it.startsWith("sm ") })
    }

    @Test fun replacementRemountAndAmbiguousOwnershipBlockFurtherActions() {
        val changed = Rig()
        val plan = changed.plan()
        changed.inode++
        assertThrows(IllegalStateException::class.java) { plan.release() }
        assertFalse(changed.events.any { it.startsWith("sm ") })
        val remount = Rig()
        val release = remount.unmount
        remount.unmount = {
            release(it)
            if (it == ids[1]) {
                remount.states[ids.first()] = "mounted"
                remount.mounted += ids.first()
            }
        }
        assertThrows(IllegalStateException::class.java) { remount.eject() }
        assertEquals("sm unmount ${ids[1]}", remount.events.last())
        for (rig in listOf(Rig().apply { mounted.clear() }, Rig().apply { states[ids.first()] = "checking" },
            Rig().apply { extra = "/dev/block/sdg5 /mnt/custom ext4 rw 0 0\n" })) {
            assertThrows(IllegalStateException::class.java) { rig.eject() }
            assertTrue(rig.events.isEmpty())
        }
    }

    @Test fun pureBitLockerDiskDoesNotRunSystemSyncOrUnmount() {
        val rig = Rig().apply { states.clear(); mounted.clear() }
        rig.eject()
        assertEquals(listOf("close sdg5", "close sdg6", "STOP"), rig.events)
    }

    @Test fun malformedSnapshotsAndNonUsbPathsAreRejected() {
        val text = Rig().snapshot()
        for (bad in listOf(text.dropLast(3), text.replace("/usb2/", "/ufs/"),
            text.replace("8:107", "8:107;bad"), text.replace("/block/sdg", "/block/sdh"))) {
            assertThrows(IllegalStateException::class.java) { RootSystemVolumeBackend.parse("sdg", bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { RootSystemVolumeBackend.inspectCommand("$disk;bad") }
    }

    private fun writable() = Rig().apply { states[ids.last()] = "mounted" }

    @Test fun restoresOnlyConfirmedReleasesAndWaitsForAndroidChecking() {
        val rig = writable()
        rig.states[ids.last()] = "unmounted"
        rig.mounted.remove(ids.last())
        val plan = rig.plan()
        plan.release()
        val mount = rig.mount
        rig.mount = { id -> rig.states[id] = "checking"; rig.onWait = { mount(id) } }
        plan.restoreReleased()
        plan.restoreReleased()
        assertEquals(2, rig.waitCount)
        assertEquals(ids.take(2).map { "sm mount $it" }, rig.events.filter { it.startsWith("sm mount ") })
    }

    @Test fun partialFailureRecoversOnlyTheReleasedVolume() {
        val rig = writable()
        rig.failure = "sm unmount ${ids[1]}"
        val plan = rig.plan()
        assertThrows(IllegalStateException::class.java) { plan.release() }
        plan.restoreReleased()
        assertEquals("sm mount ${ids.first()}", rig.events.last())
        assertEquals(ids.toSet(), rig.mounted)
    }

    @Test fun refusesReplacementReadOnlyAndChangedMountState() {
        for (replaced in listOf(false, true)) {
            val rig = if (replaced) writable() else Rig()
            val plan = rig.plan()
            plan.release()
            if (replaced) rig.inode++
            assertThrows(IllegalStateException::class.java) { plan.restoreReleased() }
            assertFalse(rig.events.any { it.startsWith("sm mount ") })
        }
        val changed = writable()
        val plan = changed.plan()
        changed.states[ids.first()] = "mounted_ro"
        assertThrows(IllegalStateException::class.java) { plan.release() }
        assertTrue(changed.events.isEmpty())
    }

    @Test fun remountTimeoutAndUnexpectedUuidCannotBeReportedAsRestored() {
        for (wrongUuid in listOf(false, true)) {
            val rig = writable()
            val plan = rig.plan()
            plan.release()
            rig.mount = { id ->
                if (wrongUuid) {
                    rig.states[id] = "mounted"
                    rig.mounted.add(id)
                    rig.uuidPrefix = "OTHER"
                }
            }
            assertThrows(IllegalStateException::class.java) { plan.restoreReleased() }
            assertEquals(1, rig.events.count { it.startsWith("sm mount ") })
        }
    }

    @Test fun perUserBindMountMustMatchTheSamePublicVolumeAndDisappearOnRelease() {
        val alias = "/dev/block/vold/public:8,107 /mnt/pass_through/0/UUID107 fuseblk rw 0 0\n"
        val rig = writable()
        rig.extra = alias
        val plan = rig.plan()
        assertThrows(IllegalStateException::class.java) { plan.release() }
        assertEquals("sm unmount ${ids.first()}", rig.events.last())
        for (invalid in listOf(alias.replace("UUID107", "OTHER"), alias.replace("/0/", "/bad/"),
            alias.replace("/0/", "/0/sub/"))) {
            rig.extra = invalid
            assertThrows(IllegalStateException::class.java) { rig.plan() }
        }
        val valid = writable()
        valid.extra = alias
        val release = valid.unmount
        valid.unmount = { id -> release(id); valid.extra = "" }
        valid.eject()
        assertEquals("STOP", valid.events.last())
    }

    @Test fun remountChecksConfirmedTargetAndRestoresAfterPartialFailure() {
        val rig = writable()
        val expected = ids.associateWith { "UUID" + it.takeLast(3) }
        assertThrows(IllegalStateException::class.java) { rig.plan().remount(124, expected) }
        assertThrows(IllegalStateException::class.java) { rig.plan().remount(123, expected - ids.first()) }
        assertThrows(IllegalStateException::class.java) { Rig().plan().remount(123, expected) }
        assertTrue(rig.events.isEmpty())
        rig.failure = "sm unmount ${ids[1]}"
        assertThrows(IllegalStateException::class.java) { rig.plan().remount(123, expected) }
        assertEquals("sm mount ${ids.first()}", rig.events.last())
        assertEquals(ids.toSet(), rig.mounted)
    }

    @Test fun completeRemountNeverRequestsPhysicalEjectOrAnUnrelatedVolume() {
        val rig = writable()
        val expected = ids.associateWith { "UUID" + it.takeLast(3) }
        rig.plan().remount(123, expected)
        assertEquals(listOf("sync") + ids.map { "sm unmount $it" } + ids.map { "sm mount $it" }, rig.events)
        assertEquals(ids.toSet(), rig.mounted)
    }
}
