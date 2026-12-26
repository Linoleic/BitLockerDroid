package com.bitlockerdroid.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.bitlockerdroid.service.BitLockerDetector
import com.bitlockerdroid.service.UnlockManager
import com.bitlockerdroid.service.MountedFileSystem
import com.bitlockerdroid.util.DeviceIdentity
import com.bitlockerdroid.util.LogFile
import me.jahnen.libaums.core.driver.scsi.ScsiBlockDevice
import me.jahnen.libaums.core.usb.UsbCommunication
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * Non-Root USB Mass Storage Manager.
 *
 * Provides userspace USB Host BOT (Bulk-Only Transport) access to BitLocker
 * drives without requiring root / su. Discovers MBR, EBR (extended/logical),
 * and GPT partitions, extracts BitLocker metadata, and bridges decrypted
 * I/O to native dislocker via high-performance Unix domain socketpairs.
 */
object UsbStorageManager {

    private const val TAG = "UsbStorageManager"
    const val ACTION_USB_PERMISSION = "com.bitlockerdroid.USB_PERMISSION"

    data class UsbPartitionInfo(
        val deviceId: Int,
        val partitionIndex: Int,
        val startLba: Long,
        val sectorCount: Long,
        val sectorSize: Int,
        val devicePath: String,
        val guid: String?,
        val recoveryKeyId: String?,
        val vendor: String,
        val model: String,
        val lun: Int = 0
    )

    data class UsbDeviceConnectionHolder(
        val usbDevice: UsbDevice,
        val connection: UsbDeviceConnection,
        val communication: UsbCommunication,
        val scsiDevice: ScsiBlockDevice,
        val link: UsbLink,
        val partitions: MutableList<UsbPartitionInfo> = mutableListOf(),
        val scsiDevices: MutableMap<Int, ScsiBlockDevice> = ConcurrentHashMap(mapOf(0 to scsiDevice)),
        val maxLun: Int = 0,
        val scsiLock: Any = Any()
    ) {
        /** Once BitLocker paths are discovered, keep them stable until physical detach. */
        @Volatile
        var hasCachedBitLockerPartitions: Boolean = false

        // A manual refresh requested while a worker is active waits for the next idle scan.
        @Volatile
        var refreshSlots: Boolean = false

        @Volatile
        var transportHealthy: Boolean = true
            get() = field && (communication as? PipelinedUsbCommunication)?.isTransportHealthy != false
    }

    class UsbSession(
        val nativeFd: Int,
        val workerPfd: ParcelFileDescriptor,
        val worker: UsbBlockDeviceWorker,
        private val onClose: (() -> Unit)? = null
    ) : AutoCloseable {
        private val isClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val isTransportHealthy: Boolean get() = worker.partitionDriver.isTransportHealthy

        override fun close() {
            if (!isClosed.compareAndSet(false, true)) return
            try {
                onClose?.invoke()
            } catch (_: Exception) {}
            worker.closeWorker()
            try { workerPfd.close() } catch (_: Exception) {}
            try { worker.join(2000) } catch (_: Exception) {}
        }
    }

    /** Cache of active USB device connections by deviceId */
    private val activeDevices = ConcurrentHashMap<Int, UsbDeviceConnectionHolder>()
    /** Do not wake an explicitly stopped attachment on the next scan. */
    private val ejectedDeviceIds = ConcurrentHashMap.newKeySet<Int>()
    /** Individually ejected LUNs (deviceId to lun) when other LUNs on the same USB device stay active. */
    private val ejectedLuns = ConcurrentHashMap.newKeySet<Pair<Int, Int>>()

    fun getActiveHolder(deviceId: Int): UsbDeviceConnectionHolder? = activeDevices[deviceId]
    fun findHolderForDevice(usbDevice: UsbDevice): UsbDeviceConnectionHolder? = activeDevices[usbDevice.deviceId]
    fun getAnyActiveHolder(): UsbDeviceConnectionHolder? = activeDevices.values.firstOrNull()

    /** A health query must never interrupt a filesystem session or race a new one opening. */
    fun <T> withIdleDeviceProbe(deviceId: Int, probe: (UsbDeviceConnectionHolder) -> T): T? =
        synchronized(activeSessionLock) {
            val holder = activeDevices[deviceId] ?: return@synchronized null
            if (!holder.transportHealthy || activeSessions.keys.any { it.startsWith("usb://$deviceId/") }) {
                return@synchronized null
            }
            synchronized(holder.scsiLock) { probe(holder) }
        }

    /** Cache of discovered BitLocker USB partitions by devicePath */
    private val discoveredPartitions = ConcurrentHashMap<String, UsbPartitionInfo>()

    /** Active worker sessions by devicePath */
    private val activeSessions = ConcurrentHashMap<String, UsbSession>()
    private val activeSessionLock = Any()

    fun getConnectedPartitionPaths(): List<String> {
        val connectedIds = activeDevices.keys
        return discoveredPartitions.keys.filter { path ->
            val devId = path.removePrefix("usb://").substringBefore('/').toIntOrNull()
            devId != null && connectedIds.contains(devId)
        }
    }

    fun getPartitionInfo(devicePath: String): UsbPartitionInfo? = discoveredPartitions[devicePath]

    /** Devices probed or system-mounted and confirmed to contain NO BitLocker partitions. Keyed by UsbDevice.deviceId */
    private val nonBitLockerDeviceIds = ConcurrentHashMap.newKeySet<Int>()

    /** Devices where USB permission was denied by the user. Keyed by UsbDevice.deviceId */
    private val deniedDeviceIds = ConcurrentHashMap.newKeySet<Int>()

    private val permissionQueue = UsbPermissionQueue()

    private val scanLock = Any()

    private data class PartitionDiscoveryResult(
        val partitions: List<UsbPartitionInfo>,
        val completed: Boolean,
        val layout: UsbDiskLayout? = null,
    )

    private data class RawPartitionDiscoveryResult(
        val partitions: List<RawPartition>,
        val completed: Boolean,
        val extendedIndex: Int? = null,
    )

    private fun canTakeOver(context: Context, device: UsbDevice): Boolean =
        UsbMountSnapshot.read(context).state(device.deviceName) == UsbMountSnapshot.State.FREE

    fun onPermissionDenied(device: UsbDevice) {
        onPermissionResult(null, device, granted = false)
    }

    fun onPermissionResult(context: Context?, device: UsbDevice?, granted: Boolean) {
        if (!granted && device != null) {
            val devKey = "${device.vendorId}:${device.productId}"
            LogFile.write("app", "UsbStorageManager: USB permission denied by user for $devKey (id=${device.deviceId}, ${device.deviceName})")
            deniedDeviceIds.add(device.deviceId)
        }
        if (granted) {
            permissionQueue.onResult(device?.deviceId, emptyList(), dispatchNext = false)
            return
        }
        val usbManager = context?.getSystemService(Context.USB_SERVICE) as? UsbManager
        if (context == null || usbManager == null) {
            permissionQueue.onResult(device?.deviceId, emptyList(), dispatchNext = false)
            return
        }
        val eligible = try {
            usbManager.deviceList.values
                .filter {
                    isMassStorageDevice(it) &&
                        it.deviceId !in ejectedDeviceIds &&
                        it.deviceId !in deniedDeviceIds &&
                        it.deviceId !in nonBitLockerDeviceIds &&
                        !usbManager.hasPermission(it) &&
                        canTakeOver(context, it)
                }
                .associateBy { it.deviceId }
        } catch (_: Exception) {
            emptyMap()
        }
        val nextId = permissionQueue.onResult(device?.deviceId, eligible.keys, dispatchNext = true)
        if (nextId != null) {
            eligible[nextId]?.let { dispatchPermissionRequest(context, usbManager, it) }
        }
    }

    fun onManualRescan() {
        nonBitLockerDeviceIds.clear()
        activeDevices.values.filter { it.maxLun > 0 || !it.transportHealthy }.forEach { it.refreshSlots = true }
        permissionQueue.clearInFlight()
    }

