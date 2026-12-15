package com.bitlockerdroid.service

import android.content.Context
import com.bitlockerdroid.usb.UsbStorageManager
import com.bitlockerdroid.util.DeviceIdentity
import com.bitlockerdroid.util.PreferenceHelper
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** App-process authorization granted by explicit confirmation in Settings. */
internal object AdbCommandAccess {
    enum class Capability { UNLOCK, CLOSE, EJECT, WRITE_BENCHMARK, UNLOCK_WITH_CREDENTIAL, FILE_WRITE, CONFIGURE_APP, EXPORT_LOG }

    data class DeviceTarget(
        val id: String,
        val label: String,
        internal val connection: Connection? = null,
        internal val volumeIds: Set<String> = emptySet()
    )

    data class Authorization(
        internal val id: String,
        val deviceId: String,
        val deviceLabel: String,
        val capabilities: Set<Capability>,
        internal val connection: Connection,
        internal val authorizedVolumeIds: Set<String> = emptySet()
    )

    data class UnlockRequest(
        val id: String,
        val label: String,
        internal val volume: VolumeTarget,
        internal val owner: String,
        internal val connection: Connection
    )

    internal data class Connection(val root: Boolean, val usbDevices: Set<String>)

    internal data class VolumeTarget(
        val path: String,
        val deviceId: String,
        val guid: String?,
        val label: String,
        val deviceLabel: String,
        val unlocked: Boolean
    ) {
        val id: String get() = if (guid.isNullOrEmpty()) path else "$path#$guid"
    }

    private val lock = Any()
    private val mutableAuthorization = MutableStateFlow<Authorization?>(null)
    private val mutablePendingUnlock = MutableStateFlow<UnlockRequest?>(null)
    val authorization: StateFlow<Authorization?> = mutableAuthorization.asStateFlow()
    val pendingUnlock: StateFlow<UnlockRequest?> = mutablePendingUnlock.asStateFlow()

    fun targets(context: Context): List<DeviceTarget> {
        val captured = connection(context)
        val currentVolumes = volumes(context)
        if (captured != connection(context)) return emptyList()
        return devices(currentVolumes).map { device ->
            device.copy(connection = captured,
                volumeIds = currentVolumes.filter { it.deviceId == device.id }.map(VolumeTarget::id).toSet())
        }
    }

    internal fun devices(volumes: List<VolumeTarget>): List<DeviceTarget> = volumes
        .groupBy(VolumeTarget::deviceId)
        .map { (id, grouped) -> DeviceTarget(id, grouped.firstNotNullOfOrNull { it.deviceLabel.takeIf(String::isNotBlank) } ?: id) }

    internal fun volumes(context: Context, cachedOnly: Boolean = false): List<VolumeTarget> {
        val connection = connection(context)
        // Root and USB Host may briefly have cached records from the other mode.
        fun isCurrentPath(path: String): Boolean {
            if (connection.root) return !path.startsWith("usb://")
            val usbId = path.removePrefix("usb://").substringBefore('/')
            return path.startsWith("usb://") && connection.usbDevices.any { it.substringBefore(':') == usbId }
        }
        val found = LinkedHashMap<String, VolumeTarget>()
        UnlockManager.detectedVolumes.filter { isCurrentPath(it.devicePath) }.forEach { volume ->
            val deviceLabel = UsbStorageManager.getPartitionInfo(volume.devicePath)?.model ?: volume.deviceName
            found[volume.devicePath] = VolumeTarget(
                volume.devicePath, DeviceIdentity.resolveParentDiskNode(volume.devicePath),
                volume.guid, volume.partitionName.ifBlank { volume.devicePath }, deviceLabel, false
            )
        }
        // Diagnostics must not start a reader, query su or read the attached disk.
        if (cachedOnly) {
            for (core in UnlockManager.activeSessions) {
                val path = core.devicePath
                if (core.isClosed || !isCurrentPath(path)) continue
                val model = UsbStorageManager.getPartitionInfo(path)?.model.orEmpty()
                found[path] = VolumeTarget(path, DeviceIdentity.resolveParentDiskNode(path),
                    core.volumeGuid, core.cachedLabel ?: path, model, true)
            }
            return found.values.toList()
        }
        UnlockManager.unlockedVolumes.filter { isCurrentPath(it.devicePath) }.forEach { volume ->
            val deviceLabel = UsbStorageManager.getPartitionInfo(volume.devicePath)?.model ?: volume.deviceName
            found[volume.devicePath] = VolumeTarget(
                volume.devicePath, DeviceIdentity.resolveParentDiskNode(volume.devicePath),
                volume.guid, volume.label, deviceLabel, true
            )
        }
        return found.values.toList()
    }

