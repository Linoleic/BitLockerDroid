package com.bitlockerdroid.service

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class DeviceEjectionTest {
    private fun parent(path: String) = path.substringBefore("/p")

    @Test fun zeroSessionsStillFinishesTheKnownPhysicalDevice() {
        val events = mutableListOf<String>()
        val result = DeviceEjection.eject("usb://2", emptyList(), listOf("usb://2/p1"), ::parent,
            { events += "close:$it" }, { events += "stop:$it"; "stopped" })
        assertEquals("stopped", result)
        assertEquals(listOf("stop:usb://2"), events)
    }

    @Test fun allTargetSessionsCloseBeforeStopWithoutTouchingAnotherDisk() {
        val events = mutableListOf<String>()
        val paths = listOf("usb://2/p1", "usb://20/p1", "usb://2/p2")
        DeviceEjection.eject("usb://2", paths, paths, ::parent,
            { events += "close:$it" }, { events += "stop:$it" })
        assertEquals(listOf("close:usb://2/p1", "close:usb://2/p2", "stop:usb://2"), events)
    }

    @Test fun failedClosureNeverStopsDiskOrClosesLaterSessions() {
        val events = mutableListOf<String>()
        val paths = listOf("usb://2/p1", "usb://2/p2")
        assertThrows(IOException::class.java) {
            DeviceEjection.eject("usb://2", paths, paths, ::parent,
                { events += it; throw IOException("write still running") }, { events += "STOP" })
        }
        assertEquals(listOf("usb://2/p1"), events)
    }

    @Test fun unknownDiskUntrackedPartitionAndStorageFallbackDoNotPerformAnyIo() {
        for (path in listOf("usb://3", "usb://2/p9", "storage:internal", "")) {
            assertThrows(IllegalArgumentException::class.java) {
                DeviceEjection.eject(path, emptyList(), listOf("usb://2/p1"), ::parent,
                    { fail("Unexpected closure") }, { fail("Unexpected STOP") })
            }
        }
    }

    @Test fun rootAliasAndPhysicalDiskUseTheSameTrackedTarget() {
        val resolve: (String) -> String = { if (it == "/dev/block/vold/public:8,5") "/dev/block/sda" else it }
        val events = mutableListOf<String>()
        DeviceEjection.eject("/dev/block/sda", emptyList(), listOf("/dev/block/vold/public:8,5"), resolve,
            { fail("Already closed") }, { events += it })
        assertEquals(listOf("/dev/block/sda"), events)
    }

    @Test fun ejectAllGroupsSessionsAndStopsOnAnUnconfirmedResult() {
        val sessions = listOf("usb://2/p1", "usb://2/p2", "usb://3/p1", "usb://4/p1")
        val stopped = Result.success(EjectResult("ok", EjectStatus.DISK_SPUN_DOWN))
        for (failure in listOf(Result.success(EjectResult("busy", EjectStatus.VOLUME_CLOSED_DISK_BUSY)),
            Result.success(EjectResult("failed", EjectStatus.VOLUME_CLOSED_SPINDOWN_FAILED)),
            Result.failure(IOException("sync failed")))) {
            val seen = mutableListOf<String>()
            val results = DeviceEjection.ejectAll(sessions, ::parent) {
                seen += it
                if (it == "usb://3") failure else stopped
            }
            assertEquals(listOf("usb://2", "usb://3"), seen)
            assertEquals(listOf(stopped, failure), results)
        }
        assertEquals(3, DeviceEjection.ejectAll(sessions, ::parent) { stopped }.size)
    }
}
