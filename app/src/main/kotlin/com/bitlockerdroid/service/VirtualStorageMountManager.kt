package com.bitlockerdroid.service

import android.content.Context
import android.util.Log
import com.bitlockerdroid.R
import com.bitlockerdroid.provider.BitLockerDocumentsProvider
import com.bitlockerdroid.util.ContextProvider
import com.bitlockerdroid.util.DeviceIdentity
import com.bitlockerdroid.util.DevicePathSecurity
import com.bitlockerdroid.util.LogFile
import com.bitlockerdroid.util.PreferenceHelper
import com.bitlockerdroid.util.RootAccess
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap

/**
 * VirtualStorageMountManager orchestrates userspace FUSE direct mounting of decrypted
 * BitLocker partitions to /storage/<ID>.
 *
 * Runs the bitlocker_fuse daemon in the PID 1 mount namespace via Root (`su -M`),
 * sharing POSIX paths globally by default. An explicit selection restricts
 * new path access for this mount only. Changes require unmounting first.
 */
object VirtualStorageMountManager {

    private const val TAG = "VirtualStorageMount"

    /** Mount points we create or accept from daemon cmdlines — strict charset, no shell metacharacters. */
    private val MOUNT_POINT_PATTERN = Regex("^/storage/[A-Za-z0-9_-]+$")

    @androidx.compose.runtime.Immutable
    data class VirtualMountInfo(
        val devicePath: String,
        val volumeGuid: String,
        val mountPoint: String,
        val volumeLabel: String,
        val pid: Int,
        val statusFile: File? = null,
        val readOnly: Boolean = false,
        val accessOption: String? = null,
        val mountedAt: Long = System.currentTimeMillis()
    )

    private val activeMounts = ConcurrentHashMap<String, VirtualMountInfo>()
    private val accessLeases = mutableMapOf<File, MountAccessLease>()

    @Synchronized
    private fun revokeMount(status: File) {
        val mount = activeMounts.values.firstOrNull { it.statusFile == status } ?: return
        // New opens are already blocked. Never forcibly detach a busy writer.
        MountAccessRevocation.attemptNormalUnmount(
            unmount = { unmountChecked(mount.devicePath, mount) },
            onDeferred = { Log.w(TAG, "Restricted mount awaiting normal unmount", it) }
        )
    }

    private fun closeLease(status: File?) {
        if (status != null) accessLeases.remove(status)?.close()
    }
    private val _activeMountsFlow = MutableStateFlow<Map<String, VirtualMountInfo>>(emptyMap())
    val activeMountsFlow: StateFlow<Map<String, VirtualMountInfo>> = _activeMountsFlow.asStateFlow()
    private val _mountState = MutableStateFlow(0L)
    val mountState: StateFlow<Long> = _mountState.asStateFlow()

    private fun notifyStateChanged() {
        _activeMountsFlow.value = java.util.HashMap(activeMounts)
        _mountState.value = System.currentTimeMillis()
    }

    fun isSupported(): Boolean = PreferenceHelper.useRootAccess && RootAccess.hasSu()

    fun isEnabled(context: Context, volumeGuid: String? = null, devicePath: String? = null): Boolean {
        if (!volumeGuid.isNullOrBlank() || !devicePath.isNullOrBlank()) {
            return PreferenceHelper.isVolumeVirtualMountEnabled(context, volumeGuid, devicePath)
        }
        return PreferenceHelper.isVirtualMountEnabled(context)
    }

