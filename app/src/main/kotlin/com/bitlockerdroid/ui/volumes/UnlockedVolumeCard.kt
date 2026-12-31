package com.bitlockerdroid.ui.volumes

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bitlockerdroid.R
import com.bitlockerdroid.service.UnlockedVolume
import com.bitlockerdroid.service.UnlockManager
import com.bitlockerdroid.service.VolumeOperationKind
import com.bitlockerdroid.service.VolumeOperationProgress
import com.bitlockerdroid.service.VolumeWriteState
import com.bitlockerdroid.service.MountAccessStatus
import com.bitlockerdroid.service.VirtualStorageMountManager
import com.bitlockerdroid.service.VirtualStorageMountManager.VirtualMountInfo
import com.bitlockerdroid.share.LanShareManager
import com.bitlockerdroid.ui.theme.SuccessGreen
import com.bitlockerdroid.ui.theme.WarningAmber
import com.bitlockerdroid.util.DeviceIdentity
import com.bitlockerdroid.util.PreferenceHelper

private data class CapacityStats(
    val fraction: Float,
    val percent: Int,
    val usedText: String,
    val totalText: String,
    val freeText: String
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UnlockedVolumeCard(
    volume: UnlockedVolume,
    modifier: Modifier = Modifier,
    vMount: VirtualMountInfo? = null,
    shareState: com.bitlockerdroid.share.LanShareState? = null,
    isVirtualMountSupported: Boolean = false,
    painters: VolumeCardPainters? = null,
    onMountReadOnlyChange: (Boolean) -> Unit,
    onOpen: () -> Unit,
    onClose: () -> Unit,
    onBenchmarkClick: () -> Unit,
    onLanShareClick: () -> Unit,
    onRepairClick: () -> Unit,
    onDiagnosticClick: () -> Unit,
    onDisasterClick: () -> Unit,
    isEjecting: Boolean = false,
    operation: VolumeOperationProgress? = null,
    condensed: Boolean = false,
    isCompact: Boolean = false
) {
    val context = LocalContext.current
    var detailsExpanded by remember(volume.devicePath, volume.guid) { mutableStateOf(false) }
    var showMenu by remember(volume.devicePath, volume.guid, isEjecting) { mutableStateOf(false) }
    val pendingWritesFlow = UnlockManager.get(volume.devicePath)?.pendingWrites?.state
    val pendingWritesState = pendingWritesFlow?.collectAsState()
        ?: remember(volume.devicePath) { mutableStateOf(VolumeWriteState.Snapshot()) }
    val pendingWrites by pendingWritesState

    val effectivePainters = painters ?: rememberVolumeCardPainters()
    val outlineColor = MaterialTheme.colorScheme.outlineVariant

    val displayName = remember(volume.label, volume.deviceName, volume.guid) {
        DeviceIdentity.getDisplayName(
            label = volume.label,
            deviceName = volume.deviceName,
            guid = volume.guid
        )
    }

    val protection = PreferenceHelper.isVolumeReadOnly(context, volume.guid, volume.devicePath)
    var readOnly by remember(volume.devicePath, volume.guid, protection) { mutableStateOf(protection) }
    var changingProtection by remember(volume.devicePath, volume.guid) { mutableStateOf(false) }
    val setReadOnly: (Boolean) -> Unit = { enabled ->
        changingProtection = true
        changeProtection(context, volume.devicePath, volume.guid, enabled) { success ->
            changingProtection = false
            if (success) {
                readOnly = enabled
                onMountReadOnlyChange(enabled)
            }
        }
    }
    val partition = listOfNotNull(
        if (volume.partitionIndex > 0) stringResource(R.string.partition_number_format, volume.partitionIndex) else null,
        volume.partitionName.takeIf { it.isNotBlank() }
    ).joinToString(" · ")
    val access = stringResource(if (volume.supportsWrite && !readOnly) R.string.writable else R.string.read_only)

    var showAccess by remember(volume.devicePath, volume.guid) { mutableStateOf(false) }
    val accessKey = volume.guid?.let { guid ->
        remember(guid) { runCatching { com.bitlockerdroid.service.VirtualMountIdentity.volumeKey(guid) }.getOrNull() }
    }
    val accessStatus = if (accessKey != null && isVirtualMountSupported) {
        rememberMountAccessStatus(accessKey, vMount, showAccess)
    } else null
    val invalidAccess = accessStatus == MountAccessStatus.Invalid
    val accessLabel = when (accessStatus) {
        MountAccessStatus.Global -> stringResource(R.string.mount_apps_global)
        is MountAccessStatus.Restricted -> stringResource(R.string.mount_apps_count, accessStatus.count)
        MountAccessStatus.Invalid -> stringResource(R.string.mount_apps_invalid)
        null -> null
    }
    if (showAccess && accessKey != null && isVirtualMountSupported && !isEjecting) {
        MountAccessDialog(accessKey, displayName, vMount != null) { showAccess = false }
    }
    val phone = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 600
    val actions: @Composable () -> Unit = {
        if (!phone) HorizontalDivider(color = outlineColor.copy(alpha = 0.6f))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            maxItemsInEachRow = if (!phone && isCompact && !condensed) 2 else 4,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            TextButton(
                onClick = { detailsExpanded = !detailsExpanded },
                contentPadding = PaddingValues(horizontal = 6.dp)
            ) {
                Text(stringResource(R.string.hardware_details_title))
                Icon(
                    if (detailsExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = stringResource(if (detailsExpanded) R.string.collapse else R.string.expand),
                    modifier = Modifier.size(18.dp)
                )
            }
            if (!condensed && !phone) {
                TextButton(onClick = onBenchmarkClick, enabled = !isEjecting) {
                    Text(stringResource(R.string.benchmark_btn))
                }
            }
            AppButton(
                onClick = onClose,
                enabled = !isEjecting,
                modifier = Modifier.heightIn(min = 48.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                containerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.primary,
                borderColor = outlineColor
            ) {
                if (isEjecting) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(if (operation?.kind == VolumeOperationKind.EJECT) R.string.safe_ejecting else R.string.volume_closing))
                } else {
                    Text(stringResource(R.string.volume_close_single_button))
                }
            }
            AppButton(
                onClick = onOpen,
                enabled = !isEjecting,
                modifier = Modifier.heightIn(min = 48.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(stringResource(R.string.open))
            }
        }
        if (detailsExpanded) {
            if (condensed || phone) VolumeIdentifiers(volume)
            VolumeDetails(volume)
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
            .border(1.dp, outlineColor.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
            .padding(horizontal = if (isCompact) 12.dp else 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = displayName,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
                maxLines = if (detailsExpanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.width(8.dp))
            Row(
                modifier = Modifier
                    .background(SuccessGreen.copy(alpha = 0.12f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(Icons.Default.Check, contentDescription = null, tint = SuccessGreen, modifier = Modifier.size(16.dp))
                Text(
                    text = stringResource(R.string.mounted),
                    style = MaterialTheme.typography.labelMedium,
                    color = SuccessGreen,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Box {
                IconButton(onClick = { showMenu = true }, enabled = !isEjecting) {
                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.volume_more_actions))
                }
                if (showMenu && !isEjecting) {
                    DropdownMenu(expanded = true, onDismissRequest = { showMenu = false }) {
                        if (isVirtualMountSupported && accessKey != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.mount_apps_title)) },
                                onClick = { showMenu = false; showAccess = true }
                            )
                        }
                        if (condensed) {
                            if (isVirtualMountSupported && vMount == null) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.virtual_mount_to_storage)) },
                                    enabled = !invalidAccess,
                                    onClick = {
                                        showMenu = false
                                        mountVolume(context, volume)
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.lan_share_title)) },
                                onClick = {
                                    showMenu = false
                                    onLanShareClick()
                                }
                            )
                            val effectiveReadOnly = readOnly || !volume.supportsWrite
                            val canToggleReadOnly = volume.canToggleReadOnly(isEjecting) && !changingProtection
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.readonly_mode_title)) },
                                trailingIcon = { Switch(checked = effectiveReadOnly, onCheckedChange = null, enabled = canToggleReadOnly) },
                                enabled = canToggleReadOnly,
                                modifier = Modifier.semantics {
                                    role = Role.Switch
                                    toggleableState = ToggleableState(effectiveReadOnly)
                                },
                                onClick = {
                                    showMenu = false
                                    setReadOnly(!readOnly)
                                }
                            )
                        }
                        if (condensed || phone) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.benchmark_btn)) },
                                onClick = {
                                    showMenu = false
                                    onBenchmarkClick()
                                }
                            )
                            HorizontalDivider()
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.diagnostic_action_btn)) },
                            onClick = {
                                showMenu = false
                                onDiagnosticClick()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.disaster_recovery_title)) },
                            onClick = {
                                showMenu = false
                                onDisasterClick()
                            }
                        )
                    }
                }
            }
        }
        if (phone) actions()
        if (condensed) {
            val summary = listOf(partition, volume.fsType, volume.cipher, access)
                .filter { it.isNotBlank() }.joinToString(" · ")
            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (partition.isNotBlank()) MetaChip(partition)
                if (volume.fsType.isNotBlank()) MetaChip(volume.fsType)
                if (volume.cipher.isNotBlank()) MetaChip(volume.cipher)
                if (volume.size > 0) MetaChip(DeviceIdentity.formatSize(volume.size))
                MetaChip(access, MaterialTheme.colorScheme.primary)
            }
            if (!phone) VolumeIdentifiers(volume)
        }
        VolumeUsage(volume, showUnknown = condensed || detailsExpanded || volume.size <= 0L)
        operation?.let { VolumeOperationStatus(it) }
        SafWriteStatus(pendingWrites)

        if (volume.isDirty) {
            FlowRow(
                modifier = Modifier.fillMaxWidth()
                    .background(WarningAmber.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(Icons.Default.Warning, contentDescription = null, tint = WarningAmber, modifier = Modifier.size(18.dp))
                Text(stringResource(R.string.dirty_volume_compact_hint), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onRepairClick, enabled = !isEjecting) {
                    Icon(effectivePainters.repair, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.repair_dirty_action))
                }
            }
        }

        if (vMount == null && accessLabel != null && accessStatus != MountAccessStatus.Global) {
            TextButton(onClick = { showAccess = true }, enabled = !isEjecting) {
                Text(stringResource(R.string.mount_apps_pending, accessLabel),
                    color = if (invalidAccess) MaterialTheme.colorScheme.error else LocalContentColor.current)
            }
        }
        if (!condensed) {
            val canMount = isVirtualMountSupported && vMount == null
            val canShare = shareState?.isRunning != true
            if (canMount || canShare) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    maxItemsInEachRow = if (isCompact) 1 else 2
                ) {
                    if (canMount) {
                        FilledTonalButton(
                            onClick = { mountVolume(context, volume) },
                            enabled = !isEjecting && !invalidAccess,
                            modifier = Modifier.weight(1f)
                        ) { Text(stringResource(R.string.virtual_mount_to_storage)) }
                    }
                    if (canShare) {
                        FilledTonalButton(
                            onClick = onLanShareClick,
                            enabled = !isEjecting,
                            modifier = Modifier.weight(1f)
                        ) { Text(stringResource(R.string.lan_share_title)) }
                    }
                }
            }
            val effectiveReadOnly = readOnly || !volume.supportsWrite
            val canToggleReadOnly = volume.canToggleReadOnly(isEjecting) && !changingProtection
            Row(
                modifier = Modifier.fillMaxWidth().toggleable(
                    value = effectiveReadOnly, enabled = canToggleReadOnly, role = Role.Switch, onValueChange = setReadOnly
                ).heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.readonly_mode_title), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(if (effectiveReadOnly) R.string.protection_enabled else R.string.protection_disabled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = effectiveReadOnly, onCheckedChange = null, enabled = canToggleReadOnly)
            }
        }
        if (vMount != null) {
            var unmounting by remember(vMount) { mutableStateOf(false) }
            ActiveService(
                title = stringResource(R.string.posix_mount_path),
                value = vMount.mountPoint,
                copyLabel = stringResource(R.string.copy_mount_path),
                copyMessage = R.string.mount_path_copied,
                stopLabel = stringResource(R.string.unmount_virtual_mount),
                enabled = !isEjecting && !unmounting,
                manageLabel = accessLabel,
                manageWarning = invalidAccess,
                onManage = if (accessLabel != null) ({ showAccess = true }) else null,
                onStop = {
                    unmounting = true
                    Thread {
                        val result = UnlockManager.unmountVirtualVolume(volume.devicePath, vMount)
                        if (result.isSuccess) {
                            PreferenceHelper.setVolumeVirtualMountEnabled(context, volume.guid, volume.devicePath, false)
                        }
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            unmounting = false
                            val message = if (result.isSuccess) R.string.unmount_success_toast else R.string.unmount_failed_toast
                            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                        }
                    }.start()
                }
            )
        }
        if (shareState?.isRunning == true) {
            ActiveService(
                title = stringResource(R.string.lan_share_title),
                value = shareState.primaryUrl,
                copyLabel = stringResource(R.string.lan_share_copy_url),
                copyMessage = R.string.lan_share_copied,
                stopLabel = stringResource(R.string.lan_share_stop_action),
                enabled = !isEjecting,
                onManage = onLanShareClick,
                onStop = { LanShareManager.stopSharing(context, volume.guid ?: volume.devicePath) }
            )
        }

        if (!phone) actions()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VolumeUsage(volume: UnlockedVolume, showUnknown: Boolean) {
    val capacityStats = remember(volume.usedBytes, volume.size, volume.freeBytes) {
        if (volume.size > 0L && volume.freeBytes in 0L..volume.size && volume.usedBytes in 0L..volume.size) {
            val usedFraction = (volume.usedBytes.toFloat() / volume.size.toFloat()).coerceIn(0f, 1f)
            val usedPercent = (usedFraction * 100).toInt()
            val usedText = DeviceIdentity.formatSize(volume.usedBytes)
            val totalText = DeviceIdentity.formatSize(volume.size)
            val freeText = DeviceIdentity.formatSize(volume.freeBytes)
            CapacityStats(usedFraction, usedPercent, usedText, totalText, freeText)
        } else null
    }

    if (capacityStats == null) {
        if (!showUnknown) return
        val summary = if (volume.size > 0) {
            stringResource(R.string.volume_free_space_unknown, DeviceIdentity.formatSize(volume.size))
        } else {
            stringResource(R.string.volume_capacity_unknown)
        }
        Text(summary, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }

    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = stringResource(R.string.storage_used, capacityStats.usedText, capacityStats.percent),
            modifier = Modifier.padding(end = 8.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = stringResource(R.string.storage_available, capacityStats.freeText, capacityStats.totalText),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    VolumeCapacityBar(
        progress = capacityStats.fraction,
        color = when {
            capacityStats.fraction > 0.9f -> MaterialTheme.colorScheme.error
            capacityStats.fraction > 0.75f -> WarningAmber
            else -> MaterialTheme.colorScheme.primary
        }
    )
}

private fun mountVolume(context: Context, volume: UnlockedVolume) {
    Thread {
        val result = VirtualStorageMountManager.mountRemembered(context, volume.devicePath, volume.guid)
        if (result.isSuccess) {
            PreferenceHelper.setVolumeVirtualMountEnabled(context, volume.guid, volume.devicePath, true)
        }
        (context as? android.app.Activity)?.runOnUiThread {
            val message = result.fold(
                onSuccess = { context.getString(R.string.mount_success_toast, it.mountPoint) },
                onFailure = { context.getString(R.string.mount_failed_toast, it.message.orEmpty()) }
            )
            Toast.makeText(context, message, if (result.isSuccess) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
        }
    }.start()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActiveService(
    title: String,
    value: String,
    copyLabel: String,
    copyMessage: Int,
    stopLabel: String,
    enabled: Boolean,
    onStop: () -> Unit,
    manageLabel: String? = null,
    manageWarning: Boolean = false,
    onManage: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    Column(
        modifier = Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(value, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
            IconButton(onClick = {
                clipboard.setText(AnnotatedString(value))
                Toast.makeText(context, copyMessage, Toast.LENGTH_SHORT).show()
            }) {
                Icon(painterResource(R.drawable.ic_content_copy), contentDescription = copyLabel)
            }
        }
        FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            if (onManage != null) {
                TextButton(onClick = onManage, enabled = enabled) {
                    Text(manageLabel ?: stringResource(R.string.lan_share_manage_action),
                        color = if (manageWarning) MaterialTheme.colorScheme.error else LocalContentColor.current)
                }
            }
            TextButton(onClick = onStop, enabled = enabled, colors = ButtonDefaults.textButtonColors(
                contentColor = MaterialTheme.colorScheme.error
            )) {
                Text(stopLabel)
            }
        }
    }
}

@Composable
private fun VolumeIdentifiers(volume: UnlockedVolume) {
    if (volume.guid.isNullOrBlank() && volume.recoveryKeyId.isNullOrBlank()) return
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    Column(
        modifier = Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f), RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        if (!volume.guid.isNullOrBlank()) {
            VolumeDetailRow(stringResource(R.string.volume_guid), volume.guid, isMonospace = true) {
                clipboardManager.setText(AnnotatedString(volume.guid))
                Toast.makeText(context, R.string.guid_copied, Toast.LENGTH_SHORT).show()
            }
        }
        if (!volume.recoveryKeyId.isNullOrBlank()) {
            VolumeDetailRow(stringResource(R.string.recovery_key_id), volume.recoveryKeyId, isMonospace = true) {
                clipboardManager.setText(AnnotatedString(volume.recoveryKeyId))
                Toast.makeText(context, R.string.recovery_id_copied, Toast.LENGTH_SHORT).show()
            }
        }
    }
}

@Composable
private fun VolumeDetails(volume: UnlockedVolume) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    Column(
        modifier = Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f), RoundedCornerShape(10.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 1. 底层块设备节点路径
        VolumeDetailRow(
            label = stringResource(R.string.device_node),
            value = volume.devicePath,
            isMonospace = true,
            onCopy = {
                clipboardManager.setText(AnnotatedString(volume.devicePath))
                Toast.makeText(context, R.string.device_node_copied, Toast.LENGTH_SHORT).show()
            }
        )

        // 2. USB 传输协议
        var usbProtocolDesc by remember(volume.devicePath) {
            mutableStateOf(DeviceIdentity.getCachedUsbProtocolDesc(volume.devicePath, context))
        }
        LaunchedEffect(volume.devicePath) {
            usbProtocolDesc = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                DeviceIdentity.getUsbProtocolDesc(volume.devicePath, context)
            }
        }
        VolumeDetailRow(
            label = stringResource(R.string.usb_protocol),
            value = usbProtocolDesc,
            isMonospace = false,
            onCopy = {
                clipboardManager.setText(AnnotatedString(usbProtocolDesc))
                Toast.makeText(context, R.string.usb_protocol_copied, Toast.LENGTH_SHORT).show()
            }
        )

        // 3. 卷序列号
        if (volume.volumeSerial != 0L) {
            val hexSerial = if ((volume.volumeSerial ushr 32) != 0L) {
                "%016X".format(volume.volumeSerial)
            } else {
                "%08X".format(volume.volumeSerial)
            }
            VolumeDetailRow(
                label = stringResource(R.string.volume_serial),
                value = "0x$hexSerial",
                isMonospace = true,
                onCopy = {
                    clipboardManager.setText(AnnotatedString("0x$hexSerial"))
                    Toast.makeText(context, R.string.volume_serial_copied, Toast.LENGTH_SHORT).show()
                }
            )
        }

        // 4. 扇区大小与对齐情况
        val sectorDesc = if (volume.sectorSize >= 4096) {
            stringResource(R.string.sector_4kn_aligned, volume.sectorSize)
        } else {
            stringResource(R.string.sector_512e_aligned, volume.sectorSize)
        }
        VolumeDetailRow(
            label = stringResource(R.string.sector_and_alignment),
            value = sectorDesc,
            isMonospace = false
        )

        // 5. 解锁方式
        val unlockMethodDesc = if (volume.isRecovery) {
            stringResource(R.string.method_recovery_key)
        } else {
            stringResource(R.string.method_user_password)
        }
        VolumeDetailRow(
            label = stringResource(R.string.unlock_method),
            value = unlockMethodDesc,
            isMonospace = false
        )

        // 6. 系统挂载权限状态
        val permissionDesc = if (volume.canWrite) {
            stringResource(R.string.perm_read_write)
        } else {
            stringResource(R.string.perm_read_only)
        }
        VolumeDetailRow(
            label = stringResource(R.string.mount_permission),
            value = permissionDesc,
            isMonospace = false
        )

        // 7. 文件系统健康度
        val healthDesc = if (volume.isDirty) {
            stringResource(R.string.health_dirty)
        } else {
            stringResource(R.string.health_clean)
        }
        VolumeDetailRow(
            label = stringResource(R.string.volume_health),
            value = healthDesc,
            isMonospace = false
        )
    }
}

@Composable
private fun VolumeDetailRow(
    label: String,
    value: String,
    isMonospace: Boolean = false,
    onCopy: (() -> Unit)? = null
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = if (isMonospace) FontFamily.Monospace else FontFamily.Default
            )
        }
        if (onCopy != null) {
            IconButton(onClick = onCopy) {
                Icon(
                    painter = painterResource(R.drawable.ic_content_copy),
                    contentDescription = stringResource(R.string.copy_field_format, label),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

internal fun changeProtection(
    context: Context, path: String, guid: String?, readOnly: Boolean, complete: (Boolean) -> Unit
) {
    val app = context.applicationContext
    Thread {
        val result = UnlockManager.setVolumeReadOnly(app, path, guid, readOnly)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (result.isFailure) {
                Toast.makeText(app, R.string.readonly_change_failed, Toast.LENGTH_LONG).show()
            }
            complete(result.isSuccess)
        }
    }.start()
}
