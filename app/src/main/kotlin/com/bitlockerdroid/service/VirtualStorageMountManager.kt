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
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap

/**
 * VirtualStorageMountManager orchestrates userspace FUSE direct mounting of decrypted
 * BitLocker partitions to /storage/BitLocker_<Label>.
 *
 * Runs the bitlocker_fuse daemon in the PID 1 mount namespace via Root (`su -M`),
 * making the decrypted storage globally accessible to all Android apps (e.g. MT Manager,
 * MX Player, Termux) through real POSIX filesystem paths.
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
        val mountedAt: Long = System.currentTimeMillis()
    )

    private val activeMounts = ConcurrentHashMap<String, VirtualMountInfo>()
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
     * Unbinds USB Mass Storage devices from kernel drivers (uas or usb-storage) so that
     * user-space UsbManager / usbfs can claim the interfaces without driver busy errors.
     */
    fun unbindUsbStorage() {
        if (!RootAccess.hasSu()) return
        try {
            val script = "for dev in /sys/bus/usb/devices/*; do " +
                    "if [ -f \"\$dev/bInterfaceClass\" ] && [ \"\$(cat \"\$dev/bInterfaceClass\" 2>/dev/null)\" = \"08\" ]; then " +
                    "if [ -d \"\$dev/driver\" ]; then " +
                    "cur=\$(basename \"\$(readlink \"\$dev/driver\" 2>/dev/null)\"); " +
                    "if [ \"\$cur\" = 'uas' ] || [ \"\$cur\" = 'usb-storage' ]; then " +
                    "name=\$(basename \"\$dev\"); " +
                    "echo -n \"\$name\" > \"/sys/bus/usb/drivers/\$cur/unbind\" 2>/dev/null; " +
                    "fi; fi; fi; done"
            RootAccess.exec(script, 3000)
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

    /**
     * Inspects /proc/mounts and running bitlocker_fuse daemons to discover mounts
     * that were created by previous sessions or survived an app restart.
     */
    fun syncStateWithSystem() {
        if (!isSupported()) return
        try {
            val output = RootAccess.execTimeout(
                "su -c 'for pid in \$(pidof bitlocker_fuse 2>/dev/null); do tr \"\\0\" \" \" < /proc/\$pid/cmdline 2>/dev/null; echo \" PID=\$pid\"; done'",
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
                val tokens = cmdPart.split(" ")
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
                            pid = pid
                        )
                        changed = true
                        Log.i(TAG, "Discovered active mount from system: $devPath -> $mountPoint (PID=$pid)")
                    }
                }
            }

            // Remove mounts whose daemon PID is dead
            val iter = activeMounts.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (!runningPids.contains(entry.value.pid)) {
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
                RootAccess.exec("su -c 'kill -USR1 ${info.pid}'", 2000)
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
        originalPath: String? = null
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

        // Check if already mounted and healthy
        val existingMatch = activeMounts[effectivePath] ?: activeMounts[devicePath] ?: (if (originalPath != null) activeMounts[originalPath] else null)
        existingMatch?.let { existing ->
            val alive = try {
                RootAccess.execTimeout("su -c 'kill -0 ${existing.pid} 2>/dev/null && echo alive'", 500)?.contains("alive") == true
            } catch (_: Exception) { true }
            if (alive) {
                Log.i(TAG, "Already mounted for $effectivePath at ${existing.mountPoint}")
                return Result.success(existing)
            } else {
                activeMounts.remove(effectivePath)
                activeMounts.remove(devicePath)
                if (originalPath != null) activeMounts.remove(originalPath)
            }
        }

        // Prune dead mounts from activeMounts
        activeMounts.entries.removeIf { (_, info) ->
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

        // Clean up any stale mount or conflicting bitlocker_fuse daemon for this devicePath
        try {
            RootAccess.exec("su -c 'for pid in \$(pidof bitlocker_fuse 2>/dev/null); do if tr \"\\0\" \"\\n\" < /proc/\$pid/cmdline 2>/dev/null | grep -Fxq -- \"$effectivePath\"; then kill -9 \$pid 2>/dev/null; fi; done'")
            RootAccess.exec("su -M -c 'umount -l \"$mountPoint\" 2>/dev/null; rmdir \"$mountPoint\" 2>/dev/null'")
            // Also cleanup legacy /storage/BitLocker_* if present
            RootAccess.exec("su -M -c 'for m in /storage/BitLocker_*; do if [ -d \"\$m\" ]; then umount -l \"\$m\" 2>/dev/null; rmdir \"\$m\" 2>/dev/null; fi; done'")
        } catch (_: Throwable) {}

        val keyType = if (isRecovery) 2 else 1
        LogFile.write("app", "VirtualStorageMount: starting FUSE mount for $effectivePath -> $mountPoint (keyType=$keyType)")

        try {
            val isRo = PreferenceHelper.isVolumeReadOnly(context, volumeGuid, effectivePath)
            val roFlag = if (isRo) "ro" else "rw"
            val cmd = "'$daemonPath' '$effectivePath' $offset $keyType - '$mountPoint' $roFlag"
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
                // Fallback check: verify if mountpoint is present in /proc/mounts
                val checkOut = RootAccess.execTimeout("su -M -c 'cat /proc/mounts | grep \"$mountPoint\"'", 2000)
                if (!checkOut.isNullOrBlank() && checkOut.contains(mountPoint)) {
                    val pidsOut = RootAccess.execTimeout("su -c 'pidof bitlocker_fuse'", 1000)?.trim()
                    mountedPid = pidsOut?.split("\\s+".toRegex())?.firstOrNull()?.toIntOrNull() ?: 1
                }
            }

            if (mountedPid > 0) {
                val info = VirtualMountInfo(
                    devicePath = effectivePath,
                    volumeGuid = volumeGuid,
                    mountPoint = mountPoint,
                    volumeLabel = volumeLabel,
                    pid = mountedPid
                )
                activeMounts[effectivePath] = info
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
                val err = errorOutput.toString().trim()
                LogFile.write("app", "VirtualStorageMount: mount failed for $effectivePath. $err")
                return Result.failure(RuntimeException("Mount failed: $err"))
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Virtual mount failed", e)
            LogFile.write("app", "VirtualStorageMount: exception mounting $effectivePath: ${e.message}")
            return Result.failure(e)
        }
    }

    /** Safe-eject variant: keep tracking a daemon that has not confirmed its exit. */
    @Synchronized
    fun unmountChecked(devicePath: String) {
        val info = activeMounts[devicePath]
            ?: activeMounts.values.firstOrNull { it.devicePath == devicePath }
            ?: return
        val detached = RootAccess.exec("su -M -c 'if grep -Fq \" ${info.mountPoint} \" /proc/mounts; then umount -l \"${info.mountPoint}\"; fi'")
        if (detached == null || detached.first != 0) {
            throw java.io.IOException("Could not detach the virtual mount")
        }
        if (info.pid <= 1) throw java.io.IOException("Could not confirm virtual mount shutdown")
        if (info.pid > 1) {
            RootAccess.exec("kill -TERM ${info.pid} 2>/dev/null")
            var exited = false
            for (attempt in 1..20) {
                val status = RootAccess.execTimeout("if kill -0 ${info.pid} 2>/dev/null; then echo alive; else echo gone; fi", 500)
                if (status?.trim() == "gone") {
                    exited = true
                    break
                }
                Thread.sleep(100)
            }
            if (!exited) throw java.io.IOException("Virtual mount is still closing; eject was cancelled")
        }
        activeMounts.entries.removeIf { it.value.mountPoint == info.mountPoint }
        RootAccess.exec("rmdir '${info.mountPoint}' 2>/dev/null")
        notifyStateChanged()
    }

    /** Unmounts a virtual storage mount point during best-effort cleanup. */
    @Synchronized
    fun unmount(devicePath: String) {
        val info = activeMounts.remove(devicePath)
            ?: activeMounts.values.firstOrNull { it.devicePath == devicePath }
        val affectedPaths = mutableSetOf(devicePath)
        if (info != null) {
            activeMounts.entries.removeIf { entry ->
                val matches = entry.value.mountPoint == info.mountPoint || entry.value.volumeGuid == info.volumeGuid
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
                RootAccess.exec("su -c 'kill -TERM ${info.pid} 2>/dev/null'")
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
                    RootAccess.exec("su -c 'kill -9 ${info.pid} 2>/dev/null'")
                }
            }
            // Also cleanup any bitlocker_fuse matching this devicePath with SIGTERM -> SIGKILL fallback
            com.bitlockerdroid.util.DevicePathSecurity.requireValid(devicePath)
            RootAccess.exec("su -c 'for pid in \$(pidof bitlocker_fuse 2>/dev/null); do if tr \"\\0\" \"\\n\" < /proc/\$pid/cmdline 2>/dev/null | grep -Fxq -- \"$devicePath\"; then kill -TERM \$pid 2>/dev/null; sleep 0.1; kill -9 \$pid 2>/dev/null; fi; done'")
        } catch (e: Throwable) {
            Log.w(TAG, "unmount error", e)
        } finally {
            // Once FUSE stops, SAF must drop data cached before its last writes.
            val openCores = affectedPaths.mapNotNull(UnlockManager::get).filterNot { it.isClosed }
            openCores.forEach(DislockerCore::invalidateLocalCacheOnly)
            notifyStateChanged()
            if (openCores.isNotEmpty()) {
                BitLockerDocumentsProvider.notifyAllDocumentsChanged(ContextProvider.app)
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
        try {
            RootAccess.exec("su -M -c 'for m in \$(grep bitlocker_fuse /proc/mounts 2>/dev/null | awk \"{print \\\$2}\"); do umount -l \"\$m\" 2>/dev/null; rmdir \"\$m\" 2>/dev/null; done'")
            RootAccess.exec("su -M -c 'for m in /storage/BitLocker_*; do if [ -d \"\$m\" ]; then umount -l \"\$m\" 2>/dev/null; rmdir \"\$m\" 2>/dev/null; fi; done'")
            RootAccess.exec("su -c 'pkill -TERM bitlocker_fuse 2>/dev/null; sleep 0.2; pkill -9 bitlocker_fuse 2>/dev/null'")
        } catch (_: Throwable) {}
    }
}
