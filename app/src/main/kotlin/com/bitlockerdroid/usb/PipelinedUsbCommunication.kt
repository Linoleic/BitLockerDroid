package com.bitlockerdroid.usb

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.util.Log
import me.jahnen.libaums.core.usb.UsbCommunication
import java.io.IOException
import java.nio.ByteBuffer

/** Synchronous USB Bulk-Only Transport (BOT) communication, capped at 16KB per transfer. */
class PipelinedUsbCommunication internal constructor(
    private val deviceConnection: UsbDeviceConnection,
    override val usbInterface: UsbInterface,
    override val inEndpoint: UsbEndpoint,
    override val outEndpoint: UsbEndpoint,
    private val claimGuard: UsbClaimGuard,
    private val forceClaim: Boolean = true
) : UsbCommunication {

    internal class InterfaceBusy : IOException("USB interface already owned")

    companion object {
        private const val TAG = "PipelinedUsbComm"
        private const val TRANSFER_TIMEOUT = 5000

        init {
            try {
                System.loadLibrary("usb-lib")
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "Could not load usb-lib for PipelinedUsbCommunication", e)
            }
        }

        @JvmStatic
        private external fun nativeBulkTransfer(fd: Int, endpoint: Int, bytes: ByteArray, length: Int, timeoutMs: Int): Int

        @JvmStatic
        private external fun nativeUsbSpeed(fd: Int): Int

        @JvmStatic
        private external fun nativeResetDevice(fd: Int): Boolean

        @JvmStatic
        private external fun nativeClearHalt(fd: Int, endpoint: Int): Boolean
    }

    @Volatile
    private var isClosed = false

    private var resetStage = 0
    private val transport = UsbBotTransport(
        transfer = { input, bytes, length, timeout ->
            val endpoint = if (input) inEndpoint.address else outEndpoint.address
            val started = System.nanoTime()
            val result = nativeBulkTransfer(deviceConnection.fileDescriptor, endpoint, bytes, length, timeout)
            if (result <= 0) Log.w(TAG, "bulk ${if (input) "IN" else "OUT"}: endpoint=$endpoint requested=$length " +
                "result=$result errno=${if (result < 0) -result else 0} elapsedMs=${(System.nanoTime() - started) / 1_000_000} timeoutMs=$timeout")
            result
        },
        clearInHalt = { nativeClearHalt(deviceConnection.fileDescriptor, inEndpoint.address) },
        log = { Log.w(TAG, it) }
    )
    internal val isTransportHealthy: Boolean get() = transport.healthy

    init {
        Log.i(TAG, "Claiming BOT interface ${usbInterface.id} before selecting alternate")
        val claimed = claimGuard.claim { deviceConnection.claimInterface(usbInterface, forceClaim) }
        if (!claimed) {
            if (!forceClaim) throw InterfaceBusy()
            throw IOException("Could not claim USB interface ${usbInterface.id}")
        }
        // Claiming uses only the interface ID. Select the BOT alternate explicitly,
        // especially after the kernel has used a UAS alternate in root mode.
        if (!deviceConnection.setInterface(usbInterface)) {
            deviceConnection.releaseInterface(usbInterface)
            throw IOException("Could not select USB alternate ${usbInterface.alternateSetting}")
        }
        Log.i(TAG, "Selected BOT interface ${usbInterface.id} alternate ${usbInterface.alternateSetting}")
    }

    /** Queries BOT GET_MAX_LUN (0xA1 / 0xFE) safely; returns 0 on STALL, timeout, or invalid replies. */
    @Synchronized
    internal fun queryMaxLun(timeoutMs: Int = 300): Int {
        if (isClosed) return 0
        val buf = ByteArray(1)
        val result = runCatching {
            deviceConnection.controlTransfer(0xA1, 0xFE, 0, usbInterface.id, buf, 1, timeoutMs)
        }.getOrDefault(-1)
        return UsbLunSupport.parseMaxLun(result, buf[0])
    }

    /** Called once before publishing the holder, never during storage transfers. */
    internal fun readLink(deviceName: String? = null): UsbLink {
        val speed = nativeUsbSpeed(deviceConnection.fileDescriptor)
        val bos = runCatching {
            val raw = deviceConnection.rawDescriptors
            if (raw.size < 18 || ((raw[3].toInt() and 255) * 256 + (raw[2].toInt() and 255)) < 0x0201) null
            else UsbBos.read { bytes ->
                deviceConnection.controlTransfer(0x80, 6, 0x0f00, 0, bytes, bytes.size, 180)
            }
        }.getOrNull()
        return UsbLink.fromHost(speed, inEndpoint.maxPacketSize, bos, UsbLink.readHostMaximum(deviceName))
    }

    @Synchronized
    override fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray,
        length: Int
    ): Int {
        if (isClosed) throw IOException("Device connection is closed")
        val result = deviceConnection.controlTransfer(requestType, request, value, index, buffer, length, TRANSFER_TIMEOUT)
        if (result == 0) {
            if (requestType == 0x21 && request == 0xff) resetStage = 1
            if (requestType == 0x02 && request == 1 && value == 0 && resetStage != 0) {
                if (index == inEndpoint.address) resetStage = resetStage or 2
                if (index == outEndpoint.address) resetStage = resetStage or 4
                if (resetStage == 7) { transport.resetAfterBotRecovery(); resetStage = 0 }
            }
        }
        return result
    }

    @Synchronized
    @Throws(IOException::class)
    override fun bulkInTransfer(dest: ByteBuffer): Int {
        if (isClosed) throw IOException("Device connection is closed")
        return transport.bulkIn(dest)
    }

    @Synchronized
    @Throws(IOException::class)
    override fun bulkOutTransfer(src: ByteBuffer): Int {
        if (isClosed) throw IOException("Device connection is closed")
        return transport.bulkOut(src)
    }

    @Synchronized
    override fun resetDevice() {
        if (isClosed) throw IOException("Device connection is closed")
        claimGuard.checkAvailable()
        Log.i(TAG, "Resetting USB device interface ${usbInterface.id}")
        try {
            deviceConnection.releaseInterface(usbInterface)
        } catch (_: Exception) {}
        val resetOk = nativeResetDevice(deviceConnection.fileDescriptor)
        if (!resetOk) {
            Log.w(TAG, "nativeResetDevice returned false")
        }
        val claimOk = claimGuard.claim { deviceConnection.claimInterface(usbInterface, forceClaim) }
        if (!claimOk) {
            throw IOException("Could not reclaim interface after reset")
        }
        if (!deviceConnection.setInterface(usbInterface)) {
            throw IOException("Could not select BOT alternate after reset")
        }
        transport.resetAfterBotRecovery()
        resetStage = 0
    }

    @Synchronized
    override fun clearFeatureHalt(endpoint: UsbEndpoint) {
        if (isClosed) throw IOException("Device connection is closed")
        Log.i(TAG, "Clearing halt on endpoint ${endpoint.address}")
        val clearOk = nativeClearHalt(deviceConnection.fileDescriptor, endpoint.address)
        if (!clearOk) {
            Log.w(TAG, "nativeClearHalt returned false for endpoint ${endpoint.address}")
            throw IOException("Could not clear USB halt on endpoint ${endpoint.address}")
        }
        if (resetStage != 0) {
            if (endpoint.address == inEndpoint.address) resetStage = resetStage or 2
            if (endpoint.address == outEndpoint.address) resetStage = resetStage or 4
            if (resetStage == 7) {
                transport.resetAfterBotRecovery()
                resetStage = 0
            }
        }
    }

    /** Reset this verified idle bridge while usbfs still owns its BOT interface. */
    @Synchronized
    internal fun resetForKernelHandoff() {
        if (isClosed) throw IOException("USB connection is already closed")
        if (!nativeResetDevice(deviceConnection.fileDescriptor)) {
            throw IOException("USB device reset failed")
        }
        Log.i(TAG, "Single-device kernel handoff reset completed")
        // Do not release before reset: releaseInterface reconnects the kernel driver,
        // which can immediately start UAS discovery.
        isClosed = true
        val released = try {
            deviceConnection.releaseInterface(usbInterface)
        } finally {
            deviceConnection.close()
        }
        // A successful device reset can already reconnect the kernel driver and
        // invalidate the old usbfs claim. Closing the connection is still required.
        if (!released) Log.i(TAG, "USB claim no longer held after reset; connection closed")
    }

    @Synchronized
    override fun close() {
        if (isClosed) return
        isClosed = true
        try { deviceConnection.releaseInterface(usbInterface) } catch (_: Exception) {}
        try { deviceConnection.close() } catch (_: Exception) {}
    }
}
