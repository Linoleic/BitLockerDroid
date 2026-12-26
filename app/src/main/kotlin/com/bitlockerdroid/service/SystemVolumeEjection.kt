package com.bitlockerdroid.service

import com.bitlockerdroid.util.RootAccess

/** Only a deliberate whole-device eject may ask Android to release its public volumes. */
internal class SystemVolumeEjection(
    private val disk: String,
    private val execute: (String, Long) -> Pair<Int, String>? = RootAccess::exec,
    private val pause: (Long) -> Unit = Thread::sleep
) {
    private val name = disk.removePrefix("/dev/block/")
    private val command = inspectCommand(disk)
    private val original = inspect()
    val diskInode: Long get() = original.inode

    private fun run(command: String, timeout: Long = 5000): String =
        checkNotNull(execute(command, timeout)?.takeIf { it.first == 0 }?.second) {
            "System volume operation failed or timed out on $disk"
        }

    private fun inspect() = parse(name, run(command))

    fun release(onReleased: (String, String) -> Unit = { _, _ -> }) {
        val pending = original.mounted.toMutableMap()
        fun verify(): Snapshot {
            val current = inspect()
            check(current.identity == original.identity && current.inode == diskInode && current.nodes == original.nodes) {
                "USB disk changed during eject"
            }
            return current
        }

        if (pending.isNotEmpty()) run("sync", 15000)
        for (id in original.mounted.keys) {
            val before = verify()
            check(before.mounted == pending && before.sources == pending && before.busy.isEmpty()) { "System mounts changed during eject" }
            // id comes exclusively from validated major/minor numbers in the target sysfs subtree.
            run("""[ "$(stat -c %i /sys/block/$name)" = "$diskInode" ] && sm unmount $id""", 15000)
            pending.remove(id)
            for (attempt in 0..10) {
                val after = verify()
                if (after.states[id] == "unmounted" && id !in after.sources &&
                    after.mounted == pending && after.sources == pending && after.busy.isEmpty()) {
                    onReleased(id, original.mounted.getValue(id))
                    break
                }
                check(attempt < 10 && after.states[id] in setOf("mounted", "mounted_ro", "ejecting", "unmounted")) {
                    "Android did not confirm unmount of $id"
                }
                pause(200)
            }
        }
        val final = verify()
        check(final.busy.isEmpty() && final.mounted.isEmpty() && final.sources.isEmpty() &&
            original.mounted.keys.all { final.states[it] == "unmounted" }) { "System disk still in use" }
    }

    internal data class Snapshot(
        val identity: String,
        val inode: Long,
        val nodes: Set<String>,
        val states: Map<String, String>,
        val mounted: Map<String, String>,
        val sources: Map<String, String>,
        val busy: Set<String>
    )

    init {
        check(original.busy.isEmpty() && original.mounted == original.sources) {
            "System mount ownership is uncertain on $disk"
        }
    }

    companion object {
        private val publicId = Regex("""public:[0-9]+,[0-9]+""")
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

        internal fun parse(name: String, text: String): Snapshot {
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
                check(path.startsWith("/mnt/media_rw/") || path.startsWith("/storage/"))
                val uuid = path.substringAfterLast('/')
                check(sources.put(id, uuid) in listOf(null, uuid))
            }
            return Snapshot(lines[0], lines[1].toLong(), nodes, states, mounted, sources, busy)
        }
    }
}
