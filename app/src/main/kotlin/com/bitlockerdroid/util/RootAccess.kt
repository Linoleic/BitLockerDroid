package com.bitlockerdroid.util

import android.util.Log
import com.bitlockerdroid.R
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Runs shell commands via KernelSU / Magisk `su` so the app can read block
 * devices that SELinux normally blocks for unprivileged apps.
 *
 * The user must grant root to com.bitlockerdroid in the KernelSU manager.
 */
object RootAccess {

    private const val TAG = "RootAccess"

    @Volatile
    var cachedHasSu: Boolean? = null
        private set
    @Volatile
    private var lastSuCheckTime = 0L

    data class RootSolutionInfo(
        val hasRoot: Boolean,
        val isDeviceRooted: Boolean = hasRoot,
        val solutionName: String,
        val version: String? = null,
        val summary: String
    )

    @Volatile
    var cachedRootSolution: RootSolutionInfo? = null
        private set

    fun invalidateCache() {
        cachedHasSu = null
        cachedRootSolution = null
        lastSuCheckTime = 0L
    }

    /** Whether `su` is available on the device (does not require an active grant). Results are cached for 10s. */
    fun isDeviceRooted(forceRefresh: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedHasSu != null && (now - lastSuCheckTime < 10000L)) {
            return cachedHasSu!!
        }
        val result = try {
            // exec() reads stdout/stderr concurrently under a hard timeout;
            // a blocking readText() here would hang forever on a grant dialog.
            val out = exec("id", 2000)?.second ?: ""
            out.contains("uid=0") || out.contains("root")
        } catch (e: Throwable) {
            Log.w(TAG, "su check failed", e)
            false
        }
        cachedHasSu = result
        lastSuCheckTime = now
        return result
    }

    /** Whether Root is currently enabled by user preference AND available on device. */
    fun hasSu(forceRefresh: Boolean = false): Boolean {
        if (!PreferenceHelper.useRootAccess) return false
        return isDeviceRooted(forceRefresh)
    }

    /**
     * Inspects the environment to dynamically detect the root solution (KernelSU, Magisk, APatch, etc.)
     * and its version string.
     */
    fun getRootSolution(forceRefresh: Boolean = false): RootSolutionInfo {
        if (!forceRefresh && cachedRootSolution != null) {
            return cachedRootSolution!!
        }

        val ctx = try { ContextProvider.app } catch (_: Throwable) { null }
        val granted = ctx?.getString(R.string.root_status_authorized) ?: "Granted"
        val unauth = ctx?.getString(R.string.root_status_unauthorized) ?: "Not granted"
        val unauthDesc = ctx?.getString(R.string.root_status_unauthorized_desc) ?: "Root access not granted"
        val authDesc = ctx?.getString(R.string.root_status_authorized_desc) ?: "Root access granted"
        val disabledBadge = ctx?.getString(R.string.settings_root_disabled_badge) ?: "Root Disabled"

        val deviceRooted = isDeviceRooted(forceRefresh)
        val rootActive = PreferenceHelper.useRootAccess && deviceRooted

        if (!deviceRooted) {
            val unauthInfo = RootSolutionInfo(
                hasRoot = false,
                isDeviceRooted = false,
                solutionName = unauth,
                version = null,
                summary = unauthDesc
            )
            cachedRootSolution = unauthInfo
            return unauthInfo
        }

        var rawVersion = ""
        try {
            // `su -v` is invoked directly (no -c). Read concurrently under a
            // timeout instead of readText(), which blocks indefinitely.
            val p = Runtime.getRuntime().exec(arrayOf("su", "-v"))
            val proc = ProcessThread(p)
            proc.start()
            proc.join(1500)
            if (proc.isAlive) destroyQuietly(p)
            rawVersion = proc.result?.trim() ?: ""
        } catch (_: Throwable) {}

        if (rawVersion.isBlank()) {
            rawVersion = execTimeout("su -v", 1500)?.trim() ?: ""
        }

        var ksudVer = ""
        if (rawVersion.contains("KernelSU", ignoreCase = true) || rawVersion.isBlank()) {
            ksudVer = execTimeout("ksud -V", 1000)?.trim() ?: ""
        }

        val info = when {
            rawVersion.contains("KernelSU", ignoreCase = true) || ksudVer.isNotBlank() -> {
                val ver = if (rawVersion.contains(":KernelSU")) {
                    rawVersion.substringBefore(":KernelSU")
                } else if (rawVersion.contains("KernelSU")) {
                    rawVersion.substringAfter("KernelSU").trim().removePrefix("v")
                } else {
                    ksudVer
                }
                val cleanVer = ver.trim().takeIf { it.isNotBlank() }
                val summ = if (!PreferenceHelper.useRootAccess) {
                    if (cleanVer != null) "KernelSU ($cleanVer) · $disabledBadge" else "KernelSU · $disabledBadge"
                } else {
                    if (cleanVer != null) "$granted · KernelSU ($cleanVer)" else "$granted · KernelSU"
                }
                RootSolutionInfo(
                    hasRoot = rootActive,
                    isDeviceRooted = true,
                    solutionName = "KernelSU",
                    version = cleanVer,
                    summary = summ
                )
            }
            rawVersion.contains("MAGISK", ignoreCase = true) -> {
                val ver = rawVersion.substringBefore(":")
                val cleanVer = ver.trim().takeIf { it.isNotBlank() }
                val summ = if (!PreferenceHelper.useRootAccess) {
                    if (cleanVer != null) "Magisk ($cleanVer) · $disabledBadge" else "Magisk · $disabledBadge"
                } else {
                    if (cleanVer != null) "$granted · Magisk ($cleanVer)" else "$granted · Magisk"
                }
                RootSolutionInfo(
                    hasRoot = rootActive,
                    isDeviceRooted = true,
                    solutionName = "Magisk",
                    version = cleanVer,
                    summary = summ
                )
            }
            rawVersion.contains("APatch", ignoreCase = true) -> {
                val ver = rawVersion.substringBefore(":")
                val cleanVer = ver.trim().takeIf { it.isNotBlank() }
                val summ = if (!PreferenceHelper.useRootAccess) {
                    if (cleanVer != null) "APatch ($cleanVer) · $disabledBadge" else "APatch · $disabledBadge"
                } else {
                    if (cleanVer != null) "$granted · APatch ($cleanVer)" else "$granted · APatch"
                }
                RootSolutionInfo(
                    hasRoot = rootActive,
                    isDeviceRooted = true,
                    solutionName = "APatch",
                    version = cleanVer,
                    summary = summ
                )
            }
            rawVersion.isNotBlank() -> {
                val summ = if (!PreferenceHelper.useRootAccess) {
                    "$rawVersion · $disabledBadge"
                } else {
                    "$granted ($rawVersion)"
                }
                RootSolutionInfo(
                    hasRoot = rootActive,
                    isDeviceRooted = true,
                    solutionName = "SU",
                    version = rawVersion,
                    summary = summ
                )
            }
            else -> {
                val summ = if (!PreferenceHelper.useRootAccess) {
                    "$granted · $disabledBadge"
                } else {
                    authDesc
                }
                RootSolutionInfo(
                    hasRoot = rootActive,
                    isDeviceRooted = true,
                    solutionName = granted,
                    version = null,
                    summary = summ
                )
            }
        }

        cachedRootSolution = info
        return info
    }

    @Volatile
    private var cachedSelinuxStatus: String? = null

    /** Inspects SELinux status directly without root requirement. */
    fun getSelinuxStatus(): String {
        cachedSelinuxStatus?.let { return it }
        val status = try {
            val f = java.io.File("/sys/fs/selinux/enforce")
            if (f.exists()) {
                val c = f.readText().trim()
                if (c == "1") "Enforcing" else "Permissive"
            } else {
                "Enforcing"
            }
        } catch (_: Exception) {
            "Enforcing"
        }
        cachedSelinuxStatus = status
        return status
    }

    /**
     * Runs `su -c <command>` and returns (exitCode, stdout).
     * Returns null if su itself fails to start or times out (default 5s).
     */
    fun exec(command: String, timeoutMs: Long = 5000): Pair<Int, String>? {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            val proc = ProcessThread(p)
            proc.start()
            proc.join(timeoutMs)
            if (proc.isAlive) {
                destroyQuietly(p)
                Log.w(TAG, "su exec timed out ($timeoutMs ms): $command")
                null
            } else {
                val exit = try { p.exitValue() } catch (_: Exception) { 0 }
                exit to (proc.result ?: "")
            }
        } catch (e: Throwable) {
            Log.w(TAG, "su exec failed: $command", e)
            null
        }
    }

    /** Runs `su -c <command>` with a timeout; returns stdout or null on timeout/error. */
    fun execTimeout(command: String, timeoutMs: Long = 5000): String? {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            val proc = ProcessThread(p)
            proc.start()
            proc.join(timeoutMs)
            if (proc.isAlive) {
                destroyQuietly(p)
                Log.w(TAG, "su exec timed out: $command")
                null
            } else {
                proc.result?.trim()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "su exec failed: $command", e)
            null
        }
    }

    /** Runs `su -c <command>` and returns raw stdout bytes, or null on timeout/error. */
    fun execBytes(command: String, timeoutMs: Long = 10000): ByteArray? {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            val proc = ByteProcessThread(p)
            proc.start()
            proc.join(timeoutMs)
            if (proc.isAlive) {
                destroyQuietly(p)
                Log.w(TAG, "su exec timed out: $command")
                null
            } else {
                proc.result
            }
        } catch (e: Throwable) {
            Log.w(TAG, "su exec failed: $command", e)
            null
        }
    }

    /**
     * Runs `su -c <command>` and streams [inputBytes] into process stdin.
     * Returns true if the process exits with status 0 within [timeoutMs].
     */
    fun execWriteBytes(command: String, inputBytes: ByteArray, timeoutMs: Long = 15000): Boolean {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            // Drain stdout/stderr so a chatty command can't block on full
            // pipe buffers while we wait for its exit.
            drainQuietly(p)
            val thread = Thread {
                try {
                    p.outputStream.use { out ->
                        out.write(inputBytes)
                        out.flush()
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "failed writing bytes to su stdin", e)
                }
            }
            thread.start()
            val finished = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                destroyQuietly(p)
                Log.w(TAG, "su execWriteBytes timed out: $command")
                false
            } else {
                p.exitValue() == 0
            }
        } catch (e: Throwable) {
            Log.w(TAG, "su execWriteBytes failed: $command", e)
            false
        }
    }

    /** Closes streams and destroys the process (best effort, also kills children of su). */
    private fun destroyQuietly(p: Process) {
        try { p.inputStream.close() } catch (_: Throwable) {}
        try { p.outputStream.close() } catch (_: Throwable) {}
        try { p.errorStream.close() } catch (_: Throwable) {}
        p.destroy()
        try { p.destroyForcibly() } catch (_: Throwable) {}
    }

    /** Consumes stdout/stderr on daemon threads, discarding the content. */
    private fun drainQuietly(p: Process) {
        Thread { try { p.inputStream.readBytes() } catch (_: Throwable) {} }.apply { isDaemon = true; start() }
        Thread { try { p.errorStream.readBytes() } catch (_: Throwable) {} }.apply { isDaemon = true; start() }
    }

    private class ByteProcessThread(private val p: Process) : Thread() {
        @Volatile
        var result: ByteArray? = null

        override fun run() {
            try {
                // Drain stderr concurrently: it must never be left unread
                // while we block on stdout, or the pipe fills and wedges su.
                val errDrain = Thread { try { p.errorStream.readBytes() } catch (_: Throwable) {} }
                errDrain.isDaemon = true
                errDrain.start()
                val out = p.inputStream.readBytes()
                p.waitFor()
                try { errDrain.join(1000) } catch (_: Throwable) {}
                result = out
            } catch (e: Throwable) {
                result = null
            }
        }
    }

    private class ProcessThread(private val p: Process) : Thread() {
        @Volatile
        var result: String? = null

        override fun run() {
            try {
                // Read stdout and stderr concurrently. Reading one fully and
                // then the other deadlocks once the unread pipe buffer (64KB)
                // fills while the process is still running.
                val errBytes = java.io.ByteArrayOutputStream()
                val errDrain = Thread {
                    try {
                        val buf = ByteArray(8192)
                        val err = p.errorStream
                        while (true) {
                            val n = err.read(buf)
                            if (n <= 0) break
                            errBytes.write(buf, 0, n)
                        }
                    } catch (_: Throwable) {}
                }
                errDrain.isDaemon = true
                errDrain.start()

                val out = p.inputStream.readBytes()
                p.waitFor()
                try { errDrain.join(1000) } catch (_: Throwable) {}
                result = (String(out) + "\n" + errBytes.toString()).trim()
            } catch (e: Throwable) {
                result = null
            }
        }
    }

    /** Returns the packaged helper or installs a verified copy in the app-private directory. */
    private fun installBundledBinary(
        context: android.content.Context,
        libFileName: String,
        targetName: String
    ): String? = installBundledBinary(
        File(context.applicationInfo.nativeLibraryDir, libFileName),
        File(context.applicationInfo.sourceDir),
        android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a",
        File(context.filesDir, targetName)
    )?.absolutePath

    internal fun installBundledBinary(
        nativeBin: File,
        apk: File,
        abi: String,
        target: File
    ): File? {
        if (nativeBin.isFile) {
            if (nativeBin.canExecute()) return nativeBin
            return installPrivateCopy(target, nativeBin.length(), nativeBin::inputStream)
        }

        return ZipFile(apk).use { archive ->
            val entry = archive.getEntry("lib/$abi/${nativeBin.name}")
                ?: archive.getEntry("lib/arm64-v8a/${nativeBin.name}")
                ?: return@use null
            installPrivateCopy(target, entry.size) { archive.getInputStream(entry) }
        }
    }

    private fun installPrivateCopy(target: File, size: Long, openSource: () -> InputStream): File? {
        val targetPath = target.toPath()
        val installedHash = if (Files.isRegularFile(targetPath, NOFOLLOW_LINKS) && target.length() == size) {
            try {
                target.inputStream().use(::sha256)
            } catch (_: IOException) {
                null
            }
        } else null
        if (installedHash != null && installedHash.contentEquals(openSource().use(::sha256))) {
            ensureOwnerOnlyExecutable(target)
            return target.takeIf { it.canExecute() }
        }

        // Stage in the same directory so replacement is atomic, including during concurrent installs.
        val staged = Files.createTempFile(targetPath.parent, "${target.name}-", ".tmp").toFile()
        try {
            val copied = openSource().use { input -> staged.outputStream().use { input.copyTo(it) } }
            if (copied != size) throw IOException("Incomplete native helper copy")
            ensureOwnerOnlyExecutable(staged)
            if (!staged.canExecute()) return null
            Files.move(staged.toPath(), targetPath, ATOMIC_MOVE, REPLACE_EXISTING)
            return target
        } finally {
            staged.delete()
        }
    }

    private fun sha256(input: InputStream): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count == -1) return digest.digest()
            digest.update(buffer, 0, count)
        }
    }

    private fun ensureOwnerOnlyExecutable(file: File) {
        val stat = try { android.system.Os.lstat(file.path) } catch (_: Throwable) { null }
        if (stat != null) {
            if ((stat.st_mode and 0b111_111_111) != 0b111_000_000) {
                android.system.Os.chmod(file.path, 0b111_000_000)
            }
            return
        }
        // Local JVM tests can stub both lstat (null) and chmod (no-op).
        // Without a real Android stat, use the host filesystem for permissions.
        try {
            Files.setPosixFilePermissions(
                file.toPath(),
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")
            )
            return
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX host (e.g., Windows unit test environment)
        }
        file.setReadable(false, false)
        file.setReadable(true, true)
        file.setWritable(false, false)
        file.setWritable(true, true)
        file.setExecutable(false, false)
        file.setExecutable(true, true)
    }

    /**
     * Ensures the high-performance bitlocker_io root helper binary is installed
     * in the app-private files directory with owner-only executable permissions.
     */
    fun ensureDaemonInstalled(context: android.content.Context): String? {
        try {
            return installBundledBinary(context, "libbitlocker_io.so", "bitlocker_io")
        } catch (e: Throwable) {
            Log.w(TAG, "ensureDaemonInstalled failed", e)
        }
        return null
    }

    /**
     * Ensures the userspace FUSE mount daemon binary (libbitlocker_fuse.so) is installed
     * in the app-private files directory with owner-only executable permissions.
     */
    fun ensureFuseDaemonInstalled(context: android.content.Context): String? {
        try {
            return installBundledBinary(context, "libbitlocker_fuse.so", "bitlocker_fuse")
        } catch (e: Throwable) {
            Log.w(TAG, "ensureFuseDaemonInstalled failed", e)
        }
        return null
    }

    /** Explicit device-cache barrier before Android detaches the kernel UAS driver. */
    internal fun syncForUsbHandoff(disk: String) {
        DevicePathSecurity.requireValid(disk)
        val helper = ensureDaemonInstalled(ContextProvider.app)
            ?: error("Root helper unavailable for USB cache sync")
        require(helper.none { it == '\'' || it.isISOControl() })
        val result = exec("'$helper' --sync-handoff '$disk'", 20_000)
        val success = result?.first == 0 && result.second.trim() == "SYNC_OK"
        val status = if (success) "confirmed" else "failed (exit=${result?.first})"
        Log.i(TAG, "USB handoff: $disk cache sync $status")
        LogFile.write("app", "USB handoff: $disk cache sync $status")
        check(success) { "Could not confirm USB cache sync for $disk" }
    }

    /**
     * Safely flushes caches, issues SCSI START STOP UNIT spindown, and offlines
     * the physical block device using bitlocker_io --spindown.
     */
    fun spindownDevice(devicePath: String, expectedDiskInode: Long? = null): Boolean {
        DevicePathSecurity.requireValid(devicePath)
        if (!hasSu()) return false
        val daemonPath = try {
            ensureDaemonInstalled(ContextProvider.app)
        } catch (_: Throwable) {
            null
        } ?: return false
        if (daemonPath.contains('\'') || daemonPath.contains('\n') || daemonPath.contains('\r')) {
            return false
        }

        val guard = if (expectedDiskInode != null) {
            require(devicePath.matches(Regex("/dev/block/sd[a-z]+")) && expectedDiskInode > 0)
            val disk = devicePath.substringAfterLast('/')
            """[ "$(stat -c %i /sys/block/$disk)" = "$expectedDiskInode" ] && """
        } else ""
        val daemonRes = exec("$guard'$daemonPath' --spindown '$devicePath'", 6000)
        if (daemonRes != null) {
            if (daemonRes.first == 0 && daemonRes.second.contains("\"success\":true")) {
                Log.i(TAG, "spindownDevice succeeded via daemon for $devicePath")
                return true
            }
            Log.e(TAG, "daemon spindown failed for $devicePath (code=${daemonRes.first}, out=${daemonRes.second}). Aborting to prevent data loss.")
            LogFile.write("app", "Root eject failed: code=${daemonRes.first}, result=${daemonRes.second.trim().take(1024)}")
            return false
        }

        Log.e(TAG, "bitlocker_io spindown command unavailable for $devicePath; refusing to report STOP/offline success")
        LogFile.write("app", "Root eject failed: spindown command unavailable for $devicePath")
        return false
    }
}
