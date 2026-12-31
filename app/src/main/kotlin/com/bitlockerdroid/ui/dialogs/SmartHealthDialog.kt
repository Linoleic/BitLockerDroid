package com.bitlockerdroid.ui.dialogs

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.bitlockerdroid.R
import com.bitlockerdroid.smart.SmartCounter
import java.math.BigInteger
import com.bitlockerdroid.smart.SmartHealthInfo
import com.bitlockerdroid.smart.SmartHealthManager
import com.bitlockerdroid.smart.SmartOverallStatus
import com.bitlockerdroid.smart.SmartFailureStage
import com.bitlockerdroid.smart.SmartDataIntegrity
import com.bitlockerdroid.ui.theme.SuccessGreen
import com.bitlockerdroid.ui.theme.WarningAmber
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

@Composable
fun SmartHealthDialog(
    devicePath: String,
    usbDeviceId: Int? = null,
    onCloseVolumes: suspend (String) -> Result<Int> = { Result.failure(IllegalStateException("Not available")) },
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var smartInfo by remember(devicePath, usbDeviceId) { mutableStateOf<SmartHealthInfo?>(null) }
    var isLoading by remember(devicePath, usbDeviceId) { mutableStateOf(true) }
    var showRawData by remember(devicePath, usbDeviceId) { mutableStateOf(false) }
    var showCloseVolumesConfirm by remember(devicePath, usbDeviceId) { mutableStateOf(false) }
    var isClosingVolumes by remember(devicePath, usbDeviceId) { mutableStateOf(false) }

    suspend fun refreshTelemetry() {
        isLoading = true
        try {
            smartInfo = SmartHealthManager.querySmart(context, devicePath, usbDeviceId)
        } finally {
            isLoading = false
        }
    }

    LaunchedEffect(devicePath, usbDeviceId) {
        refreshTelemetry()
    }

    val short = useShortDialog()
    val subtitle = smartInfo?.model ?: smartInfo?.product ?: devicePath
    val refresh: () -> Unit = { scope.launch { refreshTelemetry() } }
    Dialog(
        onDismissRequest = { if (!isClosingVolumes) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = !short,
            dismissOnBackPress = !isClosingVolumes,
            dismissOnClickOutside = !isClosingVolumes
        )
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = if (short) {
                Modifier.widthIn(max = 720.dp).fillMaxWidth(0.96f).fillMaxHeight(0.96f)
            } else {
                Modifier.fillMaxWidth().padding(vertical = 16.dp)
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (short) 16.dp else 20.dp, vertical = if (short) 6.dp else 20.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.smart_dialog_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        if (!short) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (short) {
                        IconButton(onClick = refresh, enabled = !isLoading && !isClosingVolumes) {
                            Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.smart_refresh_btn))
                        }
                    }
                    IconButton(
                        onClick = onDismiss,
                        enabled = !isClosingVolumes,
                        modifier = if (short) Modifier else Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.smart_close_btn),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (!short) Spacer(modifier = Modifier.height(14.dp))

                if (isLoading) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(modifier = Modifier.size(36.dp), strokeWidth = 3.dp)
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = stringResource(R.string.smart_loading),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    val info = smartInfo ?: SmartHealthInfo.unconfirmed()
                    val scrollState = rememberScrollState()

                    Column(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(scrollState),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (short) {
                            Text(subtitle, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        QueryResultSummary(info)

                        if (info.failureStage == SmartFailureStage.BUSY) {
                            OutlinedButton(
                                onClick = { showCloseVolumesConfirm = true },
                                enabled = !isLoading && !isClosingVolumes,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                if (isClosingVolumes) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                else Text(stringResource(R.string.smart_close_and_query))
                            }
                        }

                        // 1. Overall Health Badge Card
                        val (statusText, statusBg, statusFg) = when (info.status) {
                            SmartOverallStatus.HEALTHY -> Triple(
                                stringResource(R.string.smart_status_healthy),
                                SuccessGreen.copy(alpha = 0.15f),
                                SuccessGreen
                            )
                            SmartOverallStatus.WARNING -> Triple(
                                stringResource(R.string.smart_status_warning),
                                WarningAmber.copy(alpha = 0.15f),
                                WarningAmber
                            )
                            SmartOverallStatus.CRITICAL -> Triple(
                                stringResource(R.string.smart_status_critical),
                                MaterialTheme.colorScheme.error.copy(alpha = 0.15f),
                                MaterialTheme.colorScheme.error
                            )
                            SmartOverallStatus.UNSUPPORTED -> Triple(
                                stringResource(R.string.smart_status_unsupported),
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                                MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            SmartOverallStatus.UNCONFIRMED -> Triple(
                                stringResource(if (info.isSupported) R.string.smart_status_unknown_health else R.string.smart_status_unconfirmed),
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                                MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(statusBg, RoundedCornerShape(12.dp))
                                .border(1.dp, statusFg.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                                .padding(14.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(
                                        text = statusText,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = statusFg
                                    )
                                    val diskTypeDesc = if (info.diskType != "Unknown") info.diskType else "Storage Device"
                                    Text(
                                        text = diskTypeDesc,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                if (info.healthPercentage != null) {
                                    Text(
                                        text = "${info.healthPercentage}%",
                                        style = MaterialTheme.typography.headlineMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = statusFg
                                    )
                                }
                            }
                        }

                        if (info.isSupported && !info.diskType.contains("NVMe", ignoreCase = true)) {
                            Text(
                                text = stringResource(R.string.smart_ata_reference_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        // 2. Unsupported Telemetry Banner
                        if (!info.isSupported) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f), RoundedCornerShape(10.dp))
                                    .padding(12.dp)
                            ) {
                                Row(verticalAlignment = Alignment.Top) {
                                    Icon(
                                        imageVector = Icons.Default.Info,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = info.reason ?: stringResource(if (info.status == SmartOverallStatus.UNCONFIRMED) R.string.smart_query_failed else R.string.smart_unsupported_desc),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        } else {
                            // 3. Core Telemetry Metric Grid
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    // Temperature
                                    info.temperatureCelsius?.let { temp ->
                                        val tempColor = if ((info.criticalWarning ?: 0) and 0x02 != 0)
                                            MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                                        SmartMetricCard(
                                            modifier = Modifier.weight(1f),
                                            title = stringResource(R.string.smart_metric_temp),
                                            value = "$temp °C",
                                            valueColor = tempColor
                                        )
                                    }

                                    // Health / Remaining Life
                                    info.healthPercentage?.let { hp ->
                                        SmartMetricCard(
                                            modifier = Modifier.weight(1f),
                                            title = stringResource(R.string.smart_metric_health),
                                            value = "$hp %",
                                            valueColor = if (info.diskType.contains("NVMe", ignoreCase = true)) {
                                                if (hp == 0) WarningAmber else SuccessGreen
                                            } else MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    // Power Hours
                                    info.counterValue(SmartCounter.POWER_HOURS)?.let { ph ->
                                        val days = ph / BigInteger.valueOf(24)
                                        SmartMetricCard(
                                            modifier = Modifier.weight(1f),
                                            title = stringResource(R.string.smart_metric_power_hours),
                                            value = "$ph h",
                                            subtitle = if (days.signum() > 0) "≈ $days d" else null
                                        )
                                    }

                                    // Power Cycles
                                    info.counterValue(SmartCounter.POWER_CYCLES)?.let { pc ->
                                        SmartMetricCard(
                                            modifier = Modifier.weight(1f),
                                            title = stringResource(R.string.smart_metric_power_cycles),
                                            value = "$pc"
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    // Unsafe Shutdowns
                                    info.counterValue(SmartCounter.UNSAFE_SHUTDOWNS)?.let { us ->
                                        SmartMetricCard(
                                            modifier = Modifier.weight(1f),
                                            title = stringResource(R.string.smart_metric_unsafe_shutdowns),
                                            value = "$us",
                                            valueColor = MaterialTheme.colorScheme.onSurface
                                        )
                                    }

                                    // Total Host Writes (TBW)
                                    info.counterValue(SmartCounter.TOTAL_BYTES_WRITTEN)?.let { bytes ->
                                        val tbw = bytes.toDouble() / 1_000_000_000_000.0
                                        val displayStr = if (tbw >= 1.0) "%.2f TB".format(tbw)
                                                         else "%.1f GB".format(tbw * 1000.0)
                                        SmartMetricCard(
                                            modifier = Modifier.weight(1f),
                                            title = stringResource(R.string.smart_metric_total_writes),
                                            value = displayStr
                                        )
                                    }
                                }

                                // SATA-Specific Error Metrics (05, C5, C6)
                                if (info.reallocatedSectors != null || info.pendingSectors != null) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        info.reallocatedSectors?.let { rs ->
                                            SmartMetricCard(
                                                modifier = Modifier.weight(1f),
                                                title = stringResource(R.string.smart_metric_reallocated),
                                                value = "$rs",
                                                valueColor = if (rs > 0) MaterialTheme.colorScheme.error else SuccessGreen
                                            )
                                        }
                                        info.pendingSectors?.let { ps ->
                                            SmartMetricCard(
                                                modifier = Modifier.weight(1f),
                                                title = stringResource(R.string.smart_metric_pending),
                                                value = "$ps",
                                                valueColor = if (ps > 0) MaterialTheme.colorScheme.error else SuccessGreen
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 4. Physical Drive Information Box
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f), RoundedCornerShape(10.dp))
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                                .padding(12.dp)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                info.model?.let {
                                    SmartDetailRow(
                                        label = stringResource(R.string.smart_info_model),
                                        value = it,
                                        onCopy = {
                                            clipboardManager.setText(AnnotatedString(it))
                                            Toast.makeText(context, R.string.smart_copied, Toast.LENGTH_SHORT).show()
                                        }
                                    )
                                }

                                info.serial?.let {
                                    SmartDetailRow(
                                        label = stringResource(R.string.smart_info_serial),
                                        value = it,
                                        isMonospace = true,
                                        onCopy = {
                                            clipboardManager.setText(AnnotatedString(it))
                                            Toast.makeText(context, R.string.smart_copied, Toast.LENGTH_SHORT).show()
                                        }
                                    )
                                }

                                info.firmware?.let {
                                    SmartDetailRow(
                                        label = stringResource(R.string.smart_info_firmware),
                                        value = it,
                                        isMonospace = true
                                    )
                                }

                                val node = info.deviceNode ?: devicePath
                                SmartDetailRow(
                                    label = stringResource(R.string.smart_info_node),
                                    value = node,
                                    isMonospace = true
                                )
                            }
                        }

                        // 5. Raw S.M.A.R.T. Telemetry Data Box (Collapsible)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f), RoundedCornerShape(10.dp))
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                                .padding(12.dp)
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { showRawData = !showRawData },
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            imageVector = Icons.Default.Info,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = stringResource(R.string.smart_raw_data_title),
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }

                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = if (showRawData) stringResource(R.string.smart_raw_data_hide)
                                                   else stringResource(R.string.smart_raw_data_view),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Icon(
                                            imageVector = if (showRawData) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }

                                Text(
                                    text = stringResource(if (info.dataIntegrity == SmartDataIntegrity.ATA_CHECKSUM_FAILED || info.dataIntegrity == SmartDataIntegrity.INVALID_PAGE)
                                        R.string.smart_raw_data_untrusted_hint else R.string.smart_raw_data_source_hint),
                                    modifier = Modifier.padding(top = 6.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )

                                AnimatedVisibility(visible = showRawData) {
                                    Column(modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End
                                        ) {
                                            OutlinedButton(
                                                onClick = {
                                                    clipboardManager.setText(AnnotatedString(info.formattedRawData))
                                                    Toast.makeText(context, R.string.smart_copied, Toast.LENGTH_SHORT).show()
                                                },
                                                shape = RoundedCornerShape(8.dp),
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                modifier = Modifier.height(30.dp)
                                            ) {
                                                Icon(
                                                    painter = painterResource(R.drawable.ic_content_copy),
                                                    contentDescription = null,
                                                    modifier = Modifier.size(12.dp)
                                                )
                                                Spacer(modifier = Modifier.width(6.dp))
                                                Text(
                                                    text = stringResource(R.string.smart_raw_data_copy),
                                                    style = MaterialTheme.typography.labelSmall
                                                )
                                            }
                                        }

                                        Spacer(modifier = Modifier.height(8.dp))

                                        val rawHScroll = rememberScrollState()
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(
                                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                                    RoundedCornerShape(8.dp)
                                                )
                                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                                                .horizontalScroll(rawHScroll)
                                                .padding(10.dp)
                                        ) {
                                            SelectionContainer {
                                                Text(
                                                    text = info.formattedRawData,
                                                    softWrap = false,
                                                    style = MaterialTheme.typography.bodySmall.copy(
                                                        fontFamily = FontFamily.Monospace,
                                                        fontSize = 11.sp,
                                                        lineHeight = 16.sp
                                                    ),
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (!short) {
                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            onClick = refresh,
                            enabled = !isLoading && !isClosingVolumes
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(text = stringResource(R.string.smart_refresh_btn))
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(onClick = onDismiss, enabled = !isClosingVolumes, shape = RoundedCornerShape(8.dp)) {
                            Text(text = stringResource(R.string.smart_close_btn))
                        }
                    }
                }
            }
        }
    }

    if (showCloseVolumesConfirm) {
        AdaptiveAlertDialog(
            onDismissRequest = { if (!isClosingVolumes) showCloseVolumesConfirm = false },
            title = { Text(stringResource(R.string.volume_close_confirm_title)) },
            bodyLimit = 120.dp,
            text = { Text(stringResource(R.string.smart_close_and_query_confirm)) },
            confirmButton = {
                TextButton(
                    enabled = !isClosingVolumes,
                    onClick = {
                        showCloseVolumesConfirm = false
                        isClosingVolumes = true
                        scope.launch {
                            val result = try {
                                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                    onCloseVolumes(devicePath)
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                Result.failure(error)
                            } finally {
                                isClosingVolumes = false
                            }
                            if (result.isSuccess) {
                                refreshTelemetry()
                            } else {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.volume_close_failed, result.exceptionOrNull()?.message ?: ""),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                ) { Text(stringResource(R.string.smart_close_and_query)) }
            },
            dismissButton = {
                TextButton(onClick = { showCloseVolumesConfirm = false }, enabled = !isClosingVolumes) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun QueryResultSummary(info: SmartHealthInfo) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        info.queryCompletedAtMillis?.let { completedAt ->
            Text(
                text = stringResource(
                    R.string.smart_query_time,
                    DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(completedAt))
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        info.queryDurationMillis?.let { duration ->
            Text(
                text = stringResource(R.string.smart_query_duration, duration / 1000f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        info.failureStage?.let { stage ->
            val stageName = stringResource(
                when (stage) {
                    SmartFailureStage.AUTHORIZATION -> R.string.smart_failure_authorization
                    SmartFailureStage.CONNECTION -> R.string.smart_failure_connection
                    SmartFailureStage.BUSY -> R.string.smart_failure_busy
                    SmartFailureStage.UNSUPPORTED_ROUTE -> R.string.smart_failure_unsupported_route
                    SmartFailureStage.READ -> R.string.smart_failure_read
                    SmartFailureStage.VALIDATION -> R.string.smart_failure_validation
                    SmartFailureStage.RESPONSE -> R.string.smart_failure_response
                }
            )
            Text(
                text = stringResource(R.string.smart_failure_stage, stageName),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        val integrityName = stringResource(
            when (info.dataIntegrity) {
                SmartDataIntegrity.NOT_CHECKED -> R.string.smart_integrity_not_checked
                SmartDataIntegrity.ATA_CHECKSUM_PASSED -> R.string.smart_integrity_ata_passed
                SmartDataIntegrity.ATA_CHECKSUM_FAILED -> R.string.smart_integrity_ata_failed
                SmartDataIntegrity.INVALID_PAGE -> R.string.smart_integrity_invalid_page
                SmartDataIntegrity.NVME_VALIDATED -> R.string.smart_integrity_nvme_validated
            }
        )
        Text(
            text = stringResource(R.string.smart_integrity_status, integrityName),
            style = MaterialTheme.typography.bodySmall,
            color = if (info.dataIntegrity == SmartDataIntegrity.ATA_CHECKSUM_FAILED || info.dataIntegrity == SmartDataIntegrity.INVALID_PAGE)
                MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun SmartMetricCard(
    modifier: Modifier = Modifier,
    title: String,
    value: String,
    subtitle: String? = null,
    valueColor: Color = MaterialTheme.colorScheme.onSurface
) {
    Box(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f), RoundedCornerShape(10.dp))
            .padding(10.dp)
    ) {
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.sp
            )
            Spacer(modifier = Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = valueColor
                )
                subtitle?.let {
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun SmartDetailRow(
    label: String,
    value: String,
    isMonospace: Boolean = false,
    onCopy: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onCopy != null) Modifier.clickable { onCopy() } else Modifier),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = if (isMonospace) FontFamily.Monospace else FontFamily.Default
                ),
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.Medium
            )
            if (onCopy != null) {
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    painter = painterResource(R.drawable.ic_content_copy),
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = MaterialTheme.colorScheme.outline
                )
            }
        }
    }
}
