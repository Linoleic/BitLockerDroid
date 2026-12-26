package com.bitlockerdroid.service

import com.bitlockerdroid.util.RootAccess

internal class RootSystemVolumeBackend(
    private val disk: String,
    private val execute: (String, Long) -> Pair<Int, String>? = RootAccess::exec
) : SystemVolumeBackend {
    private val name = disk.removePrefix("/dev/block/")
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

    private fun changeMount(id: String, diskInode: Long, mount: Boolean) {
        val action = if (mount) "mount" else "unmount"
        require(publicId.matches(id) && diskInode > 0)
        run("""[ "$(stat -c %i /sys/block/$name)" = "$diskInode" ] && sm $action $id""", 15000)
    }

    companion object {
        private val publicId = Regex("""public:[0-9]+,[0-9]+""")
        // Android may also bind the same public volume into a per-user pass-through path.
        private val publicMount = Regex("""/(?:mnt/media_rw|storage|mnt/pass_through/[0-9]+)/([^/]+)""")
        private val usbPath = Regex("""/usb[0-9]+/""")

        internal fun inspectCommand(disk: String): String {
            require(disk.matches(Regex("/dev/block/sd[a-z]+")))
            val name = disk.substringAfterLast('/')
            val dir = "/sys/block/$name"
            return """
                set -e
                readlink -f $dir
                stat -c %i $dir
                cat $dir/dev
                for f in $dir/$name[0-9]*/dev; do
                    [ -f "${'$'}f" ] || continue
                    cat "${'$'}f"
                done
                echo VOLUMES
                sm list-volumes public
                echo MOUNTS
                grep '^/dev/block/' /proc/1/mounts
                echo END
            """.trimIndent()
        }

        internal fun parse(name: String, text: String): SystemVolumeSnapshot {
            val lines = text.trim().lines()
            val volumes = lines.indexOf("VOLUMES")
            val mounts = lines.indexOf("MOUNTS")
            check(volumes >= 3 && mounts > volumes && lines.last() == "END")
            check(usbPath.containsMatchIn(lines[0]) && lines[0].endsWith("/block/$name") &&
                lines[1].toLongOrNull()?.let { it > 0 } == true) { "Unverified USB disk" }
            val nodes = lines.subList(2, volumes).map { "public:" + it.replace(':', ',') }.toSet()
            check(nodes.size == volumes - 2 && nodes.all(publicId::matches))
            val states = mutableMapOf<String, String>()
            val mounted = mutableMapOf<String, String>()
            val sources = mutableMapOf<String, String>()
            val busy = mutableSetOf<String>()
            for (line in lines.subList(volumes + 1, mounts)) {
                val fields = line.trim().split(Regex("""\s+"""))
                val id = fields.first()
                check(publicId.matches(id) && fields.size >= 2)
                if (id !in nodes) continue
                val state = fields[1]
                check(states.put(id, state) == null)
                when (state) {
                    "unmounted", "unmountable" -> Unit
                    "mounted", "mounted_ro" -> {
                        val uuid = fields.getOrNull(2)
                        check(!uuid.isNullOrBlank() && uuid != "null")
                        mounted[id] = uuid
                    }
                    else -> busy.add(id)
                }
            }
            val direct = Regex("""/dev/block/$name[0-9]*""")
            for (line in lines.subList(mounts + 1, lines.lastIndex)) {
                val fields = line.split(' ', limit = 3)
                check(fields.size == 3 && fields[0].startsWith("/dev/block/"))
                val source = fields[0]
                if (direct.matches(source)) busy.add(source)
                val id = source.removePrefix("/dev/block/vold/")
                if (id !in nodes) continue
                val path = fields[1]
                val uuid = checkNotNull(publicMount.matchEntire(path)) {
                    "Unexpected mount for $id"
                }.groupValues[1]
                check(sources.put(id, uuid) in listOf(null, uuid))
            }
            return SystemVolumeSnapshot(lines[0], lines[1].toLong(), nodes, states, mounted, sources, busy)
        }
    }
}
