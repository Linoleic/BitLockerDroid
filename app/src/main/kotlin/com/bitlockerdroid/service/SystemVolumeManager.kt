package com.bitlockerdroid.service

/** Backend operations are scoped to a single physical disk. No USB ownership or STOP here. */
internal interface SystemVolumeBackend {
    fun inspect(): SystemVolumeSnapshot
    fun sync()
    fun unmount(id: String, diskInode: Long)
    fun mount(id: String, diskInode: Long)
}

internal data class SystemVolumeSnapshot(
    val identity: String,
    val inode: Long,
    val nodes: Set<String>,
    val states: Map<String, String>,
    val mounted: Map<String, String>,
    val sources: Map<String, String>,
    val busy: Set<String>,
    val uuids: Map<String, String> = emptyMap(),
    val portDiskCount: Int = 1
)

/** Short-lived plan. Callers serialize operations with the disk lock and admission gate. */
internal class SystemVolumeManager(
    private val backend: SystemVolumeBackend,
    private val pause: (Long) -> Unit = Thread::sleep
) {
    private val original = backend.inspect()
    private val released = linkedSetOf<String>()
    val diskInode: Long get() = original.inode

    init {
        check(original.mounted.keys.all { it in original.nodes && original.states[it] in mountedStates })
        check(original.states.filterValues { it in mountedStates }.keys == original.mounted.keys)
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

    /** Never start a temporary release if its original access mode cannot be restored. */
    fun validateHandoff(inode: Long, expected: Map<String, String>) {
        check(inode == diskInode && expected.isNotEmpty() && original.mounted == expected)
        check(original.portDiskCount == 1) { "Multiple disks share the USB port" }
        check(expected.keys.all { original.states[it] == "mounted" }) {
            "Cannot guarantee a read-only remount"
        }
    }

    fun remount(inode: Long, expected: Map<String, String>, onReleased: (String) -> Unit = {}) {
        check(inode == diskInode && expected.isNotEmpty() && original.mounted == expected)
        check(expected.keys.all { original.states[it] == "mounted" })
        try {
            release { id, _ -> onReleased(id) }
        } finally {
            restoreReleased()
        }
    }

    fun release(onReleased: (String, String) -> Unit = { _, _ -> }) {
        check(released.isEmpty()) { "A release is already in progress" }
        val pending = original.mounted.toMutableMap()
        if (pending.isNotEmpty()) {
            requireMounted(verify(), pending)
            backend.sync()
        }
        for (id in original.mounted.keys) {
            requireMounted(verify(), pending)
            backend.unmount(id, diskInode)
            pending.remove(id)
            for (attempt in 0..10) {
                val after = verify()
                if (after.states[id] == "unmounted" && id !in after.sources &&
                    after.mounted == pending && after.sources == pending && after.busy.isEmpty()) {
                    released.add(id)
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

    private fun requireMounted(current: SystemVolumeSnapshot, expected: Map<String, String>) {
        check(current.busy.isEmpty() && current.mounted == expected && current.sources == expected &&
            expected.keys.all { current.states[it] == original.states[it] }) {
            "System mounts changed during volume operation"
        }
    }

    /** Explicit recovery only, never called by eject. Do not mount an unrelated or previously
     * unmounted partition. Android's public mount command cannot enforce a read-only mount. */
    fun restoreReleased() {
        check(released.none { original.states[it] == "mounted_ro" }) {
            "Cannot guarantee a read-only remount"
        }
        for (id in released.toList()) {
            val expected = original.mounted.filterKeys { it !in released }.toMutableMap()
            val before = verify()
            if (id !in before.mounted) {
                requireMounted(before, expected)
                check(before.states[id] == "unmounted") { "Volume no longer available: $id" }
                backend.mount(id, diskInode)
            }
            expected[id] = original.mounted.getValue(id)
            for (attempt in 0..10) {
                val after = verify()
                if (after.mounted[id] != null && after.sources[id] != null) {
                    requireMounted(after, expected)
                    released.remove(id)
                    break
                }
                check(attempt < 10 && after.states[id] in setOf("checking", "unmounted", "mounted")) {
                    "Android did not confirm remount of $id"
                }
                pause(200)
            }
        }
        requireMounted(verify(), original.mounted)
    }

    private companion object {
        val mountedStates = setOf("mounted", "mounted_ro")
    }
}
