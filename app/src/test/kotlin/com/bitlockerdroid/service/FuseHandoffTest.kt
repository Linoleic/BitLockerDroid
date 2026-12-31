package com.bitlockerdroid.service

import com.bitlockerdroid.service.VirtualStorageMountManager.VirtualMountInfo
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FuseHandoffTest {
    @get:Rule val folder = TemporaryFolder()
    private val disk = "/dev/block/sdg"
    private val device = "/dev/block/sdg5"
    private val point = "/storage/6C1E-A528"
    private val status get() = File(folder.root, "fuse-status-123.status")
    private val daemon get() = "PID 42 /app/bitlocker_fuse $device 0 1   $point rw --status=$status"
    private val row = "380 232 0:341 / $point rw shared:103 - fuse bitlocker rw"
    private fun snapshot(process: String = daemon, mounts: String = row) =
        0 to listOf(process, "MOUNTS", mounts, "END").filter { it.isNotEmpty() }.joinToString("\n")

    private fun scan(
        result: Pair<Int, String>? = snapshot(),
        known: List<VirtualMountInfo> = emptyList(),
        target: String? = disk
    ) = FuseHandoff.inventory(result, folder.root, known, target) { it.trimEnd { c -> c.isDigit() } }

    @Test fun clearedArgumentAndAliasesRetainOriginalIdentity() {
        val found = scan().single()
        assertEquals(status, found.statusFile)
        for (separator in listOf(" - ", "  ", "   ")) {
            val active = daemon.replace("   ", separator)
            assertSame(found, scan(snapshot(active), listOf(found)).single())
        }
        assertEquals(device, found.devicePath)
        assertSame(found, scan(known = listOf(found, found)).single())
        assertTrue(scan(snapshot("", "")).isEmpty())
    }

    @Test fun ejectOnlyTouchesTargetWhileModeSwitchIncludesBothDisks() {
        val other = daemon.replace("42 ", "43 ").replace("sdg5", "sdh2").replace(point, "/storage/B")
            .replace("123.status", "124.status").replace("bitlocker_fuse", "libbitlocker_fuse.so")
        val both = snapshot("$daemon\n$other", "$row\n" + row.replace(point, "/storage/B"))
        assertEquals(listOf(device), scan(both).map { it.devicePath })
        assertEquals(2, scan(both, target = null).size)
    }

    @Test fun incompleteOrAmbiguousInventoryFailsClosed() {
        val foreign = row.replace("fuse bitlocker", "vfat /dev/block/sda1")
        for (result in listOf(null, 1 to "MOUNTS\nEND", 0 to "MOUNTS", snapshot("", row),
            snapshot(daemon, ""), snapshot(daemon, foreign), snapshot(daemon, "$row\n$foreign"),
            snapshot(daemon.replace("123.status", "bad.status")), snapshot(daemon.replace(device, "/dev/block/unknown")),
            snapshot(daemon.replace("PID 42", "PID 0")), snapshot(daemon, "$row\n$row"))) {
            assertThrows(IOException::class.java) { scan(result) }
        }
    }

    @Test fun staleRecordCannotDetachNewOwner() {
        val old = scan().single()
        assertThrows(IOException::class.java) { scan(snapshot(daemon.replace("42 ", "44 ")), listOf(old)) }
        assertThrows(IOException::class.java) { scan(snapshot("", row.replace("bitlocker", "other")), listOf(old)) }
        assertSame(old, scan(snapshot("", ""), listOf(old)).single())
    }

    @Test fun noSessionStillRequiresSuccessfulShutdownBeforeDeviceRelease() {
        for (outcome in listOf("busy", "failed", "replaced", "ok")) {
            var scans = 0
            val events = mutableListOf<String>()
            status.writeText(if (outcome == "failed") "ERROR" else "OK")
            val result = runCatching {
                DeviceEjection.eject(disk, emptyList(), listOf(device), { disk }, { fail() }) {
                    FuseHandoff.closeRemaining({
                        if (++scans == 1) scan() else if (outcome == "replaced") {
                            scan(snapshot(daemon.replace("42 ", "44 ")))
                        } else scan(snapshot("", ""))
                    }) {
                        events.add("close")
                        if (outcome == "busy") throw IOException("busy")
                        FuseExitStatus.finish(it.statusFile) {}
                    }
                    events.add("release")
                }
            }
            assertEquals(outcome, outcome == "ok", result.isSuccess)
            assertEquals(if (outcome == "ok") listOf("close", "release") else listOf("close"), events)
            if (outcome != "ok") assertTrue(result.exceptionOrNull() is IOException)
        }
    }
}
