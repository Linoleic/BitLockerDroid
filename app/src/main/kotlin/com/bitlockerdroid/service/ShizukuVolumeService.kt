package com.bitlockerdroid.service

import android.os.Process
import android.util.Log
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** A narrow Binder surface. No command strings or arbitrary paths from the client. */
class ShizukuVolumeService : ISystemVolumes.Stub() {
    override fun destroy() = exitProcess(0)

    @Synchronized
    override fun remount(disk: String, inode: Long, ids: Array<String>, uuids: Array<String>): String {
        check(Process.myUid() == 2000) { "Shell service required" }
        require(ids.isNotEmpty() && ids.size == uuids.size && ids.distinct().size == ids.size)
        val backend = ShellSystemVolumeBackend(disk, ::execute)
        val expected = ids.zip(uuids).toMap()
        Log.i(TAG, "Shell uid=${Process.myUid()} remount $disk count=${ids.size}")
        return try {
            val plan = SystemVolumeManager(backend)
            plan.remount(inode, expected) { id -> Log.i(TAG, "Confirmed unmounted $id") }
            Log.i(TAG, "Confirmed restored $disk count=${ids.size}")
            "OK"
        } catch (e: Exception) {
            Log.w(TAG, "Remount failed", e)
            "FAILED"
        }
    }

    @Synchronized
    override fun release(disk: String, inode: Long, ids: Array<String>, uuids: Array<String>): String =
        handoff(disk, inode, ids, uuids, releasing = true)

    @Synchronized
    override fun restore(disk: String, inode: Long, ids: Array<String>, uuids: Array<String>): String =
        handoff(disk, inode, ids, uuids, releasing = false)

    private fun handoff(
        disk: String, inode: Long, ids: Array<String>, uuids: Array<String>, releasing: Boolean
    ): String {
        check(Process.myUid() == 2000) { "Shell service required" }
        return try {
            require(ids.isNotEmpty() && ids.size == uuids.size && ids.distinct().size == ids.size)
            val expected = ids.zip(uuids).toMap()
            val plan = ShellVolumeHandoff(ShellSystemVolumeBackend(disk, ::execute))
            if (releasing) plan.release(inode, expected) else plan.restore(inode, expected)
            "OK"
        } catch (e: Exception) {
            Log.w(TAG, if (releasing) "Release failed" else "Restore failed", e)
            "FAILED"
        }
    }

    private fun execute(command: String, timeout: Long): Pair<Int, String>? {
        val process = ProcessBuilder("/system/bin/sh", "-c", command).redirectErrorStream(true).start()
        val output = FutureTask { process.inputStream.bufferedReader().use { it.readText() } }
        Thread(output, "volume-output").apply { isDaemon = true; start() }
        return try {
            if (!process.waitFor(timeout, TimeUnit.MILLISECONDS)) return null
            process.exitValue() to output.get(2, TimeUnit.SECONDS)
        } finally {
            if (process.isAlive) process.destroyForcibly()
            process.inputStream.close()
        }
    }

    private companion object { const val TAG = "BldSystemVolumes" }
}
