package com.bitlockerdroid.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean

/** One listener per restricted mount. The file lock is also released by process exit. */
internal class MountAccessLease(
    private val app: Context,
    status: File,
    private val selection: MountSelection,
    private val option: String,
    private val onInvalidated: () -> Unit
) : Closeable {
    private val closed = AtomicBoolean()
    private val file = RandomAccessFile(status, "rw")
    private val changes = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.data?.schemeSpecificPart !in selection.permissions.keys) return
            val removed = intent.action == Intent.ACTION_PACKAGE_REMOVED
            if (removed && intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            val result = goAsync()
            Thread {
                try {
                    if ((removed || !stillValid()) && release()) onInvalidated()
                } finally {
                    result.finish()
                }
            }.start()
        }
    }

    init {
        try {
            app.registerReceiver(changes, IntentFilter().apply {
                addDataScheme("package")
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
            }, Context.RECEIVER_NOT_EXPORTED)
            checkNotNull(file.channel.tryLock(0, 1, false))
            // Close the race between resolving the UID and starting observation.
            check(stillValid()) { "Application access changed during mount" }
        } catch (e: Throwable) {
            release()
            throw e
        }
    }

    fun stillValid(): Boolean = !closed.get() && runCatching {
        selection.resolve { VirtualMountIdentity.lookup(app, it) } == option
    }.getOrDefault(false)

    private fun release(): Boolean {
        if (!closed.compareAndSet(false, true)) return false
        try {
            file.close()
        } finally {
            runCatching { app.unregisterReceiver(changes) }
        }
        return true
    }

    override fun close() { release() }
}
