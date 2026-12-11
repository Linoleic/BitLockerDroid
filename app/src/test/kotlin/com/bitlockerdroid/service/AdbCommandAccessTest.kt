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
}