    /**
     * Binds any unattached USB Mass Storage devices to the kernel uas or usb-storage driver
     * and triggers SCSI bus rescan so that /dev/block/sd* nodes are generated.
     */
    fun ensureUsbStorageBound() {
        if (!RootAccess.hasSu()) return
        try {
            val script = "bound=0; for dev in /sys/bus/usb/devices/*; do " +
                    "if [ -f \"\$dev/bInterfaceClass\" ] && [ \"\$(cat \"\$dev/bInterfaceClass\" 2>/dev/null)\" = \"08\" ]; then " +
                    "if [ -d \"\$dev/driver\" ]; then " +
                    "cur=\$(basename \"\$(readlink \"\$dev/driver\" 2>/dev/null)\"); " +
                    "if [ \"\$cur\" = 'uas' ] || [ \"\$cur\" = 'usb-storage' ]; then continue; fi; " +
                    "fi; " +
                    "name=\$(basename \"\$dev\"); " +
                    "proto=\$(cat \"\$dev/bInterfaceProtocol\" 2>/dev/null); " +
                    "echo -n \"\$name\" > /sys/bus/usb/drivers/usbfs/unbind 2>/dev/null; " +
                    "if [ \"\$proto\" = '62' ] && [ -d /sys/bus/usb/drivers/uas ] && echo -n \"\$name\" > /sys/bus/usb/drivers/uas/bind 2>/dev/null; then " +
                    "bound=1; " +
                    "elif [ -d /sys/bus/usb/drivers/usb-storage ] && echo -n \"\$name\" > /sys/bus/usb/drivers/usb-storage/bind 2>/dev/null; then " +
                    "bound=1; " +
                    "elif [ -d /sys/bus/usb/drivers/uas ] && echo -n \"\$name\" > /sys/bus/usb/drivers/uas/bind 2>/dev/null; then " +
                    "bound=1; fi; fi; done; " +
                    "if [ \"\$bound\" = \"1\" ]; then " +
                    "for h in /sys/class/scsi_host/host*; do [ -e \"\$h\" ] || continue; echo \"- - -\" > \"\$h/scan\" 2>/dev/null; done; " +
                    "sleep 0.8; " +
                    "for b in /sys/block/sd*; do [ -d \"\$b/queue\" ] || continue; " +
                    "echo 2048 > \"\$b/queue/read_ahead_kb\" 2>/dev/null; " +
                    "echo 1024 > \"\$b/queue/max_sectors_kb\" 2>/dev/null; " +
                    "echo 256 > \"\$b/queue/nr_requests\" 2>/dev/null; done; " +
                    "fi"
            RootAccess.exec(script, 4000)
        } catch (_: Throwable) {}
    }

    /**
     * Resolves a block device path for a given device path and volume GUID.
     * If [devicePath] is already a /dev/block/ node, returns it.
     * If [devicePath] is a usb:// URI, searches kernel block nodes matching [guid].
     */
    fun resolveBlockDevice(devicePath: String, guid: String?): String? {
        if (devicePath.startsWith("/dev/block/")) {
            return devicePath.takeIf {
                guid.isNullOrBlank() || BitLockerDetector.getVolumeGuid(it).equals(guid, ignoreCase = true)
            }
        }
        if (guid.isNullOrBlank()) return null
        val nodes = BitLockerDetector.enumerateVoldNodes()
        for (node in nodes) {
            val g = BitLockerDetector.getVolumeGuid(node)
            if (g.equals(guid, ignoreCase = true)) {
                return node
            }
        }
        ensureUsbStorageBound()
        val rescannedNodes = BitLockerDetector.enumerateVoldNodes()
        for (node in rescannedNodes) {
            val g = BitLockerDetector.getVolumeGuid(node)
            if (g.equals(guid, ignoreCase = true)) {
                return node
            }
        }
        return null
    }

    private val recoveryScript by lazy {
        ContextProvider.app.assets.open("recover_fuse.sh").bufferedReader().use { it.readText() }
    }

