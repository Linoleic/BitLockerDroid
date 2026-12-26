package com.bitlockerdroid.service

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.IBinder
import android.system.Os
import com.bitlockerdroid.BuildConfig
import com.bitlockerdroid.usb.UsbMountSnapshot
import com.bitlockerdroid.usb.UsbStorageManager
import com.bitlockerdroid.util.LogFile
import com.bitlockerdroid.util.PreferenceHelper
import rikka.shizuku.Shizuku
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal object ShizukuVolumes {
    const val PACKAGE = "moe.shizuku.privileged.api"
    const val REQUEST = 8125
    enum class Access { ABSENT, STOPPED, NOT_SHELL, REQUIRED, DENIED, GRANTED }

    fun access(context: Context): Access = try {
        when {
            !Shizuku.pingBinder() -> if (context.packageManager.getLaunchIntentForPackage(PACKAGE) == null)
                Access.ABSENT else Access.STOPPED
            else -> connectedAccess(Shizuku.getUid(),
                { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED },
                Shizuku::shouldShowRequestPermissionRationale)
        }
    } catch (_: Exception) { Access.STOPPED }

    internal fun connectedAccess(uid: Int, granted: () -> Boolean, denied: () -> Boolean) = when {
        uid != 2000 -> Access.NOT_SHELL
        granted() -> Access.GRANTED
        denied() -> Access.DENIED
        else -> Access.REQUIRED
    }

    data class Target(val disk: String, val name: String, val labels: List<String>,
                      val inode: Long, val volumes: Map<String, String>)

    fun targets(
        volumes: List<UnencryptedVolume>,
        inodeOf: (String) -> Long = { Os.lstat("/sys/block/" + it.substringAfterLast('/')).st_ino }
    ): List<Target> =
        volumes.filter { it.systemDisk != null }.groupBy { it.systemDisk!! }.mapNotNull { (disk, parts) ->
            if (!disk.path.matches(Regex("/dev/block/sd[a-z]+")) || parts.any { it.readOnly }) return@mapNotNull null
            val ids = parts.associate { it.blockDevice.orEmpty().removePrefix("/dev/block/vold/") to it.uuid.orEmpty() }
            if (ids.size != parts.size || ids.any { !it.key.matches(Regex("public:[0-9]+,[0-9]+")) || it.value.isBlank() })
                return@mapNotNull null
            val inode = runCatching { inodeOf(disk.path) }.getOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            Target(disk.path, disk.name.ifBlank { disk.path }, parts.map { it.label }, inode, ids)
        }

    /** Runs on an IO worker. Binder callbacks arrive on the main thread. */
    fun withService(context: Context, action: (ISystemVolumes) -> Unit) {
        val args = Shizuku.UserServiceArgs(ComponentName(context, ShizukuVolumeService::class.java))
            .daemon(false).tag("system-volumes").processNameSuffix("volumes").version(BuildConfig.VERSION_CODE)
        val future = CompletableFuture<ISystemVolumes>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                future.complete(ISystemVolumes.Stub.asInterface(binder))
            }
            override fun onServiceDisconnected(name: ComponentName) {
                future.completeExceptionally(IllegalStateException("Shizuku disconnected"))
            }
        }
        check(access(context) == Access.GRANTED)
        try {
            Shizuku.bindUserService(args, connection)
            val remote = future.get(12, TimeUnit.SECONDS)
            action(remote)
        } finally {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
        }
    }

    fun remount(context: Context, target: Target) = withService(context) { remote ->
        ProcessSessionTransition.gate.withAdmissionsPaused {
            check(UsbTakeover.state.value.phase == UsbTakeover.Phase.IDLE)
            check(!PreferenceHelper.useRootAccess && access(context) == Access.GRANTED)
            val mounts = UsbMountSnapshot.read(context)
            val device = context.getSystemService(UsbManager::class.java)!!.deviceList.values.single {
                mounts.ownsDisk(it.deviceName, target.disk)
            }
            check(UsbStorageManager.findHolderForDevice(device) == null)
            check(target in targets(UnlockManager.unencryptedVolumes))
            UsbMountSnapshot.hold(context, device.deviceName)
            val ids = target.volumes.keys.toTypedArray()
            val result = remote.remount(target.disk, target.inode, ids, ids.map { target.volumes.getValue(it) }.toTypedArray())
            check(result == "OK")
            check(UsbMountSnapshot.read(context).ownsDisk(device.deviceName, target.disk))
            UsbMountSnapshot.clearHold(context, device.deviceName)
            LogFile.write("app", "Shizuku remount confirmed for ${target.disk}, count=${ids.size}")
        }
    }
}
