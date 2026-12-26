package com.bitlockerdroid.usb

import android.content.Context
import android.os.Environment
import android.os.storage.StorageManager
import android.system.Os
import java.io.File
import java.io.IOException

/** A single observation, never cached across scans or permission dialogs. */
internal class UsbMountSnapshot private constructor(
    private val diskPorts: Map<String, String>,
    private val unresolved: Boolean,
    private val held: Set<String> = emptySet()
) {
    val mountedDisks: Set<String> get() = diskPorts.keys

    enum class State { FREE, MOUNTED, UNKNOWN }

    fun state(deviceName: String, readLink: (String) -> String? = ::sysLink): State {
        if (deviceName in held) return State.UNKNOWN
        return ownership(deviceName, readLink)
    }

    /** Only explicit handoff code may bypass the app's own hold, never a live system mount. */
    internal fun ownership(deviceName: String, readLink: (String) -> String? = ::sysLink): State {
        if (diskPorts.isEmpty()) return if (unresolved) State.UNKNOWN else State.FREE
        val port = portOf(deviceName, readLink) ?: return State.UNKNOWN
        return when {
            port in diskPorts.values -> State.MOUNTED
            unresolved -> State.UNKNOWN
            else -> State.FREE
        }
    }

    fun ownsDisk(deviceName: String, disk: String, readLink: (String) -> String? = ::sysLink): Boolean {
        val port = diskPorts[disk] ?: return false
        return portOf(deviceName, readLink) == port
    }

    private fun portOf(deviceName: String, readLink: (String) -> String?): String? {
        // usbfs device nodes use major 189 and 128 minors per bus. Compare the
        // physical port, not a VID/PID, a volume label or a SCSI disk number.
        val address = usbPath.matchEntire(deviceName) ?: return null
        val bus = address.groupValues[1].toInt()
        val dev = address.groupValues[2].toInt()
        if (bus < 1 || dev !in 1..127) return null
        val minor = (bus - 1) * 128 + dev - 1
        val port = readLink("/sys/dev/char/189:$minor")?.substringAfterLast('/')
        if (port == null || !usbPort.matches(port) || !port.startsWith("$bus-")) return null
        return port
    }

    companion object {
        private val usbPath = Regex("/dev/bus/usb/([0-9]{1,3})/([0-9]{1,3})")
        private val usbPort = Regex("""[0-9]+-[0-9]+(?:\.[0-9]+)*""")
        private val publicNode = Regex("""/dev/block/vold/public:([0-9]+),([0-9]+)""")
        private val blockNode = Regex("""/dev/block/(sd[a-z]+[0-9]*|mmcblk[0-9]+(?:p[0-9]+)?)""")
        private val activeStates = setOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY,
            Environment.MEDIA_CHECKING, Environment.MEDIA_EJECTING)
        private val unknown = UsbMountSnapshot(emptyMap(), true)

        private fun sysLink(path: String): String? = try { Os.readlink(path) } catch (_: Exception) { null }

        // Persist before the first unmount. Process death must not turn an intentionally
        // released system volume into an invitation for a forced USB claim.
        private fun holds(context: Context) = context.getSharedPreferences("system-volume-holds", Context.MODE_PRIVATE)

        private fun boot(context: Context) = android.provider.Settings.Global.getInt(
            context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1
        )

        fun hold(context: Context, address: String) {
            val current = boot(context)
            check(current >= 0 && holds(context).edit().putInt(address, current).commit())
        }

        fun clearHold(context: Context, address: String) {
            holds(context).edit().remove(address).apply()
        }

        internal fun heldAddresses(saved: Map<String, *>, currentBoot: Int): Set<String> =
            saved.filterValues { currentBoot < 0 || it == currentBoot }.keys

        fun read(context: Context): UsbMountSnapshot = try {
            val manager = context.getSystemService(StorageManager::class.java)
            if (manager == null) unknown else {
                val ids = manager.storageVolumes.filter {
                    it.isRemovable && it.state in activeStates
                }.map { it.uuid }
                val saved = holds(context).all
                val held = if (saved.isEmpty()) emptySet() else heldAddresses(saved, boot(context))
                File("/proc/self/mounts").useLines { parse(ids, it, ::sysLink, held) }
            }
        } catch (_: Exception) { unknown }

        internal fun parse(ids: List<String?>, lines: Sequence<String>, readLink: (String) -> String?, held: Set<String> = emptySet()): UsbMountSnapshot {
            val missing = ids.filterNotNull().map { it.lowercase() }.toMutableSet()
            var uncertain = ids.any { it.isNullOrBlank() }
            val diskPorts = mutableMapOf<String, String>()
            for (line in lines) {
                val fields = line.split(' ', limit = 3)
                if (fields.size < 3) continue
                val path = fields[1]
                if (!path.startsWith("/mnt/media_rw/") && !path.startsWith("/storage/")) continue
                val node = fields[0]
                if (!node.startsWith("/dev/block/")) continue
                val public = publicNode.matchEntire(node)
                val block = blockNode.matchEntire(node)
                val link = when {
                    public != null -> readLink("/sys/dev/block/${public.groupValues[1]}:${public.groupValues[2]}")
                    block != null -> readLink("/sys/class/block/${block.groupValues[1]}")
                    else -> null
                }
                missing.remove(path.substringAfterLast('/').lowercase())
                val disk = link?.substringAfter("/block/", "")?.substringBefore('/')
                if (disk.isNullOrBlank()) {
                    uncertain = true
                    continue
                }
                val port = link.substringBefore("/block/").split('/').lastOrNull(usbPort::matches)
                if (port != null) {
                    diskPorts["/dev/block/$disk"] = port
                } else if (!disk.startsWith("mmcblk") || !link.contains("/mmc_host/")) {
                    uncertain = true
                }
            }
            return UsbMountSnapshot(diskPorts, uncertain || missing.isNotEmpty(), held)
        }
    }
}

/** Never reuse a pre-dialog or pre-reset decision for a new forced claim. */
internal class UsbClaimGuard(private val current: () -> UsbMountSnapshot.State) {
    fun claim(action: () -> Boolean): Boolean {
        checkAvailable()
        return action()
    }

    fun checkAvailable() {
        val state = current()
        if (state != UsbMountSnapshot.State.FREE) throw IOException("USB takeover blocked: $state")
    }
}
