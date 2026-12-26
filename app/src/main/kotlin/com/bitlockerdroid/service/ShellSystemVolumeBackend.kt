package com.bitlockerdroid.service

internal class ShellSystemVolumeBackend(
    private val disk: String,
    private val execute: (String, Long) -> Pair<Int, String>?
) : ShellHandoffBackend {
    private val name = disk.substringAfterLast('/')
    private val command = inspectCommand(disk)

    private fun run(command: String, timeout: Long = 5000): String =
        checkNotNull(execute(command, timeout)?.takeIf { it.first == 0 }?.second) {
            "System volume operation failed or timed out on $disk"
        }

    override fun inspect() = parse(name, run(command))

    override fun sync() {
        run("sync", 15000)
    }

    override fun unmount(id: String, diskInode: Long) = changeMount(id, diskInode, false)

    override fun mount(id: String, diskInode: Long) = changeMount(id, diskInode, true)

    override fun listVolumes(): Map<String, ShellVolumeRecord> =
        parseVolumes(run("sm list-volumes public").lines())

    override fun mountVerified(id: String, diskInode: Long, uuid: String) =
        changeMount(id, diskInode, true, uuid)

    override fun unmountVerified(id: String, diskInode: Long, uuid: String) =
        changeMount(id, diskInode, false, uuid)

    private fun changeMount(id: String, diskInode: Long, mount: Boolean, uuid: String? = null) {
        require(publicId.matches(id) && diskInode > 0)
        require(uuid == null || validUuid.matches(uuid))
        val raw = run(command)
        val snapshot = parse(name, raw)
        val allowedState = if (mount) setOf("unmounted") else setOf("mounted", "mounted_ro")
        check(snapshot.inode == diskInode && id in snapshot.nodes &&
            snapshot.busy.isEmpty() && snapshot.mounted == snapshot.sources &&
            snapshot.states[id] in allowedState) { "Unverified system volume $id" }
        if (uuid != null) check(snapshot.uuids[id] == uuid) { "Volume identity changed: $id" }
        if (uuid != null && !mount) check(snapshot.portDiskCount == 1 && snapshot.states[id] == "mounted")
        // Recheck both links and the disk inode in the shell that performs the action.
        val diskLink = "../" + snapshot.identity.removePrefix("/sys/")
        val linkRecord = raw.trim().lines().let { lines ->
            lines.subList(lines.indexOf("LINKS") + 1, lines.indexOf("MOUNTS"))
                .single { it.substringBefore(' ') == id }.substringAfter(' ')
        }
        val target = resolve("/sys/dev/block", linkRecord)
        val expectedLink = "../../" + target.removePrefix("/sys/")
        check(diskLink.matches(safeLink) && expectedLink.matches(safeLink))
        val number = id.removePrefix("public:").replace(',', ':')
        val action = if (mount) "mount" else "unmount"
        // Check vold's current UUID in the same shell that issues mount. The node number
        // alone can be reused after a disconnect.
        val expectedState = if (mount) "unmounted" else "mounted"
        val uuidGuard = if (uuid == null) "" else """
            volumes=$(sm list-volumes public) &&
            printf '%s\n' "${'$'}volumes" | (
                found=0
                while read -r vol state fsuuid rest; do
                    if [ "${'$'}vol" = "$id" ] && [ "${'$'}state" = "$expectedState" ] && [ "${'$'}fsuuid" = "$uuid" ]; then
                        found=${'$'}((found + 1))
                    fi
                done
                [ "${'$'}found" = 1 ]
            ) &&
        """.trimIndent()
        run("""[ "$(stat -c %i /sys/block/$name)" = "$diskInode" ] && [ "$(readlink /sys/block/$name)" = "$diskLink" ] && [ "$(readlink /sys/dev/block/$number)" = "$expectedLink" ] && $uuidGuard sm $action $id""", 15000)
    }

    companion object {
        private val publicId = Regex("""public:[0-9]+,[0-9]+""")
        private val diskId = Regex("""disk:[0-9]+,[0-9]+""")
        private val usbPath = Regex("""/usb[0-9]+/""")
        private val safeLink = Regex("""[.a-zA-Z0-9_:/+-]+""")
        internal val validUuid = Regex("""[A-Za-z0-9-]{1,128}""")

        internal fun parseVolumes(lines: List<String>): Map<String, ShellVolumeRecord> {
            val result = linkedMapOf<String, ShellVolumeRecord>()
            for (line in lines.filter { it.isNotBlank() }) {
                val fields = line.trim().split(Regex("""\s+"""))
                check(fields.size in 2..3 && publicId.matches(fields[0]))
                val uuid = fields.getOrNull(2)?.takeUnless { it == "null" }
                check(uuid == null || validUuid.matches(uuid))
                check(result.put(fields[0], ShellVolumeRecord(fields[1], uuid)) == null)
            }
            return result
        }

        internal fun inspectCommand(disk: String): String {
            require(disk.matches(Regex("/dev/block/sd[a-z]+")))
            val name = disk.substringAfterLast('/')
            return """
                set -e
                readlink /sys/block/$name
                stat -c %i /sys/block/$name
                disks=$(sm list-disks)
                volumes=$(sm list-volumes public)
                echo DISKS
                printf '%s\n' "${'$'}disks" | while read -r id rest; do
                    [ -n "${'$'}id" ] || continue
                    case "${'$'}id" in disk:*) num=${'$'}{id#*:} ;; *) exit 1 ;; esac
                    case "${'$'}num" in ''|*[!0-9,]*) exit 1 ;; esac
                    link=$(readlink "/sys/dev/block/${'$'}{num%,*}:${'$'}{num#*,}") || exit 1
                    echo "${'$'}id ${'$'}link"
                done
                echo VOLUMES
                printf '%s\n' "${'$'}volumes" | while read -r id rest; do
                    [ -n "${'$'}id" ] || continue
                    echo "${'$'}id ${'$'}rest"
                done
                echo LINKS
                printf '%s\n' "${'$'}volumes" | while read -r id rest; do
                    [ -n "${'$'}id" ] || continue
                    case "${'$'}id" in public:*) num=${'$'}{id#*:} ;; *) exit 1 ;; esac
                    case "${'$'}num" in ''|*[!0-9,]*) exit 1 ;; esac
                    link=$(readlink "/sys/dev/block/${'$'}{num%,*}:${'$'}{num#*,}") || exit 1
                    echo "${'$'}id ${'$'}link"
                done
                echo MOUNTS
                grep '^/dev/block/' /proc/self/mounts || [ "$?" = 1 ]
                echo END
            """.trimIndent()
        }

        // Resolve sysfs relative links lexically. Shell cannot traverse all sysfs directories.
        private fun resolve(base: String, link: String): String {
            check(safeLink.matches(link))
            val parts = mutableListOf<String>()
            for (part in (if (link.startsWith('/')) link else "$base/$link").split('/')) {
                when (part) {
                    "", "." -> Unit
                    ".." -> { check(parts.isNotEmpty()); parts.removeAt(parts.lastIndex) }
                    else -> parts.add(part)
                }
            }
            return "/" + parts.joinToString("/")
        }

        internal fun parse(name: String, text: String): SystemVolumeSnapshot {
            val lines = text.trim().lines()
            val disks = lines.indexOf("DISKS")
            val volumes = lines.indexOf("VOLUMES")
            val links = lines.indexOf("LINKS")
            val mounts = lines.indexOf("MOUNTS")
            check(disks == 2 && volumes > disks && links > volumes && mounts > links && lines.last() == "END")
            val identity = resolve("/sys/block", lines[0])
            val inode = lines[1].toLongOrNull()
            check(identity.startsWith("/sys/devices/") && usbPath.containsMatchIn(identity) &&
                identity.endsWith("/block/$name") && inode != null && inode > 0)
            fun linkMap(start: Int, end: Int, pattern: Regex): Map<String, String> {
                val result = mutableMapOf<String, String>()
                for (line in lines.subList(start + 1, end)) {
                    val fields = line.trim().split(Regex("""\s+"""))
                    check(fields.size == 2 && pattern.matches(fields[0]))
                    val path = resolve("/sys/dev/block", fields[1])
                    check(result.put(fields[0], path) == null)
                }
                return result
            }
            val diskPaths = linkMap(disks, volumes, diskId)
            check(diskPaths.values.count { it == identity } == 1) { "USB disk missing from Android" }
            val portPattern = Regex("""[0-9]+-[0-9]+(?:\.[0-9]+)*""")
            val parts = identity.split('/')
            val portIndex = parts.indexOfLast { portPattern.matches(it) }
            check(portIndex >= 0) { "USB port missing from disk path" }
            val port = parts.take(portIndex + 1).joinToString("/")
            val portDiskCount = diskPaths.values.count { it.startsWith("$port/") }
            val paths = linkMap(links, mounts, publicId)
            val records = lines.subList(volumes + 1, links)
            val ids = records.map { it.trim().split(Regex("""\s+""")).first() }
            check(ids.distinct().size == ids.size && ids.toSet() == paths.keys)
            for (path in paths.values) {
                if (path.startsWith("$identity/")) {
                    check(path.removePrefix("$identity/").matches(Regex(name + "[0-9]+"))) {
                        "Unexpected child of USB disk"
                    }
                }
            }
            val owned = paths.filterValues { path ->
                path == identity || (path.startsWith("$identity/") &&
                    path.removePrefix("$identity/").matches(Regex(name + "[0-9]+")))
            }
            val nodes = owned.keys
            // The shared parser expects at least one device number, including on disks
            // that have no public volumes. Use the disk number only for parsing in that case.
            val diskNumber = diskPaths.entries.single { it.value == identity }.key.removePrefix("disk:")
            val placeholder = "public:$diskNumber"
            if (nodes.isEmpty()) check(placeholder !in ids)
            val normalized = buildString {
                appendLine(identity)
                appendLine(inode)
                for (id in nodes.ifEmpty { setOf(placeholder) }) appendLine(id.removePrefix("public:").replace(',', ':'))
                appendLine("VOLUMES")
                records.forEach { appendLine(it) }
                appendLine("MOUNTS")
                lines.subList(mounts + 1, lines.lastIndex).forEach { appendLine(it) }
                append("END")
            }
            val uuids = parseVolumes(records).filterKeys { it in nodes }
                .mapNotNull { (id, record) -> record.uuid?.let { id to it } }.toMap()
            val result = RootSystemVolumeBackend.parse(name, normalized)
                .copy(uuids = uuids, portDiskCount = portDiskCount)
            if (nodes.isNotEmpty()) return result
            check(result.sources.isEmpty() && result.states.isEmpty() && result.mounted.isEmpty())
            return result.copy(nodes = emptySet())
        }
    }
}