    /** Only reap disconnected kernel mounts. Never acknowledge a daemon's final sync here. */
    @Synchronized
    internal fun recoverDisconnectedMounts() {
        if (!isSupported()) return
        try {
            val tracked = activeMounts.values.map { it.mountPoint }.distinct()
            if (!tracked.all(MOUNT_POINT_PATTERN::matches)) return
            val script = "set -- " + tracked.joinToString(" ") + "\n" + recoveryScript
            val quoted = script.replace("'", "'\\''")
            val result = RootAccess.exec("su -M -c '$quoted'", 5000)
            if (result == null || result.first != 0) {
                Log.w(TAG, "Could not complete disconnected mount check")
                return
            }
            for (line in result.second.lines()) {
                val point = line.substringAfter(' ', "")
                if (!MOUNT_POINT_PATTERN.matches(point)) continue
                when (line.substringBefore(' ')) {
                    "detached" -> LogFile.write("app", "VirtualStorageMount: removed disconnected mount $point; previous shutdown unconfirmed")
                    "busy" -> LogFile.write("app", "VirtualStorageMount: could not remove disconnected mount $point")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Disconnected mount check failed", e)
        }
    }

    /**
     * Inspects /proc/mounts and running bitlocker_fuse daemons to discover mounts
     * that were created by previous sessions or survived an app restart.
     */
    @Synchronized
    fun syncStateWithSystem() {
        if (!isSupported()) return
        recoverDisconnectedMounts()
        try {
            val output = RootAccess.execTimeout(
                "su -c 'for pid in \$(pidof bitlocker_fuse libbitlocker_fuse.so 2>/dev/null); do tr \"\\0\" \" \" < /proc/\$pid/cmdline 2>/dev/null; echo \" PID=\$pid\"; done'",
                2000
            ) ?: return

            var changed = false
            val runningPids = HashSet<Int>()

            for (line in output.lines()) {
                val trimmed = line.trim()
                if (trimmed.isBlank() || !trimmed.contains("PID=")) continue
                val pidStr = trimmed.substringAfter("PID=").trim()
                val pid = pidStr.toIntOrNull() ?: continue
                runningPids.add(pid)
                val cmdPart = trimmed.substringBefore("PID=").trim()
                val tokens = FuseHandoff.daemonArgs(cmdPart)
                // Usage: <daemon> <dev_path> <offset> <key_type> - <mountpoint>
                if (tokens.size >= 6) {
                    val devPath = tokens[1]
                    val mountPoint = tokens[5]
                    // The cmdline comes from the global mount namespace and is
                    // interpolated into root shell commands below: accept only
                    // a valid block node and a strict /storage/<id> point.
                    if (!DevicePathSecurity.isValid(devPath) || !MOUNT_POINT_PATTERN.matches(mountPoint)) continue
                    val isMounted = RootAccess.execTimeout(
                        "su -M -c 'cat /proc/mounts | grep \"$mountPoint\"'",
                        1000
                    )?.contains(mountPoint) == true

                    if (isMounted && !activeMounts.containsKey(devPath)) {
                        val guid = BitLockerDetector.getVolumeGuid(devPath) ?: devPath.takeLast(8)
                        val label = mountPoint.removePrefix("/storage/BitLocker_").removePrefix("/storage/")
                        activeMounts[devPath] = VirtualMountInfo(
                            devicePath = devPath,
                            volumeGuid = guid,
                            mountPoint = mountPoint,
                            volumeLabel = label,
                            pid = pid,
                            readOnly = tokens.getOrNull(6) == "ro",
                            accessOption = tokens.firstOrNull { it.startsWith("--access=") },
                            statusFile = FuseExitStatus.recover(ContextProvider.app.noBackupFilesDir, tokens)
                        )
                        changed = true
                        Log.i(TAG, "Discovered active mount from system: $devPath -> $mountPoint (PID=$pid)")
                    }
                }
            }

            // A new process cannot inherit the previous authorization lock.
            activeMounts.values.distinct().filter { it.accessOption != null && it.statusFile !in accessLeases }
                .forEach { mount ->
                    runCatching { unmountChecked(mount.devicePath, mount) }
                        .onFailure { Log.w(TAG, "Could not retire orphaned restricted mount", it) }
                }
            // Keep tracked shutdown results until checked unmount consumes them.
            val iter = activeMounts.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.statusFile == null && !runningPids.contains(entry.value.pid)) {
                    iter.remove()
                    changed = true
                    Log.i(TAG, "Pruned dead mount for ${entry.key}")
                }
            }

            if (changed) {
                notifyStateChanged()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "syncStateWithSystem error", e)
        }
    }

    fun getMount(devicePath: String): VirtualMountInfo? = activeMounts[devicePath]

    fun getAllMounts(): List<VirtualMountInfo> = activeMounts.values.toList()

