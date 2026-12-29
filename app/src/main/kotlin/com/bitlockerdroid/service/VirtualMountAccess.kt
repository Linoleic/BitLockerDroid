package com.bitlockerdroid.service

/** Per-mount selection only. Never persist numeric UIDs across installations. */
enum class VirtualMountPermission { READ_ONLY, READ_WRITE }

internal object VirtualMountAccess {
    /** Only generated decimal IDs and fixed mode names enter the daemon command. */
    fun option(
        selection: Map<String, VirtualMountPermission>?,
        resolveUid: (String) -> Int
    ): String? {
        if (selection == null) return null
        require(selection.size in 1..64) { "Expected 1–64 apps for restricted access" }
        val grants = sortedMapOf<Int, VirtualMountPermission>()
        for ((name, permission) in selection) {
            require(name.isNotBlank())
            val uid = resolveUid(name)
            require(uid % 100000 in 10000..19999) { "Expected an application UID" }
            require(grants.put(uid, permission) == null) { "Ambiguous application UID" }
        }
        return grants.entries.joinToString(",", prefix = "--access=") { (uid, permission) ->
            val mode = when (permission) {
                VirtualMountPermission.READ_ONLY -> "ro"
                VirtualMountPermission.READ_WRITE -> "rw"
            }
            "$uid:$mode"
        }
    }
}
