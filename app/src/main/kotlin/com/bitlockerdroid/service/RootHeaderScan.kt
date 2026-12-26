package com.bitlockerdroid.service

import com.bitlockerdroid.util.DevicePathSecurity

/** A failed read cannot prove that a partition is unencrypted or that its session is stale. */
internal class RootHeaderScan(
    private val read: (String, Long, Int) -> ByteArray?,
    private val clockMs: () -> Long,
    private val failed: (String, String, Long) -> Unit
) {
    val fileSystems = mutableMapOf<String, String>()
    private val stalled = mutableSetOf<String>()
    var incomplete = false
        private set

    fun probe(path: String, accept: (BitLockerDetector.BitLockerHeaderInfo?) -> Unit) {
        if (!DevicePathSecurity.isValid(path)) return
        val disk = diskKey(path)
        if (disk in stalled) return

        fun load(offset: Long, count: Int): ByteArray? {
            val start = clockMs()
            val bytes = read(path, offset, count)
            if (bytes != null && bytes.size == count) return bytes
            val elapsed = clockMs() - start
            incomplete = true
            // A timed-out dd can still be blocked in kernel I/O. Do not queue sibling reads.
            // An immediate failure (e.g. a small partition) must not hide healthy siblings.
            if (elapsed >= TIMEOUT_MS) stalled.add(disk)
            failed(path, if (offset == 0L) "boot" else "metadata", elapsed)
            return null
        }

        val boot = load(0, 512) ?: return
        MountedFileSystem.bootType(boot)?.let { fileSystems[path] = it }
        val signature = String(boot, 3, 8, Charsets.US_ASCII)
        if (signature != "-FVE-FS-" && signature != "MSWIN4.1") {
            accept(null)
            return
        }
        var unreadable = false
        val metadata = BitLockerDetector.extractMetadataGuidsFromReader(signature, boot) { offset, count ->
            load(offset, count).also { if (it == null) unreadable = true }
        }
        if (!unreadable) accept(BitLockerDetector.BitLockerHeaderInfo(
            signature, metadata.volumeGuid, metadata.recoveryKeyId, metadata.verifiedMetadata
        ))
    }

    companion object {
        const val TIMEOUT_MS = 2500L
        private val partition = Regex("""(/dev/block/sd[a-z]+)[0-9]*""")
        private fun diskKey(node: String): String {
            if (node.startsWith("/dev/block/vold/")) {
                return com.bitlockerdroid.util.DeviceIdentity.resolveParentDiskNode(node)
            }
            return partition.matchEntire(node)?.groupValues?.get(1) ?: node
        }
    }
}
