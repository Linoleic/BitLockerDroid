package com.bitlockerdroid.ui.dialogs

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.bitlockerdroid.R
import com.bitlockerdroid.service.ShizukuVolumes
import com.bitlockerdroid.service.ShizukuVolumes.Access
import com.bitlockerdroid.service.UnencryptedVolume
import com.bitlockerdroid.service.UsbTakeover
import com.bitlockerdroid.util.LogFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

@Composable
internal fun ShizukuSection(volumes: List<UnencryptedVolume>, onRecheck: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    var access by remember { mutableStateOf(ShizukuVolumes.access(app)) }
    var selected by remember { mutableStateOf<ShizukuVolumes.Target?>(null) }
    var takeSelection by remember { mutableStateOf(false) }
    var returnConfirm by remember { mutableStateOf(false) }
    val takeover by UsbTakeover.state.collectAsState()
    var wasTakeover by remember { mutableStateOf(false) }
    val currentRecheck by rememberUpdatedState(onRecheck)
    LaunchedEffect(takeover.phase) {
        if (takeover.phase == UsbTakeover.Phase.IDLE) {
            if (wasTakeover) currentRecheck()
            wasTakeover = false
        } else {
            wasTakeover = true
            if (takeover.phase == UsbTakeover.Phase.ACTIVE || takeover.phase == UsbTakeover.Phase.RECOVERY) currentRecheck()
        }
    }
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Int?>(null) }
    fun refresh() { access = ShizukuVolumes.access(app) }
    LifecycleResumeEffect(Unit) {
        refresh()
        onPauseOrDispose { }
    }
    DisposableEffect(Unit) {
        val received = Shizuku.OnBinderReceivedListener { refresh() }
        val dead = Shizuku.OnBinderDeadListener { refresh() }
        val permission = Shizuku.OnRequestPermissionResultListener { code, _ ->
            if (code == ShizukuVolumes.REQUEST) refresh()
        }
        Shizuku.addBinderReceivedListenerSticky(received)
        Shizuku.addBinderDeadListener(dead)
        Shizuku.addRequestPermissionResultListener(permission)
        onDispose {
            Shizuku.removeBinderReceivedListener(received)
            Shizuku.removeBinderDeadListener(dead)
            Shizuku.removeRequestPermissionResultListener(permission)
        }
    }
    if (takeover.phase != UsbTakeover.Phase.IDLE) {
        val phaseText = when (takeover.phase) {
            UsbTakeover.Phase.IDLE -> R.string.takeover_idle
            UsbTakeover.Phase.REQUESTING -> R.string.takeover_requesting
            UsbTakeover.Phase.RELEASING -> R.string.takeover_releasing
            UsbTakeover.Phase.CLAIMING -> R.string.takeover_claiming
            UsbTakeover.Phase.ACTIVE -> R.string.takeover_active
            UsbTakeover.Phase.RETURNING -> R.string.takeover_returning
            UsbTakeover.Phase.RECOVERY -> R.string.takeover_recovery
        }
        Text(stringResource(phaseText, takeover.name), style = MaterialTheme.typography.bodyMedium)
        if (takeover.error) {
            Text(stringResource(R.string.takeover_error), color = MaterialTheme.colorScheme.error)
        }
        if (takeover.phase == UsbTakeover.Phase.ACTIVE || takeover.phase == UsbTakeover.Phase.RECOVERY) {
            Button(onClick = { returnConfirm = true }) {
                Text(stringResource(if (takeover.phase == UsbTakeover.Phase.RECOVERY) R.string.takeover_retry_return else R.string.takeover_return))
            }
        } else {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    } else if (takeover.error) {
        Text(stringResource(R.string.takeover_error), color = MaterialTheme.colorScheme.error)
    }
    HorizontalDivider()
    Text(stringResource(R.string.shizuku_title), style = MaterialTheme.typography.titleSmall)
    Text(stringResource(when (access) {
        Access.ABSENT -> R.string.shizuku_absent
        Access.STOPPED -> R.string.shizuku_stopped
        Access.NOT_SHELL -> R.string.shizuku_not_shell
        Access.REQUIRED -> R.string.shizuku_required
        Access.DENIED -> R.string.shizuku_denied
        Access.GRANTED -> R.string.shizuku_granted
    }), style = MaterialTheme.typography.bodyMedium)
    if (access != Access.ABSENT) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (access == Access.REQUIRED) {
                Button(onClick = {
                    runCatching { Shizuku.requestPermission(ShizukuVolumes.REQUEST) }.onFailure { refresh() }
                }) { Text(stringResource(R.string.shizuku_request)) }
            }
            TextButton(enabled = !running, onClick = {
                runCatching {
                    context.startActivity(checkNotNull(context.packageManager.getLaunchIntentForPackage(ShizukuVolumes.PACKAGE)))
                }.onFailure { Toast.makeText(app, R.string.open_failed, Toast.LENGTH_SHORT).show() }
            }) { Text(stringResource(R.string.shizuku_manage)) }
        }
    }
    if (access == Access.GRANTED && takeover.phase == UsbTakeover.Phase.IDLE) {
        val targets = remember(volumes) { ShizukuVolumes.targets(volumes) }
        if (targets.isEmpty()) Text(stringResource(R.string.shizuku_none), style = MaterialTheme.typography.bodySmall)
        for (target in targets) {
            Button(modifier = Modifier.fillMaxWidth(), enabled = !running,
                onClick = { takeSelection = true; selected = target; result = null }) {
                Text(stringResource(R.string.takeover_action, target.name))
            }
            OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !running,
                onClick = { takeSelection = false; selected = target; result = null }) {
                Text(stringResource(R.string.shizuku_action, target.name, target.volumes.size))
            }
        }
    }
    result?.let { message ->
        AlertDialog(onDismissRequest = { result = null },
            title = { Text(stringResource(R.string.shizuku_title)) },
            text = { Text(stringResource(message)) },
            confirmButton = {
                TextButton(onClick = { result = null }) { Text(stringResource(android.R.string.ok)) }
            })
    }
    if (running) {
        AlertDialog(onDismissRequest = {}, title = { Text(stringResource(R.string.shizuku_running)) },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) }, confirmButton = {})
    }
    selected?.let { target ->
        if (takeSelection) {
            AlertDialog(onDismissRequest = { selected = null },
                title = { Text(stringResource(R.string.takeover_confirm, target.name)) },
                text = { Text(stringResource(R.string.takeover_warning, target.labels.joinToString(" · ")), Modifier.verticalScroll(rememberScrollState())) },
                dismissButton = { TextButton(onClick = { selected = null }) { Text(stringResource(android.R.string.cancel)) } },
                confirmButton = {
                    Button(onClick = {
                        selected = null
                        UsbTakeover.start(app, target)
                        onRecheck()
                    }) { Text(stringResource(R.string.takeover_proceed)) }
                })
        } else {
            AlertDialog(onDismissRequest = { selected = null },
                title = { Text(stringResource(R.string.shizuku_confirm, target.name)) },
                text = { Text(stringResource(R.string.shizuku_warning, target.labels.joinToString(" · ")), Modifier.verticalScroll(rememberScrollState())) },
                dismissButton = { TextButton(onClick = { selected = null }) { Text(stringResource(android.R.string.cancel)) } },
                confirmButton = {
                    Button(onClick = {
                        selected = null
                        running = true
                        scope.launch {
                            try {
                                val ok = withContext(Dispatchers.IO) {
                                    runCatching { ShizukuVolumes.remount(app, target) }.onFailure {
                                        LogFile.write("app", "Shizuku remount: ${it.javaClass.simpleName} ${it.message}")
                                    }.isSuccess
                                }
                                result = if (ok) R.string.shizuku_success else R.string.shizuku_failed
                                refresh()
                                onRecheck()
                            } finally { running = false }
                        }
                    }) { Text(stringResource(R.string.shizuku_proceed)) }
                })
        }
    }
    if (returnConfirm) {
        AlertDialog(onDismissRequest = { returnConfirm = false },
            title = { Text(stringResource(R.string.takeover_return_confirm, takeover.name)) },
            text = { Text(stringResource(R.string.takeover_return_warning), Modifier.verticalScroll(rememberScrollState())) },
            dismissButton = { TextButton(onClick = { returnConfirm = false }) { Text(stringResource(android.R.string.cancel)) } },
            confirmButton = {
                Button(onClick = {
                    returnConfirm = false
                    UsbTakeover.giveBack(app)
                    onRecheck()
                }) { Text(stringResource(R.string.takeover_return)) }
            })
    }
}
