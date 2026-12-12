package com.bitlockerdroid.service

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal fun storageDeviceIds(context: Context): Set<String> {
    val usb = context.getSystemService(UsbManager::class.java)
    return usb?.deviceList?.values.orEmpty().filter { device ->
        device.deviceClass == UsbConstants.USB_CLASS_MASS_STORAGE ||
            (0 until device.interfaceCount).any { device.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE }
    }.map { "${it.deviceId}:${it.deviceName}:${it.vendorId}:${it.productId}" }.toSet()
}

/** Scan I/O is serialized by the detector. USB broadcasts must never wait on its lock. */
internal class RootScanRecovery {
    class Ticket(val generation: Long, val devices: Set<String>)

    private var generation = 0L
    private var pending: Ticket? = null
    private val warning = MutableStateFlow(false)
    val incomplete = warning.asStateFlow()

    @Synchronized fun invalidate() {
        generation++
        warning.value = false
        pending = null
    }

    @Synchronized fun generation() = generation
    @Synchronized fun current(epoch: Long) = epoch == generation

    // Only a foreground scan can arm a retry. A second failed background scan
    // at startup must neither replace the foreground ticket nor create its own.
    @Synchronized fun finish(epoch: Long, failed: Boolean, uiDevices: Set<String>?): Ticket? {
        if (epoch != generation) return null
        warning.value = failed
        if (!failed || uiDevices != null) pending = null
        if (!failed || uiDevices.isNullOrEmpty()) return null
        return Ticket(epoch, uiDevices).also { pending = it }
    }

    @Synchronized fun consume(ticket: Ticket, devices: Set<String>): Boolean {
        if (ticket !== pending || ticket.generation != generation) return false
        pending = null
        if (ticket.devices != devices) {
            invalidate()
            return false
        }
        return true
    }
}
