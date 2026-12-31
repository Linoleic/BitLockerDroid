package com.bitlockerdroid.service

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import com.bitlockerdroid.usb.UsbStorageManager
import java.util.concurrent.Executors

internal object UsbDetach {
    private val queue = UsbDetachQueue<UsbDevice>(
        ProcessSessionTransition.gate,
        Executors.newSingleThreadExecutor { Thread(it, "BitLocker-UsbDetachCleanup") },
        { it.deviceId },
        UsbStorageManager::onDeviceDetached,
        UnlockManager::cleanupDetached,
        { Log.w("UsbDetach", "USB cleanup failed", it) }
    )

    fun isStorage(device: UsbDevice) =
        device.deviceClass == UsbConstants.USB_CLASS_MASS_STORAGE ||
            (0 until device.interfaceCount).any {
                device.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE
            }

    private fun inventory(context: Context): Set<Int>? = try {
        context.getSystemService(UsbManager::class.java)?.deviceList?.values
            ?.filter(::isStorage)?.mapTo(mutableSetOf()) { it.deviceId }
    } catch (e: RuntimeException) {
        Log.w("UsbDetach", "USB inventory unavailable", e)
        null
    }

    fun attached(context: Context) {
        inventory(context)?.let(queue::connected)
    }

    /** Never infer physical removal from an unavailable inventory or stale intent. */
    fun report(context: Context, device: UsbDevice?): Boolean {
        val remaining = inventory(context)
        val storage = device?.takeIf(::isStorage)
        queue.report(remaining, storage)
        return remaining?.isEmpty() == true
    }

    fun awaitIdle() = ProcessSessionTransition.gate.awaitUsbCleanup()
}
