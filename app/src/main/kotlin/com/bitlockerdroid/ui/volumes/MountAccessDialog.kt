package com.bitlockerdroid.ui.volumes

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.bitlockerdroid.R
import com.bitlockerdroid.service.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class Candidate(val name: String, val label: String, val identity: MountAppIdentity)
private data class AccessList(val saved: Result<MountSelection?>, val apps: List<Candidate>) {
    val identities = apps.associate { it.name to it.identity }
}

private fun loadAccess(context: Context, guid: String): AccessList {
    val saved = runCatching { VirtualMountIdentity.load(context, guid) }
    val pm = context.packageManager
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val names = pm.queryIntentActivities(launcher, 0).map { it.activityInfo.packageName }.toSet()
    val apps = (names - context.packageName).mapNotNull { name ->
        runCatching {
            val app = VirtualMountIdentity.lookup(context, name)
            require(app.uid % 100000 in 10000..19999)
            Candidate(name, pm.getApplicationLabel(pm.getApplicationInfo(name, 0)).toString(), app.identity)
        }.getOrNull()
    }.sortedWith(compareBy({ it.name !in saved.getOrNull()?.permissions.orEmpty() }, { it.label.lowercase() }))
    return AccessList(saved, apps)
}

@Composable
internal fun MountAccessDialog(guid: String, title: String, mounted: Boolean, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var data by remember { mutableStateOf<AccessList?>(null) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var restricted by remember { mutableStateOf(false) }
    var grants by remember { mutableStateOf<Map<String, VirtualMountPermission>>(emptyMap()) }
    var stale by remember { mutableStateOf<Set<String>>(emptySet()) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(guid) {
        val loaded = withContext(Dispatchers.IO) { runCatching { loadAccess(context, guid) } }.getOrNull()
        if (loaded == null) {
            failed = true
            return@LaunchedEffect
        }
        val saved = loaded.saved.getOrNull()
        restricted = saved != null
        grants = saved?.permissions.orEmpty()
        stale = saved?.staleApps(loaded.identities).orEmpty()
        data = loaded
    }
    val list = data
    val editable = !mounted && !busy && list != null
    fun save() {
        if (!editable) return
        busy = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val selection = if (restricted) {
                        check(stale.isEmpty())
                        MountSelection(grants, grants.keys.associateWith { list.identities.getValue(it) })
                    } else null
                    VirtualStorageMountManager.setAppAccess(context, guid, selection)
                }.isSuccess
            }
            busy = false
            if (ok) dismiss() else failed = true
        }
    }
    Dialog(onDismissRequest = { if (!busy) dismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 560.dp).heightIn(max = 760.dp).fillMaxSize(), shape = MaterialTheme.shapes.large) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.mount_apps_title), style = MaterialTheme.typography.titleMedium)
                        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = dismiss, enabled = !busy) {
                        Text(stringResource(if (mounted) R.string.close else R.string.cancel))
                    }
                    if (!mounted) {
                        TextButton(
                            enabled = editable && if (restricted) {
                                grants.size in 1..64 && stale.isEmpty() && (grants != list.saved.getOrNull()?.permissions || list.saved.getOrNull()?.identities != grants.keys.associateWith { list.identities[it] })
                            } else list.saved.isFailure || list.saved.getOrNull() != null,
                            onClick = {
                                if (!restricted && (list?.saved?.isFailure == true || list?.saved?.getOrNull() != null)) {
                                    confirm = true
                                } else save()
                            }
                        ) { Text(stringResource(R.string.mount_apps_save)) }
                    }
                }
                if (failed) Text(stringResource(R.string.mount_apps_error), color = MaterialTheme.colorScheme.error)
                if (mounted) Text(stringResource(R.string.mount_apps_mounted), color = MaterialTheme.colorScheme.primary)
                if (list == null) {
                    if (!failed) LinearProgressIndicator(Modifier.fillMaxWidth())
                    return@Column
                }
                if (list.saved.isFailure) {
                    Text(stringResource(R.string.mount_apps_bad), color = MaterialTheme.colorScheme.error)
                    return@Column
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !restricted, enabled = editable, onClick = { restricted = false },
                        label = { Text(stringResource(R.string.mount_apps_global)) })
                    FilterChip(selected = restricted, enabled = editable, onClick = { restricted = true },
                        label = { Text(stringResource(R.string.mount_apps_selected, grants.size)) })
                }
                if (restricted) {
                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.mount_apps_search)) })
                }
                LazyColumn(Modifier.weight(1f)) {
                    item {
                        Text(stringResource(R.string.mount_apps_hint), Modifier.padding(vertical = 12.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (restricted) {
                        items(stale.toList(), key = { "stale:$it" }) { name ->
                            Text(name)
                            Text(stringResource(R.string.mount_apps_stale), color = MaterialTheme.colorScheme.error)
                            TextButton(enabled = editable, onClick = { grants = grants - name; stale = stale - name }) {
                                Text(stringResource(R.string.mount_apps_remove))
                            }
                        }
                        val filtered = list.apps.filter { it.name !in stale &&
                            (it.name.contains(query.trim(), true) || it.label.contains(query.trim(), true)) }
                        if (filtered.isEmpty()) item { Text(stringResource(R.string.mount_apps_empty)) }
                        items(filtered, key = { it.name }) { app ->
                            val mode = grants[app.name]
                            AppPermissionRow(app, mode, editable && (mode != null || grants.size < 64)) {
                                grants = if (it == null) grants - app.name else grants + (app.name to it)
                            }
                        }
                    }
                }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        text = { Text(stringResource(R.string.mount_apps_reset)) },
        confirmButton = { TextButton(onClick = { confirm = false; save() }, enabled = editable) {
            Text(stringResource(R.string.mount_apps_global))
        } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } }
    )
}

@Composable
private fun AppPermissionRow(app: Candidate, mode: VirtualMountPermission?, enabled: Boolean,
                             change: (VirtualMountPermission?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val options = mapOf(null to R.string.mount_apps_off, VirtualMountPermission.READ_ONLY to R.string.read_only,
        VirtualMountPermission.READ_WRITE to R.string.writable)
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(app.label, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(app.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box {
            TextButton(enabled = enabled, onClick = { expanded = true }) { Text(stringResource(options.getValue(mode))) }
            DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
                options.forEach { (value, label) ->
                    DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { expanded = false; change(value) })
                }
            }
        }
    }
    HorizontalDivider()
}