    /** Require a separate, explicit reset to return a protected volume to global sharing. */
    @Synchronized
    internal fun setAppAccess(context: Context, volumeGuid: String, selection: MountSelection?) {
        val guid = VirtualMountIdentity.volumeKey(volumeGuid)
        check(activeMounts.values.none { it.volumeGuid.equals(guid, ignoreCase = true) }) {
            "Unmount before changing virtual mount access"
        }
        selection?.resolve { VirtualMountIdentity.lookup(context, it) }
        VirtualMountIdentity.save(context, guid, selection)
    }

    // Tracked results can outlive their daemon. Check its per-mount argument again
    // in the same shell before signalling a potentially recycled process ID.
    private fun daemonMatches(info: VirtualMountInfo): String {
        val identity = info.statusFile?.let { "--status=${it.absolutePath}" } ?: info.mountPoint
        return "tr \"\\0\" \"\\n\" < /proc/${info.pid}/cmdline 2>/dev/null | grep -Fxq -- '$identity'"
    }

    /**
     * Tells the FUSE daemon serving [devicePath] that the volume changed
     * through the SAF provider's own session: SIGUSR1 makes it rebuild its
     * FatFs/ntfs-3g caches, so the next FUSE request sees the new content.
     * No-op (and no root exec) when nothing is virtually mounted.
     */
    fun notifyDataChanged(devicePath: String) {
        val info = activeMounts[devicePath] ?: return
        if (info.pid <= 1) return
        Thread {
            try {
                RootAccess.exec("${daemonMatches(info)} && kill -USR1 ${info.pid}", 2000)
            } catch (_: Throwable) {}
        }.apply { isDaemon = true; name = "fuse-notify" }.start()
    }

    /** Notifies every active virtual mount (used by the manual refresh). */
    fun notifyAllDataChanged() {
        for (path in activeMounts.keys) {
            notifyDataChanged(path)
        }
    }

    /**
     * Mounts only from a live unlocked session. Any automatic restoration goes
     * through the same authorization gate as SAF and device detection.
     */
    fun mountRemembered(context: Context, devicePath: String, expectedGuid: String? = null): Result<VirtualMountInfo> {
        return when (val admission = ProcessSessionTransition.gate.admit {
            mountRememberedAdmitted(context, devicePath, expectedGuid)
        }) {
            is SessionTransitionGate.Admission.Accepted -> admission.value
            SessionTransitionGate.Admission.Rejected -> Result.failure(IOException("Volume session is changing"))
        }
    }

    private fun mountRememberedAdmitted(context: Context, devicePath: String, expectedGuid: String?): Result<VirtualMountInfo> {
        val guid = expectedGuid?.takeIf { it.isNotBlank() }
            ?: UnlockManager.getGuidForPath(devicePath)
            ?: BitLockerDetector.getVolumeGuid(devicePath)
            ?: return Result.failure(IllegalStateException(context.getString(R.string.mount_err_cannot_get_guid)))
        if (UnlockManager.isManuallyLocked(guid, devicePath)) {
            return Result.failure(IllegalStateException(context.getString(R.string.mount_err_manually_locked)))
        }

        var sessionCred = UnlockManager.getSessionCredential(devicePath, guid)
        if (sessionCred == null) {
            UnlockManager.ensureUnlocked(context, devicePath, 0L, guid)
            sessionCred = UnlockManager.getSessionCredential(devicePath, guid)
        }
        val (cleanKey, isRecovery) = sessionCred
            ?: return Result.failure(IllegalStateException(context.getString(R.string.unlock_authentication_required)))
        val devInfo = DeviceIdentity.queryDeviceInfo(devicePath)

        val resolvedPath = resolveBlockDevice(devicePath, guid)
            ?: return Result.failure(IllegalStateException(context.getString(R.string.mount_err_no_block_device)))

        return mount(
            context = context,
            devicePath = resolvedPath,
            offset = 0L,
            key = cleanKey,
            isRecovery = isRecovery,
            volumeLabel = devInfo.friendlyName,
            volumeGuid = guid,
            originalPath = devicePath
        )
    }

