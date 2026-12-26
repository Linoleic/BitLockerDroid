package com.bitlockerdroid.service

/** Backend operations are scoped to a single physical disk. No USB ownership or STOP here. */
internal interface SystemVolumeBackend {
    fun inspect(): SystemVolumeSnapshot
    fun sync()
    fun unmount(id: String, diskInode: Long)
}

internal data class SystemVolumeSnapshot(
    val identity: String,
    val inode: Long,
    val nodes: Set<String>,
    val states: Map<String, String>,
    val mounted: Map<String, String>,
    val sources: Map<String, String>,
    val busy: Set<String>
)

/** Short-lived plan. Callers serialize operations with the disk lock and admission gate. */
internal class SystemVolumeManager(
    private val backend: SystemVolumeBackend,
    private val pause: (Long) -> Unit = Thread::sleep
) {
    private val original = backend.inspect()
    val diskInode: Long get() = original.inode

    init {
        check(original.busy.isEmpty() && original.mounted == original.sources) {
            "System mount ownership is uncertain on ${original.identity}"
        }
    }

    private fun verify(): SystemVolumeSnapshot {
        val current = backend.inspect()
        check(current.identity == original.identity && current.inode == diskInode && current.nodes == original.nodes) {
            "USB disk changed during volume operation"
        }
        return current
    }

    fun release(onReleased: (String, String) -> Unit = { _, _ -> }) {
        val pending = original.mounted.toMutableMap()
        if (pending.isNotEmpty()) backend.sync()
        for (id in original.mounted.keys) {
            val before = verify()
            check(before.mounted == pending && before.sources == pending && before.busy.isEmpty()) { "System mounts changed during volume operation" }
            backend.unmount(id, diskInode)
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
}
