package com.bitlockerdroid.ui.volumes

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bitlockerdroid.R
import com.bitlockerdroid.service.DetectedVolume
import com.bitlockerdroid.service.UsbTakeover
import com.bitlockerdroid.service.UnencryptedVolume
import com.bitlockerdroid.service.UnlockedVolume
import com.bitlockerdroid.service.VolumeOperationOutcome
import com.bitlockerdroid.service.VolumeOperationProgress
import com.bitlockerdroid.service.VirtualStorageMountManager.VirtualMountInfo
import com.bitlockerdroid.share.LanShareState
import com.bitlockerdroid.util.PreferenceHelper
import com.bitlockerdroid.util.DeviceIdentity

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DeviceGroupCard(
    group: DeviceVolumeGroup,
    isVirtualMountSupported: Boolean = false,
    canBiometric: Boolean = false,
    savedCredentialGuids: Set<String> = emptySet(),
    ejectingPaths: Set<String> = emptySet(),
    painters: VolumeCardPainters? = null,
    activeMounts: Map<String, VirtualMountInfo> = emptyMap(),
    shareStates: Map<String, LanShareState> = emptyMap(),
    isCompact: Boolean = false,
    onMountReadOnlyChange: (Boolean) -> Unit,
    onOpenVolume: (String) -> Unit,
    onCloseVolume: (String) -> Unit,
    onUnlockDetected: (String) -> Unit,
    onBiometricUnlockDetected: ((String) -> Unit)? = null,
    onOpenUnencrypted: (UnencryptedVolume) -> Unit,
    onBenchmarkClick: (String) -> Unit,
    onLanShareClick: (UnlockedVolume) -> Unit,
    onRepairClick: (UnlockedVolume) -> Unit,
    onDiagnosticClick: (UnlockedVolume) -> Unit,
    onDisasterUnlockedClick: (UnlockedVolume) -> Unit,
    onDisasterDetectedClick: (DetectedVolume) -> Unit,
    onSmartHealthClick: (String) -> Unit,
    onEjectGroup: ((String, List<String>) -> Unit)? = null,
    onCloseGroup: ((String, List<String>) -> Unit)? = null,
    operationStates: Map<String, VolumeOperationProgress> = emptyMap(),
    modifier: Modifier = Modifier
) {
    val takeover by UsbTakeover.state.collectAsState()
    val managed = takeover.phase != UsbTakeover.Phase.IDLE && UsbTakeover.owns(group.physicalDiskPath)
    val canEjectDevice = !managed && (group.hasUnlocked || group.hasDetected) && !group.physicalDiskPath.startsWith("storage:")
    val ejectLabel = stringResource(R.string.eject_device)
    var isExpanded by rememberSaveable(group.physicalDiskPath) { mutableStateOf(true) }
    var selectedId by rememberSaveable(group.physicalDiskPath) { mutableStateOf<String?>(null) }
    var showCloseVolumesConfirm by remember(group.deviceKey) { mutableStateOf(false) }
    val outlineColor = MaterialTheme.colorScheme.outlineVariant
    val context = androidx.compose.ui.platform.LocalContext.current
    val widthDp = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
    val compactCards = remember(context, widthDp) { PreferenceHelper.compactVolumeCards(context, widthDp) }
    val diskOperation = remember(operationStates, group.physicalDiskPath) {
        operationStates.values
            .filter { it.diskPath == group.physicalDiskPath && it.outcome == VolumeOperationOutcome.RUNNING }
            .maxByOrNull { it.id }
    }

    var isSmartSupported by remember(group.deviceKey) {
        mutableStateOf(com.bitlockerdroid.smart.SmartHealthManager.getCachedSupport(group.deviceKey) ?: false)
    }

    LaunchedEffect(group.deviceKey) {
        val supported = com.bitlockerdroid.smart.SmartHealthManager.isDeviceSmartSupported(
            context = context,
            devicePath = group.physicalDiskPath,
            usbDeviceId = group.usbDeviceId,
            cacheKey = group.deviceKey
        )
        isSmartSupported = supported
    }

    val formattedCapacity = remember(group.totalCapacityBytes) {
        if (group.totalCapacityBytes > 0L) DeviceIdentity.formatSize(group.totalCapacityBytes) else null
    }

    val partitionCountText = if (group.mountedOnly) {
        stringResource(R.string.device_group_mounted_only, group.unencryptedVolumes.size)
    } else if (group.totalVolumeCount <= 1) {
        stringResource(R.string.device_group_partition_single)
    } else {
        stringResource(R.string.device_group_partitions_count, group.totalVolumeCount)
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Physical Device Classification Header
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f), RoundedCornerShape(20.dp))
                .border(1.dp, outlineColor.copy(alpha = 0.5f), RoundedCornerShape(20.dp))
        ) {
            val narrow = widthDp < 420 || maxWidth < 360.dp
            val useCompactHeader = isCompact || maxWidth < 680.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp)
            ) {
                if (!useCompactHeader) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f), RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_storage_device),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                        }

                        Spacer(modifier = Modifier.width(12.dp))

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = group.deviceName,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            val infoParts = buildList {
                                if (group.physicalDiskPath.isNotBlank() && !group.physicalDiskPath.startsWith("storage:")) {
                                    add(group.physicalDiskPath)
                                }
                                if (formattedCapacity != null) {
                                    add(formattedCapacity)
                                }
                                add(partitionCountText)
                            }.joinToString(" · ")
                            Text(
                                text = infoParts,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            UsbLinkStatus(group.physicalDiskPath)
                        }

                        Spacer(modifier = Modifier.width(8.dp))

                        // S.M.A.R.T. Telemetry Action Button (Only shown on supported storage devices)
                        if (isSmartSupported) {
                            AppButton(
                                onClick = { onSmartHealthClick(group.physicalDiskPath) },
                                shape = RoundedCornerShape(10.dp),
                                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_smart_health),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.device_smart_telemetry_btn),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }

                            Spacer(modifier = Modifier.width(4.dp))
                        }

                        // Eject All Action Button (Shown when group contains unlocked volumes)
                        if (canEjectDevice && onEjectGroup != null) {
                            val unlockedPaths = remember(group.unlockedVolumes) { group.unlockedVolumes.map { it.devicePath } }
                            val isAnyEjecting = remember(unlockedPaths, ejectingPaths, group.physicalDiskPath, diskOperation) {
                                diskOperation != null || group.physicalDiskPath in ejectingPaths || unlockedPaths.any { ejectingPaths.contains(it) }
                            }
                            AppButton(
                                onClick = { onEjectGroup(group.physicalDiskPath, unlockedPaths) },
                                enabled = !isAnyEjecting,
                                shape = RoundedCornerShape(10.dp),
                                containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                if (isAnyEjecting && diskOperation?.kind == com.bitlockerdroid.service.VolumeOperationKind.EJECT) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.safe_ejecting),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                } else {
                                    Icon(
                                        painter = painterResource(id = R.drawable.ic_eject),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = ejectLabel,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.width(4.dp))
                        }

                        if (group.hasUnlocked && onCloseGroup != null) {
                            val unlockedPaths = remember(group.unlockedVolumes) { group.unlockedVolumes.map { it.devicePath } }
                            val isAnyClosing = diskOperation != null || group.physicalDiskPath in ejectingPaths || unlockedPaths.any { it in ejectingPaths }
                            AppButton(
                                onClick = { showCloseVolumesConfirm = true },
                                enabled = !isAnyClosing,
                                shape = RoundedCornerShape(10.dp),
                                containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                if (isAnyClosing && diskOperation?.kind == com.bitlockerdroid.service.VolumeOperationKind.CLOSE) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.volume_closing), style = MaterialTheme.typography.labelMedium)
                                } else {
                                    Text(stringResource(R.string.volume_close_button), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                }
                            }
                            Spacer(modifier = Modifier.width(4.dp))
                        }

                        // Expand / Collapse Chevron
                        AppIconButton(
                            onClick = { isExpanded = !isExpanded },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = if (isExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                contentDescription = stringResource(
                                    if (isExpanded) R.string.hide_device_partitions else R.string.show_device_partitions,
                                    group.deviceName
                                ),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                } else {
                    // Keep capacity and partition count visible even on narrow phones.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (!narrow) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f), RoundedCornerShape(12.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_storage_device),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }

                            Spacer(modifier = Modifier.width(12.dp))
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = group.deviceName,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            val infoParts = buildList {
                                if (group.physicalDiskPath.isNotBlank() && !group.physicalDiskPath.startsWith("storage:")) {
                                    add(group.physicalDiskPath.removePrefix("/dev/block/"))
                                }
                                if (formattedCapacity != null) {
                                    add(formattedCapacity)
                                }
                                add(partitionCountText)
                            }.joinToString(" · ")
                            Text(
                                text = infoParts,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            UsbLinkStatus(group.physicalDiskPath)
                        }

                        Spacer(modifier = Modifier.width(6.dp))

                        // Expand / Collapse Chevron
                        AppIconButton(
                            onClick = { isExpanded = !isExpanded },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = if (isExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                contentDescription = stringResource(
                                    if (isExpanded) R.string.hide_device_partitions else R.string.show_device_partitions,
                                    group.deviceName
                                ),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    // Keep each action at its natural width and wrap when needed.
                    val hasActions = isSmartSupported || (canEjectDevice && onEjectGroup != null) || (group.hasUnlocked && onCloseGroup != null)
                    if (hasActions) {
                        Spacer(modifier = Modifier.height(10.dp))
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (isSmartSupported) {
                                AppButton(
                                    onClick = { onSmartHealthClick(group.physicalDiskPath) },
                                    shape = RoundedCornerShape(10.dp),
                                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.heightIn(min = if (narrow) 48.dp else 0.dp),
                                    contentPadding = PaddingValues(horizontal = if (narrow) 8.dp else 10.dp, vertical = 6.dp)
                                ) {
                                    if (!narrow) {
                                        Icon(
                                            painter = painterResource(id = R.drawable.ic_smart_health),
                                            contentDescription = null,
                                            modifier = Modifier.size(15.dp),
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                    }
                                    Text(
                                        text = stringResource(R.string.device_smart_telemetry_btn),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }

                            if (canEjectDevice && onEjectGroup != null) {
                                val unlockedPaths = remember(group.unlockedVolumes) { group.unlockedVolumes.map { it.devicePath } }
                                val isAnyEjecting = remember(unlockedPaths, ejectingPaths, group.physicalDiskPath, diskOperation) {
                                    diskOperation != null || group.physicalDiskPath in ejectingPaths || unlockedPaths.any { ejectingPaths.contains(it) }
                                }
                                AppButton(
                                    onClick = { onEjectGroup(group.physicalDiskPath, unlockedPaths) },
                                    enabled = !isAnyEjecting,
                                    shape = RoundedCornerShape(10.dp),
                                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.heightIn(min = if (narrow) 48.dp else 0.dp),
                                    contentPadding = PaddingValues(horizontal = if (narrow) 8.dp else 10.dp, vertical = 6.dp)
                                ) {
                                    if (isAnyEjecting && diskOperation?.kind == com.bitlockerdroid.service.VolumeOperationKind.EJECT) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(15.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.onErrorContainer
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = stringResource(R.string.safe_ejecting),
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    } else {
                                        if (!narrow) {
                                            Icon(
                                                painter = painterResource(id = R.drawable.ic_eject),
                                                contentDescription = null,
                                                modifier = Modifier.size(15.dp),
                                                tint = MaterialTheme.colorScheme.onErrorContainer
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                        }
                                        Text(
                                            text = ejectLabel,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                            }

                            if (group.hasUnlocked && onCloseGroup != null) {
                                val unlockedPaths = remember(group.unlockedVolumes) { group.unlockedVolumes.map { it.devicePath } }
                                val isAnyClosing = diskOperation != null || group.physicalDiskPath in ejectingPaths || unlockedPaths.any { it in ejectingPaths }
                                AppButton(
                                    onClick = { showCloseVolumesConfirm = true },
                                    enabled = !isAnyClosing,
                                    shape = RoundedCornerShape(10.dp),
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.heightIn(min = if (narrow) 48.dp else 0.dp),
                                    contentPadding = PaddingValues(horizontal = if (narrow) 8.dp else 10.dp, vertical = 6.dp)
                                ) {
                                    if (isAnyClosing && diskOperation?.kind == com.bitlockerdroid.service.VolumeOperationKind.CLOSE) {
                                        CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(stringResource(R.string.volume_closing), style = MaterialTheme.typography.labelMedium)
                                    } else {
                                        Text(stringResource(R.string.volume_close_button), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        diskOperation?.let { VolumeOperationStatus(it) }
        if (managed) {
            Text(stringResource(R.string.takeover_return_hint),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 8.dp))
        } else if (canEjectDevice && group.hasUnencrypted) {
            Text(stringResource(R.string.mixed_disk_eject_hint),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp))
        } else if (canEjectDevice && !group.hasUnlocked) {
            Text(stringResource(R.string.closed_device_eject_hint),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp))
        }

        // Child Partitions List
        AnimatedVisibility(visible = isExpanded) {
            VolumePanels(
                group = group,
                activeMounts = activeMounts,
                shareStates = shareStates,
                selectedId = selectedId,
                onSelect = { selectedId = it }
            ) { selection, compactPane ->
                // 1. Detected Locked BitLocker Volumes
                if (group.hasDetected) {
                    if (selection == null && (group.hasUnlocked || group.hasUnencrypted)) {
                        SectionHeader(
                            title = stringResource(R.string.device_group_locked_header),
                            count = group.detectedVolumes.size,
                            isWarning = true
                        )
                    }
                    group.detectedVolumes.forEach { detected ->
                        if (selection != null && selection != detected.devicePath) return@forEach
                        key(detected.devicePath) {
                            val hasSavedCredential = remember(detected.guid, savedCredentialGuids) {
                                !detected.guid.isNullOrBlank() && detected.guid.lowercase() in savedCredentialGuids
                            }
                            DetectedVolumeCard(
                                volume = detected,
                                hasSavedCredential = hasSavedCredential,
                                canBiometric = canBiometric,
                                painters = painters,
                                onMountReadOnlyChange = onMountReadOnlyChange,
                                onUnlock = { onUnlockDetected(detected.devicePath) },
                                onBiometricUnlock = onBiometricUnlockDetected?.let { unlock -> { unlock(detected.devicePath) } },
                                onDisasterClick = { onDisasterDetectedClick(detected) },
                                isCompact = isCompact || compactPane
                            )
                        }
                    }
                }

                // 2. Unlocked Volumes
                if (group.hasUnlocked) {
                    if (selection == null && (group.hasDetected || group.hasUnencrypted)) {
                        SectionHeader(
                            title = stringResource(R.string.device_group_unlocked_header),
                            count = group.unlockedVolumes.size,
                            isWarning = false
                        )
                    }
                    group.unlockedVolumes.forEach { volume ->
                        if (selection != null && selection != volume.devicePath) return@forEach
                        key(volume.devicePath) {
                            val vMount = volume.findMount(activeMounts)
                            val effectiveShareGuid = volume.guid ?: volume.devicePath
                            val shareState = shareStates[effectiveShareGuid]

                            UnlockedVolumeCard(
                                condensed = compactCards && (selection == null || widthDp < 600),
                                volume = volume,
                                vMount = vMount,
                                shareState = shareState,
                                painters = painters,
                                isVirtualMountSupported = isVirtualMountSupported,
                                onMountReadOnlyChange = onMountReadOnlyChange,
                                onOpen = { onOpenVolume(volume.devicePath) },
                                onClose = { onCloseVolume(volume.devicePath) },
                                onBenchmarkClick = { onBenchmarkClick(volume.devicePath) },
                                onLanShareClick = { onLanShareClick(volume) },
                                onRepairClick = { onRepairClick(volume) },
                                onDiagnosticClick = { onDiagnosticClick(volume) },
                                onDisasterClick = { onDisasterUnlockedClick(volume) },
                                isEjecting = ejectingPaths.contains(volume.devicePath) || operationStates[volume.devicePath]?.outcome == VolumeOperationOutcome.RUNNING,
                                operation = operationStates[volume.devicePath]?.takeIf { it.outcome == VolumeOperationOutcome.RUNNING },
                                isCompact = isCompact || compactPane
                            )
                        }
                    }
                }

                group.unidentified.forEach { part ->
                    if (selection == null || selection == part.node) {
                        key(part.node) {
                            OutlinedCard(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        stringResource(R.string.partition_number_with_node, part.index, part.node) +
                                            (if (part.bytes > 0) " · " + DeviceIdentity.formatSize(part.bytes) else ""),
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Text(stringResource(if (part.previouslyBitLocker) R.string.partition_system_bitlocker_help else R.string.partition_unidentified_help),
                                        style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                }
                // 3. Unencrypted Volumes
                if (group.hasUnencrypted) {
                    if (selection == null && (group.hasDetected || group.hasUnlocked)) {
                        SectionHeader(
                            title = stringResource(R.string.device_group_unencrypted_header),
                            count = group.unencryptedVolumes.size,
                            isWarning = false
                        )
                    }
                    group.unencryptedVolumes.forEach { unenc ->
                        if (selection != null && selection != unenc.id) return@forEach
                        key(unenc.id) {
                            UnencryptedVolumeCard(
                                volume = unenc,
                                onOpen = { onOpenUnencrypted(unenc) },
                                isCompact = isCompact || compactPane
                            )
                        }
                    }
                }
            }
        }
    }

    if (showCloseVolumesConfirm && onCloseGroup != null) {
        AlertDialog(
            onDismissRequest = { showCloseVolumesConfirm = false },
            title = { Text(stringResource(R.string.volume_close_confirm_title)) },
            text = {
                Box(Modifier.heightIn(max = 120.dp).verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.volume_close_confirm_message))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showCloseVolumesConfirm = false
                    onCloseGroup(group.physicalDiskPath, group.unlockedVolumes.map { it.devicePath })
                }) { Text(stringResource(R.string.volume_close_confirm_action)) }
            },
            dismissButton = {
                TextButton(onClick = { showCloseVolumesConfirm = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }
}
