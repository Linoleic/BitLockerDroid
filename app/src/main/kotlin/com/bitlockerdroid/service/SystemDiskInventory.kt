package com.bitlockerdroid.service

import android.content.Context
import android.hardware.usb.UsbManager
import android.provider.Settings
import android.system.Os
import com.bitlockerdroid.usb.UsbMountSnapshot
import com.bitlockerdroid.util.DeviceIdentity
import com.bitlockerdroid.util.LogFile
import com.bitlockerdroid.util.RootAccess
import java.io.File

/** Display-only kernel inventory. Never register these nodes as unlockable volumes. */
data class SystemDiskInventory(
    val path: String,
    val name: String,
    val capacity: Long,
    val partitions: List<Partition>
) {
    data class Partition(val node: String, val index: Int, val bytes: Long, val previouslyBitLocker: Boolean = false, val fsType: String? = null)

    companion object {
        private val diskName = Regex("sd[a-z]+")
        private val whitespace = Regex("""\s+""")

        internal fun parse(path: String, name: String, lines: Sequence<String>): SystemDiskInventory {
            val disk = path.substringAfterLast('/')
            if (!diskName.matches(disk)) return SystemDiskInventory(path, name, 0, emptyList())
            val parts = sortedMapOf<Int, Partition>()
            var capacity = 0L
            for (line in lines) {
                val fields = line.trim().split(whitespace)
                if (fields.size != 4) continue
                val node = fields[3]
                if (!node.startsWith(disk)) continue
                val kib = fields[2].toLongOrNull() ?: continue
                if (kib !in 1..Long.MAX_VALUE / 1024) continue
                if (node == disk) {
                    capacity = kib * 1024
                    continue
                }
                val index = node.removePrefix(disk).toIntOrNull() ?: continue
                // Linux exposes the MBR extended container as a 1 KiB placeholder.
                if (index <= 0 || node != "$disk$index" || kib == 1L) continue
                parts[index] = Partition(node, index, kib * 1024)
            }
            return SystemDiskInventory(path, name, capacity, parts.values.toList())
        }

        // Only use historical sizes/types on the same boot, USB attachment and kernel
        // block nodes. Never persist keys, GUIDs, paths usable by the I/O worker or grants.
        private fun identity(context: Context, path: String, address: String, nodes: List<String>): String? {
            val boot = runCatching {
                Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
            }.getOrNull() ?: return null
            if (boot < 0 || nodes.isEmpty()) return null
            val ids = nodes.map { node ->
                val link = "/sys/class/block/$node"
                val inode = runCatching { Os.lstat(link).st_ino }.getOrNull() ?: return null
                "$node:$inode"
            }
            return "$boot|$address|$path|${ids.joinToString()}"
        }

        private fun liveNodes(disk: String, rows: List<String>): List<String> {
            // Some Android builds allow readlink/lstat but deny directory listing.
            // Use kernel row names as candidates only, then verify each live sysfs link.
            val names = runCatching { File("/sys/class/block").list()?.asList() }.getOrNull()
                ?: rows.map { it.trim().split(whitespace).last() }.distinct()
            return names.filter { node ->
                node.startsWith(disk) && node.removePrefix(disk).toIntOrNull() != null &&
                    runCatching { Os.readlink("/sys/class/block/$node").endsWith("/block/$disk/$node") }
                        .getOrDefault(false)
            }.sorted()
        }

        private fun cache(context: Context, disk: String) = File(context.cacheDir, "layout-$disk.txt")

        internal fun rememberBeforeSwitch(context: Context, snapshot: UsbMountSnapshot, bitLockerPaths: Set<String>,
                                          mounted: List<UnencryptedVolume>) {
            if (snapshot.mountedDisks.isEmpty()) return
            runCatching {
                val devices = context.getSystemService(UsbManager::class.java)?.deviceList?.values.orEmpty()
                val lines = RootAccess.exec("cat /proc/partitions")?.takeIf { it.first == 0 }?.second?.lines().orEmpty()
                for (path in snapshot.mountedDisks) {
                    val disk = path.substringAfterLast('/')
                    if (!diskName.matches(disk)) continue
                    val file = cache(context, disk)
                    file.delete()
                    val device = devices.singleOrNull { snapshot.ownsDisk(it.deviceName, path) } ?: continue
                    val nodes = liveNodes(disk, lines)
                    val id = identity(context, path, device.deviceName, nodes) ?: continue
                    val layout = parse(path, "", lines.asSequence())
                    if (layout.capacity <= 0 || !nodes.containsAll(layout.partitions.map { it.node })) continue
                    val encrypted = layout.partitions.filter { "/dev/block/${it.node}" in bitLockerPaths }
                    val expected = nodes.toSet() + disk
                    val rows = lines.map { it.trim().split(whitespace).joinToString(" ") }
                        .filter { it.substringAfterLast(' ') in expected }
                    val types = mounted.filter { it.partitionName in nodes && it.fsType in setOf("NTFS", "exFAT", "FAT32") }
                        .map { "${it.partitionName}:${it.fsType}" }
                    val hints = encrypted.map { it.node } + types
                    file.writeText(listOf(id, hints.joinToString(",")).plus(rows).plus("end").joinToString("\n"))
                }
            }.onFailure { LogFile.write("app", "System partition snapshot unavailable: ${it.javaClass.simpleName}") }
        }

        internal fun combine(live: SystemDiskInventory, nodes: List<String>, id: String?, saved: List<String>): SystemDiskInventory {
            val disk = live.path.substringAfterLast('/')
            // A node name alone cannot distinguish a data partition from an extended container.
            if (id == null || saved.size < 4 || saved.first() != id || saved.last() != "end") return live
            val rows = saved.subList(2, saved.lastIndex)
            if (rows.map { it.substringAfterLast(' ') }.toSet() != nodes.toSet() + disk) return live
            val layout = parse(live.path, live.name, rows.asSequence())
            if (layout.capacity <= 0 || (live.capacity > 0 && live != layout)) return live
            val encrypted = saved[1].split(',').toSet()
            val types = encrypted.filter { ':' in it }.associate { it.substringBefore(':') to it.substringAfter(':') }
            return layout.copy(partitions = layout.partitions.map {
                it.copy(previouslyBitLocker = it.node in encrypted, fsType = types[it.node])
            })
        }

        internal fun attach(context: Context, volumes: List<UnencryptedVolume>): List<UnencryptedVolume> {
            if (volumes.isEmpty()) return volumes
            val snapshot = UsbMountSnapshot.read(context)
            if (snapshot.mountedDisks.isEmpty()) return volumes
            val devices = runCatching {
                context.getSystemService(UsbManager::class.java)?.deviceList?.values.orEmpty()
            }.getOrDefault(emptyList())
            val lines = runCatching { File("/proc/partitions").readLines() }.getOrDefault(emptyList())
            val disks = snapshot.mountedDisks.associateWith { path ->
                val usb = devices.singleOrNull { snapshot.ownsDisk(it.deviceName, path) }
                val name = listOfNotNull(usb?.manufacturerName, usb?.productName)
                    .map { it.trim() }.filter { it.isNotBlank() }.distinct().joinToString(" ")
                val disk = path.substringAfterLast('/')
                if (!diskName.matches(disk)) return@associateWith null
                val saved = runCatching { cache(context, disk).readLines() }.getOrDefault(emptyList())
                val nodes = liveNodes(disk, lines.ifEmpty { saved.drop(2) })
                val id = usb?.let { identity(context, path, it.deviceName, nodes) }
                val inventory = combine(parse(path, name, lines.asSequence()), nodes, id, saved)
                LogFile.write("app", "System inventory $path: ${inventory.capacity} bytes, ${inventory.partitions.size} partitions")
                inventory
            }
            return volumes.map { volume ->
                val disk = volume.blockDevice?.let(DeviceIdentity::resolveParentDiskNode)?.let(disks::get)
                if (disk == null) volume else {
                    val hint = disk.partitions.firstOrNull { it.node == volume.partitionName }?.fsType
                    volume.copy(systemDisk = disk, fsType = MountedFileSystem.display(volume.fsType, hint))
                }
            }
        }
    }
}
