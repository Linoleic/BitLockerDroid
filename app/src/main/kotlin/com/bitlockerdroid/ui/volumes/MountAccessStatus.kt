package com.bitlockerdroid.ui.volumes

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.bitlockerdroid.service.MountAccessStatus
import com.bitlockerdroid.service.VirtualMountIdentity
import com.bitlockerdroid.service.VirtualStorageMountManager.VirtualMountInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun rememberMountAccessStatus(
    guid: String,
    mount: VirtualMountInfo?,
    editing: Boolean
): MountAccessStatus? {
    val app = LocalContext.current.applicationContext
    var revision by remember(guid) { mutableIntStateOf(0) }
    var status by remember(guid, mount, editing) { mutableStateOf<MountAccessStatus?>(null) }
    LifecycleResumeEffect(guid) {
        revision++
        onPauseOrDispose { }
    }
    // An active lease observes package changes itself. Also watch the time between mounts.
    if (!editing && mount == null && status != null && status != MountAccessStatus.Global) {
        DisposableEffect(app, guid) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != Intent.ACTION_PACKAGE_REMOVED ||
                        !intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) revision++
                }
            }
            app.registerReceiver(receiver, IntentFilter().apply {
                addDataScheme("package")
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
            }, Context.RECEIVER_NOT_EXPORTED)
            revision++
            onDispose { app.unregisterReceiver(receiver) }
        }
    }
    LaunchedEffect(guid, mount, editing, revision) {
        if (!editing) {
            status = withContext(Dispatchers.IO) {
                MountAccessStatus.check(mount != null, mount?.accessOption,
                    { VirtualMountIdentity.load(app, guid) },
                    { VirtualMountIdentity.lookup(app, it) })
            }
        }
    }
    return status
}
