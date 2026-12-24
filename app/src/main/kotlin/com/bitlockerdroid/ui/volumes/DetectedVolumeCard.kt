package com.bitlockerdroid.ui.volumes

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.sp
import com.bitlockerdroid.R
import com.bitlockerdroid.service.DetectedVolume
import com.bitlockerdroid.ui.theme.WarningAmber
import com.bitlockerdroid.util.DeviceIdentity

@Composable
fun DetectedVolumeCard(
    volume: DetectedVolume,
    hasSavedCredential: Boolean = false,
    canBiometric: Boolean = false,
    painters: VolumeCardPainters? = null,
    onMountReadOnlyChange: (Boolean) -> Unit,
    onUnlock: () -> Unit,
    onBiometricUnlock: (() -> Unit)? = null,
    onDisasterClick: () -> Unit,
    isCompact: Boolean = false,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val effectivePainters = painters ?: rememberVolumeCardPainters()
    val copyPainter = effectivePainters.copy
    var changingProtection by remember(volume.devicePath, volume.guid) { mutableStateOf(false) }
    var isReadOnly by remember(volume.devicePath, volume.isReadOnly) {
        mutableStateOf(volume.isReadOnly)
    }

    val displayName = remember(volume.deviceName) {
        volume.deviceName.ifBlank {
            context.getString(R.string.encrypted_storage_device)
        }
    }

    val formattedCapacity = remember(volume.capacity) {
        if (volume.capacity > 0L) DeviceIdentity.formatSize(volume.capacity) else null
    }

    val showDualUnlock = hasSavedCredential && onBiometricUnlock != null

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(WarningAmber.copy(alpha = 0.08f), RoundedCornerShape(20.dp))
            .border(1.dp, WarningAmber.copy(alpha = 0.4f), RoundedCornerShape(20.dp))
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .background(WarningAmber.copy(alpha = 0.2f), RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        tint = WarningAmber,
                        modifier = Modifier.size(24.dp)
                    )
                }

                Spacer(modifier = Modifier.width(14.dp))

                Column(modifier = Modifier.weight(1f)) {
                    val titleText = when {
                        volume.partitionIndex > 0 && volume.partitionName.isNotBlank() ->
                            stringResource(R.string.partition_number_with_node, volume.partitionIndex, volume.partitionName)
                        volume.partitionIndex > 0 ->
                            stringResource(R.string.partition_number_format, volume.partitionIndex)
                        else -> displayName
                    }
                    Text(
                        text = titleText,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    val statusText = if (formattedCapacity != null) {
                        stringResource(R.string.locked_status_with_size, formattedCapacity)
                    } else {
                        stringResource(R.string.locked_status)
                    }
                    val subtitleText = when {
                        volume.partitionIndex > 0 && volume.deviceName.isNotBlank() && volume.deviceName != displayName ->
                            "${volume.deviceName} · $statusText"
                        else -> statusText
                    }
                    Text(
                        text = subtitleText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (!isCompact && showDualUnlock) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AppButton(
                            onClick = onBiometricUnlock!!,
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            if (canBiometric) {
                                Icon(
                                    painter = effectivePainters.fingerprint,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                            }
                            Text(
                                text = stringResource(
                                    if (canBiometric) R.string.biometric_unlock_button
                                    else R.string.saved_credential_unlock_button
                                ),
                                fontSize = 12.sp
                            )
                        }
                        AppButton(
                            onClick = onUnlock,
                            shape = RoundedCornerShape(12.dp),
                            containerColor = Color.Transparent,
                            contentColor = MaterialTheme.colorScheme.primary,
                            borderColor = MaterialTheme.colorScheme.outlineVariant,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(text = stringResource(R.string.detected_unlock), fontSize = 12.sp)
                        }
                    }
                } else if (!showDualUnlock) {
                    AppButton(
                        onClick = onUnlock,
                        shape = RoundedCornerShape(12.dp),
                        containerColor = WarningAmber,
                        contentColor = Color.White
                    ) {
                        Text(text = stringResource(R.string.detected_unlock))
                    }
                }
            }

            // Compact mode dual unlock action buttons on separate line
            if (isCompact && showDualUnlock) {
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AppButton(
                        onClick = onBiometricUnlock!!,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        if (canBiometric) {
                            Icon(
                                painter = effectivePainters.fingerprint,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        Text(
                            text = stringResource(
                                if (canBiometric) R.string.biometric_unlock_button
                                else R.string.saved_credential_unlock_button
                            ),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    AppButton(
                        onClick = onUnlock,
                        shape = RoundedCornerShape(12.dp),
                        containerColor = Color.Transparent,
                        contentColor = MaterialTheme.colorScheme.primary,
                        borderColor = MaterialTheme.colorScheme.outlineVariant,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = stringResource(R.string.detected_unlock),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Full GUID Section with copy button
            if (!volume.guid.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(WarningAmber.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.volume_guid),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = WarningAmber
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = volume.guid,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = if (isCompact) 10.sp else 11.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        AppIconButton(
                            onClick = {
                                clipboardManager.setText(AnnotatedString(volume.guid))
                                Toast.makeText(context, R.string.guid_copied, Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                painter = copyPainter,
                                contentDescription = stringResource(R.string.copy_guid),
                                tint = WarningAmber,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            // Recovery Key Identifier Section with copy button
            if (!volume.recoveryKeyId.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(WarningAmber.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.recovery_key_id),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = WarningAmber
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = volume.recoveryKeyId,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = if (isCompact) 10.sp else 11.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        AppIconButton(
                            onClick = {
                                clipboardManager.setText(AnnotatedString(volume.recoveryKeyId))
                                Toast.makeText(context, R.string.recovery_id_copied, Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                painter = copyPainter,
                                contentDescription = stringResource(R.string.copy_recovery_id),
                                tint = WarningAmber,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Read-Only Control (per-volume independent)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(WarningAmber.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.unlock_readonly_mode),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (isReadOnly) stringResource(R.string.mount_readonly_desc_active) else stringResource(R.string.mount_full_access),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = isReadOnly,
                        enabled = !changingProtection,
                        onCheckedChange = { checked ->
                            changingProtection = true
                            changeProtection(context, volume.devicePath, volume.guid, checked) { success ->
                                changingProtection = false
                                if (success) {
                                    isReadOnly = checked
                                    onMountReadOnlyChange(checked)
                                }
                            }
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Disaster Recovery & Low-level Protection Action
            AppButton(
                onClick = onDisasterClick,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
                containerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.primary,
                borderColor = MaterialTheme.colorScheme.outlineVariant,
                contentPadding = PaddingValues(vertical = 6.dp)
            ) {
                Icon(
                    painter = effectivePainters.shieldCheck,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.disaster_recovery_title),
                    style = MaterialTheme.typography.labelMedium
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.detected_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
