package com.bitlockerdroid.ui.dialogs

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bitlockerdroid.R
import com.bitlockerdroid.ui.mountNotice
import com.bitlockerdroid.ui.AuthorizationState
import com.bitlockerdroid.ui.AuthorizationStatus
import com.bitlockerdroid.ui.authorizationLabel
import com.bitlockerdroid.util.RootAccess
import com.bitlockerdroid.service.UsbTakeover

@Composable
internal fun ConnectionAuthorizationDialog(
    useRootAccess: Boolean,
    volumes: List<com.bitlockerdroid.service.UnencryptedVolume>,
    status: AuthorizationStatus,
    rootSolution: RootAccess.RootSolutionInfo,
    unlockedCount: Int,
    volumeCount: Int,
    onDiagnostics: () -> Unit,
    onRecheck: () -> Unit,
    onUseRootAccessChange: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val takeover by UsbTakeover.state.collectAsState()
    val takeoverBusy = takeover.phase != UsbTakeover.Phase.IDLE
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.connection_authorization_title)) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val needsAccess = status.state == AuthorizationState.REQUIRED || status.state == AuthorizationState.ERROR
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = if (needsAccess) MaterialTheme.colorScheme.errorContainer
                        else MaterialTheme.colorScheme.surfaceContainerHighest
                ) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(authorizationLabel(useRootAccess, status.state), style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (status.deviceCount != null) stringResource(R.string.connection_usb_connected, status.deviceCount)
                            else stringResource(if (status.state == AuthorizationState.CHECKING) R.string.authorization_checking else R.string.connection_usb_unknown)
                        )
                        if (volumeCount > 0) {
                            Text(stringResource(R.string.connection_volume_count, unlockedCount, volumeCount))
                        }
                        val help = when {
                            status.requestFailed -> R.string.authorization_request_failed
                            useRootAccess && needsAccess -> R.string.authorization_su_help
                            status.state == AuthorizationState.NO_DEVICE -> R.string.authorization_usb_connect_help
                            status.state == AuthorizationState.ERROR -> R.string.authorization_error_help
                            status.state == AuthorizationState.REQUIRED -> R.string.authorization_usb_help
                            else -> null
                        }
                        if (!takeoverBusy && status.blockedCount > 0) Text(status.mountNotice())
                        if (!takeoverBusy && help != null) {
                            Text(stringResource(help, status.grantedCount, (status.deviceCount ?: 0) - status.blockedCount))
                        }
                        if (!takeoverBusy && !useRootAccess && status.state == AuthorizationState.REQUIRED) {
                            Button(onClick = status.requestUsbPermission) { Text(stringResource(status.requestLabel)) }
                        }
                    }
                }
                Text(stringResource(R.string.connection_mode_label), style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilterChip(
                        selected = !useRootAccess,
                        enabled = !takeoverBusy,
                        onClick = { if (useRootAccess) onUseRootAccessChange(false) },
                        label = { Text(stringResource(R.string.connection_mode_usb)) }
                    )
                    FilterChip(
                        selected = useRootAccess,
                        enabled = !takeoverBusy,
                        onClick = { if (!useRootAccess) onUseRootAccessChange(true) },
                        label = { Text(stringResource(R.string.connection_mode_root)) }
                    )
                }
                Text(
                    stringResource(if (useRootAccess) R.string.connection_mode_root_desc else R.string.connection_mode_usb_desc),
                    style = MaterialTheme.typography.bodyMedium
                )
                if (useRootAccess) {
                    HorizontalDivider()
                    Text(stringResource(R.string.settings_root_status), style = MaterialTheme.typography.titleSmall)
                    Text(rootSolution.summary.ifBlank { stringResource(R.string.authorization_checking) })
                    Text(
                        stringResource(R.string.connection_root_warning_filter),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (!useRootAccess || takeoverBusy) ShizukuSection(volumes, onRecheck)
                TextButton(onClick = onDiagnostics) { Text(stringResource(R.string.settings_header_diag)) }
            }
        },
        confirmButton = {
            TextButton(onClick = onRecheck, enabled = status.state != AuthorizationState.CHECKING) {
                Text(stringResource(R.string.authorization_recheck))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } }
    )
}
