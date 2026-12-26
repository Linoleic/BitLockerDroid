package com.bitlockerdroid.service

internal data class ShellVolumeRecord(val state: String, val uuid: String?)

internal interface ShellHandoffBackend : SystemVolumeBackend {
    fun listVolumes(): Map<String, ShellVolumeRecord>
    fun unmountVerified(id: String, diskInode: Long, uuid: String)
    fun mountVerified(id: String, diskInode: Long, uuid: String)
}

/** Performs a temporary release and recovers only volumes with the supplied identities. */
internal class ShellVolumeHandoff(
    private val backend: ShellHandoffBackend,
    private val pause: (Long) -> Unit = Thread::sleep
) {
    fun release(inode: Long, expected: Map<String, String>) {
        validate(inode, expected)
        val guarded = object : SystemVolumeBackend by backend {
            override fun inspect(): SystemVolumeSnapshot = backend.inspect().also {
                check(it.portDiskCount == 1) { "Multiple disks share the USB port" }
            }

            override fun unmount(id: String, diskInode: Long) =
                backend.unmountVerified(id, diskInode, expected.getValue(id))
        }
        val plan = SystemVolumeManager(guarded, pause)
        plan.validateHandoff(inode, expected)
        try {
            plan.release()
        } catch (failure: Exception) {
            // A command can succeed even when confirmation times out. Inspect every
            // original volume, including the last one attempted, during recovery.
            try {
                restore(inode, expected)
            } catch (recovery: Exception) {
                failure.addSuppressed(recovery)
            }
            throw failure
        }
    }

    fun restore(inode: Long, expected: Map<String, String>) {
        validate(inode, expected)
        val initial = runCatching { backend.inspect() }.getOrNull()
        if (initial == null || initial.inode != inode) {
            // The name may have disappeared or been reused. Only vold's current
            // mounted UUIDs are consulted. Never issue a mount on this path.
            confirmAutomaticallyMounted(expected.values.toSet())
            return
        }

        val failures = mutableListOf<Exception>()
        for ((id, uuid) in expected) {
            try {
                restoreOne(id, uuid, inode)
            } catch (failure: Exception) {
                val current = runCatching { backend.inspect() }.getOrNull()
                if (current == null || current.inode != inode) {
                    confirmAutomaticallyMounted(expected.values.toSet())
                    return
                }
                failures += failure
            }
        }
        if (failures.isNotEmpty()) {
            throw IllegalStateException("Could not restore all original volumes", failures.first())
                .also { error -> failures.drop(1).forEach(error::addSuppressed) }
        }
    }

    private fun restoreOne(id: String, uuid: String, inode: Long) {
        val before = backend.inspect()
        check(before.inode == inode && id in before.nodes && before.uuids[id] == uuid) {
            "Volume identity changed: $id"
        }
        check(before.busy.isEmpty() && before.mounted == before.sources)
        if (before.states[id] == "mounted" && before.mounted[id] == uuid) return
        check(before.states[id] == "unmounted" && id !in before.mounted) {
            "Volume cannot be restored: $id"
        }
        backend.mountVerified(id, inode, uuid)
        for (attempt in 0..10) {
            val after = backend.inspect()
            val observedUuid = after.uuids[id]
            check(after.inode == inode && id in after.nodes &&
                (observedUuid == uuid || (observedUuid == null && after.states[id] == "checking"))) {
                "Volume changed during restore: $id"
            }
            if (after.states[id] == "mounted" && after.mounted[id] == uuid &&
                after.sources[id] == uuid && after.busy.isEmpty() && after.mounted == after.sources) return
            check(attempt < 10 && after.states[id] in setOf("unmounted", "checking", "mounted")) {
                "Android did not confirm writable mount: $id"
            }
            check(after.busy.all { it == id } &&
                after.mounted.filterKeys { it != id } == after.sources.filterKeys { it != id }) {
                "Other volumes changed during restore: $id"
            }
            pause(200)
        }
    }

    private fun confirmAutomaticallyMounted(uuids: Set<String>) {
        val records = backend.listVolumes().values
        for (uuid in uuids) {
            val matches = records.filter { it.uuid == uuid }
            check(matches.size == 1 && matches.single().state == "mounted") {
                "Original volume is not automatically mounted: $uuid"
            }
        }
    }

    private fun validate(inode: Long, expected: Map<String, String>) {
        require(inode > 0 && expected.isNotEmpty())
        require(expected.keys.all { Regex("public:[0-9]+,[0-9]+").matches(it) })
        require(expected.values.all { ShellSystemVolumeBackend.validUuid.matches(it) })
        require(expected.values.map { it.lowercase() }.distinct().size == expected.size)
    }
}
