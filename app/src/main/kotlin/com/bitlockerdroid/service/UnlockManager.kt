package com.bitlockerdroid.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.bitlockerdroid.R
import com.bitlockerdroid.ui.BitLockerSettingsActivity
import com.bitlockerdroid.ui.UnlockDialogActivity
import com.bitlockerdroid.util.PreferenceHelper
import com.bitlockerdroid.util.LogFile
import com.bitlockerdroid.util.DeviceIdentity
import com.bitlockerdroid.util.RootAccess
import com.bitlockerdroid.usb.UsbMountSnapshot

/**
 * Orchestrates the unlock flow: holds the currently unlocked volumes, raises
 * the unlock dialog when a new BitLocker device is detected, and notifies the
 * DocumentsProvider of state changes.
 */
object UnlockManager {

    private const val TAG = "UnlockManager"
    val volumeOperations = VolumeOperationTracker()
    const val CHANNEL_ID = "bitlocker_status"
    const val CHANNEL_ID_ALERTS = "bitlocker_alerts"
    const val RECOVERY_PREFIX = "RECOVERY:"

    interface StateChangeListener {
        fun onUnlockManagerStateChanged()
    }

    private val listeners = java.util.concurrent.CopyOnWriteArraySet<StateChangeListener>()

    fun addListener(listener: StateChangeListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: StateChangeListener) {
        listeners.remove(listener)
    }

    fun notifyStateChanged() {
        for (l in listeners) {
            try {
                l.onUnlockManagerStateChanged()
            } catch (e: Throwable) {
                Log.w(TAG, "listener error", e)
            }
        }
    }

    private val inProgressUnlocks = java.util.Collections.synchronizedSet(HashSet<String>())
    private val unlockingLatch = java.util.concurrent.atomic.AtomicInteger(0)
    private val unlockWaitLock = Object()

