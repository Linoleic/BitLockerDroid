package com.bitlockerdroid.service

import org.junit.Assert.*
import org.junit.Test

class ShellSystemVolumeBackendTest {
    private val disk = "/dev/block/sdg"
    private val path = "/sys/devices/platform/usb2/2-1/host1/block/sdg"
    private val relative = path.removePrefix("/sys/")
    private val id = "public:8,107"

    private fun snapshot(
        inode: Long = 123,
        state: String = "mounted",
        mounts: String = "/dev/block/vold/$id /mnt/media_rw/UUID exfat rw 0 0\n" +
            "/dev/block/vold/$id /mnt/pass_through/0/UUID exfat rw 0 0\n",
        link: String = "../../$relative/sdg11"
    ) = """
        ../$relative
        $inode
        DISKS
        disk:8,96 ../../$relative
        disk:8,112 ../../devices/platform/usb3/3-1/host2/block/sdh
        VOLUMES
        $id $state UUID
        public:8,108 unmountable null
        public:8,113 unmounted null
        LINKS
        $id $link
        public:8,108 ../../$relative/sdg12
        public:8,113 ../../devices/platform/usb3/3-1/host2/block/sdh/sdh1
        MOUNTS
    """.trimIndent() + "\n" + mounts + "END"

    @Test fun resolvesOnlyTargetDiskAndAcceptsMatchingPassThrough() {
        val result = ShellSystemVolumeBackend.parse("sdg", snapshot())
        assertEquals(path, result.identity)
        assertEquals(123L, result.inode)
        assertEquals(setOf(id, "public:8,108"), result.nodes)
        assertEquals("unmountable", result.states["public:8,108"])
        assertEquals(mapOf(id to "UUID"), result.mounted)
        assertEquals(result.mounted, result.sources)
        assertTrue(result.busy.isEmpty())
    }

    @Test fun rejectsWrongDiskMissingLinksAndAmbiguousMounts() {
        val valid = snapshot()
        for (bad in listOf(
            valid.replace("/usb2/", "/platform/"),
            valid.replace("disk:8,96 ../../$relative", "disk:8,96 ../../devices/other"),
            valid.replace("$id ../../$relative/sdg11", ""),
            valid.replace("/mnt/pass_through/0/UUID", "/mnt/pass_through/0/OTHER"),
            snapshot(mounts = "/dev/block/vold/$id /mnt/custom/UUID exfat rw 0 0\n"),
            valid.replace("END", "")
        )) {
            assertThrows(IllegalStateException::class.java) { ShellSystemVolumeBackend.parse("sdg", bad) }
        }
    }

    @Test fun operationsReinspectAndGuardIdentityAndTarget() {
        val commands = mutableListOf<String>()
        var raw = snapshot()
        val backend = ShellSystemVolumeBackend(disk) { command, _ ->
            commands += command
            0 to if (command == ShellSystemVolumeBackend.inspectCommand(disk)) raw else ""
        }
        backend.unmount(id, 123)
        assertEquals(2, commands.size)
        assertTrue(commands.last().contains("stat -c %i /sys/block/sdg"))
        assertTrue(commands.last().contains("readlink /sys/dev/block/8:107"))
        assertTrue(commands.last().endsWith("sm unmount $id"))
        commands.clear()
        raw = snapshot(inode = 124)
        assertThrows(IllegalStateException::class.java) { backend.unmount(id, 123) }
        assertEquals(1, commands.size)
        commands.clear()
        raw = snapshot()
        assertThrows(IllegalStateException::class.java) { backend.unmount("public:8,113", 123) }
        assertEquals(1, commands.size)
        commands.clear()
        raw = snapshot(state = "unmounted", mounts = "")
        backend.mount(id, 123)
        assertTrue(commands.last().endsWith("sm mount $id"))
    }

    @Test fun acceptsDiskWithoutPublicVolumesButDetectsDirectMounts() {
        val raw = """
            ../$relative
            123
            DISKS
            disk:8,96 ../../$relative
            VOLUMES
            LINKS
            MOUNTS
            /dev/block/sdg11 /mnt/custom ext4 rw 0 0
            END
        """.trimIndent()
        val result = ShellSystemVolumeBackend.parse("sdg", raw)
        assertTrue(result.nodes.isEmpty())
        assertTrue("/dev/block/sdg11" in result.busy)
    }

    @Test fun rejectsInvalidArgumentsAndFailedCommands() {
        assertThrows(IllegalArgumentException::class.java) {
            ShellSystemVolumeBackend.inspectCommand("$disk;bad")
        }
        val backend = ShellSystemVolumeBackend(disk) { _, _ -> null }
        assertThrows(IllegalArgumentException::class.java) { backend.unmount("$id;bad", 123) }
        assertThrows(IllegalStateException::class.java) { backend.inspect() }
        assertThrows(IllegalStateException::class.java) { backend.sync() }
    }

    @Test fun verifiedMountRequiresMatchingUuidAndChecksItInTheActionShell() {
        val commands = mutableListOf<String>()
        var raw = snapshot(state = "unmounted", mounts = "")
        val backend = ShellSystemVolumeBackend(disk) { command, _ ->
            commands += command
            0 to if (command == ShellSystemVolumeBackend.inspectCommand(disk)) raw else ""
        }
        assertThrows(IllegalStateException::class.java) { backend.mountVerified(id, 123, "OTHER") }
        commands.clear()
        backend.mountVerified(id, 123, "UUID")
        assertTrue(commands.last().contains("sm list-volumes public"))
        assertTrue(commands.last().contains("[ \"${'$'}fsuuid\" = \"UUID\" ]"))
        assertTrue(commands.last().endsWith("sm mount $id"))
        raw = snapshot(state = "unmounted", mounts = "").replace("$id unmounted UUID", "$id unmounted null")
        assertThrows(IllegalStateException::class.java) { backend.mountVerified(id, 123, "UUID") }
    }

    @Test fun countsDisksOnTheSameUsbPort() {
        val raw = snapshot().replace(
            "disk:8,112 ../../devices/platform/usb3/3-1/host2/block/sdh",
            "disk:8,112 ../../$relative/sdh"
        )
        assertEquals(2, ShellSystemVolumeBackend.parse("sdg", raw).portDiskCount)
    }
}