    /**
     * Checks if a UsbDevice implements USB Mass Storage Class (BOT).
     */
    fun isMassStorageDevice(device: UsbDevice): Boolean {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                iface.interfaceSubclass == 0x06 && // SCSI transparent command set
                iface.interfaceProtocol == 0x50 // Bulk-Only Transport (BOT)
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Finds the primary Mass Storage interface and Bulk IN/OUT endpoints.
     */
    private fun findMassStorageInterface(device: UsbDevice): Triple<UsbInterface, UsbEndpoint, UsbEndpoint>? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                iface.interfaceSubclass == 0x06 &&
                iface.interfaceProtocol == 0x50
            ) {
                var inEp: UsbEndpoint? = null
                var outEp: UsbEndpoint? = null
                for (j in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(j)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN && inEp == null) {
                            inEp = ep
                        } else if (ep.direction == UsbConstants.USB_DIR_OUT && outEp == null) {
                            outEp = ep
                        }
                    }
                }
                if (inEp != null && outEp != null) {
                    return Triple(iface, inEp, outEp)
                }
            }
        }
        return null
    }

    private fun dispatchPermissionRequest(context: Context, usbManager: UsbManager, device: UsbDevice): Boolean {
        if (!canTakeOver(context, device)) {
            permissionQueue.onResult(device.deviceId, emptyList(), dispatchNext = false)
            return false
        }
        LogFile.write("app", "Requesting USB permission for ${device.deviceName} (id=${device.deviceId}, vid=${device.vendorId}, pid=${device.productId})")
        val intent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(context.packageName)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(context, device.deviceId, intent, flags)
        usbManager.requestPermission(device, pendingIntent)
        return true
    }

    /**
     * Requests USB permission from the user for the specified device.
     */
    fun requestPermission(context: Context, device: UsbDevice) {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        // An explicit retry must also lift scan suppression from an earlier denial.
        if (usbManager.hasPermission(device) || !canTakeOver(context, device)) return
        deniedDeviceIds.remove(device.deviceId)
        dispatchPermissionRequest(context, usbManager, device)
    }

    fun requestNextPermission(context: Context): Boolean {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        val ungranted = try {
            usbManager.deviceList.values
                .filter {
                    isMassStorageDevice(it) &&
                        it.deviceId !in ejectedDeviceIds &&
                        !usbManager.hasPermission(it) && canTakeOver(context, it)
                }
                .associateBy { it.deviceId }
        } catch (_: Exception) {
            return false
        }
        val (nextId, liftedDenial) = permissionQueue.requestExplicit(ungranted.keys, deniedDeviceIds.toSet())
        if (nextId == null) return false
        if (liftedDenial) {
            deniedDeviceIds.remove(nextId)
        }
        val target = ungranted[nextId] ?: return false
        return dispatchPermissionRequest(context, usbManager, target)
    }

    /**
     * Scans all connected USB devices for BitLocker partitions.
     * Returns list of discovered BitLocker partition descriptors.
     */
    fun scanUsbDevices(context: Context, requestPermissions: Boolean = true): List<UsbPartitionInfo> {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return emptyList()
        val deviceList = try { usbManager.deviceList } catch (e: Exception) {
            Log.e(TAG, "Failed to get USB device list", e)
            return emptyList()
        }

        val results = mutableListOf<UsbPartitionInfo>()
        val currentDeviceIds = deviceList.values.filter { isMassStorageDevice(it) }.map { it.deviceId }.toSet()
        ejectedDeviceIds.retainAll(currentDeviceIds)
        ejectedLuns.removeIf { (devId, _) -> devId !in currentDeviceIds }

        // Clean up detached devices
        for ((devId, _) in activeDevices) {
            if (!currentDeviceIds.contains(devId)) {
                LogFile.write("app", "UsbStorageManager: device $devId detached, cleaning up")
                closeDevice(devId)
            }
        }
        nonBitLockerDeviceIds.retainAll(currentDeviceIds)
        deniedDeviceIds.retainAll(currentDeviceIds)
        permissionQueue.retainAttached(currentDeviceIds)
        val ungrantedEligible = LinkedHashMap<Int, UsbDevice>()
        val mounts = UsbMountSnapshot.read(context)

        for (device in deviceList.values) {
            if (!isMassStorageDevice(device)) continue
            if (device.deviceId in ejectedDeviceIds) continue

            val devKey = "${device.vendorId}:${device.productId}"

            // A successfully identified holder remains authoritative until detach. In particular,
            // do this before VID:PID and Android-mount filters so a later system mount of a sibling
            // partition cannot hide already discovered BitLocker paths.
            val cachedHolder = activeDevices[device.deviceId]
            if (cachedHolder?.hasCachedBitLockerPartitions == true) {
                val cached = synchronized(scanLock) {
                    if (cachedHolder.refreshSlots && activeDevices[device.deviceId] === cachedHolder &&
                        mounts.state(device.deviceName) == UsbMountSnapshot.State.FREE) {
                        refreshIdleSlots(cachedHolder)
                    }
                    cachedHolder.partitions.toList().ifEmpty {
                        discoveredPartitions.values.filter { it.deviceId == device.deviceId }
                    }
                }
                results.addAll(cached)
                LogFile.write("app", "UsbStorageManager: reusing ${cached.size} cached BitLocker partitions for USB device ${device.deviceId} until detach")
                continue
            }

            // If already verified to be an unencrypted/non-BitLocker drive, leave it to the Android OS
            if (nonBitLockerDeviceIds.contains(device.deviceId)) {
                continue
            }

            // If user previously denied USB permission for this drive, do not ask again
            if (deniedDeviceIds.contains(device.deviceId)) {
                continue
            }

            // A mounted sibling is a temporary ownership conflict, not proof of an empty disk.
            val ownership = mounts.state(device.deviceName)
            if (ownership != UsbMountSnapshot.State.FREE) {
                LogFile.write("app", "USB takeover blocked for ${device.deviceName}: $ownership")
                continue
            }

            if (!usbManager.hasPermission(device)) {
                if (requestPermissions) {
                    LogFile.write("app", "UsbStorageManager: device ${device.deviceName} ($devKey) has no permission, queueing request")
                    ungrantedEligible[device.deviceId] = device
                }
                continue
            }

            synchronized(scanLock) {
                try {
                    val holder = getOrCreateDeviceHolder(context.applicationContext, usbManager, device)
                    if (holder == null) {
                        LogFile.write("app", "UsbStorageManager: failed to initialize SCSI driver for ${device.deviceName}")
                        return@synchronized
                    }

                    // Do not issue fresh BOT transactions while a native session is using this device.
                    // Return the cached scan so detection keeps these paths present.
                    if (holder.hasCachedBitLockerPartitions || hasActiveSessionForDevice(device.deviceId)) {
                        val cached = holder.partitions.toList().ifEmpty {
                            discoveredPartitions.values.filter { it.deviceId == device.deviceId }
                        }
                        results.addAll(cached)
                        LogFile.write("app", "UsbStorageManager: skipping partition rescan for USB device ${device.deviceId}; reusing ${cached.size} cached BitLocker partitions")
                        return@synchronized
                    }

                    // Discovery shares the SCSI lock with partition workers; partial I/O errors are
                    // tracked separately so they cannot be mistaken for a confirmed empty disk.
                    if (holder.refreshSlots && !holder.transportHealthy) {
                        recoverIdleTransport(holder)
                        if (!holder.transportHealthy) holder.refreshSlots = false
                    }
                    val discovery = discoverPartitions(holder)

                    if (UsbPartitionScanPolicy.isConfirmedEmpty(discovery.completed, discovery.partitions.size)) {
                        val closedAsEmpty = synchronized(activeSessionLock) {
                            val sessionStartedDuringScan = activeSessions.keys.any {
                                it.startsWith("usb://${device.deviceId}/")
                            }
                            if (sessionStartedDuringScan) {
                                false
                            } else {
                                LogFile.write("app", "UsbStorageManager: device ${device.deviceName} ($devKey) has NO BitLocker partitions. Releasing interface so Android OS can mount it.")
                                nonBitLockerDeviceIds.add(device.deviceId)
                                closeDevice(device.deviceId)
                                true
                            }
                        }
                        if (!closedAsEmpty) {
                            val cached = holder.partitions.toList().ifEmpty {
                                discoveredPartitions.values.filter { it.deviceId == device.deviceId }
                            }
                            results.addAll(cached)
                            LogFile.write("app", "UsbStorageManager: a USB session started during an empty scan; preserving the active holder and cached partitions for ${device.deviceId}")
                        }
                        return@synchronized
                    }

                    if (!discovery.completed) {
                        LogFile.write("app", "UsbStorageManager: incomplete partition scan for ${device.deviceName} ($devKey); keeping cached partitions and retrying on a later scan")
                    } else {
                        val currentPaths = discovery.partitions.mapTo(HashSet()) { it.devicePath }
                        holder.partitions.filter { it.devicePath !in currentPaths }.forEach { stale ->
                            discoveredPartitions.remove(stale.devicePath)
                            DeviceIdentity.invalidate(stale.devicePath)
                        }
                    }

                    val partitions = if (discovery.completed) {
                        discovery.partitions
                    } else {
                        (discovery.partitions + holder.partitions).distinctBy { it.devicePath }
                    }
                    holder.partitions.clear()
                    holder.partitions.addAll(partitions)
                    if (partitions.isNotEmpty()) {
                        // Discovery itself happens before openSession can see a published path.
                        // Set this before publishing paths to prevent later scans from racing the
                        // native auto-unlock/openSession setup window.
                        holder.hasCachedBitLockerPartitions = true
                    }

                    for (p in partitions) {
                        discoveredPartitions[p.devicePath] = p
                        DeviceIdentity.invalidate(p.devicePath)
                        results.add(p)
                        LogFile.write("app", "UsbStorageManager: BitLocker partition found -> ${p.devicePath} guid=${p.guid} rkId=${p.recoveryKeyId}")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error scanning USB device ${device.deviceName}", e)
                }
            }
        }

        if (requestPermissions && ungrantedEligible.isNotEmpty()) {
            permissionQueue.enqueueAndPoll(ungrantedEligible.keys)?.let { nextId ->
                ungrantedEligible[nextId]?.let { dispatchPermissionRequest(context, usbManager, it) }
            }
        }

        return results
    }

    private fun hasActiveSessionForDevice(deviceId: Int): Boolean = synchronized(activeSessionLock) {
        activeSessions.keys.any { it.startsWith("usb://$deviceId/") }
    }

    internal fun checkTakeoverTarget(device: UsbDevice) {
        check(findMassStorageInterface(device) != null && device.deviceId !in ejectedDeviceIds)
        val interfaces = (0 until device.interfaceCount).map(device::getInterface)
        check(interfaces.map { it.id }.distinct().size == 1) { "Composite device" }
        val uas = interfaces.any { it.interfaceProtocol == 0x62 }
        check(!uas || UsbKernelHandoffPolicy.needsReset(device.vendorId, device.productId, true)) {
            "Unverified UAS bridge"
        }
        check(activeDevices[device.deviceId] == null && stoppedSlots(device.deviceId).isEmpty())
    }

    /** The caller owns the admission gate. Do not enumerate, prompt for or reset other disks. */
    internal fun claimReleasedDisk(
        context: Context, device: UsbDevice, sameAttachment: () -> Boolean
    ): UsbDiskLayout? = synchronized(scanLock) {
        checkTakeoverTarget(device)
        val manager = checkNotNull(context.getSystemService(UsbManager::class.java))
        val guard = UsbClaimGuard {
            if (!sameAttachment() || !manager.hasPermission(device)) UsbMountSnapshot.State.UNKNOWN
            else UsbMountSnapshot.read(context).ownership(device.deviceName)
        }
        val holder = checkNotNull(getOrCreateDeviceHolder(context, manager, device, guard)) { "USB claim failed" }
        check(holder.maxLun == 0 && holder.scsiDevices.keys == setOf(0)) { "Multiple LUNs" }
        val discovery = discoverPartitions(holder)
        check(discovery.completed && discovery.partitions.isNotEmpty() && holder.transportHealthy) {
            "No complete BitLocker layout"
        }
        check(sameAttachment())
        holder.partitions.addAll(discovery.partitions)
        holder.hasCachedBitLockerPartitions = true
        for (part in discovery.partitions) {
            discoveredPartitions[part.devicePath] = part
            DeviceIdentity.invalidate(part.devicePath)
        }
        discovery.layout
    }

    /** Explicit return only. A non-forced claim fails if Android has already rebound. */
    internal fun recoverReleasedInterface(
        context: Context, device: UsbDevice, available: () -> Boolean
    ): Boolean = synchronized(scanLock) {
        checkTakeoverTarget(device)
        check(!hasActiveSessionForDevice(device.deviceId))
        val usb = checkNotNull(context.getSystemService(UsbManager::class.java))
        val guard = UsbClaimGuard {
            if (available() && usb.hasPermission(device)) UsbMountSnapshot.State.FREE
            else UsbMountSnapshot.State.UNKNOWN
        }
        val (iface, input, output) = checkNotNull(findMassStorageInterface(device))
        guard.checkAvailable()
        val connection = checkNotNull(usb.openDevice(device))
        try {
            val comm = try {
                PipelinedUsbCommunication(connection, iface, input, output, guard, forceClaim = false)
            } catch (_: PipelinedUsbCommunication.InterfaceBusy) {
                return@synchronized false
            }
            try {
                guard.checkAvailable()
                check(comm.queryMaxLun() == 0)
                check(ScsiCacheSync(comm::bulkOutTransfer, comm::bulkInTransfer,
                    { LogFile.write("app", "USB recovery: $it") }).synchronize()) { "Cache sync failed" }
                guard.checkAvailable()
                val uas = (0 until device.interfaceCount).any { device.getInterface(it).interfaceProtocol == 0x62 }
                if (UsbKernelHandoffPolicy.needsReset(device.vendorId, device.productId, uas)) {
                    comm.resetForKernelHandoff()
                }
                LogFile.write("app", "USB recovery: idle interface synchronized for ${device.deviceId}")
            } finally {
                comm.close()
            }
            true
        } finally {
            connection.close()
        }
    }

    /** Keep ownership on a sync error. No START STOP, offline or unrelated session cleanup. */
    internal fun returnClaimedDisk(context: Context, device: UsbDevice) {
        synchronized(scanLock) {
            synchronized(activeSessionLock) {
                val id = device.deviceId
                val holder = activeDevices[id] ?: return
                check(holder.usbDevice.deviceName == device.deviceName && !hasActiveSessionForDevice(id))
                check(UsbMountSnapshot.read(context).ownership(device.deviceName) == UsbMountSnapshot.State.FREE)
                synchronized(holder.scsiLock) {
                    val comm = holder.communication
                    if (holder.hasCachedBitLockerPartitions) {
                        check(holder.transportHealthy && holder.maxLun == 0)
                        check(ScsiCacheSync(comm::bulkOutTransfer, comm::bulkInTransfer,
                            { LogFile.write("app", "USB return: $it") }).synchronize()) { "Cache sync failed" }
                        LogFile.write("app", "USB return: cache sync confirmed for $id")
                    }
                    if (UsbKernelHandoffPolicy.needsReset(device.vendorId, device.productId, exposesUas(holder))) {
                        (comm as PipelinedUsbCommunication).resetForKernelHandoff()
                    }
                }
                closeDevice(id)
            }
        }
    }

    private fun getOrCreateDeviceHolder(
        context: Context, usbManager: UsbManager, device: UsbDevice,
        guard: UsbClaimGuard = UsbClaimGuard { UsbMountSnapshot.read(context).state(device.deviceName) }
    ): UsbDeviceConnectionHolder? {
        activeDevices[device.deviceId]?.let { return it }

        val mscInfo = findMassStorageInterface(device) ?: return null
        val (iface, inEp, outEp) = mscInfo

        guard.checkAvailable()
        val conn = usbManager.openDevice(device) ?: run {
            Log.e(TAG, "Failed to open UsbDeviceConnection for ${device.deviceName}")
            return null
        }

        var comm: UsbCommunication? = null
        try {
            Log.i(TAG, "Initializing PipelinedUsbCommunication for ${device.deviceName}")
            // A failed claim/alternate selection must not be bypassed by opening a
            // second connection. The outer failure handler owns cleanup of conn.
            val communication = PipelinedUsbCommunication(conn, iface, inEp, outEp, guard)
            comm = communication

            val maxLun = communication.queryMaxLun()
            val readyLuns = LinkedHashMap<Int, ScsiBlockDevice>()

            if (maxLun == 0) {
                if (0 in stoppedSlots(device.deviceId)) {
                    communication.close()
                    return null
                }
                val scsi = ScsiBlockDevice(communication, 0)
                try {
                    scsi.init()
                } catch (initializationError: Exception) {
                    // Recovery is only safe before this holder is published and while this device has
                    // no worker session. Use the BOT class reset, never UsbCommunication.resetDevice(),
                    // which issues a device-wide USB reset in libaums.
                    if (hasActiveSessionForDevice(device.deviceId)) {
                        throw initializationError
                    }

                    Log.w(TAG, "SCSI initialization failed for ${device.deviceName}; attempting one BOT reset and retry", initializationError)
                    try {
                        resetBotTransport(communication)
                        scsi.init()
                    } catch (recoveryError: Exception) {
                        initializationError.addSuppressed(recoveryError)
                        throw initializationError
                    }
                }
                readyLuns[0] = scsi
            } else {
                Log.i(TAG, "Multi-LUN device ${device.deviceName} reports maxLun=$maxLun")
                readyLuns.putAll(UsbLunPolicy.discoverReadySlots(
                    maxLun = maxLun,
                    healthy = { communication.isTransportHealthy },
                    // Holder is not published yet and no worker may own this device.
                    recover = { recoverBotTransport(communication) },
                    initialize = { lun -> ScsiBlockDevice(communication, lun.toByte()).also { it.init() } },
                    onFailure = { lun, e -> Log.i(TAG, "LUN $lun on ${device.deviceName} unavailable (${e.message})") },
                    stopped = stoppedSlots(device.deviceId)
                ))
            }

            if (readyLuns.isEmpty()) {
                Log.w(TAG, "No ready LUNs on ${device.deviceName}")
                try { communication.close() } catch (_: Throwable) {}
                try { conn.close() } catch (_: Throwable) {}
                return null
            }

            val holder = UsbDeviceConnectionHolder(
                usbDevice = device,
                connection = conn,
                communication = communication,
                scsiDevice = readyLuns.values.first(),
                link = communication.readLink(device.deviceName),
                scsiDevices = ConcurrentHashMap(readyLuns),
                maxLun = maxLun
            )
            activeDevices[device.deviceId] = holder
            return holder
        } catch (e: Throwable) {
            try { comm?.close() } catch (_: Throwable) {}
            try { conn.close() } catch (_: Throwable) {}
            if (e !is Exception) throw e
            Log.e(TAG, "Failed to initialize UsbCommunication / ScsiBlockDevice", e)
            return null
        }
    }

    /** Runs libaums' standard BOT reset recovery without resetting the whole USB device. */
    private fun resetBotTransport(communication: UsbCommunication) {
        val result = communication.controlTransfer(
            0x21, // Host-to-device, class, interface
            0xFF, // Bulk-Only Mass Storage Reset
            0,
            communication.usbInterface.id,
            ByteArray(2),
            0,
        )
        if (result < 0) {
            throw java.io.IOException("Bulk-Only Mass Storage Reset failed (result=$result)")
        }

        communication.clearFeatureHalt(communication.inEndpoint)
        communication.clearFeatureHalt(communication.outEndpoint)
    }

    /** Reset only BOT framing. Never retry or replay the command that failed. */
    private fun recoverBotTransport(communication: PipelinedUsbCommunication): Boolean = try {
        resetBotTransport(communication)
        communication.isTransportHealthy
    } catch (e: Exception) {
        Log.w(TAG, "BOT reset recovery failed", e)
        false
    }

    /** Caller holds scanLock. Drain sessions before resetting the shared BOT channel. */
    private fun recoverIdleTransport(holder: UsbDeviceConnectionHolder) {
        synchronized(activeSessionLock) {
            val id = holder.usbDevice.deviceId
            val busy = activeSessions.keys.any { it.startsWith("usb://$id/") }
            if (!UsbLunPolicy.canRecover(busy, holder.transportHealthy)) return
            val communication = holder.communication as? PipelinedUsbCommunication ?: return
            synchronized(holder.scsiLock) {
                if (recoverBotTransport(communication)) holder.transportHealthy = true
            }
        }
    }

    private data class RawPartition(
        val index: Int,
        val startLba: Long,
        val sectorCount: Long,
        val sectorSize: Int = 512
    )

    /**
     * Parses MBR, EBR (logical chain), and GPT partition tables to discover all partitions.
     */
    private fun discoverPartitions(holder: UsbDeviceConnectionHolder): PartitionDiscoveryResult =
        synchronized(activeSessionLock) {
            if (hasActiveSessionForDevice(holder.usbDevice.deviceId)) {
                PartitionDiscoveryResult(emptyList(), completed = false)
            } else synchronized(holder.scsiLock) {
                discoverPartitionsLocked(holder)
            }
        }

    private fun stoppedSlots(deviceId: Int): Set<Int> =
        ejectedLuns.filter { it.first == deviceId }.mapTo(mutableSetOf()) { it.second }

    private fun reinitializeSlot(holder: UsbDeviceConnectionHolder, lun: Int): ScsiBlockDevice? {
        holder.scsiDevices.remove(lun)
        return try {
            val scsi = ScsiBlockDevice(holder.communication, lun.toByte())
            scsi.init()
            holder.scsiDevices[lun] = scsi
            scsi
        } catch (e: Exception) {
            Log.i(TAG, "LUN $lun on device ${holder.usbDevice.deviceId} remains unavailable: ${e.message}")
            null
        }
    }

    /** scanLock -> activeSessionLock -> scsiLock, as for eject and kernel handoff.
     * Never reinitialize a published partition or wake a stopped slot. */
    private fun refreshIdleSlots(holder: UsbDeviceConnectionHolder) = synchronized(activeSessionLock) {
        val dev = holder.usbDevice
        val id = dev.deviceId
        val busy = activeSessions.keys.any { it.startsWith("usb://$id/") }
        if (!busy && !holder.transportHealthy) {
            recoverIdleTransport(holder)
            if (!holder.transportHealthy) {
                holder.refreshSlots = false
                return@synchronized
            }
        }
        val targets = UsbLunPolicy.refreshTargets(
            holder.maxLun, holder.partitions.mapTo(mutableSetOf()) { it.lun },
            stoppedSlots(id), busy, holder.transportHealthy
        )
        if (busy || !holder.transportHealthy) return@synchronized
        holder.refreshSlots = false
        synchronized(holder.scsiLock) {
            for (lun in targets) {
                if (!holder.transportHealthy || activeDevices[id] !== holder) break
                try {
                    val scsi = reinitializeSlot(holder, lun)
                    if (scsi == null) {
                        // A not-ready LUN may have returned a valid failed CSW. Only a
                        // broken framing channel needs recovery before probing siblings.
                        if (!holder.transportHealthy) recoverIdleTransport(holder)
                        continue
                    }
                    val scan = discoverPartitionsForLun(dev, scsi, lun, dev.manufacturerName.orEmpty(),
                        dev.productName ?: "USB Drive")
                    if (!holder.transportHealthy) {
                        recoverIdleTransport(holder)
                        continue
                    }
                    for (part in scan.partitions) {
                        holder.hasCachedBitLockerPartitions = true
                        holder.partitions.add(part)
                        discoveredPartitions[part.devicePath] = part
                        DeviceIdentity.invalidate(part.devicePath)
                    }
                    scan.partitions.firstOrNull()?.let {
                        DeviceIdentity.invalidate(UsbPartitionPathSupport.parentDiskNode(it.devicePath))
                    }
                } catch (e: Exception) {
                    if (!holder.transportHealthy) recoverIdleTransport(holder)
                    Log.i(TAG, "LUN $lun on device $id remains unavailable: ${e.message}")
                }
            }
        }
    }

    private fun discoverPartitionsLocked(holder: UsbDeviceConnectionHolder): PartitionDiscoveryResult {
        if (!holder.transportHealthy) return PartitionDiscoveryResult(emptyList(), completed = false)
        val dev = holder.usbDevice
        val vendor = dev.manufacturerName ?: ""
        val model = dev.productName ?: "USB Drive"
        val bitlockerPartitions = mutableListOf<UsbPartitionInfo>()
        var allLunsCompleted = true
        var layout: UsbDiskLayout? = null

        // A prior incomplete scan may have left an idle holder without any published paths.
        if (holder.refreshSlots) {
            holder.refreshSlots = false
            for (lun in UsbLunPolicy.refreshTargets(holder.maxLun, emptySet(), stoppedSlots(dev.deviceId),
                busy = false, healthy = holder.transportHealthy)) {
                if (!holder.transportHealthy) break
                reinitializeSlot(holder, lun)
                if (!holder.transportHealthy) recoverIdleTransport(holder)
            }
        }
        // An interrupted probe must not classify a reader as an empty disk or
        // publish partitions whose connection has already failed.
        if (!holder.transportHealthy || holder.scsiDevices.isEmpty()) {
            return PartitionDiscoveryResult(emptyList(), completed = false)
        }
        for ((lun, scsi) in holder.scsiDevices.entries) {
            if ((dev.deviceId to lun) in ejectedLuns) continue
            val lunResult = discoverPartitionsForLun(dev, scsi, lun, vendor, model)
            if (!holder.transportHealthy) {
                recoverIdleTransport(holder)
                if (!holder.transportHealthy) return PartitionDiscoveryResult(emptyList(), completed = false)
                allLunsCompleted = false
                continue
            }
            if (holder.maxLun == 0) layout = lunResult.layout
            if (!lunResult.completed) allLunsCompleted = false
            bitlockerPartitions.addAll(lunResult.partitions)
        }

        return PartitionDiscoveryResult(bitlockerPartitions, completed = allLunsCompleted, layout = layout)
    }

    private fun discoverPartitionsForLun(
        dev: UsbDevice,
        scsi: ScsiBlockDevice,
        lun: Int,
        vendor: String,
        model: String
    ): PartitionDiscoveryResult {
        val sectorSize = if (scsi.blockSize > 0) scsi.blockSize else 512
        val raw = enumerateRawPartitions(scsi, sectorSize)
        return identifyBitLockerPartitions(dev, scsi, lun, vendor, model, sectorSize, raw)
    }

    private fun enumerateRawPartitions(scsi: ScsiBlockDevice, sectorSize: Int): RawPartitionDiscoveryResult {
        val rawPartitions = mutableListOf<RawPartition>()
        var scanCompleted = true

        // 1. Read LBA 0 (MBR)
        val mbrBuffer = ByteBuffer.allocate(sectorSize).order(ByteOrder.LITTLE_ENDIAN)
        try {
            scsi.read(0L, mbrBuffer)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read LBA 0", e)
            return RawPartitionDiscoveryResult(emptyList(), completed = false)
        }
        mbrBuffer.flip()

        val isMbrValid = mbrBuffer.limit() >= 512 &&
                (mbrBuffer.get(510).toInt() and 0xFF) == 0x55 &&
                (mbrBuffer.get(511).toInt() and 0xFF) == 0xAA

        var hasGpt = false
        var extendedBaseLba = 0L
        var extendedIndex: Int? = null

        if (isMbrValid) {
            for (i in 0 until 4) {
                val off = 446 + i * 16
                val type = mbrBuffer.get(off + 4).toInt() and 0xFF
                val startLba = mbrBuffer.getInt(off + 8).toLong() and 0xFFFFFFFFL
                val count = mbrBuffer.getInt(off + 12).toLong() and 0xFFFFFFFFL

                if (type == 0xEE) {
                    hasGpt = true
                    break
                }
                if (type in listOf(0x05, 0x0F, 0x85)) {
                    extendedBaseLba = startLba
                    extendedIndex = i + 1
                } else if (type != 0 && count > 0) {
                    rawPartitions.add(RawPartition(i + 1, startLba, count, sectorSize))
                }
            }

            // Follow EBR chain for extended partitions
            if (extendedBaseLba > 0L) {
                var curEbrLba = extendedBaseLba
                var ebrIdx = 5
                val ebrBuf = ByteBuffer.allocate(sectorSize).order(ByteOrder.LITTLE_ENDIAN)

                while (curEbrLba > 0L && ebrIdx < 64) {
                    ebrBuf.clear()
                    try {
                        scsi.read(curEbrLba, ebrBuf)
                        ebrBuf.flip()
                        if ((ebrBuf.get(510).toInt() and 0xFF) != 0x55 || (ebrBuf.get(511).toInt() and 0xFF) != 0xAA) {
                            scanCompleted = false
                            break
                        }

                        // Entry 0: logical partition
                        val pStart = curEbrLba + (ebrBuf.getInt(446 + 8).toLong() and 0xFFFFFFFFL)
                        val pCount = ebrBuf.getInt(446 + 12).toLong() and 0xFFFFFFFFL
                        val pType = ebrBuf.get(446 + 4).toInt() and 0xFF

                        if (pCount > 0 && pType != 0) {
                            rawPartitions.add(RawPartition(ebrIdx, pStart, pCount, sectorSize))
                        }

                        // Entry 1: next EBR (relative to extendedBaseLba)
                        val nextRel = ebrBuf.getInt(462 + 8).toLong() and 0xFFFFFFFFL
                        val nextCount = ebrBuf.getInt(462 + 12).toLong() and 0xFFFFFFFFL
                        if (nextRel == 0L || nextCount == 0L) {
                            break
                        }
                        curEbrLba = extendedBaseLba + nextRel
                        ebrIdx++
                    } catch (e: Exception) {
                        Log.e(TAG, "Error reading EBR at LBA $curEbrLba", e)
                        scanCompleted = false
                        break
                    }
                }
            }
        }

        // 2. Parse GPT if present
        if (hasGpt) {
            extendedIndex = null
            rawPartitions.clear()
            val gptBuf = ByteBuffer.allocate(sectorSize).order(ByteOrder.LITTLE_ENDIAN)
            try {
                scsi.read(1L, gptBuf)
                gptBuf.flip()
                val sig = gptBuf.getLong(0)
                // Signature: "EFI PART" (0x5452415020494645L)
                if (sig == 0x5452415020494645L) {
                    val partEntriesLba = gptBuf.getLong(72)
                    val numParts = gptBuf.getInt(80)
                    val partEntrySize = gptBuf.getInt(84)
                    val totalTableBytes = numParts.toLong() * partEntrySize.toLong()
                    if (partEntriesLba < 2L || numParts <= 0 || numParts > 16384 ||
                        partEntrySize < 128 || partEntrySize > 4096 ||
                        totalTableBytes !in 128L..(2L * 1024 * 1024)
                    ) {
                        throw java.io.IOException("Invalid GPT partition entry geometry")
                    }

                    val sectorsToRead = ((totalTableBytes + sectorSize - 1) / sectorSize).toInt()
                    if (scsi.blocks > 0L && partEntriesLba + sectorsToRead > scsi.blocks) {
                        throw java.io.IOException("GPT partition table extends past device size")
                    }
                    val entriesBuf = ByteBuffer.allocate(totalTableBytes.toInt()).order(ByteOrder.LITTLE_ENDIAN)
                    val sBuf = ByteBuffer.allocate(sectorSize)
                    for (s in 0 until sectorsToRead) {
                        sBuf.clear()
                        scsi.read(partEntriesLba + s, sBuf)
                        sBuf.flip()
                        val toCopy = minOf(sBuf.remaining(), entriesBuf.remaining())
                        sBuf.limit(sBuf.position() + toCopy)
                        entriesBuf.put(sBuf)
                    }
                    entriesBuf.flip()

                    for (p in 0 until numParts) {
                        entriesBuf.position(p * partEntrySize)
                        val guidLow = entriesBuf.getLong()
                        val guidHigh = entriesBuf.getLong()
                        if (guidLow == 0L && guidHigh == 0L) continue // Unused partition entry

                        entriesBuf.position(p * partEntrySize + 32)
                        val startLba = entriesBuf.getLong()
                        val endLba = entriesBuf.getLong()
                        if (startLba > 0L && endLba >= startLba && (scsi.blocks <= 0L || endLba < scsi.blocks)) {
                            val count = endLba - startLba + 1
                            rawPartitions.add(RawPartition(p + 1, startLba, count, sectorSize))
                        }
                    }
                } else {
                    scanCompleted = false
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error parsing GPT", e)
                scanCompleted = false
            }
        }

        // 3. Fallback: Super Floppy (whole-disk filesystem)
        if (rawPartitions.isEmpty() && !hasGpt) {
            rawPartitions.add(RawPartition(1, 0L, scsi.blocks, sectorSize))
        }

        return RawPartitionDiscoveryResult(rawPartitions, completed = scanCompleted, extendedIndex = extendedIndex)
    }

    private fun identifyBitLockerPartitions(
        dev: UsbDevice,
        scsi: ScsiBlockDevice,
        lun: Int,
        vendor: String,
        model: String,
        sectorSize: Int,
        raw: RawPartitionDiscoveryResult,
    ): PartitionDiscoveryResult {
        val formats = mutableMapOf<Int, String>()
        var scanCompleted = raw.completed
        // Test each partition for a BitLocker signature and extract metadata.
        val bitlockerPartitions = mutableListOf<UsbPartitionInfo>()

        for (part in raw.partitions) {
            val pBuf = ByteBuffer.allocate(sectorSize)
            try {
                scsi.read(part.startLba, pBuf)
                val bytes = pBuf.array()
                MountedFileSystem.bootType(bytes)?.let { formats[part.index] = it }
                val sig = String(bytes, 3, 8, Charsets.US_ASCII)

                if (sig == "-FVE-FS-" || sig == "MSWIN4.1") {
                    val guids = BitLockerDetector.extractMetadataGuidsFromReader(sig, bytes) { offBytes, cntBytes ->
                        if (offBytes < 0L || cntBytes <= 0 ||
                            offBytes % sectorSize != 0L || cntBytes % sectorSize != 0
                        ) {
                            return@extractMetadataGuidsFromReader null
                        }
                        val skipSectors = offBytes / sectorSize
                        val countSectors = cntBytes / sectorSize
                        if (skipSectors < 0L || countSectors <= 0L || skipSectors > part.sectorCount - countSectors) {
                            return@extractMetadataGuidsFromReader null
                        }
                        val readBuf = ByteBuffer.allocate(cntBytes)
                        var cur = part.startLba + skipSectors
                        var remSectors = countSectors
                        val tmpBuf = ByteBuffer.allocate(sectorSize)

                        while (remSectors > 0) {
                            tmpBuf.clear()
                            scsi.read(cur, tmpBuf)
                            tmpBuf.flip()
                            readBuf.put(tmpBuf)
                            cur++
                            remSectors--
                        }
                        readBuf.array()
                    }
                    if (sig == "MSWIN4.1" && !guids.verifiedMetadata) {
                        continue
                    }

                    val devPath = UsbPartitionPathSupport.format(dev.deviceId, part.index, lun)
                    bitlockerPartitions.add(
                        UsbPartitionInfo(
                            deviceId = dev.deviceId,
                            partitionIndex = part.index,
                            startLba = part.startLba,
                            sectorCount = part.sectorCount,
                            sectorSize = part.sectorSize,
                            devicePath = devPath,
                            guid = guids.volumeGuid,
                            recoveryKeyId = guids.recoveryKeyId,
                            vendor = vendor,
                            model = model,
                            lun = lun
                        )
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error checking partition ${part.index} at LBA ${part.startLba}", e)
                scanCompleted = false
            }
        }

        val layout = if (scanCompleted && bitlockerPartitions.isNotEmpty()) {
            val encrypted = bitlockerPartitions.mapTo(hashSetOf()) { it.partitionIndex }
            UsbDiskLayout(UsbDiskLayout.blockCount(scsi.blocks), sectorSize, raw.partitions.map {
                UsbDiskLayout.Entry(it.index, it.startLba, it.sectorCount, it.index in encrypted, formats[it.index])
            }, raw.extendedIndex)
        } else null
        return PartitionDiscoveryResult(bitlockerPartitions, completed = scanCompleted, layout = layout)
    }

    /**
     * Resolves device hardware info (vendor, model, size) for UI display.
     */
    fun getDeviceInfo(devicePath: String): DeviceIdentity.DeviceInfo? {
        val part = discoveredPartitions[devicePath]
        if (part != null) {
            val baseModel = if (part.lun > 0) "${part.model} (LUN ${part.lun})" else part.model
            return DeviceIdentity.DeviceInfo(
                vendor = part.vendor,
                model = if (part.partitionIndex > 1) "$baseModel (Part ${part.partitionIndex})" else baseModel,
                sizeBytes = part.sectorCount * part.sectorSize
            )
        }
        if (devicePath.startsWith("usb://")) {
            val devIdStr = devicePath.removePrefix("usb://").substringBefore('/')
            val devId = devIdStr.toIntOrNull()
            if (devId != null) {
                val holder = activeDevices[devId]
                if (holder != null) {
                    val lun = UsbPartitionPathSupport.parseLun(devicePath)
                    val matchingParts = discoveredPartitions.values.filter { it.deviceId == devId && it.lun == lun }
                    val vendor = matchingParts.firstOrNull()?.vendor ?: holder.usbDevice.manufacturerName ?: ""
                    val rawModel = matchingParts.firstOrNull()?.model ?: holder.usbDevice.productName ?: ""
                    val model = if (holder.maxLun > 0) {
                        if (rawModel.isNotBlank()) "$rawModel (LUN $lun)" else "LUN $lun"
                    } else {
                        rawModel
                    }
                    val scsiBytes = holder.scsiDevices[lun]?.let { scsi ->
                        if (scsi.blocks > 0L && scsi.blockSize > 0) scsi.blocks * scsi.blockSize else 0L
                    }?.takeIf { it > 0L }
                    val totalBytes = scsiBytes ?: matchingParts.sumOf { it.sectorCount * it.sectorSize }
                    return DeviceIdentity.DeviceInfo(
                        vendor = vendor,
                        model = model,
                        sizeBytes = totalBytes
                    )
                }
            }
        }
        return null
    }

    fun getUsbLink(devicePath: String): UsbLink? {
        val id = discoveredPartitions[devicePath]?.deviceId
            ?: devicePath.removePrefix("usb://").substringBefore('/').toIntOrNull()
        return id?.let { activeDevices[it]?.link }
    }

    /**
     * Opens a native dislocker worker session for the specified USB partition.
     * Creates a Unix socketpair and background SCSI I/O worker thread.
     */
    fun openSession(devicePath: String): UsbSession? = synchronized(activeSessionLock) {
        openSessionLocked(devicePath)
    }

    private fun openSessionLocked(devicePath: String): UsbSession? {
        val part = discoveredPartitions[devicePath] ?: run {
            Log.e(TAG, "openSession: unknown partition $devicePath")
            return null
        }

        val holder = activeDevices[part.deviceId] ?: run {
            Log.e(TAG, "openSession: USB device ${part.deviceId} is not active")
            return null
        }
        if (!holder.transportHealthy) {
            Log.w(TAG, "openSession: USB transport needs reconnection for ${part.deviceId}")
            return null
        }

        // A second native owner must never replace a worker serving a live core.
        if (activeSessions.containsKey(devicePath)) {
            Log.w(TAG, "openSession: partition already has an active session: $devicePath")
            return null
        }

        val scsi = holder.scsiDevices[part.lun] ?: run {
            Log.e(TAG, "openSession: LUN ${part.lun} not ready on USB device ${part.deviceId}")
            return null
        }

        val fds = ParcelFileDescriptor.createSocketPair()
        val nativePfd = fds[0]
        val workerPfd = fds[1]

        val rawNativeFd = nativePfd.detachFd() // Native dis_io_destroy will close this

        val driver = PartitionBlockDeviceDriver(
            scsiDevice = scsi,
            startLba = part.startLba,
            sectorCount = part.sectorCount,
            sectorSize = part.sectorSize,
            transportHealth = { holder.transportHealthy },
            scsiLock = holder.scsiLock
        )

        val worker = UsbBlockDeviceWorker(driver, workerPfd)
        worker.start()

        val sessionRef = java.util.concurrent.atomic.AtomicReference<UsbSession?>()
        val session = UsbSession(rawNativeFd, workerPfd, worker) {
            synchronized(activeSessionLock) {
                sessionRef.get()?.let { activeSessions.remove(devicePath, it) }
            }
        }
        sessionRef.set(session)
        activeSessions[devicePath] = session
        return session
    }

    /**
     * Sends a SCSI command with no data phase using standard USB BOT (Bulk-Only Transport)
     * CBW (Command Block Wrapper) and CSW (Command Status Wrapper).
     */
    private fun sendScsiCommandNoData(
        comm: UsbCommunication,
        cdb: ByteArray,
        tag: Int,
        lun: Int = 0
    ): Boolean {
        return try {
            val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN)
            cbw.putInt(0x43425355) // 'USBC'
            cbw.putInt(tag)
            cbw.putInt(0)          // Data transfer length: 0
            cbw.put(0.toByte())    // Direction: Out (no data)
            cbw.put((lun and 0x0F).toByte()) // LUN
            cbw.put(cdb.size.toByte()) // CDB length
            cbw.put(cdb)
            for (i in cdb.size until 16) {
                cbw.put(0.toByte())
            }
            cbw.flip()

            val cbwBytesSent = comm.bulkOutTransfer(cbw)
            if (cbwBytesSent != 31) {
                Log.w(TAG, "SCSI BOT command block was not fully sent ($cbwBytesSent/31 bytes)")
                return false
            }

            val csw = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
            val cswBytesReceived = comm.bulkInTransfer(csw)
            if (cswBytesReceived != 13 || csw.position() != 13) {
                Log.w(TAG, "SCSI BOT status block was not exactly 13 bytes ($cswBytesReceived bytes)")
                return false
            }
            BotCommandStatus.isSuccessful(csw.array(), tag)
        } catch (e: Exception) {
            Log.w(TAG, "sendScsiCommandNoData error: ${e.message}")
            false
        }
    }

    private fun exposesUas(holder: UsbDeviceConnectionHolder): Boolean =
        (0 until holder.usbDevice.interfaceCount).any {
            val iface = holder.usbDevice.getInterface(it)
            iface.interfaceClass == 8 && iface.interfaceProtocol == 0x62
        }

    internal fun kernelHandoffResetTargets(): List<Int> =
        activeDevices.values
            .filter { holder ->
                holder.hasCachedBitLockerPartitions &&
                    UsbKernelHandoffPolicy.needsReset(holder.usbDevice.vendorId, holder.usbDevice.productId, exposesUas(holder))
            }
            .map { it.usbDevice.deviceId }
            .sorted()

    internal fun validateKernelHandoffTarget(deviceId: Int) {
        val holder = activeDevices[deviceId] ?: throw java.io.IOException("USB device not connected")
        check(holder.hasCachedBitLockerPartitions && UsbKernelHandoffPolicy.needsReset(
            holder.usbDevice.vendorId, holder.usbDevice.productId, exposesUas(holder)
        )) { "USB device is not a verified kernel handoff target" }
    }

    /** The transition gate must have drained all scans and volume workers before entry. */
    internal fun resetAndReleaseForKernelHandoff(deviceId: Int) {
        synchronized(scanLock) {
            synchronized(activeSessionLock) {
                validateKernelHandoffTarget(deviceId)
                check(activeSessions.isEmpty()) { "USB volume workers are still active" }
                val holder = activeDevices.getValue(deviceId)
                check(holder.transportHealthy) { "USB transport is not healthy" }
                synchronized(holder.scsiLock) {
                    val syncCdb = byteArrayOf(0x35.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0)
                    val targets = UsbLunPolicy.handoffTargets(holder.scsiDevices.keys, stoppedSlots(deviceId))
                    check(targets.isNotEmpty()) { "No active LUN for kernel handoff" }
                    for ((index, lun) in targets.withIndex()) {
                        check(sendScsiCommandNoData(holder.communication, syncCdb, 0x1101 + index, lun = lun)) {
                            "SCSI cache flush failed on LUN $lun; reset aborted"
                        }
                    }
                    val communication = holder.communication as? PipelinedUsbCommunication
                        ?: throw java.io.IOException("Unexpected USB transport")
                    communication.resetForKernelHandoff()
                }
                closeDevice(deviceId)
            }
        }
    }

    /** Flushes and stops the physical disk for an explicit safe eject. */
    fun spindownDevice(
        devicePath: String,
        onStage: (com.bitlockerdroid.service.VolumeOperationStage) -> Unit = {}
    ): Boolean {
        synchronized(scanLock) {
            synchronized(activeSessionLock) {
                if (!devicePath.startsWith("usb://")) return false
                val devIdStr = devicePath.removePrefix("usb://").substringBefore('/')
                val devId = devIdStr.toIntOrNull() ?: return false
                val holder = activeDevices[devId] ?: return false
                if (!holder.transportHealthy) return false

                val lun = UsbPartitionPathSupport.parseLun(devicePath)
                if (lun !in holder.scsiDevices || (devId to lun) in ejectedLuns) return false
                val parentDisk = UsbPartitionPathSupport.parentDiskNode(devicePath)

                // Check if any other sessions on this physical disk (device + LUN) are still active
                val hasOtherActiveSessions = activeSessions.keys.any { otherPath ->
                    DeviceIdentity.resolveParentDiskNode(otherPath) == parentDisk
                }
                if (hasOtherActiveSessions) {
                    Log.i(TAG, "spindownDevice: skipping physical spindown for $devicePath as other sessions are active on $parentDisk")
                    return false
                }

                Log.i(TAG, "spindownDevice: issuing SCSI cache sync and START STOP UNIT to USB device $devId (LUN $lun)")
                try {
                    val comm = holder.communication
                    synchronized(holder.scsiLock) {
                        val context = com.bitlockerdroid.util.ContextProvider.app
                        if (!canTakeOver(context, holder.usbDevice)) return false
                        // Keep each complete CBW/CSW exchange atomic with partition worker I/O.
                        onStage(com.bitlockerdroid.service.VolumeOperationStage.SYNCING_DEVICE)
                        val syncSuccess = ScsiCacheSync(
                            bulkOut = comm::bulkOutTransfer,
                            bulkIn = comm::bulkInTransfer,
                            log = { LogFile.write("app", "USB eject: $it") },
                            lun = lun
                        ).synchronize()
                        if (!syncSuccess) {
                            Log.w(TAG, "spindownDevice: SCSI SYNCHRONIZE CACHE returned failure on USB device $devId LUN $lun. Aborting spindown.")
                            return false
                        }

                        if (!canTakeOver(context, holder.usbDevice)) return false
                        onStage(com.bitlockerdroid.service.VolumeOperationStage.STOPPING_DEVICE)
                        val stopCdb = byteArrayOf(0x1B.toByte(), 0, 0, 0, 0x00.toByte(), 0)
                        val stopSuccess = sendScsiCommandNoData(comm, stopCdb, 0x1002, lun = lun)
                        if (!stopSuccess) {
                            Log.w(TAG, "spindownDevice: SCSI START STOP UNIT returned error or unsupported on USB device $devId LUN $lun")
                            return false
                        }
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "spindownDevice error during SCSI commands", e)
                    return false
                }

                ejectedLuns.add(devId to lun)
                // Uninitialized slots may acquire media later. Keep the holder and its stopped-slot
                // guard until every advertised slot has explicitly been stopped.
                if (!UsbLunPolicy.allSlotsStopped(holder.maxLun, stoppedSlots(devId))) {
                    val removedPaths = holder.partitions.filter { it.lun == lun }.map { it.devicePath }
                    holder.partitions.removeAll { it.lun == lun }
                    for (p in removedPaths) {
                        discoveredPartitions.remove(p)
                        DeviceIdentity.invalidate(p)
                        UnlockManager.forgetDetected(p)
                    }
                    DeviceIdentity.invalidate(parentDisk)
                } else {
                    ejectedDeviceIds.add(devId)
                    closeDevice(devId)
                }
                return true
            }
        }
    }

    /**
     * Handles physical detachment of a USB device.
     */
    fun onDeviceDetached(device: UsbDevice) {
        val context = com.bitlockerdroid.util.ContextProvider.app
        com.bitlockerdroid.service.UsbTakeover.detached(context, device.deviceName)
        UsbMountSnapshot.clearHold(context, device.deviceName)
        val devKey = "${device.vendorId}:${device.productId}"
        LogFile.write("app", "UsbStorageManager: onDeviceDetached $devKey (${device.deviceName})")
        nonBitLockerDeviceIds.remove(device.deviceId)
        deniedDeviceIds.remove(device.deviceId)
        ejectedDeviceIds.remove(device.deviceId)
        ejectedLuns.removeIf { (devId, _) -> devId == device.deviceId }
        permissionQueue.onDeviceDetached(device.deviceId)
        closeDevice(device.deviceId)
    }

    private fun closeDevice(deviceId: Int) {
        val app = com.bitlockerdroid.util.ContextProvider.app
        // Close sessions for this device
        val toRemoveSessions = activeSessions.filter { it.key.startsWith("usb://$deviceId/") }
        for ((path, session) in toRemoveSessions) {
            synchronized(activeSessionLock) {
                activeSessions.remove(path, session)
                session.close()
            }
            app?.let {
                com.bitlockerdroid.share.LanShareManager.stopSharingForDevice(it, path, null)
            }
            UnlockManager.closeSessionIfPresent(path)
        }

        // Forget partitions
        val toRemoveParts = discoveredPartitions.filter { it.value.deviceId == deviceId }
        for ((path, _) in toRemoveParts) {
            discoveredPartitions.remove(path)
            DeviceIdentity.invalidate(path)
            UnlockManager.forgetDetected(path)
        }

        activeDevices.remove(deviceId)?.let { holder ->
            try { holder.communication.close() } catch (_: Exception) {}
            try { holder.connection.close() } catch (_: Exception) {}
        }
    }

    /**
     * Slices the underlying USB ScsiBlockDevice for a single partition.
     * Translates partition-relative byte offsets to physical disk LBAs.
     */
    private class ChunkDegradedException(val newChunkSize: Int) : Exception("Degraded chunk size to $newChunkSize")

    class PartitionBlockDeviceDriver(
        val scsiDevice: ScsiBlockDevice,
        val startLba: Long,
        val sectorCount: Long,
        val sectorSize: Int = 512,
        private val transportHealth: () -> Boolean = { true },
        private val scsiLock: Any = scsiDevice
    ) {
        val isTransportHealthy: Boolean get() = transportHealth()
        val sizeBytes: Long = sectorCount * sectorSize
        @Volatile
        var maxChunkBytes = 128 * 1024 // 128KB default (256 sectors); adaptively degrades to 64KB -> 16KB if device rejects
        private val reusableChunkBuf = ByteBuffer.allocate(128 * 1024)
        private var reusableTempBuf: ByteBuffer? = null

        private fun downgradeChunkSize(failedChunkBytes: Int): Int {
            val target = when {
                failedChunkBytes > 64 * 1024 -> 64 * 1024
                failedChunkBytes > 16 * 1024 -> 16 * 1024
                else -> 16 * 1024
            }
            if (target < maxChunkBytes) {
                Log.w(TAG, "SCSI transfer rejected at ${failedChunkBytes / 1024}KB, adaptively downgrading maxChunkBytes to ${target / 1024}KB")
                maxChunkBytes = target
            }
            return target
        }

        private fun acquireTempBuf(capacity: Int): ByteBuffer {
            val existing = reusableTempBuf
            return if (existing != null && existing.capacity() >= capacity) {
                existing.clear()
                existing.limit(capacity)
                existing
            } else {
                val newBuf = ByteBuffer.allocate(maxOf(capacity, 128 * 1024))
                newBuf.limit(capacity)
                reusableTempBuf = newBuf
                newBuf
            }
        }

        private fun safeScsiRead(lba: Long, buf: ByteBuffer) {
            synchronized(scsiLock) {
                buf.position(0)
                try {
                    scsiDevice.read(lba, buf)
                } catch (e: Exception) {
                    if (!isTransportHealthy) throw e
                    if (buf.remaining() > 16 * 1024) {
                        val newMax = downgradeChunkSize(buf.remaining())
                        try { scsiDevice.init() } catch (_: Exception) {}
                        throw ChunkDegradedException(newMax)
                    }
                    Log.w(TAG, "SCSI read error at LBA $lba, reinitializing and retrying...", e)
                    try { scsiDevice.init() } catch (_: Exception) {}
                    buf.position(0)
                    scsiDevice.read(lba, buf)
                }
            }
        }

        private fun safeScsiWrite(lba: Long, buf: ByteBuffer) {
            synchronized(scsiLock) {
                buf.position(0)
                try {
                    scsiDevice.write(lba, buf)
                } catch (e: Exception) {
                    if (!isTransportHealthy) throw e
                    if (buf.remaining() > 16 * 1024) {
                        val newMax = downgradeChunkSize(buf.remaining())
                        try { scsiDevice.init() } catch (_: Exception) {}
                        throw ChunkDegradedException(newMax)
                    }
                    Log.w(TAG, "SCSI write error at LBA $lba, reinitializing and retrying...", e)
                    try { scsiDevice.init() } catch (_: Exception) {}
                    buf.position(0)
                    scsiDevice.write(lba, buf)
                }
            }
        }

        @Synchronized
        fun read(byteOffset: Long, dest: ByteBuffer) {
            if (!isTransportHealthy) throw java.io.IOException("USB transport failed; reconnect required")
            if (byteOffset >= sizeBytes) return
            val toRead = minOf(dest.remaining().toLong(), sizeBytes - byteOffset).toInt()
            if (toRead <= 0) return

            var currentOffset = byteOffset
            var remainingBytes = toRead

            while (remainingBytes > 0) {
                val lba = startLba + (currentOffset / sectorSize)
                val offInSector = (currentOffset % sectorSize).toInt()

                if (offInSector == 0 && (remainingBytes % sectorSize) == 0) {
                    val thisChunk = minOf(remainingBytes, maxChunkBytes)
                    reusableChunkBuf.clear()
                    reusableChunkBuf.limit(thisChunk)
                    try {
                        safeScsiRead(lba, reusableChunkBuf)
                        reusableChunkBuf.flip()
                        dest.put(reusableChunkBuf)
                        currentOffset += thisChunk
                        remainingBytes -= thisChunk
                    } catch (_: ChunkDegradedException) {
                        continue
                    }
                } else {
                    val startSector = lba
                    val endByte = currentOffset + remainingBytes
                    val endSector = startLba + ((endByte + sectorSize - 1) / sectorSize)
                    val numSectors = (endSector - startSector).toInt()
                    val fullBytes = numSectors * sectorSize
                    val tempBuf = acquireTempBuf(fullBytes)

                    var curLba = startSector
                    var rem = fullBytes
                    var failed = false
                    while (rem > 0) {
                        val thisChunk = minOf(rem, maxChunkBytes)
                        reusableChunkBuf.clear()
                        reusableChunkBuf.limit(thisChunk)
                        try {
                            safeScsiRead(curLba, reusableChunkBuf)
                            reusableChunkBuf.flip()
                            tempBuf.put(reusableChunkBuf)
                            curLba += thisChunk / sectorSize
                            rem -= thisChunk
                        } catch (_: ChunkDegradedException) {
                            failed = true
                            break
                        }
                    }
                    if (failed) {
                        continue
                    }
                    tempBuf.flip()
                    tempBuf.position(offInSector)
                    tempBuf.limit(offInSector + remainingBytes)
                    dest.put(tempBuf)
                    remainingBytes = 0
                }
            }
        }

        @Synchronized
        fun write(byteOffset: Long, src: ByteBuffer) {
            if (!isTransportHealthy) throw java.io.IOException("USB transport failed; reconnect required")
            if (byteOffset >= sizeBytes) return
            val toWrite = minOf(src.remaining().toLong(), sizeBytes - byteOffset).toInt()
            if (toWrite <= 0) return

            var currentOffset = byteOffset
            var remainingBytes = toWrite

            while (remainingBytes > 0) {
                val lba = startLba + (currentOffset / sectorSize)
                val offInSector = (currentOffset % sectorSize).toInt()

                if (offInSector == 0 && (remainingBytes % sectorSize) == 0) {
                    val thisChunk = minOf(remainingBytes, maxChunkBytes)
                    reusableChunkBuf.clear()
                    val oldLimit = src.limit()
                    src.limit(src.position() + thisChunk)
                    reusableChunkBuf.put(src)
                    src.limit(oldLimit)
                    reusableChunkBuf.flip()
                    try {
                        safeScsiWrite(lba, reusableChunkBuf)
                        currentOffset += thisChunk
                        remainingBytes -= thisChunk
                    } catch (_: ChunkDegradedException) {
                        src.position(src.position() - thisChunk)
                        continue
                    }
                } else {
                    val startSector = lba
                    val endByte = currentOffset + remainingBytes
                    val endSector = startLba + ((endByte + sectorSize - 1) / sectorSize)
                    val numSectors = (endSector - startSector).toInt()
                    val fullBytes = numSectors * sectorSize
                    val fullBuf = acquireTempBuf(fullBytes)

                    var curLba = startSector
                    var rem = fullBytes
                    var failed = false
                    while (rem > 0) {
                        val thisChunk = minOf(rem, maxChunkBytes)
                        reusableChunkBuf.clear()
                        reusableChunkBuf.limit(thisChunk)
                        try {
                            safeScsiRead(curLba, reusableChunkBuf)
                            reusableChunkBuf.flip()
                            fullBuf.put(reusableChunkBuf)
                            curLba += thisChunk / sectorSize
                            rem -= thisChunk
                        } catch (_: ChunkDegradedException) {
                            failed = true
                            break
                        }
                    }
                    if (failed) {
                        continue
                    }

                    fullBuf.position(offInSector)
                    val srcStartPos = src.position()
                    val oldLimit = src.limit()
                    src.limit(srcStartPos + remainingBytes)
                    fullBuf.put(src)
                    src.limit(oldLimit)
                    fullBuf.clear()

                    curLba = startSector
                    rem = fullBytes
                    while (rem > 0) {
                        val thisChunk = minOf(rem, maxChunkBytes)
                        reusableChunkBuf.clear()
                        fullBuf.limit(fullBuf.position() + thisChunk)
                        reusableChunkBuf.put(fullBuf)
                        reusableChunkBuf.flip()
                        try {
                            safeScsiWrite(curLba, reusableChunkBuf)
                            curLba += thisChunk / sectorSize
                            rem -= thisChunk
                        } catch (_: ChunkDegradedException) {
                            failed = true
                            break
                        }
                    }
                    if (failed) {
                        src.position(srcStartPos)
                        continue
                    }
                    remainingBytes = 0
                }
            }
        }
    }

    /** Dedicated worker; each response confirms completed partition I/O. */
    class UsbBlockDeviceWorker(
        val partitionDriver: PartitionBlockDeviceDriver,
        val workerPfd: ParcelFileDescriptor
    ) : Thread("UsbBlockWorker-${partitionDriver.startLba}") {
        @Volatile
        var running = true

        fun closeWorker() {
            running = false
            interrupt()
        }

        override fun run() {
            Log.i(TAG, "UsbBlockDeviceWorker starting for LBA ${partitionDriver.startLba}, pfd=${workerPfd.fd}")
            val input = FileInputStream(workerPfd.fileDescriptor)
            val output = FileOutputStream(workerPfd.fileDescriptor)
            try {
                UsbBlockProtocol(
                    partitionDriver.sizeBytes,
                    partitionDriver::read,
                    partitionDriver::write
                ) { command, offset, length, error ->
                    Log.e(TAG, "USB block I/O failed: command=$command offset=$offset length=$length", error)
                }.serve(input, output) { running }
            } catch (error: Exception) {
                if (running) Log.w(TAG, "USB block channel ended", error)
            } finally {
                running = false
                try { input.close() } catch (_: Exception) {}
                try { output.close() } catch (_: Exception) {}
                try { workerPfd.close() } catch (_: Exception) {}
            }
        }
    }
}