    fun awaitPendingUnlocks(timeoutMs: Long = 6000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(unlockWaitLock) {
            while (unlockingLatch.get() > 0) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                try {
                    (unlockWaitLock as java.lang.Object).wait(remaining)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    /** devicePath -> live core session */
    private val sessions = HashMap<String, DislockerCore>()
    private val sessionCredentials = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Boolean>>()

    fun getSessionCredential(devicePath: String, guid: String? = null): Pair<String, Boolean>? {
        return synchronized(lock) {
            fun isUsable(path: String, core: DislockerCore): Boolean =
                !core.isClosed && !closingSessions.contains(path) &&
                    (guid.isNullOrBlank() || core.volumeGuid.equals(guid, ignoreCase = true))
            sessions[devicePath]?.takeIf { isUsable(devicePath, it) }?.let {
                sessionCredentials[devicePath]?.let { credential -> return@synchronized credential }
            }
            if (!guid.isNullOrBlank()) {
                sessions.entries.firstOrNull { isUsable(it.key, it.value) }
                    ?.let { sessionCredentials[it.key] }
            } else null
        }
    }

    /** devicePath -> detected-but-not-yet-unlocked volume. */
    private val detected = HashMap<String, DetectedVolume>()

    private val lock = Any()
    private val closingSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val parentDiskLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private fun getParentDiskLock(parentDisk: String): Any {
        return parentDiskLocks.computeIfAbsent(parentDisk) { Any() }
    }

    /** Tracks volumes that the user explicitly locked while plugged in, suppressing auto-unlock until replug or manual refresh. */
    private val manuallyLockedGuids = java.util.Collections.synchronizedSet(HashSet<String>())

    fun clearManualLockSuppression() {
        manuallyLockedGuids.clear()
        LogFile.write("app", "UnlockManager: cleared manual lock suppression")
    }

    fun isManuallyLocked(guid: String?, devicePath: String): Boolean {
        if (!guid.isNullOrBlank() && manuallyLockedGuids.contains(guid)) return true
        if (manuallyLockedGuids.contains(devicePath)) return true
        return false
    }

    /** Active native handles kept alive while a volume is unlocked. */
    val unlockedVolumes: List<UnlockedVolume>
        get() {
            // Snapshot under the lock; the per-volume queries below do
            // root execs and native IO and must not hold the lock.
            val snapshot = synchronized(lock) {
                sessions.filterKeys { !closingSessions.contains(it) }.toList()
            }
            val seenGuids = mutableSetOf<String>()
            val result = mutableListOf<UnlockedVolume>()
            for ((path, core) in snapshot) {
                var volumeGuid: String? = null
                val volume = try {
                    synchronized(core) {
                        val stillCurrent = synchronized(lock) {
                            sessions[path] === core && !closingSessions.contains(path)
                        }
                        if (!stillCurrent || core.isClosed) return@synchronized null
                        val currentGuid = core.volumeGuid
                        volumeGuid = currentGuid
                        if (!currentGuid.isNullOrBlank() && currentGuid.lowercase() in seenGuids) {
                            return@synchronized null
                        }

                        // Reader validation is read-only. Do not initialize a
                        // writer just to populate this management snapshot.
                        val reader = core.reader
                        val fsName = when (reader) {
                            is com.bitlockerdroid.ntfs.NtfsReader -> "NTFS"
                            is com.bitlockerdroid.ntfs.ExFatReader -> "exFAT"
                            is com.bitlockerdroid.ntfs.Fat32Reader -> "FAT32"
                            else -> "Unknown"
                        }
                        val devInfo = com.bitlockerdroid.util.DeviceIdentity.queryDeviceInfo(path)
                        val partInfo = com.bitlockerdroid.util.DeviceIdentity.resolvePartitionInfo(path)
                        val space = core.cachedSpaceInfo
                        val totalBytes = if (space != null && space.first > 0L) space.first else core.info.volumeSize
                        val freeBytes = space?.second ?: -1L
                        val usedBytes = if (freeBytes >= 0L) (totalBytes - freeBytes).coerceAtLeast(0L) else -1L
                        val serial = reader.volumeSerial()
                        val isRo = com.bitlockerdroid.util.ContextProvider.app?.let { app ->
                            PreferenceHelper.isVolumeReadOnly(app, volumeGuid, path)
                        } ?: false
                        val readerSupportsWrite =
                            reader is com.bitlockerdroid.ntfs.NtfsReader ||
                                reader is com.bitlockerdroid.ntfs.ExFatReader ||
                                reader is com.bitlockerdroid.ntfs.Fat32Reader
                        val supportsWrite = core.canWriteWithoutInitializingWriter(readerSupportsWrite)
                        val canWrite = supportsWrite && !isRo
                        UnlockedVolume(
                            devicePath = path,
                            size = totalBytes,
                            label = core.volumeLabel,
                            fsType = fsName,
                            cipher = core.info.algorithmName,
                            canWrite = canWrite,
                            supportsWrite = supportsWrite,
                            guid = volumeGuid,
                            recoveryKeyId = core.recoveryKeyId,
                            deviceName = devInfo.friendlyName,
                            freeBytes = freeBytes,
                            usedBytes = usedBytes,
                            sectorSize = core.info.sectorSize,
                            volumeSerial = serial,
                            isRecovery = core.isRecovery,
                            isDirty = reader.isDirty,
                            partitionIndex = partInfo.partitionIndex,
                            partitionName = partInfo.partitionNodeName
                        )
                    }
                } catch (e: Exception) {
                    LogFile.write("app", "unlockedVolumes: omitting unreadable session $path: ${e.message}")
                    null
                }
                if (volume != null) {
                    volumeGuid?.lowercase()?.let { seenGuids.add(it) }
                    result.add(volume)
                }
            }
            return result
        }

    /**
     * Volumes that carry a BitLocker signature but are not unlocked yet.
     * Persists across reformats because the entry is keyed by the block node
     * path and re-registered on each successful signature scan, so a stale
     * entry may keep a reformatted drive listed. Visible in the management UI
     * so the user can unlock manually.
     */
    val detectedVolumes: List<DetectedVolume>
        get() = synchronized(lock) {
            val activeGuids = sessions.values.mapNotNull { it.volumeGuid?.lowercase() }.toSet()
            val seenGuids = mutableSetOf<String>()
            val result = mutableListOf<DetectedVolume>()
            for (d in detected.values) {
                if (sessions.containsKey(d.devicePath)) continue
                val g = d.guid
                if (!g.isNullOrBlank()) {
                    val lower = g.lowercase()
                    if (activeGuids.contains(lower)) continue
                    if (!seenGuids.add(lower)) continue
                }
                result.add(d)
            }
            result
        }

    private val unencrypted = mutableListOf<UnencryptedVolume>()

    val unencryptedVolumes: List<UnencryptedVolume>
        get() = synchronized(lock) {
            unencrypted.toList()
        }

    fun updateUnencryptedVolumes(volumes: List<UnencryptedVolume>) {
        synchronized(lock) {
            unencrypted.clear()
            unencrypted.addAll(volumes)
        }
    }

    val activeSessions: List<DislockerCore>
        get() = synchronized(lock) {
            sessions.values.toList()
        }

    val isEmpty: Boolean
        get() = synchronized(lock) {
            sessions.isEmpty() && detected.isEmpty() && unencrypted.isEmpty()
        }

    fun isUnlocked(devicePath: String): Boolean = synchronized(lock) {
        if (sessions.containsKey(devicePath)) return true
        val g = detected[devicePath]?.guid
        if (!g.isNullOrBlank() && sessions.values.any { it.volumeGuid.equals(g, ignoreCase = true) }) {
            return true
        }
        return false
    }

    /** True if an active decrypted session exists for this volume GUID or device path and hardware is still connected. */
    fun isVolumeSessionActive(guidOrDevicePath: String?): Boolean {
        if (guidOrDevicePath.isNullOrBlank()) return false
        val session: DislockerCore? = synchronized(lock) {
            sessions[guidOrDevicePath] ?: sessions.values.firstOrNull {
                it.volumeGuid.equals(guidOrDevicePath, ignoreCase = true) ||
                it.devicePath == guidOrDevicePath
            }
        }
        if (session == null) return false

        // For non-root USB Host mode, check physical USB connection directly
        if (session.devicePath.startsWith("usb://")) {
            val parts = session.devicePath.removePrefix("usb://").split('/')
            val deviceId = parts.firstOrNull()?.toIntOrNull()
            if (deviceId != null) {
                val app = com.bitlockerdroid.util.ContextProvider.app
                val usbManager = app?.getSystemService(android.hardware.usb.UsbManager::class.java)
                val deviceStillAttached = usbManager?.deviceList?.values?.any { it.deviceId == deviceId } == true
                if (!deviceStillAttached) {
                    Log.i(TAG, "isVolumeSessionActive: UsbDevice $deviceId physically disconnected")
                    closeSessionIfPresent(session.devicePath)
                    return false
                }
            }
        }

        return true
    }

    fun closeSessionIfPresent(devicePath: String) {
        val app = com.bitlockerdroid.util.ContextProvider.app
        // Remove under the lock, but close outside it: close() flushes and
        // does native IO, and holding `lock` during that stalls every
        // get()/isUnlocked() caller.
        val removed: DislockerCore? = synchronized(lock) {
            sessionCredentials.remove(devicePath)
            sessions.remove(devicePath)
        }
        removed?.close()
        if (removed != null) {
            app?.let {
                com.bitlockerdroid.share.LanShareManager.stopSharingForDevice(it, devicePath, removed.volumeGuid)
                BitLockerCoreService.updateForegroundState(it)
                com.bitlockerdroid.provider.BitLockerDocumentsProvider.notifyRootsChanged(it)
            }
            notifyStateChanged()
        }
    }

    /** Marks [devicePath] as a BitLocker volume needing unlock. Idempotent. */
    fun registerDetected(devicePath: String, guid: String? = null, recoveryKeyId: String? = null) {
        // Query heavy info outside the lock so UI queries are never blocked
        val effectiveGuid = guid ?: BitLockerDetector.getVolumeGuid(devicePath)
        val effectiveRecoveryKeyId = recoveryKeyId ?: BitLockerDetector.getRecoveryKeyId(devicePath)
        val devInfo = com.bitlockerdroid.util.DeviceIdentity.queryDeviceInfo(devicePath, forceRefresh = false)
        val partInfo = com.bitlockerdroid.util.DeviceIdentity.resolvePartitionInfo(devicePath)

        var changed = false
        synchronized(lock) {
            val isAlreadyUnlocked = sessions.containsKey(devicePath) ||
                (!effectiveGuid.isNullOrBlank() && sessions.values.any { it.volumeGuid.equals(effectiveGuid, ignoreCase = true) })
            if (!isAlreadyUnlocked) {
                if (!effectiveGuid.isNullOrBlank()) {
                    val duplicateEntry = detected.entries.find { it.key != devicePath && it.value.guid.equals(effectiveGuid, ignoreCase = true) }
                    if (duplicateEntry != null) {
                        return
                    }
                }
                val prev = detected[devicePath]
                val isRo = com.bitlockerdroid.util.PreferenceHelper.isVolumeReadOnly(com.bitlockerdroid.util.ContextProvider.app, effectiveGuid, devicePath)
                if (prev == null || prev.guid != effectiveGuid || prev.recoveryKeyId != effectiveRecoveryKeyId || prev.deviceName != devInfo.friendlyName || prev.isReadOnly != isRo || prev.partitionIndex != partInfo.partitionIndex || prev.partitionName != partInfo.partitionNodeName) {
                    detected[devicePath] = DetectedVolume(
                        devicePath = devicePath,
                        guid = effectiveGuid,
                        recoveryKeyId = effectiveRecoveryKeyId,
                        deviceName = devInfo.friendlyName,
                        capacity = devInfo.sizeBytes,
                        isReadOnly = isRo,
                        partitionIndex = partInfo.partitionIndex,
                        partitionName = partInfo.partitionNodeName
                    )
                    changed = true
                }
            }
        }
        if (changed) {
            notifyStateChanged()
        }
    }

    /** Clears a volume from the detected (locked) list, e.g. after it is
     *  unlocked or physically removed. */
    fun forgetDetected(devicePath: String) {
        com.bitlockerdroid.util.ContextProvider.app?.let { app ->
            dismissAllNotificationsForDevice(app, devicePath)
        }
        var removed = false
        synchronized(lock) {
            val entry = detected.remove(devicePath)
            if (entry != null) {
                removed = true
                val g = entry.guid
                if (!g.isNullOrBlank()) {
                    val aliases = detected.entries.filter { it.value.guid.equals(g, ignoreCase = true) }.map { it.key }
                    aliases.forEach { detected.remove(it) }
                }
            }
        }
        if (removed) {
            notifyStateChanged()
        }
    }

    /** True if [devicePath] is either unlocked or pending unlock in the list. */
    fun isKnown(devicePath: String): Boolean = synchronized(lock) {
        sessions.containsKey(devicePath) || detected.containsKey(devicePath)
    }

    /** True if a volume with [guid] is already unlocked or pending unlock. */
    fun isGuidKnown(guid: String?): Boolean {
        if (guid.isNullOrBlank()) return false
        synchronized(lock) {
            if (sessions.values.any { it.volumeGuid == guid }) return true
            if (detected.values.any { it.guid == guid }) return true
        }
        return false
    }

    /** Returns the known Volume GUID associated with [devicePath], if known. */
    fun getGuidForPath(devicePath: String): String? = synchronized(lock) {
        sessions[devicePath]?.volumeGuid ?: detected[devicePath]?.guid
    }

    /** Null [remember] preserves saved credentials; explicit false forgets them after a successful unlock. */
    fun unlockWithPassword(
        context: Context,
        devicePath: String,
        offset: Long,
        password: String,
        remember: Boolean?,
        expectedGuid: String? = null
    ): Result<DislockerCore> {
        return unlockWithCredential(
            context = context,
            devicePath = devicePath,
            offset = offset,
            credential = password,
            isRecovery = false,
            remember = remember,
            expectedGuid = expectedGuid
        )
    }

    /** Called by the unlock dialog with a 48-digit recovery key. */
    fun unlockWithRecoveryKey(
        context: Context,
        devicePath: String,
        offset: Long,
        recoveryKey: String,
        remember: Boolean?,
        expectedGuid: String? = null
    ): Result<DislockerCore> {
        return unlockWithCredential(
            context = context,
            devicePath = devicePath,
            offset = offset,
            credential = recoveryKey,
            isRecovery = true,
            remember = remember,
            expectedGuid = expectedGuid
        )
    }

    /** Unified unlock logic supporting both passwords and 48-digit recovery keys. */
    fun unlockWithCredential(
        context: Context,
        devicePath: String,
        offset: Long,
        credential: String,
        isRecovery: Boolean,
        remember: Boolean?,
        expectedGuid: String? = null,
        autoUnlock: Boolean? = null
    ): Result<DislockerCore> {
        return when (val admission = ProcessSessionTransition.gate.admit {
            synchronized(getParentDiskLock(com.bitlockerdroid.util.DeviceIdentity.resolveParentDiskNode(devicePath))) {
                unlockWithCredentialLocked(context, devicePath, offset, credential, isRecovery, remember, expectedGuid, autoUnlock)
            }
        }) {
            is SessionTransitionGate.Admission.Accepted -> admission.value
            SessionTransitionGate.Admission.Rejected -> Result.failure(
                IllegalStateException("Session admission is closed for mode transition")
            )
        }
    }

    private fun unlockWithCredentialLocked(
        context: Context, devicePath: String, offset: Long, credential: String,
        isRecovery: Boolean, remember: Boolean?, expectedGuid: String?, autoUnlock: Boolean? = null
    ): Result<DislockerCore> {
        return try {
            if (devicePath.startsWith("/dev/block/") && !expectedGuid.isNullOrBlank() &&
                !BitLockerDetector.getVolumeGuid(devicePath).equals(expectedGuid, ignoreCase = true)) {
                return Result.failure(SecurityException(context.getString(R.string.unlock_target_changed)))
            }
            // Duplicate notifications or unlock requests must not replace a live
            // filesystem/USB worker, which may still be serving file operations.
            val existing = synchronized(lock) { sessions[devicePath] }
            if (existing != null && !existing.isClosed) {
                if (closingSessions.contains(devicePath)) {
                    return Result.failure(IllegalStateException("Volume is being closed"))
                }
                if (existing.offset != offset || (!expectedGuid.isNullOrBlank() &&
                        !existing.volumeGuid.equals(expectedGuid, ignoreCase = true))) {
                    return Result.failure(SecurityException(context.getString(R.string.unlock_target_changed)))
                }
                // Reusing an unlocked volume does not validate the supplied key.
                // Keep its current credentials and remember preference intact.
                return Result.success(existing)
            }
            val openedCore = if (isRecovery) {
                DislockerCore.openWithRecoveryKey(devicePath, offset, credential)
            } else {
                DislockerCore.open(devicePath, offset, credential)
            }
            var guid: String? = null
            var stale: DislockerCore? = null
            val core = SessionAdmission.validateBeforePublish(
                candidate = openedCore,
                validate = { candidate ->
                    candidate.validateReadableFilesystem()
                    // The device node may have been reused while authentication was on screen.
                    if (!expectedGuid.isNullOrBlank() && !candidate.volumeGuid.equals(expectedGuid, ignoreCase = true)) {
                        throw SecurityException(context.getString(R.string.unlock_target_changed))
                    }
                    guid = candidate.volumeGuid ?: expectedGuid ?: BitLockerDetector.getVolumeGuid(devicePath)
                },
                publish = { candidate ->
                    synchronized(lock) {
                        if (!guid.isNullOrBlank()) manuallyLockedGuids.remove(guid)
                        manuallyLockedGuids.remove(devicePath)
                        // Replace any stale session: take it out under the lock,
                        // close outside so native teardown never runs under `lock`.
                        stale = sessions.put(devicePath, candidate)
                        detected.remove(devicePath)
                        if (!guid.isNullOrBlank()) {
                            val aliases = detected.entries.filter { it.value.guid.equals(guid, ignoreCase = true) }.map { it.key }
                            aliases.forEach { detected.remove(it) }
                        }
                    }
                }
            ).getOrThrow()
            stale?.close()
            val effectiveGuid = guid
            clearPreviousStop(context, devicePath, effectiveGuid)
            // Save session credentials in memory for the duration of this session
            sessionCredentials[devicePath] = Pair(credential, isRecovery)

            // Only an explicit persistence choice may save or forget a credential.
            // Saved-credential unlocks and provider calls without a choice preserve it.
            if (!effectiveGuid.isNullOrBlank()) {
                SavedCredentialPersistence.update(remember, save = {
                    val rawStored = if (isRecovery) "$RECOVERY_PREFIX$credential" else credential
                    KeyGuardService.encrypt(rawStored)?.let { blob ->
                        val friendly = core.volumeLabel.ifBlank {
                            com.bitlockerdroid.util.DeviceIdentity.queryDeviceInfo(devicePath, forceRefresh = true).friendlyName
                        }
                        PreferenceHelper.saveRememberedPassword(
                            context, effectiveGuid, blob, friendlyName = friendly,
                            isRecoveryKey = isRecovery, autoUnlock = autoUnlock
                        )
                    }
                }, forget = {
                    PreferenceHelper.clearRememberedPassword(context, effectiveGuid)
                })
            } else {
                LogFile.write("app", "unlockWithCredential: no volume GUID found for $devicePath, skipping credential persistence")
            }

            // Trigger userspace FUSE virtual mount to /storage/<ID> if enabled for this volume
            val mountGuid = effectiveGuid ?: ""
            val effectiveLabel = core.volumeLabel.ifBlank {
                com.bitlockerdroid.util.DeviceIdentity.queryDeviceInfo(devicePath).friendlyName
            }
            val shouldVirtualMount = VirtualStorageMountManager.isSupported() &&
                PreferenceHelper.isVolumeVirtualMountEnabled(context, mountGuid, devicePath)
            if (shouldVirtualMount) {
                val resolvedBlock = VirtualStorageMountManager.resolveBlockDevice(devicePath, mountGuid)
                if (resolvedBlock != null) {
                    Thread {
                        VirtualStorageMountManager.mount(
                            context = context,
                            devicePath = resolvedBlock,
                            offset = offset,
                            key = credential,
                            isRecovery = isRecovery,
                            volumeLabel = effectiveLabel,
                            volumeGuid = mountGuid,
                            originalPath = devicePath
                        )
                    }.start()
                }
            }

            dismissLockedNotification(context, devicePath)
            BitLockerCoreService.updateForegroundState(context)
            com.bitlockerdroid.provider.BitLockerDocumentsProvider.notifyRootsChanged(context)
            notifyStateChanged()
            Result.success(core)
        } catch (e: UnlockException) {
            Log.w(TAG, "unlock failed for $devicePath", e)
            registerDetected(devicePath, expectedGuid)
            notifyStateChanged()
            Result.failure(e)
        } catch (e: Exception) {
            Log.e(TAG, "unlock error", e)
            registerDetected(devicePath, expectedGuid)
            notifyStateChanged()
            Result.failure(e)
        }
    }

    /**
     * Ensures a session for [devicePath] exists, re-unlocking from the saved
     * encrypted password or recovery key if this process lost it (e.g. after a kill).
     * Returns the core or null.
     */
    fun ensureUnlocked(context: Context, devicePath: String, offset: Long, guid: String? = null): DislockerCore? {
        return when (val admission = ProcessSessionTransition.gate.admit {
            if (closingSessions.contains(devicePath)) return@admit null
            synchronized(getParentDiskLock(com.bitlockerdroid.util.DeviceIdentity.resolveParentDiskNode(devicePath))) {
                if (closingSessions.contains(devicePath)) return@synchronized null
                val existing = synchronized(lock) { sessions[devicePath] }
                if (existing != null && !existing.isClosed &&
                    (guid.isNullOrBlank() || existing.volumeGuid.equals(guid, ignoreCase = true))) {
                    return@synchronized existing
                }
                val actualGuid = if (devicePath.startsWith("/dev/block/")) BitLockerDetector.getVolumeGuid(devicePath) else null
                if (devicePath.startsWith("/dev/block/") &&
                    (actualGuid.isNullOrBlank() || (!guid.isNullOrBlank() && !actualGuid.equals(guid, ignoreCase = true)))) {
                    return@synchronized null
                }
                val volId = actualGuid ?: guid ?: return@synchronized null
                val raw = SavedCredentialAccess.readForAutomaticUnlock(
                    context, volId, isManuallyLocked(volId, devicePath), closingSessions.contains(devicePath)
                ) ?: return@synchronized null
                // Settings can change while the Keystore operation is running.
                if (!SavedCredentialAccess.canAutomaticallyUnlock(
                        context, volId, isManuallyLocked(volId, devicePath), closingSessions.contains(devicePath)
                    )) return@synchronized null
                val isRecovery = raw.startsWith(RECOVERY_PREFIX)
                val cleanKey = if (isRecovery) raw.removePrefix(RECOVERY_PREFIX) else raw
                unlockWithCredentialLocked(context, devicePath, offset, cleanKey, isRecovery, null, volId).getOrNull()
            }
        }) {
            is SessionTransitionGate.Admission.Accepted -> admission.value
            SessionTransitionGate.Admission.Rejected -> null
        }
    }

    /**
     * Safely ejects an unlocked BitLocker volume:
     * 1. Freezes admissions and drains this session's SAF stream writes
     * 2. Stops sharing and waits for the FUSE daemon to exit without force-killing it
     * 3. Flushes and closes decrypted session and block device
     * 4. Multi-Partition Safe Physical Spindown & Offline:
     *    Checks remaining sessions AND sibling system partition mounts before spindown.
     * 5. Updates DocumentsProvider roots, foreground state, and posts safe-to-unplug notification
     */
    fun safeEject(devicePath: String): Result<EjectResult> = try {
        ProcessSessionTransition.gate.withAdmissionsPaused {
            if (devicePath.startsWith("/dev/block/")) {
                check(PreferenceHelper.useRootAccess) { "Root access required" }
                VirtualStorageMountManager.refreshForHandoff(DeviceIdentity.resolveParentDiskNode(devicePath))
            }
            closeVolume(devicePath, stopPhysicalDisk = true, postEjectNotification = true)
                .map { it ?: throw IllegalStateException("Safe eject did not produce a result") }
        }
    } catch (e: Exception) { Result.failure(e) }

    private fun closeVolume(
        devicePath: String,
        stopPhysicalDisk: Boolean,
        postEjectNotification: Boolean,
        operationKind: VolumeOperationKind = if (stopPhysicalDisk) VolumeOperationKind.EJECT else VolumeOperationKind.CLOSE,
        systemEject: SystemVolumeManager? = null,
        rememberManualLock: Boolean = true
    ): Result<EjectResult?> {
        val app = com.bitlockerdroid.util.ContextProvider.app
        val parentDisk = com.bitlockerdroid.util.DeviceIdentity.resolveParentDiskNode(devicePath)
        if (stopPhysicalDisk && UsbTakeover.owns(parentDisk)) return Result.failure(IllegalStateException("Return the USB disk first"))
        val diskLock = getParentDiskLock(parentDisk)

        synchronized(diskLock) {
            val progress = volumeOperations.begin(devicePath, parentDisk, operationKind)
            closingSessions.add(devicePath)
            var ejectingCore: DislockerCore? = null
            var stoppingGuids = emptySet<String>()
            try {
                val devInfo = com.bitlockerdroid.util.DeviceIdentity.queryDeviceInfo(devicePath, forceRefresh = true)
                require(parentDisk.isNotBlank() && !parentDisk.startsWith("storage:")) { "A physical device is required" }
                val stale: DislockerCore?
                val effectiveLabel: String
                val closedVolume: DetectedVolume?
                synchronized(lock) {
                    val core = sessions[devicePath]
                    stale = core
                    ejectingCore = core
                    if (core == null) {
                        val known = detected[devicePath] ?: detected.values.firstOrNull {
                            devicePath == parentDisk && com.bitlockerdroid.util.DeviceIdentity.resolveParentDiskNode(it.devicePath) == parentDisk
                        }
                        check(stopPhysicalDisk && known != null) { "No tracked BitLocker device at this path" }
                        effectiveLabel = devInfo.friendlyName.ifBlank { known.deviceName.ifBlank { parentDisk } }
                        closedVolume = null
                    } else {
                        val guid = core.volumeGuid ?: BitLockerDetector.getVolumeGuid(devicePath)
                        val recoveryKeyId = core.recoveryKeyId ?: BitLockerDetector.getRecoveryKeyId(devicePath)
                        if (rememberManualLock) {
                            if (!guid.isNullOrBlank()) manuallyLockedGuids.add(guid)
                            manuallyLockedGuids.add(devicePath)
                        }
                        val fallbackLabel = app.getString(R.string.notification_drive_title)
                        effectiveLabel = core.volumeLabel.ifBlank { devInfo.friendlyName.ifBlank { fallbackLabel } }
                        progress.label(effectiveLabel)

                        LogFile.write("app", "UnlockManager.closeVolume: closing $devicePath ($effectiveLabel, guid=$guid, rkId=$recoveryKeyId)")

                        val isRo = com.bitlockerdroid.util.PreferenceHelper.isVolumeReadOnly(app, guid, devicePath)
                        val partInfo = com.bitlockerdroid.util.DeviceIdentity.resolvePartitionInfo(devicePath)
                        closedVolume = DetectedVolume(
                            devicePath = devicePath,
                            guid = guid,
                            recoveryKeyId = recoveryKeyId,
                            deviceName = devInfo.friendlyName,
                            capacity = devInfo.sizeBytes,
                            isReadOnly = isRo,
                            partitionIndex = partInfo.partitionIndex,
                            partitionName = partInfo.partitionNodeName
                        )
                    }
                }
                progress.label(effectiveLabel)
                if (stale != null) {
                    // Freeze admissions before waiting, without discarding the live session.
                    // A timeout must leave the worker's native handles open.
                    progress.stage(VolumeOperationStage.WAITING_FOR_WRITES)
                    com.bitlockerdroid.provider.BitLockerDocumentsProvider.drainActiveWrites(stale)

                    // Stop any active LAN sharing for this volume.
                    progress.stage(VolumeOperationStage.STOPPING_SHARES)
                    try {
                        app?.let { appCtx ->
                            com.bitlockerdroid.share.LanShareManager.stopSharingForDevice(appCtx, devicePath, stale.volumeGuid)
                        }
                    } catch (e: Throwable) {
                        Log.w(TAG, "LAN share stop warning for $devicePath", e)
                    }

                    // Unmount POSIX FUSE before closing the backing session.
                    progress.stage(VolumeOperationStage.UNMOUNTING)
                    VirtualStorageMountManager.unmountChecked(devicePath)

                    // Flush & close only after all writes really completed.
                    progress.stage(VolumeOperationStage.SYNCING_VOLUME)
                    stale.closeChecked { progress.stage(VolumeOperationStage.CLOSING_VOLUME) }
                    synchronized(lock) {
                        sessions.remove(devicePath)
                        detected[devicePath] = checkNotNull(closedVolume)
                    }
                    sessionCredentials.remove(devicePath)
                }

                var spindownError: String? = null
                val outcome: EjectStatus? = if (!stopPhysicalDisk) {
                    null
                } else {
                    progress.stage(VolumeOperationStage.CHECKING_DISK)
                    // Safe eject may stop/offline the physical disk only after checking
                    // sibling BitLocker sessions and system partitions.
                    val hasOtherBitLockerSessions = synchronized(lock) {
                        sessions.keys.any { otherPath ->
                            otherPath != devicePath && com.bitlockerdroid.util.DeviceIdentity.resolveParentDiskNode(otherPath) == parentDisk
                        }
                    } || closingSessions.any { otherPath ->
                        otherPath != devicePath && com.bitlockerdroid.util.DeviceIdentity.resolveParentDiskNode(otherPath) == parentDisk
                    }

                    if (!hasOtherBitLockerSessions && parentDisk.startsWith("/dev/block/")) {
                        progress.stage(VolumeOperationStage.UNMOUNTING)
                        VirtualStorageMountManager.finishHandoff(parentDisk)
                    }
                    if (!hasOtherBitLockerSessions && systemEject != null) {
                        progress.stage(VolumeOperationStage.RELEASING_SYSTEM_VOLUMES)
                        systemEject.release { id, uuid ->
                            // Broadcast scans can be deferred by the admission gate. Keep unrelated
                            // volumes and their format hints intact, including on a partial failure.
                            synchronized(lock) {
                                unencrypted.removeAll { it.blockDevice == "/dev/block/vold/$id" && it.uuid == uuid }
                            }
                        }
                        progress.stage(VolumeOperationStage.CHECKING_DISK)
                    }
                    val hasSystemPartitionsInUse = com.bitlockerdroid.util.DeviceIdentity.isParentDiskInUseBySystem(
                        parentDiskNode = parentDisk,
                        excludeDevicePaths = if (stale != null) setOf(devicePath) else emptySet()
                    )

                    if (hasOtherBitLockerSessions || hasSystemPartitionsInUse) {
                        LogFile.write("app", "UnlockManager.safeEject: physical disk $parentDisk still in use (hasOtherBitLockerSessions=$hasOtherBitLockerSessions, hasSystemPartitionsInUse=$hasSystemPartitionsInUse), skipping hardware spindown and offlining")
                        EjectStatus.VOLUME_CLOSED_DISK_BUSY
                    } else {
                        LogFile.write("app", "UnlockManager.safeEject: no other active sessions or system partitions on physical disk $parentDisk, initiating hardware spindown and offline")
                        // USB stop removes detected partitions before it returns. Capture their
                        // identities now so a later scan can retire this result under a new path.
                        stoppingGuids = synchronized(lock) { detected.values.toList() }
                            .filter { com.bitlockerdroid.util.DeviceIdentity.resolveParentDiskNode(it.devicePath) == parentDisk }
                            .mapNotNull { it.guid?.takeIf(String::isNotBlank) }.toSet()
                        var spindownOk = false
                        var physicalStage = VolumeOperationStage.CHECKING_DISK
                        try {
                            spindownOk = if (devicePath.startsWith("usb://")) {
                                com.bitlockerdroid.usb.UsbStorageManager.spindownDevice(devicePath) { stage ->
                                    physicalStage = stage
                                    progress.stage(stage)
                                }
                            } else if (com.bitlockerdroid.util.RootAccess.hasSu()) {
                                physicalStage = VolumeOperationStage.SYNCING_AND_STOPPING_DEVICE
                                progress.stage(physicalStage)
                                com.bitlockerdroid.util.RootAccess.spindownDevice(devicePath, systemEject?.diskInode)
                            } else {
                                false
                            }
                        } catch (e: Throwable) {
                            Log.w(TAG, "Physical spindown warning for $devicePath ($parentDisk)", e)
                            spindownOk = false
                            spindownError = e.message ?: e.javaClass.simpleName
                        }

                        if (spindownOk) {
                            com.bitlockerdroid.util.DeviceIdentity.invalidate(devicePath)
                            com.bitlockerdroid.util.DeviceIdentity.invalidate(parentDisk)
                            synchronized(lock) {
                                val toRemove = detected.keys.filter {
                                    it == devicePath || com.bitlockerdroid.util.DeviceIdentity.resolveParentDiskNode(it) == parentDisk
                                }
                                toRemove.forEach { detected.remove(it) }
                            }
                            EjectStatus.DISK_SPUN_DOWN
                        } else {
                            Log.w(TAG, "Physical spindown failed for $devicePath ($parentDisk)")
                            if (spindownError == null) spindownError = when (physicalStage) {
                                VolumeOperationStage.SYNCING_DEVICE -> "SCSI cache synchronization failed or is unsupported"
                                VolumeOperationStage.STOPPING_DEVICE -> "SCSI stop command failed or is unsupported"
                                VolumeOperationStage.SYNCING_AND_STOPPING_DEVICE -> "Root cache synchronization, stop or offline failed; see logs"
                                else -> "Physical disk is unavailable or permission is missing"
                            }
                            EjectStatus.VOLUME_CLOSED_SPINDOWN_FAILED
                        }
                    }
                }

                // Keep the physical device online for mode changes and do not emit a
                // safe-to-unplug message. Ordinary safe eject retains its old notice.
                // Retain a failed physical stage even when the decrypted session is gone.
                if (outcome != EjectStatus.VOLUME_CLOSED_SPINDOWN_FAILED) progress.stage(VolumeOperationStage.FINALIZING)
                app?.let {
                    dismissAllNotificationsForDevice(it, devicePath)
                    BitLockerCoreService.updateForegroundState(it)
                    com.bitlockerdroid.provider.BitLockerDocumentsProvider.notifyRootsChanged(it)
                    if (postEjectNotification && outcome != null) {
                        postSafeToUnplugNotification(it, devicePath, effectiveLabel, outcome)
                    }
                }
                notifyStateChanged()
                progress.finish(when (outcome) {
                    null -> VolumeOperationOutcome.VOLUME_CLOSED
                    EjectStatus.DISK_SPUN_DOWN -> VolumeOperationOutcome.DISK_STOPPED
                    EjectStatus.VOLUME_CLOSED_DISK_BUSY -> VolumeOperationOutcome.DISK_BUSY
                    EjectStatus.VOLUME_CLOSED_SPINDOWN_FAILED -> VolumeOperationOutcome.FAILED
                }, spindownError, stoppingGuids)
                return Result.success(outcome?.let { EjectResult(effectiveLabel, it) })
            } catch (e: Exception) {
                progress.finish(VolumeOperationOutcome.FAILED, e.message ?: e.javaClass.simpleName)
                Log.w(TAG, "Safe close aborted for $devicePath", e)
                if (ejectingCore?.isClosed == true) {
                    synchronized(lock) { sessions.remove(devicePath) }
                    sessionCredentials.remove(devicePath)
                    registerDetected(devicePath)
                }
                dismissEjectedNotification(app, devicePath)
                BitLockerCoreService.updateForegroundState(app)
                com.bitlockerdroid.provider.BitLockerDocumentsProvider.notifyRootsChanged(app)
                notifyStateChanged()
                return Result.failure(e)
            } finally {
                closingSessions.remove(devicePath)
                if (ejectingCore?.isClosed == false) ejectingCore?.pendingWrites?.resume()
            }
        }
    }

    fun lock(devicePath: String): Result<EjectResult> {
        return safeEject(devicePath)
    }

    /** Repairs unclean unmount dirty flags for the volume at [devicePath]. */
    fun repairDirtyVolume(devicePath: String): Result<String> {
        val core: DislockerCore
        synchronized(lock) {
            core = sessions[devicePath] ?: return Result.failure(IllegalStateException("Volume session not found"))
        }
        val res = core.repairDirty()
        if (res.isSuccess) {
            notifyStateChanged()
            com.bitlockerdroid.util.ContextProvider.app?.let { ctx ->
                com.bitlockerdroid.provider.BitLockerDocumentsProvider.notifyRootsChanged(ctx)
            }
        }
        return res
    }

    /** Performs non-destructive integrity diagnostics on filesystem metadata structures. */
    fun diagnoseVolume(devicePath: String): com.bitlockerdroid.ntfs.VolumeDiagnostic? {
        val core: DislockerCore
        synchronized(lock) {
            core = sessions[devicePath] ?: return null
        }
        return try {
            core.diagnose()
        } catch (e: Throwable) {
            Log.e(TAG, "diagnose failed for $devicePath", e)
            null
        }
    }

    /** Safely ejects all active unlocked BitLocker volumes. */
    fun safeEjectAll(): List<Result<EjectResult>> {
        val paths = try {
            ProcessSessionTransition.gate.withAdmissionsPaused {
                val mounted = if (PreferenceHelper.useRootAccess) {
                    VirtualStorageMountManager.refreshForHandoff(null).map { it.devicePath }
                } else emptyList()
                synchronized(lock) { sessions.keys.toList() } + mounted
            }
        } catch (e: Exception) {
            return listOf(Result.failure(e))
        }
        return DeviceEjection.ejectAll(paths, DeviceIdentity::resolveParentDiskNode, ::safeEjectDevice)
    }

    fun setVolumeReadOnly(
        context: android.content.Context, devicePath: String, expectedGuid: String?, readOnly: Boolean
    ): Result<Unit> = runCatching {
        ProcessSessionTransition.gate.withAdmissionsPaused {
            val parent = com.bitlockerdroid.util.DeviceIdentity.resolveParentDiskNode(devicePath)
            synchronized(getParentDiskLock(parent)) {
                val core = get(devicePath)
                val guid = getGuidForPath(devicePath) ?: expectedGuid
                check(expectedGuid.isNullOrBlank() || guid.equals(expectedGuid, ignoreCase = true)) {
                    "Volume identity changed"
                }
                val mounts = VirtualStorageMountManager
                synchronized(mounts) {
                    val active = mounts.getMount(devicePath)
                        ?: mounts.getAllMounts().firstOrNull { !guid.isNullOrBlank() && it.volumeGuid.equals(guid, true) }
                    val previous = PreferenceHelper.isVolumeReadOnly(context, guid, devicePath)
                    val publish: (Boolean) -> Unit = {
                        PreferenceHelper.setVolumeReadOnly(context, guid, devicePath, it)
                    }
                    if (core == null) {
                        check(active == null && !isUnlocked(devicePath) && isKnown(devicePath))
                        publish(readOnly)
                    } else if (previous != readOnly || (active != null && active.readOnly != readOnly)) {
                        check(!core.isClosed && !com.bitlockerdroid.share.LanShareManager.isSharing(guid.orEmpty()))
                        val remount: ((Boolean) -> Unit)? = active?.let { old ->
                            val credential = checkNotNull(getSessionCredential(devicePath, guid))
                            val replace: (Boolean) -> Unit = { mode ->
                                val mounted = mounts.mount(
                                    context, old.devicePath, core.offset, credential.first, credential.second,
                                    old.volumeLabel, old.volumeGuid, devicePath, requestedReadOnly = mode
                                ).getOrThrow()
                                check(mounted.readOnly == mode)
                            }
                            replace
                        }
                        ReadOnlyTransition.change(
                            core.pendingWrites, core, previous, readOnly,
                            detach = { if (active != null) mounts.unmountChecked(devicePath, active) },
                            resetWriter = core::resetWriterForPermissionChange,
                            mount = remount, publish = publish
                        )
                    }
                }
            }
        }
        notifyStateChanged()
    }.onFailure { Log.w(TAG, "Could not change volume protection", it) }

    fun unmountVirtualVolume(
        devicePath: String, expected: VirtualStorageMountManager.VirtualMountInfo
    ): Result<Unit> = runCatching {
        ProcessSessionTransition.gate.withAdmissionsPaused {
            val parent = com.bitlockerdroid.util.DeviceIdentity.resolveParentDiskNode(devicePath)
            synchronized(getParentDiskLock(parent)) {
                val core = checkNotNull(get(devicePath)) { "Volume is locked" }
                core.pendingWrites.withWritesDrained {
                    VirtualStorageMountManager.unmountChecked(devicePath, expected)
                }
            }
        }
    }.onFailure { Log.w(TAG, "Virtual unmount failed for $devicePath", it) }

    /** Closes only the selected volume, including the last one, without stopping its device. */
    fun closeUnlockedVolume(devicePath: String): Result<Unit> = try {
        ProcessSessionTransition.gate.withAdmissionsPaused {
            closeVolume(devicePath, stopPhysicalDisk = false, postEjectNotification = false)
                .map { Unit }
        }
    } catch (e: Exception) { Result.failure(e) }

    /** Flushes and closes this device's volumes without stopping or releasing the device. */
    fun closeDeviceVolumes(devicePath: String): Result<Int> = try {
        val count = ProcessSessionTransition.gate.withAdmissionsPaused {
            closeForHandoff(devicePath, rememberManualLock = true)
        }
        Result.success(count)
    } catch (e: Exception) {
        Log.w(TAG, "Device volume closure failed for $devicePath", e)
        Result.failure(e)
    }

    /** Caller must hold the admission gate for the entire close and driver handoff. */
    internal fun closeForHandoff(devicePath: String, rememberManualLock: Boolean = false): Int {
        val parentDisk = com.bitlockerdroid.util.DeviceIdentity.resolveParentDiskNode(devicePath)
        return synchronized(getParentDiskLock(parentDisk)) {
            DeviceVolumeClosure.close(
                devicePath = devicePath,
                sessionPaths = synchronized(lock) { sessions.keys.toList() },
                parentDisk = com.bitlockerdroid.util.DeviceIdentity::resolveParentDiskNode,
                closeVolume = { path ->
                    closeVolume(path, stopPhysicalDisk = false, postEjectNotification = false,
                        rememberManualLock = rememberManualLock).getOrThrow()
                }
            )
        }
    }

    /** Closes all tracked sessions, then ejects even when they were already closed. */
    fun safeEjectDevice(devicePath: String): Result<EjectResult> = try {
        val result = ProcessSessionTransition.gate.withAdmissionsPaused {
            val parent = com.bitlockerdroid.util.DeviceIdentity.resolveParentDiskNode(devicePath)
            check(!UsbTakeover.owns(parent)) { "Return the USB disk first" }
            synchronized(getParentDiskLock(parent)) {
                val (open, known) = synchronized(lock) {
                    sessions.keys.toList() to (sessions.keys + detected.keys).distinct()
                }
                val systemEject = if (parent.startsWith("usb://")) null else {
                    check(PreferenceHelper.useRootAccess && RootAccess.hasSu()) { "Root access required" }
                    VirtualStorageMountManager.refreshForHandoff(parent)
                    SystemVolumeManager(RootSystemVolumeBackend(parent))
                }
                DeviceEjection.eject(
                    devicePath, open, known,
                    com.bitlockerdroid.util.DeviceIdentity::resolveParentDiskNode,
                    closeVolume = { path -> closeVolume(path, false, false, VolumeOperationKind.EJECT).getOrThrow() },
                    finishDevice = { disk -> checkNotNull(closeVolume(disk, true, true, systemEject = systemEject).getOrThrow()) }
                )
            }
        }
        Result.success(result)
    } catch (e: Exception) {
        Log.w(TAG, "Device eject failed for $devicePath", e)
        Result.failure(e)
    }

    /** Already inside the transition gate: no new scan or worker can enter here. */
    private fun prepareUsbKernelHandoff(targets: List<Int>) {
        check(synchronized(lock) { sessions.isEmpty() }) { "Volume sessions remain open" }
        for (deviceId in targets) {
            com.bitlockerdroid.usb.UsbStorageManager.validateKernelHandoffTarget(deviceId)
            com.bitlockerdroid.usb.UsbStorageManager.resetAndReleaseForKernelHandoff(deviceId)
        }
    }

    /** Quiesces sessions and shared USB state before changing connection mode. */
    fun prepareForModeSwitch(targetRoot: Boolean, beforeClose: () -> Unit = {}): Result<Unit> = try {
        ProcessSessionTransition.gate.prepare {
            check(UsbTakeover.state.value.phase == UsbTakeover.Phase.IDLE) { "Return the USB disk first" }
            // Validate ADB scope after blocking new sessions, before closing any volume.
            beforeClose()
            val root = PreferenceHelper.useRootAccess
            val independent = if (root) {
                VirtualStorageMountManager.refreshForHandoff(null).map { it.devicePath }
            } else {
                check(VirtualStorageMountManager.getAllMounts().isEmpty()) { "Virtual mounts remain active" }
                emptyList()
            }
            // A mode change hands disks to another backend; STOP UNIT
            // and disk offlining belong only to an explicit user eject.
            val paths = synchronized(lock) { sessions.keys.toList() }
            paths.forEach {
                closeVolume(it, stopPhysicalDisk = false, postEjectNotification = false).getOrThrow()
            }
            check(synchronized(lock) { sessions.isEmpty() }) { "Volume sessions remain open" }
            val remaining = if (root) VirtualStorageMountManager.finishHandoff(null) else emptyList()
            if (root && !targetRoot) {
                // closeVolume returns closed volumes to detected. Include those on retry
                // even if an earlier switch closed every session before a sync failed.
                val blockPaths = synchronized(lock) { detected.keys.filter { it.startsWith("/dev/block/") }.toSet() }
                val disks = (blockPaths + independent + remaining).map(DeviceIdentity::resolveParentDiskNode).distinct()
                val context = com.bitlockerdroid.util.ContextProvider.app
                val snapshot = UsbMountSnapshot.read(context)
                SystemDiskInventory.rememberBeforeSwitch(context, snapshot, blockPaths, unencryptedVolumes)
                for (disk in disks) {
                    // No driver handoff for mounted disks. All app sessions were synced
                    // above, and the system retains its own filesystem and block cache.
                    if (disk in snapshot.mountedDisks) {
                        LogFile.write("app", "USB handoff: leaving mounted $disk with Android")
                        continue
                    }
                    if (DeviceIdentity.detectUsbLink(disk)?.transport != "UAS") continue
                    check(!DeviceIdentity.isParentDiskInUseBySystem(disk)) { "USB disk still mounted: $disk" }
                    RootAccess.syncForUsbHandoff(disk)
                }
            }
            val handoffTargets = if (!PreferenceHelper.useRootAccess && targetRoot) {
                com.bitlockerdroid.usb.UsbStorageManager.kernelHandoffResetTargets()
            } else emptyList()
            if (handoffTargets.isNotEmpty()) {
                prepareUsbKernelHandoff(handoffTargets)
            }
            check(synchronized(lock) { sessions.isEmpty() }) { "Volume sessions remain open" }
            sessionCredentials.clear()
            com.bitlockerdroid.util.ContextProvider.app?.let { app ->
                com.bitlockerdroid.share.LanShareManager.stopAll(app)
            }
            Unit
        }
        Result.success(Unit)
    } catch (e: Exception) {
        Log.w(TAG, "Mode switch preparation failed", e)
        Result.failure(e)
    }

    /**
     * Removes detected-but-not-unlocked entries whose block node is no longer
     * present on the bus (device unplugged). Also closes and drops unlocked
     * sessions whose node disappeared — otherwise a stale session keeps the
     * volume listed and blocks detection of a newly-inserted drive that reuses
     * the same vold node path.
     */
    internal fun forgetDetectedMissing(
        online: Map<Int, String>, root: UsbPresence?, usbNodes: List<String>
    ) {
        val mounts = VirtualStorageMountManager.getAllMounts().distinct()
        val tracked = synchronized(lock) { sessions.keys + detected.keys } + mounts.map { it.devicePath }
        val presentNodes = root?.confirmedNodes(online.values.toSet(), tracked)
            ?: UsbPresence.hostNodes(usbNodes, online.keys, tracked)
        var removedAny = false
        val toClose = mutableListOf<Pair<String, DislockerCore>>()
        com.bitlockerdroid.util.DeviceIdentity.retainOnly(presentNodes)
        val missingDetectedList = mutableListOf<String>()
        val missingSessionsList = mutableListOf<String>()
        synchronized(lock) {
            val present = presentNodes.toHashSet()
            val missingDetected = detected.keys.filter { it in tracked && !present.contains(it) }
            if (missingDetected.isNotEmpty()) {
                missingDetected.forEach { path ->
                    detected[path]?.guid?.let { manuallyLockedGuids.remove(it) }
                    manuallyLockedGuids.remove(path)
                    detected.remove(path)
                    missingDetectedList.add(path)
                }
                removedAny = true
            }
            val missingSessions = sessions.keys.filter { it in tracked && !present.contains(it) }
            if (missingSessions.isNotEmpty()) {
                missingSessions.forEach { path ->
                    sessionCredentials.remove(path)
                    val core = sessions.remove(path)
                    if (core != null) {
                        core.volumeGuid?.let { manuallyLockedGuids.remove(it) }
                        manuallyLockedGuids.remove(path)
                        toClose.add(path to core)
                        missingSessionsList.add(path)
                        Log.i(TAG, "forgetDetectedMissing: closing stale session for $path (node gone)")
                    }
                }
            }
        }
        // Close and unmount outside the lock: both are slow IO.
        val cleanup = DetachCleanup()
        toClose.forEach { (path, core) ->
            cleanup.step { core.close() }
            cleanup.step {
                com.bitlockerdroid.share.LanShareManager.stopSharingForDevice(
                    com.bitlockerdroid.util.ContextProvider.app, path, core.volumeGuid
                )
            }
        }
        if (root != null) {
            mounts.filterNot { it.devicePath in presentNodes }.forEach { mount ->
                cleanup.step { VirtualStorageMountManager.cleanupDisconnected(mount) }
            }
        }
        val closedAny = toClose.isNotEmpty()
        com.bitlockerdroid.util.ContextProvider.app?.let { app ->
            missingDetectedList.forEach { path -> dismissAllNotificationsForDevice(app, path) }
            missingSessionsList.forEach { path -> dismissAllNotificationsForDevice(app, path) }
            BitLockerCoreService.updateForegroundState(app)
            if (closedAny) {
                com.bitlockerdroid.provider.BitLockerDocumentsProvider.notifyRootsChanged(app)
            }
        }
        if (closedAny || removedAny) {
            notifyStateChanged()
        }
        cleanup.finish()
    }

    /** Called on the shared detach worker with session admissions paused. */
    internal fun cleanupDetached(allStorageGone: Boolean) {
        LogFile.write("app", "UnlockManager.cleanupDetached(allStorageGone=$allStorageGone)")
        val app = com.bitlockerdroid.util.ContextProvider.app
        if (allStorageGone) {
            val toClose: List<Pair<String, DislockerCore>>
            val hadEntries: Boolean
            synchronized(lock) {
                hadEntries = sessions.isNotEmpty() || detected.isNotEmpty() || unencrypted.isNotEmpty()
                toClose = sessions.toList()
                sessions.clear()
                sessionCredentials.clear()
                detected.clear()
                unencrypted.clear()
                manuallyLockedGuids.clear()
            }
            if (hadEntries) {
                notifyStateChanged()
            }
            val cleanup = DetachCleanup()
            for ((_, core) in toClose) cleanup.step { core.close() }
            for (mount in VirtualStorageMountManager.getAllMounts().distinct()) {
                cleanup.step { VirtualStorageMountManager.cleanupDisconnected(mount) }
            }
            cleanup.step {
                check(VirtualStorageMountManager.recoverDisconnectedMounts()) {
                    "Could not confirm disconnected mount cleanup"
                }
            }
            com.bitlockerdroid.util.DeviceIdentity.clearCache()
            app?.let { ctx ->
                com.bitlockerdroid.share.LanShareManager.stopAll(ctx)
                val nm = ctx.getSystemService(NotificationManager::class.java)
                nm?.cancelAll()
                BitLockerCoreService.updateForegroundState(ctx)
                com.bitlockerdroid.provider.BitLockerDocumentsProvider.notifyRootsChanged(ctx)
            }
            cleanup.finish()
        } else {
            val online = checkNotNull(UsbDetach.devices(app)) { "USB inventory unavailable" }
            check(online.isNotEmpty()) { "USB topology changed" }
            val root = if (PreferenceHelper.useRootAccess) {
                check(RootAccess.hasSu()) { "Root inventory unavailable" }
                BitLockerDetector.rootInventory()
            } else null
            check(online == UsbDetach.devices(app)) { "USB topology changed" }
            forgetDetectedMissing(online, root, emptyList())
            app?.let { ctx ->
                val hasActiveSessions = synchronized(lock) { sessions.isNotEmpty() }
                if (!hasActiveSessions) {
                    com.bitlockerdroid.share.LanShareManager.stopAll(ctx)
                }
                BitLockerCoreService.updateForegroundState(ctx)
            }
        }
    }

    /** Registers an already-opened core session (recovery-key path). */
    fun registerDirect(
        core: DislockerCore,
        context: Context?,
        key: String? = null,
        isRecovery: Boolean = false
    ) {
        when (ProcessSessionTransition.gate.admit {
            registerDirectAdmitted(core, context, key, isRecovery)
        }) {
            is SessionTransitionGate.Admission.Accepted -> Unit
            SessionTransitionGate.Admission.Rejected -> {
                try {
                    core.close()
                } catch (closeFailure: Throwable) {
                    LogFile.write("app", "registerDirect: failed to close rejected session ${core.devicePath}: ${closeFailure.message}")
                }
            }
        }
    }

    private fun registerDirectAdmitted(
        core: DislockerCore,
        context: Context?,
        key: String?,
        isRecovery: Boolean
    ) {
        var stale: DislockerCore? = null
        val admission = SessionAdmission.validateBeforePublish(
            candidate = core,
            validate = { it.validateReadableFilesystem() },
            publish = { candidate ->
                synchronized(lock) {
                    val guid = candidate.volumeGuid ?: BitLockerDetector.getVolumeGuid(candidate.devicePath)
                    if (!guid.isNullOrBlank()) manuallyLockedGuids.remove(guid)
                    manuallyLockedGuids.remove(candidate.devicePath)
                    stale = sessions.put(candidate.devicePath, candidate)
                    detected.remove(candidate.devicePath)
                }
            }
        )
        val admittedCore = admission.getOrElse { e ->
            LogFile.write("app", "registerDirect: refusing unreadable session ${core.devicePath}: ${e.message}")
            return
        }
        stale?.close()

        clearPreviousStop(context, admittedCore.devicePath, admittedCore.volumeGuid)
        if (key != null && context != null &&
            VirtualStorageMountManager.isSupported() &&
            PreferenceHelper.isVolumeVirtualMountEnabled(context, admittedCore.volumeGuid, admittedCore.devicePath)
        ) {
            val guid = admittedCore.volumeGuid ?: ""
            val effectiveLabel = admittedCore.volumeLabel.ifBlank {
                com.bitlockerdroid.util.DeviceIdentity.queryDeviceInfo(admittedCore.devicePath).friendlyName
            }
            val resolvedBlock = VirtualStorageMountManager.resolveBlockDevice(admittedCore.devicePath, guid)
            if (resolvedBlock != null) {
                Thread {
                    VirtualStorageMountManager.mount(
                        context = context,
                        devicePath = resolvedBlock,
                        offset = admittedCore.offset,
                        key = key,
                        isRecovery = isRecovery,
                        volumeLabel = effectiveLabel,
                        volumeGuid = guid,
                        originalPath = admittedCore.devicePath
                    )
                }.start()
            }
        }

        context?.let {
            BitLockerCoreService.updateForegroundState(it)
            com.bitlockerdroid.provider.BitLockerDocumentsProvider.notifyRootsChanged(it)
        }
        notifyStateChanged()
    }

    fun get(devicePath: String): DislockerCore? = synchronized(lock) {
        sessions[devicePath]
    }

    /**
     * Restores all remembered (saved-password) volumes into memory so the
     * DocumentsProvider can serve them even after this process was killed.
     * Scans both kernel block devices and USB Host partitions and auto-unlocks remembered drives.
     * Returns the count restored.
     */
    fun restoreRemembered(context: Context): Int {
        return BitLockerDetector.scanAndDetect(context)
    }

    /** Called when a BitLocker volume is found on the bus. Records the volume so it appears in the
     *  management UI, and auto-unlocks if a saved credential exists AND auto-unlock is enabled.
     *  Posts a high-priority notification to open directly if ready, or to prompt unlock if locked. */
    private val autoUnlockExecutor = java.util.concurrent.Executors.newFixedThreadPool(2, object : java.util.concurrent.ThreadFactory {
        private val count = java.util.concurrent.atomic.AtomicInteger(1)
        override fun newThread(r: Runnable): Thread {
            return Thread(r, "BitLocker-AutoUnlock-${count.getAndIncrement()}").apply {
                priority = Thread.NORM_PRIORITY
            }
        }
    })

    @Volatile
    private var lastReadyVibrateTime = 0L

    private fun clearPreviousStop(context: Context?, path: String, guid: String?) {
        if (volumeOperations.states.value.values.none { it.outcome == VolumeOperationOutcome.DISK_STOPPED }) return
        val disk = com.bitlockerdroid.util.DeviceIdentity.resolveParentDiskNode(path)
        val notifications = volumeOperations.diskOnline(disk, guid)
        if (context != null) notifications.forEach { oldPath ->
            runCatching { dismissEjectedNotification(context, oldPath) }
                .onFailure { Log.w(TAG, "Failed to dismiss previous eject notification", it) }
        }
    }

    fun onDeviceDetected(
        context: Context,
        devicePath: String,
        offset: Long,
        guid: String? = null,
        recoveryKeyId: String? = null,
        allowAutomaticUnlock: Boolean = true
    ) {
        val volumeId = guid ?: BitLockerDetector.getVolumeGuid(devicePath)
        val rkId = recoveryKeyId ?: BitLockerDetector.getRecoveryKeyId(devicePath)

        clearPreviousStop(context, devicePath, volumeId)

        // Check if an existing session on this node has a DIFFERENT volume GUID (user swapped drive on same USB port)
        val swappedOut: DislockerCore? = synchronized(lock) {
            val existing = sessions[devicePath]
            if (existing != null) {
                val existingGuid = existing.volumeGuid
                if (!volumeId.isNullOrBlank() && !existingGuid.isNullOrBlank() && volumeId != existingGuid) {
                    sessions.remove(devicePath)
                } else null
            } else null
        }
        if (swappedOut != null) {
            LogFile.write("app", "onDeviceDetected: volume swapped at $devicePath, closing stale session")
            swappedOut.close()
            com.bitlockerdroid.provider.BitLockerDocumentsProvider.notifyRootsChanged(context)
            notifyStateChanged()
        }

        // Record the volume so it stays reachable from the management UI.
        registerDetected(devicePath, volumeId, rkId)
        if (!allowAutomaticUnlock) return

        val alreadyUnlocked = synchronized(lock) {
            sessions.containsKey(devicePath) ||
            (!volumeId.isNullOrBlank() && sessions.values.any { it.volumeGuid.equals(volumeId, ignoreCase = true) })
        }
        if (alreadyUnlocked) {
            LogFile.write("app", "onDeviceDetected: volume $devicePath (guid=$volumeId) is already unlocked")
            return
        }
        if (volumeId.isNullOrBlank()) {
            notifyVolumeLocked(context, devicePath, offset, volumeId, rkId)
            return
        }

        if (isManuallyLocked(volumeId, devicePath)) {
            LogFile.write("app", "onDeviceDetected: skipping background auto-unlock for $devicePath (guid=$volumeId) - manually locked")
            notifyVolumeLocked(context, devicePath, offset, volumeId, rkId)
            return
        }

        if (!SavedCredentialAccess.canAutomaticallyUnlock(
                context, volumeId, isManuallyLocked(volumeId, devicePath), closingSessions.contains(devicePath)
            )) {
            LogFile.write("app", "onDeviceDetected: automatic credential access denied for $volumeId")
            notifyVolumeLocked(context, devicePath, offset, volumeId, rkId)
            return
        }

        if (PreferenceHelper.getRememberedPassword(context, volumeId) != null) {
            val gate = ProcessSessionTransition.gate
            val generation = gate.usbGeneration
            if (gate.cleaningUsb) return
            val lockKey = "$generation:$volumeId"
            if (!inProgressUnlocks.add(lockKey)) {
                LogFile.write("app", "onDeviceDetected: unlock already in progress for $lockKey")
                return
            }
            unlockingLatch.incrementAndGet()
            autoUnlockExecutor.execute {
                try {
                    gate.admitUsbTask(generation) {
                        // Check authorization inside the queued task, not just when it was enqueued.
                        val core = ensureUnlocked(context, devicePath, offset, volumeId)
                        if (core == null) {
                            LogFile.write("app", "auto-unlock denied or failed for $devicePath (guid=$volumeId)")
                            notifyVolumeLocked(context, devicePath, offset, volumeId, rkId)
                        } else {
                            LogFile.write("app", "auto-unlock succeeded for $devicePath (guid=$volumeId)")
                            notifyVolumeReady(context, devicePath, core, isAutoUnlock = true)
                        }
                    }
                } finally {
                    inProgressUnlocks.remove(lockKey)
                    unlockingLatch.decrementAndGet()
                    synchronized(unlockWaitLock) {
                        (unlockWaitLock as java.lang.Object).notifyAll()
                    }
                }
            }
            return
        }

        // No saved credential or auto-unlock disabled: post high-priority unlock prompt notification
        notifyVolumeLocked(context, devicePath, offset, volumeId, rkId)
    }

    fun notifyVolumeReady(context: Context, devicePath: String, core: DislockerCore, isAutoUnlock: Boolean = false) {
        if (isAutoUnlock) {
            val now = System.currentTimeMillis()
            val shouldVibrate = synchronized(lock) {
                if (now - lastReadyVibrateTime > 2000L) {
                    lastReadyVibrateTime = now
                    true
                } else {
                    false
                }
            }

            if (shouldVibrate && PreferenceHelper.isOtgFeedbackVibration(context)) {
                triggerHapticFeedback(context)
            }
        }
    }

    private fun triggerHapticFeedback(context: Context) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                val vm = context.getSystemService(android.os.VibratorManager::class.java)
                val vibrator = vm?.defaultVibrator
                vibrator?.vibrate(android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_CLICK))
            } else if (android.os.Build.VERSION.SDK_INT >= 26) {
                @Suppress("DEPRECATION")
                val v = context.getSystemService(android.os.Vibrator::class.java)
                v?.vibrate(android.os.VibrationEffect.createOneShot(40, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Throwable) {}
    }

    fun notifyVolumeLocked(context: Context, devicePath: String, offset: Long, guid: String? = null, recoveryKeyId: String? = null) {
        if (!PreferenceHelper.isNotificationsEnabled(context)) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannels(context)

        val devInfo = com.bitlockerdroid.util.DeviceIdentity.queryDeviceInfo(devicePath)
        val friendly = devInfo.friendlyName.ifBlank { context.getString(R.string.usb_storage_device) }

        val unlockIntent = Intent(context, UnlockDialogActivity::class.java).apply {
            putExtra(UnlockDialogActivity.EXTRA_DEVICE_PATH, devicePath)
            putExtra(UnlockDialogActivity.EXTRA_OFFSET, offset)
            if (guid != null) putExtra(UnlockDialogActivity.EXTRA_GUID, guid)
            if (recoveryKeyId != null) putExtra(UnlockDialogActivity.EXTRA_RECOVERY_KEY_ID, recoveryKeyId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val unlockPendingIntent = PendingIntent.getActivity(
            context,
            (devicePath.hashCode() + 2) and 0x7FFFFFFF,
            unlockIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notification_drive_detected_title))
            .setContentText(context.getString(R.string.notification_drive_detected_desc, friendly))
            .setContentIntent(unlockPendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .build()

        nm.notify("bitlocker_locked:$devicePath", 2, notif)
    }

    fun dismissReadyNotification(context: Context, devicePath: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel("bitlocker_ready:$devicePath", 1)
    }

    fun dismissLockedNotification(context: Context, devicePath: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel("bitlocker_locked:$devicePath", 2)
    }

    fun dismissEjectedNotification(context: Context, devicePath: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel("bitlocker_ejected:$devicePath", 3)
    }

    fun dismissAllNotificationsForDevice(context: Context, devicePath: String) {
        dismissReadyNotification(context, devicePath)
        dismissLockedNotification(context, devicePath)
        dismissEjectedNotification(context, devicePath)
    }

    fun postSafeToUnplugNotification(
        context: Context,
        devicePath: String,
        label: String,
        status: EjectStatus = EjectStatus.DISK_SPUN_DOWN
    ) {
        if (!PreferenceHelper.isNotificationsEnabled(context)) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannels(context)

        val (title, text) = when (status) {
            EjectStatus.DISK_SPUN_DOWN -> {
                context.getString(R.string.safe_to_unplug_title, label) to
                    context.getString(R.string.safe_to_unplug_desc)
            }
            EjectStatus.VOLUME_CLOSED_DISK_BUSY -> {
                context.getString(R.string.volume_closed_title, label) to
                    context.getString(R.string.volume_closed_disk_busy_desc)
            }
            EjectStatus.VOLUME_CLOSED_SPINDOWN_FAILED -> {
                context.getString(R.string.volume_closed_title, label) to
                    context.getString(R.string.volume_closed_spindown_failed_desc)
            }
        }

        val notif = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setTimeoutAfter(8000)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        nm.notify("bitlocker_ejected:$devicePath", 3, notif)
    }

    fun showUnlockDialog(context: Context, devicePath: String, offset: Long, guid: String? = null, recoveryKeyId: String? = null) {
        val intent = Intent(context, UnlockDialogActivity::class.java).apply {
            putExtra(UnlockDialogActivity.EXTRA_DEVICE_PATH, devicePath)
            putExtra(UnlockDialogActivity.EXTRA_OFFSET, offset)
            if (guid != null) putExtra(UnlockDialogActivity.EXTRA_GUID, guid)
            if (recoveryKeyId != null) putExtra(UnlockDialogActivity.EXTRA_RECOVERY_KEY_ID, recoveryKeyId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        try {
            context.startActivity(intent)
            com.bitlockerdroid.util.LogFile.write("app", "unlock dialog launched for $devicePath (guid=$guid, rkId=$recoveryKeyId)")
        } catch (e: Exception) {
            Log.e(TAG, "cannot show unlock dialog", e)
            com.bitlockerdroid.util.LogFile.write("app", "cannot show unlock dialog: ${e.message}")
        }
    }

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_status_channel),
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val alertChannel = NotificationChannel(
            CHANNEL_ID_ALERTS,
            context.getString(R.string.notification_alert_channel),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.notification_alert_desc)
            enableVibration(true)
        }
        nm.createNotificationChannel(alertChannel)
    }

    fun ensureChannel(context: Context) = ensureChannels(context)
}

enum class EjectStatus {
    DISK_SPUN_DOWN,
    VOLUME_CLOSED_DISK_BUSY,
    VOLUME_CLOSED_SPINDOWN_FAILED
}

@androidx.compose.runtime.Immutable
data class EjectResult(
    val label: String,
    val status: EjectStatus,
    val message: String? = null
) {
    override fun toString(): String = label
}

@androidx.compose.runtime.Immutable
data class UnlockedVolume(
    val devicePath: String,
    val size: Long,
    val label: String,
    val fsType: String = "",
    val cipher: String = "",
    val canWrite: Boolean = true,
    val guid: String? = null,
    val recoveryKeyId: String? = null,
    val deviceName: String = "",
    val freeBytes: Long = 0L,
    val usedBytes: Long = 0L,
    val sectorSize: Int = 512,
    val volumeSerial: Long = 0L,
    val isRecovery: Boolean = false,
    val isDirty: Boolean = false,
    val partitionIndex: Int = 0,
    val partitionName: String = "",
    /** Write capability before the user's read-only preference is applied. */
    val supportsWrite: Boolean = canWrite
) {
    fun canToggleReadOnly(isEjecting: Boolean): Boolean = supportsWrite && !isEjecting
}

/** A BitLocker volume detected on the bus but not yet unlocked. */
@androidx.compose.runtime.Immutable
data class DetectedVolume(
    val devicePath: String,
    val guid: String? = null,
    val recoveryKeyId: String? = null,
    val deviceName: String = "",
    val capacity: Long = 0L,
    val isReadOnly: Boolean = false,
    val partitionIndex: Int = 0,
    val partitionName: String = ""
)

/** An unencrypted storage volume (e.g. FAT32, exFAT) managed natively by Android OS. */
@androidx.compose.runtime.Immutable
data class UnencryptedVolume(
    val id: String,
    val label: String,
    val fsType: String = "",
    val mountPath: String = "",
    val totalBytes: Long = 0L,
    val freeBytes: Long = 0L,
    val uuid: String? = null,
    val blockDevice: String? = null,
    val partitionIndex: Int = 0,
    val partitionName: String = "",
    val systemDisk: SystemDiskInventory? = null,
    val readOnly: Boolean = false
)
