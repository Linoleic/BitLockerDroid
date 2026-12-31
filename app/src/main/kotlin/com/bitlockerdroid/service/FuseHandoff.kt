package com.bitlockerdroid.service

import com.bitlockerdroid.service.VirtualStorageMountManager.VirtualMountInfo
import com.bitlockerdroid.util.DevicePathSecurity
import java.io.File
import java.io.IOException

/** Startup discovery is best effort. A disk handoff needs a complete, global snapshot. */
internal object FuseHandoff {
    val command = """
        su -M -c 'pids=$(pidof bitlocker_fuse libbitlocker_fuse.so 2>/dev/null)
        case $? in 0|1) ;; *) exit 1;; esac
        for pid in ${'$'}pids; do
            printf "PID %s " "${'$'}pid"
            tr "\000" " " < /proc/${'$'}pid/cmdline || exit 1
            echo
        done
        echo MOUNTS
        grep -F " /storage/" /proc/self/mountinfo
        case $? in 0|1) ;; *) exit 1;; esac
        echo END'
    """.trimIndent()

    private val point = Regex("/storage/[A-Za-z0-9_-]+")
    private val disk = Regex("/dev/block/(sd[a-z]+|nvme[0-9]+n[0-9]+|mmcblk[0-9]+)")

    private fun uncertain(): Nothing = throw IOException("Could not confirm virtual mount ownership")

    // Clearing the one-byte stdin marker leaves two NULs before the mount point,
    // in addition to the previous argument separator. tr emits a space for each.
    fun daemonArgs(line: String): List<String> {
        val args = line.split(' ').filter(String::isNotEmpty)
        return if (args.getOrNull(4)?.startsWith("/storage/") == true) {
            args.take(4) + "-" + args.drop(4)
        } else args
    }

    fun inventory(
        result: Pair<Int, String>?,
        directory: File,
        tracked: Collection<VirtualMountInfo>,
        target: String?,
        parent: (String) -> String
    ): List<VirtualMountInfo> {
        if (result == null || result.first != 0) uncertain()
        val lines = result.second.trim().lines()
        val split = lines.indexOf("MOUNTS")
        if (split < 0 || lines.last() != "END") uncertain()
        val occupied = mutableListOf<String>()
        val mounted = mutableSetOf<String>()
        for (line in lines.subList(split + 1, lines.lastIndex)) {
            val fields = line.split(' ')
            val separator = fields.indexOf("-")
            if (separator < 6 || fields.size < separator + 4) uncertain()
            val path = fields[4]
            if (!path.startsWith("/storage/")) continue
            occupied.add(path)
            if (fields[separator + 2] == "bitlocker") {
                if (fields[separator + 1] != "fuse" || fields[3] != "/" || !mounted.add(path)) uncertain()
            }
        }
        val known = tracked.distinct()
        val live = lines.take(split).map { line ->
            val fields = line.split(' ', limit = 3)
            if (fields.size != 3 || fields[0] != "PID") uncertain()
            val pid = fields[1].toIntOrNull()?.takeIf { it > 1 } ?: uncertain()
            val args = daemonArgs(fields[2])
            if (args.size < 8 || args[4] != "-" || args[6] !in setOf("ro", "rw")) uncertain()
            val device = args[1]
            val path = args[5]
            if (args[0].substringAfterLast('/') !in setOf("bitlocker_fuse", "libbitlocker_fuse.so") ||
                !device.startsWith("/dev/block/") || !DevicePathSecurity.isValid(device) ||
                !point.matches(path) || !mounted.remove(path) || occupied.count { it == path } != 1
            ) uncertain()
            val status = FuseExitStatus.recover(directory, args) ?: uncertain()
            val matches = known.filter {
                it.devicePath == device || it.mountPoint == path || it.pid == pid || it.statusFile == status
            }
            if (matches.isEmpty()) {
                VirtualMountInfo(device, device.takeLast(8), path, path.substringAfterLast('/'), pid,
                    status, args[6] == "ro", args.firstOrNull { it.startsWith("--access=") })
            } else {
                matches.singleOrNull()?.takeIf {
                    it.devicePath == device && it.mountPoint == path && it.pid == pid && it.statusFile == status
                } ?: uncertain()
            }
        }
        if (mounted.isNotEmpty() || live.distinctBy { it.pid }.size != live.size ||
            live.distinctBy { it.devicePath }.size != live.size ||
            live.distinctBy { it.statusFile }.size != live.size
        ) uncertain()
        // Already exited daemons still owe a checked final sync. Never detach a replacement.
        val exited = known.filterNot { it in live }
        if (exited.any { it.mountPoint in occupied }) uncertain()
        if (target != null && !disk.matches(target)) uncertain()
        return (live + exited).filter {
            val owner = parent(it.devicePath)
            if (!disk.matches(owner)) uncertain()
            target == null || owner == target
        }
    }

    fun closeRemaining(
        inventory: () -> List<VirtualMountInfo>,
        close: (VirtualMountInfo) -> Unit
    ): List<String> {
        val pending = inventory()
        pending.forEach(close)
        if (pending.isNotEmpty() && inventory().isNotEmpty()) {
            throw IOException("Virtual mounts remain active")
        }
        return pending.map { it.devicePath }
    }
}