    /**
     * Formats a standard USB drive storage ID (e.g. ABCD-1234) mimicking Android's native
     * OTG mount point naming convention, derived from the first 8 hex characters of the volume GUID.
     */
    fun formatStorageId(guid: String?, devicePath: String): String {
        val rawGuid = if (!guid.isNullOrBlank()) {
            guid
        } else {
            BitLockerDetector.getVolumeGuid(devicePath) ?: ""
        }
        val clean = rawGuid.replace("-", "").trim().uppercase().filter { it.isLetterOrDigit() }
        if (clean.length >= 8) {
            val p1 = clean.substring(0, 4)
            val p2 = clean.substring(4, 8)
            return "$p1-$p2"
        }
        val devClean = devicePath.filter { it.isLetterOrDigit() }.takeLast(8).uppercase().padStart(8, '0')
        return "${devClean.substring(0, 4)}-${devClean.substring(4, 8)}"
    }

    /**
     * Mounts a BitLocker volume via FUSE daemon directly to /storage/<ID> (e.g. /storage/ABCD-1234).
     */
    @Synchronized
    fun mount(
        context: Context,
        devicePath: String,
        offset: Long,
        key: String,
        isRecovery: Boolean,
        volumeLabel: String,
        volumeGuid: String,
        originalPath: String? = null,
        requestedReadOnly: Boolean? = null,
        appAccess: Map<String, VirtualMountPermission>? = null
    ): Result<VirtualMountInfo> {
        if (!isSupported()) {
            return Result.failure(IllegalStateException("Root access is required for /storage virtual mount"))
        }
        val effectivePath = if (devicePath.startsWith("/dev/block/")) {
            devicePath
        } else {
            resolveBlockDevice(devicePath, volumeGuid)
                ?: return Result.failure(IllegalArgumentException(context.getString(R.string.mount_err_no_block_device)))
        }

        // Defense in depth: devicePath, offset-derived strings and the storage
        // id below are all interpolated into `su -c` commands. The mount entry
        // points (remembered / registerDirect / dialog) bypass
        // DislockerCore.open, so validate here, at the choke point.
        DevicePathSecurity.requireValid(effectivePath)

        val selection: MountSelection?
        val accessOption = try {
            val saved = VirtualMountIdentity.load(context, volumeGuid)
            require(saved == null || appAccess == null || appAccess == saved.permissions) {
                "Cannot override saved application access during mount"
            }
            selection = saved ?: appAccess?.let { VirtualMountIdentity.capture(context, it) }
            selection?.resolve { VirtualMountIdentity.lookup(context, it) }
        } catch (e: Exception) {
            return Result.failure(e)
        }

        // Check if already mounted and healthy
        val existingMatch = activeMounts[effectivePath] ?: activeMounts[devicePath] ?: (if (originalPath != null) activeMounts[originalPath] else null)
        existingMatch?.let { existing ->
            val alive = try {
                RootAccess.execTimeout("${daemonMatches(existing)} && echo alive", 500)?.contains("alive") == true
            } catch (_: Exception) { true }
            if (alive) {
                if (existing.accessOption != accessOption ||
                    (accessOption != null && accessLeases[existing.statusFile]?.stillValid() != true)) {
                    return Result.failure(IOException("Unmount before changing virtual mount access"))
                }
                Log.i(TAG, "Already mounted for $effectivePath at ${existing.mountPoint}")
                return Result.success(existing)
            } else {
                if (existing.statusFile != null) {
                    return Result.failure(IOException("Previous virtual mount needs shutdown confirmation"))
                }
                activeMounts.remove(effectivePath)
                activeMounts.remove(devicePath)
                if (originalPath != null) activeMounts.remove(originalPath)
            }
        }

        // Prune dead mounts from activeMounts
        activeMounts.entries.removeIf { (_, info) ->
            if (info.statusFile != null) return@removeIf false
            val dead = try {
                RootAccess.execTimeout("su -c 'kill -0 ${info.pid} 2>/dev/null && echo alive'", 300)?.contains("alive") != true
            } catch (_: Exception) { false }
            dead
        }

        com.bitlockerdroid.util.DevicePathSecurity.requireValid(effectivePath)
        val daemonPath = RootAccess.ensureFuseDaemonInstalled(context)
        if (daemonPath.isNullOrBlank() || daemonPath.contains('\'') || daemonPath.contains('\n') || daemonPath.contains('\r')) {
            LogFile.write("app", "VirtualStorageMount: bitlocker_fuse binary unavailable")
            return Result.failure(IllegalStateException("bitlocker_fuse binary unavailable"))
        }

        // Mimic real Android USB OTG naming: /storage/ABCD-1234 using the first 8 hex characters of GUID
        val storageId = formatStorageId(volumeGuid, effectivePath)
        var mountPoint = "/storage/$storageId"
        var suffix = 1
        while (activeMounts.values.any { it.mountPoint == mountPoint && it.devicePath != effectivePath }) {
            suffix++
            mountPoint = "/storage/${storageId}_$suffix"
        }

        recoverDisconnectedMounts()
        // A daemon left by another process may still be flushing. Never kill it to remount.
        val available = RootAccess.exec(
            "su -M -c 'for pid in \$(pidof bitlocker_fuse); do " +
                "tr \"\\0\" \"\\n\" < /proc/\$pid/cmdline | grep -Fxq -- \"$effectivePath\" && exit 1; done; " +
                "grep -Fq \" $mountPoint \" /proc/mounts; test \$? -eq 1'"
        )
        if (available?.first != 0) return Result.failure(IOException("Virtual mount is busy or unavailable"))

        val keyType = if (isRecovery) 2 else 1
        LogFile.write("app", "VirtualStorageMount: starting FUSE mount for $effectivePath -> $mountPoint (keyType=$keyType)")

        val status = try {
            File.createTempFile("fuse-status-", ".status", context.noBackupFilesDir)
        } catch (e: IOException) {
            return Result.failure(e)
        }
        var registered = false
        try {
            if (selection != null) {
                accessLeases[status] = MountAccessLease(
                    context.applicationContext, status, selection, checkNotNull(accessOption)
                ) { revokeMount(status) }
            }
            val isRo = requestedReadOnly ?: PreferenceHelper.isVolumeReadOnly(context, volumeGuid, originalPath ?: effectivePath)
            val roFlag = if (isRo) "ro" else "rw"
            val accessArg = accessOption?.let { " '$it'" }.orEmpty()
            val cmd = "'$daemonPath' '$effectivePath' $offset $keyType - '$mountPoint' $roFlag '--status=${status.absolutePath}'$accessArg"
            val pb = ProcessBuilder("su", "-M", "-c", cmd)
            pb.redirectErrorStream(true)
            val proc = pb.start()

            // Pass key via stdin to bitlocker_fuse
            proc.outputStream.bufferedWriter().use { writer ->
                writer.write(key + "\n")
                writer.flush()
            }

            val reader = BufferedReader(InputStreamReader(proc.inputStream))
            var mountedPid = -1
            val errorOutput = StringBuilder()

            val deadline = System.currentTimeMillis() + 8000L
            while (System.currentTimeMillis() < deadline) {
                if (reader.ready()) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("MOUNTED_PID=")) {
                        mountedPid = line.substringAfter("MOUNTED_PID=").trim().toIntOrNull() ?: -1
                        break
                    } else {
                        errorOutput.append(line).append("\n")
                    }
                } else {
                    try {
                        proc.exitValue()
                        while (reader.ready()) {
                            reader.readLine()?.let { errorOutput.append(it).append("\n") }
                        }
                        break
                    } catch (_: IllegalThreadStateException) {
                        Thread.sleep(100)
                    }
                }
            }

