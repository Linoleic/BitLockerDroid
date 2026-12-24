package com.bitlockerdroid.service

import java.io.File
import java.io.IOException

/** One private file per daemon. Process disappearance alone cannot prove durable shutdown. */
internal object FuseExitStatus {
    private val name = Regex("fuse-status-[0-9]{1,32}[.]status")

    fun recover(directory: File, args: List<String>): File? {
        val value = args.singleOrNull { it.startsWith("--status=") } ?: return null
        val file = File(value.removePrefix("--status="))
        return file.takeIf { it.parentFile == directory && name.matches(it.name) && it.canonicalFile == File(directory.canonicalFile, it.name) }
    }

    fun finish(file: File?, invalidate: () -> Unit) {
        val confirmed = runCatching { file != null && file.length() == 2L && file.readText() == "OK" }
        try {
            // Also discard stale mappings after a crash or a failed final sync.
            invalidate()
            if (!confirmed.getOrDefault(false)) {
                throw IOException("Virtual filesystem shutdown was not confirmed", confirmed.exceptionOrNull())
            }
        } finally {
            file?.delete()
        }
    }
}