    fun enable(
        context: Context,
        device: DeviceTarget,
        capabilities: Set<Capability>,
        expectedGrantId: String?
    ): Boolean {
        val captured = device.connection ?: return false
        if (device !in targets(context) || captured != connection(context)) return false
        val grant = Authorization(UUID.randomUUID().toString(), device.id, device.label,
            capabilities.toSet(), captured, device.volumeIds.toSet())
        val previous = synchronized(lock) {
            val old = mutableAuthorization.value
            // A revoke or a replacement while the device list was loading invalidates this edit.
            if (old?.id != expectedGrantId) return false
            mutablePendingUnlock.value = null
            mutableAuthorization.value = grant
            old
        }
        previous?.let {
            AdbBenchmarkJobs.revoke(it.id)
            AdbLogExport.revoke(it.id)
        }
        return true
    }

    fun disable() {
        mutableAuthorization.value?.let { disableIfCurrent(it.id) }
    }

    internal fun disableIfCurrent(id: String) {
        val revoked = synchronized(lock) {
            if (mutableAuthorization.value?.id != id) return@synchronized false
            mutableAuthorization.value = null
            if (mutablePendingUnlock.value?.owner == id) mutablePendingUnlock.value = null
            true
        }
        if (revoked) {
            AdbBenchmarkJobs.revoke(id)
            AdbLogExport.revoke(id)
        }
    }

    internal fun current(context: Context): Authorization? {
        val grant = mutableAuthorization.value ?: return null
        if (!isCurrent(grant, connection(context))) {
            disableIfCurrent(grant.id)
            return null
        }
        return grant.takeIf { mutableAuthorization.value?.id == grant.id }
    }

    internal fun isCurrent(grant: Authorization, connection: Connection): Boolean = grant.connection == connection

    internal fun isVolumeAllowed(grant: Authorization, volume: VolumeTarget): Boolean {
        if (volume.deviceId != grant.deviceId) return false
        if (grant.authorizedVolumeIds.isEmpty()) return true
        return volume.id in grant.authorizedVolumeIds || volume.path in grant.authorizedVolumeIds
    }

    internal fun onUsbTopologyChanged(context: Context) {
        current(context)
        mutablePendingUnlock.value?.let { request ->
            if (request.connection != connection(context)) dismissUnlock(request.id)
        }
    }

    internal fun requestUnlock(context: Context, owner: String, volume: VolumeTarget): UnlockRequest {
        val capture = connection(context)
        return synchronized(lock) {
            check(mutableAuthorization.value?.id == owner) { "ADB command authorization is no longer active" }
            val previous = mutablePendingUnlock.value?.takeIf { it.connection == capture }
            if (previous != null) {
                check(previous.owner == owner && previous.volume.id == volume.id) { "An unlock request is already pending" }
                return@synchronized previous
            }
            val deviceLabel = volume.deviceLabel.ifBlank { volume.deviceId }
            UnlockRequest(UUID.randomUUID().toString(), "${volume.label} · $deviceLabel", volume, owner,
                capture).also { mutablePendingUnlock.value = it }
        }
    }

    fun takeUnlock(context: Context, requestId: String): String? {
        val request = synchronized(lock) {
            val pending = mutablePendingUnlock.value?.takeIf { it.id == requestId } ?: return null
            mutablePendingUnlock.value = null
            pending
        }
        if (request.connection != connection(context)) return null
        if (current(context)?.id != request.owner) return null
        return volumes(context).singleOrNull { it.id == request.volume.id && !it.unlocked }?.path
    }

    fun dismissUnlock(requestId: String) = synchronized(lock) {
        if (mutablePendingUnlock.value?.id == requestId) mutablePendingUnlock.value = null
    }

    private fun connection(context: Context): Connection {
        return Connection(PreferenceHelper.useRootAccess, storageDeviceIds(context))
    }
}