            if (mountedPid <= 0) {
                // A different volume may have a running daemon too.
                mountedPid = RootAccess.execTimeout(
                    "for pid in \$(pidof bitlocker_fuse); do tr \"\\0\" \"\\n\" < /proc/\$pid/cmdline " +
                        "| grep -Fxq -- \"--status=${status.absolutePath}\" && echo \$pid; done", 1000
                )?.trim()?.toIntOrNull() ?: -1
            }

            if (mountedPid > 0) {
                val info = VirtualMountInfo(
                    devicePath = effectivePath,
                    volumeGuid = volumeGuid,
                    mountPoint = mountPoint,
                    volumeLabel = volumeLabel,
                    pid = mountedPid,
                    readOnly = isRo,
                    accessOption = accessOption,
                    statusFile = status
                )
                activeMounts[effectivePath] = info
                registered = true
                if (!originalPath.isNullOrBlank()) {
                    activeMounts[originalPath] = info
                }
                if (devicePath != effectivePath) {
                    activeMounts[devicePath] = info
                }
                notifyStateChanged()
                LogFile.write("app", "VirtualStorageMount: mounted successfully at $mountPoint (PID=$mountedPid)")
                return Result.success(info)
            } else {
                status.delete()
                val err = errorOutput.toString().trim()
                LogFile.write("app", "VirtualStorageMount: mount failed for $effectivePath. $err")
                return Result.failure(RuntimeException("Mount failed: $err"))
            }
        } catch (e: Throwable) {
            status.delete()
            Log.e(TAG, "Virtual mount failed", e)
            LogFile.write("app", "VirtualStorageMount: exception mounting $effectivePath: ${e.message}")
            return Result.failure(e)
        } finally {
            if (!registered) closeLease(status)
        }
    }

    /** Called under the session admission gate, before closing backing sessions. */
    @Synchronized
    internal fun refreshForHandoff(disk: String?): List<VirtualMountInfo> {
        val mounts = FuseHandoff.inventory(
            RootAccess.exec(FuseHandoff.command), ContextProvider.app.noBackupFilesDir,
            activeMounts.values, disk, DeviceIdentity::resolveParentDiskNode
        )
        val additions = mounts.filter { it !in activeMounts.values }
        if (additions.any { activeMounts.containsKey(it.devicePath) }) {
            throw IOException("Virtual mount alias changed")
        }
        for (mount in additions) {
            val guid = UnlockManager.getGuidForPath(mount.devicePath)
            activeMounts[mount.devicePath] = if (guid == null) mount else mount.copy(volumeGuid = guid)
        }
        if (additions.isNotEmpty()) notifyStateChanged()
        return mounts.map { activeMounts[it.devicePath] ?: throw IOException("Virtual mount changed") }
    }

    /** Includes daemons which outlived the app process and have no unlocked session. */
    @Synchronized
    internal fun finishHandoff(disk: String?): List<String> = FuseHandoff.closeRemaining(
        inventory = { refreshForHandoff(disk) },
        close = { unmountChecked(it.devicePath, it) }
    )

    /** Safe-eject variant: keep tracking a daemon that has not confirmed its exit. */
    @Synchronized
    fun unmountChecked(devicePath: String, expected: VirtualMountInfo? = null) {
        val info = activeMounts[devicePath] ?: expected?.let { activeMounts[it.devicePath] }
            ?: activeMounts.values.firstOrNull { it.devicePath == devicePath }
        if (expected != null && info !== expected) throw java.io.IOException("Virtual mount changed")
        if (info == null) return
        if (info.pid <= 1) throw IOException("Could not confirm virtual mount identity")
        // Normal umount rejects busy files and lets the kernel close /dev/fuse.
        // Do not interrupt in-flight requests or the daemon's final metadata sync.
        val detached = RootAccess.exec(
            "su -M -c 'rows=\$(grep -F \" ${info.mountPoint} \" /proc/mounts); " +
                "case \$? in 1) exit 0;; 0) ;; *) exit 1;; esac; " +
                "test \"\$(echo \"\$rows\" | wc -l)\" -eq 1 || exit 1; " +
                "case \"\$rows\" in \"bitlocker ${info.mountPoint} fuse \"*) ;; *) exit 1;; esac; " +
                "${daemonMatches(info)} && umount \"${info.mountPoint}\"'"
        )
        if (detached?.first != 0) throw IOException("Could not detach the virtual mount")
        val deadline = android.os.SystemClock.elapsedRealtime() + 8000
        while (true) {
            val status = RootAccess.execTimeout(
                "if kill -0 ${info.pid} 2>/dev/null; then echo alive; else echo gone; fi", 500
            )
            if (status?.trim() == "gone") break
            if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                throw IOException("Virtual mount is still closing")
            }
            Thread.sleep(100)
        }
        closeLease(info.statusFile)
        val affectedPaths = mutableSetOf(devicePath, info.devicePath)
        activeMounts.entries.removeIf { entry ->
            val matches = entry.value === info
            if (matches) affectedPaths.add(entry.key)
            matches
        }
        RootAccess.exec("rmdir '${info.mountPoint}' 2>/dev/null")
        val openCores = affectedPaths.mapNotNull(UnlockManager::get).distinct().filterNot { it.isClosed }
        try {
            FuseExitStatus.finish(info.statusFile) {
                var failure: Throwable? = null
                for (core in openCores) {
                    try {
                        core.invalidateAfterVirtualUnmount()
                    } catch (e: Throwable) {
                        if (failure == null) failure = e else failure.addSuppressed(e)
                    }
                }
                failure?.let { throw it }
            }
            Log.i(TAG, "Confirmed virtual unmount for $devicePath")
        } finally {
            notifyStateChanged()
            if (openCores.isNotEmpty()) {
                runCatching { BitLockerDocumentsProvider.notifyAllDocumentsChanged(ContextProvider.app) }
            }
        }
    }

    /** Unmounts a virtual storage mount point during best-effort cleanup. */
    @Synchronized
    fun unmount(devicePath: String) {
        val info = activeMounts.remove(devicePath)
            ?: activeMounts.values.firstOrNull { it.devicePath == devicePath }
        val affectedPaths = mutableSetOf(devicePath)
        if (info != null) {
            affectedPaths.add(info.devicePath)
            activeMounts.entries.removeIf { entry ->
                val matches = entry.value === info
                if (matches) affectedPaths.add(entry.key)
                matches
            }
        }
        val mountPoint = info?.mountPoint
        LogFile.write("app", "VirtualStorageMount: unmounting $devicePath ($mountPoint)")
        try {
            if (!mountPoint.isNullOrBlank()) {
                // Lazy detach mountpoint in global mount namespace and cleanup dir
                RootAccess.exec("su -M -c 'umount -l \"$mountPoint\" 2>/dev/null; rmdir \"$mountPoint\" 2>/dev/null'")
            }
            if (info != null && info.pid > 1) {
                RootAccess.exec("${daemonMatches(info)} && kill -TERM ${info.pid} 2>/dev/null")
                // Wait up to 1000ms for daemon to flush and cleanly terminate
                var terminated = false
                for (i in 1..10) {
                    val alive = try {
                        RootAccess.execTimeout("su -c 'kill -0 ${info.pid} 2>/dev/null && echo alive'", 200)?.contains("alive") == true
                    } catch (_: Exception) { false }
                    if (!alive) {
                        terminated = true
                        break
                    }
                    Thread.sleep(100)
                }
                if (!terminated) {
                    // Force kill if daemon failed to cleanly terminate within timeout
                    RootAccess.exec("${daemonMatches(info)} && kill -9 ${info.pid} 2>/dev/null")
                }
            }
            if (info == null) {
                // No tracked PID on physical disconnect. Only signal matching FUSE daemons.
                DevicePathSecurity.requireValid(devicePath)
                RootAccess.exec(
                    "for pid in \$(pidof bitlocker_fuse 2>/dev/null); do " +
                        "tr \"\\0\" \"\\n\" < /proc/\$pid/cmdline 2>/dev/null | " +
                        "grep -Fxq -- \"$devicePath\" && kill -TERM \$pid; done"
                )
            }
        } catch (e: Throwable) {
            Log.w(TAG, "unmount error", e)
        } finally {
            closeLease(info?.statusFile)
            info?.statusFile?.delete()
            // Once FUSE stops, SAF must drop data cached before its last writes.
            val openCores = affectedPaths.mapNotNull(UnlockManager::get).filterNot { it.isClosed }
            openCores.forEach { core -> runCatching { core.invalidateAfterVirtualUnmount() } }
            notifyStateChanged()
            if (openCores.isNotEmpty()) {
                runCatching { BitLockerDocumentsProvider.notifyAllDocumentsChanged(ContextProvider.app) }
            }
        }
    }

    /**
     * Unmounts all active virtual mounts.
     */
    @Synchronized
    fun unmountAll() {
        for (path in activeMounts.keys) {
            unmount(path)
        }
        activeMounts.clear()
        notifyStateChanged()
        recoverDisconnectedMounts()
    }
}
