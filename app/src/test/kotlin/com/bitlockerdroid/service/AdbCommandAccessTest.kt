package com.bitlockerdroid.service

import android.os.Process
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbCommandAccessTest {
    @Test fun `command transport accepts shell and rooted adb callers exclusively`() {
        assertTrue(AdbCommands.isAdbCaller(Process.SHELL_UID))
        assertTrue(AdbCommands.isAdbCaller(0))
        assertFalse(AdbCommands.isAdbCaller(1000))
        assertFalse(AdbCommands.isAdbCaller(10200))
    }

    @Test fun `authorization stays bound to the original connection and access mode`() {
        val original = AdbCommandAccess.Connection(root = false, usbDevices = setOf("10:disk"))
        val grant = AdbCommandAccess.Authorization("grant", "usb://10", "Test disk", emptySet(), original)
        assertTrue(AdbCommandAccess.isCurrent(grant, original))
        assertFalse(AdbCommandAccess.isCurrent(grant, original.copy(root = true)))
        assertFalse(AdbCommandAccess.isCurrent(grant, original.copy(usbDevices = emptySet())))
        assertFalse(AdbCommandAccess.isCurrent(grant, original.copy(usbDevices = setOf("11:replacement"))))
    }

    @Test fun `root authorization rejects swapped card with a different volume guid on same block path`() {
        val original = AdbCommandAccess.Connection(root = true, usbDevices = emptySet())
        val authVol = AdbCommandAccess.VolumeTarget(
            path = "/dev/block/sda1",
            deviceId = "/dev/block/sda",
            guid = "11111111-1111-1111-1111-111111111111",
            label = "Card A",
            deviceLabel = "Reader",
            unlocked = false
        )
        val grant = AdbCommandAccess.Authorization(
            id = "grant",
            deviceId = "/dev/block/sda",
            deviceLabel = "Reader",
            capabilities = emptySet(),
            connection = original,
            authorizedVolumeIds = setOf(authVol.id)
        )
        assertTrue(AdbCommandAccess.isVolumeAllowed(grant, authVol.copy(unlocked = true)))
        val swapped = authVol.copy(guid = "22222222-2222-2222-2222-222222222222", label = "Card B")
        assertFalse(AdbCommandAccess.isVolumeAllowed(grant, swapped))
    }
}
