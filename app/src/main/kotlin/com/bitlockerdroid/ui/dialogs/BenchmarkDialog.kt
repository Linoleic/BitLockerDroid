package com.bitlockerdroid.ui.dialogs

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.bitlockerdroid.R
import com.bitlockerdroid.service.UnlockManager
import com.bitlockerdroid.ui.volumes.UsbLinkStatus
import com.bitlockerdroid.util.BenchmarkEngine
import com.bitlockerdroid.util.BenchmarkPlan
import com.bitlockerdroid.util.BenchmarkResult
import com.bitlockerdroid.util.BenchmarkRows
import com.bitlockerdroid.util.BenchmarkTestType
import com.bitlockerdroid.util.PreferenceHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun BenchmarkDialog(
    devicePath: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val core = remember(devicePath) {
        UnlockManager.activeSessions.find { it.devicePath == devicePath }
    }

    val isReadOnly = core == null ||
        core.isClosed ||
        !core.canWriteWithoutInitializingWriter(readerSupportsWrite = true) ||
        PreferenceHelper.isVolumeReadOnly(context, core.volumeGuid, core.devicePath)

    val available = if (isReadOnly) BenchmarkTestType.READ_ONLY else BenchmarkTestType.ALL
    var selectedTests by remember(available) { mutableStateOf(available) }
    var profile by remember { mutableStateOf("quick") }
    val plan = remember(profile) { BenchmarkPlan.create(profile) }
    val scroll = rememberScrollState()
    var job by remember { mutableStateOf<Job?>(null) }
    val isRunning = job != null
    var cancelling by remember { mutableStateOf(false) }
    var cancelled by remember { mutableStateOf(false) }
    var currentPhase by remember { mutableStateOf("") }
    var currentProgress by remember { mutableStateOf(0f) }
    var rows by remember(devicePath, profile) { mutableStateOf(BenchmarkRows()) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(isRunning, cancelled, errorMessage) {
        if (isRunning || cancelled || errorMessage != null) scroll.scrollTo(0)
    }

    fun runTests(testsToRun: Set<BenchmarkTestType>) {
        if (job != null || testsToRun.isEmpty()) return
        rows = rows.starting(testsToRun)
        cancelled = false
        if (core == null) {
            errorMessage = context.getString(R.string.benchmark_session_lost)
            return
        }

        cancelling = false
        errorMessage = null
        currentProgress = 0f
        currentPhase = context.getString(R.string.benchmark_preparing)

        job = coroutineScope.launch(start = CoroutineStart.LAZY) {
            try {
                val newRes = BenchmarkEngine.runPlan(core, testsToRun, context, plan) { phase, progress ->
                    currentPhase = phase
                    currentProgress = progress
                }
                rows = rows.completed(testsToRun, newRes)
            } catch (e: CancellationException) {
                if (e.suppressed.isEmpty()) {
                    cancelled = true
                } else {
                    errorMessage = context.getString(R.string.benchmark_error, e.suppressed.first().message.orEmpty())
                }
                throw e
            } catch (e: Exception) {
                val cleanupMsg = e.suppressed.firstOrNull()?.message?.takeIf { it.isNotBlank() && it != e.message }
                val detail = listOfNotNull(e.message?.takeIf { it.isNotBlank() }, cleanupMsg).joinToString(" | ")
                errorMessage = context.getString(R.string.benchmark_error, detail)
            } finally {
                job = null
            }
        }
        job?.start()
    }

    AlertDialog(
        onDismissRequest = { if (!isRunning) onDismiss() },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                    modifier = Modifier.size(34.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = stringResource(R.string.benchmark_dialog_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = core?.volumeLabel ?: devicePath,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                UsbLinkStatus(devicePath, showCapability = true)
                if (!isRunning) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((id, label) in listOf(
                            "quick" to R.string.benchmark_quick,
                            "standard" to R.string.benchmark_standard
                        )) {
                            FilterChip(
                                selected = profile == id,
                                onClick = {
                                    profile = id
                                    cancelled = false
                                    errorMessage = null
                                },
                                label = { Text(stringResource(label)) }
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.benchmark_intro, plan.warmup, plan.samples),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!isReadOnly) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for ((tests, label) in listOf(
                                BenchmarkTestType.ALL to R.string.benchmark_opt_all,
                                BenchmarkTestType.READ_ONLY to R.string.benchmark_opt_readonly,
                                BenchmarkTestType.WRITE_ONLY to R.string.benchmark_opt_writeonly
                            )) {
                                FilterChip(
                                    selected = selectedTests == tests,
                                    onClick = { selectedTests = tests },
                                    label = { Text(stringResource(label), fontSize = 12.sp) }
                                )
                            }
                        }
                        val bytes = plan.writeBytes(selectedTests)
                        if (bytes > 0) {
                            Text(
                                text = stringResource(R.string.benchmark_write_estimate, bytes / 1048576.0),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                // Progress indicator during run
                if (isRunning) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = if (cancelling) stringResource(R.string.benchmark_cancelling) else currentPhase,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            LinearProgressIndicator(
                                progress = { currentProgress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp)),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.surfaceVariant
                            )
                            Text(
                                text = "${(currentProgress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.align(Alignment.End)
                            )
                        }
                    }
                }

                if (cancelled) {
                    Text(
                        text = stringResource(R.string.benchmark_cancelled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Error banner
                if (errorMessage != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = errorMessage ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }

                for (test in BenchmarkTestType.entries) {
                    val title = when (test) {
                        BenchmarkTestType.SEQ_READ -> R.string.benchmark_item_seq_read_title
                        BenchmarkTestType.SEQ_WRITE -> R.string.benchmark_item_seq_write_title
                        BenchmarkTestType.RAND_4K_READ -> R.string.benchmark_item_rand_read_title
                        BenchmarkTestType.RAND_4K_WRITE -> R.string.benchmark_item_rand_write_title
                    }
                    val subtitle = when (test) {
                        BenchmarkTestType.SEQ_READ -> stringResource(R.string.benchmark_item_seq_read_sub, plan.readMiB)
                        BenchmarkTestType.SEQ_WRITE -> stringResource(R.string.benchmark_item_seq_write_sub, plan.writeMiB)
                        BenchmarkTestType.RAND_4K_READ -> stringResource(R.string.benchmark_item_rand_read_sub, plan.randomReads)
                        BenchmarkTestType.RAND_4K_WRITE -> stringResource(R.string.benchmark_item_rand_write_sub, plan.randomWrites)
                    }
                    val itemSummary = if (test.isWrite && test in available) {
                        val bytes = plan.writeBytes(setOf(test))
                        subtitle + "\n" + stringResource(R.string.benchmark_single_write_estimate, bytes / 1048576.0)
                    } else subtitle
                    BenchmarkItemCard(
                        title = stringResource(title),
                        subtitle = itemSummary,
                        isSelected = test in selectedTests,
                        isReadOnlyRestricted = test !in available,
                        isRunning = isRunning,
                        valueText = rows[test]?.metric(test),
                        onToggleSelect = {
                            selectedTests = if (test in selectedTests) selectedTests - test else selectedTests + test
                        },
                        onRunSingle = { runTests(setOf(test)) }
                    )
                }
            }
        },
        confirmButton = {
            if (!isRunning) {
                Button(
                    onClick = { runTests(selectedTests) },
                    enabled = selectedTests.isNotEmpty(),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(
                        imageVector = if (selectedTests.any { rows[it] != null }) Icons.Default.Refresh else Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.benchmark_run_selected, selectedTests.size)
                    )
                }
            }
        },
        dismissButton = {
            if (isRunning) {
                OutlinedButton(
                    onClick = {
                        cancelling = true
                        job?.cancel()
                    },
                    enabled = !cancelling
                ) { Text(stringResource(R.string.cancel)) }
            } else {
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(text = stringResource(R.string.close))
                }
            }
        }
    )
}

private fun BenchmarkResult.metric(test: BenchmarkTestType): String? {
    fun throughput(rate: Double?) = rate?.let { String.format(Locale.US, "%.1f MiB/s", it) }
    fun random(iops: Double?, latency: Double?) = if (iops == null || latency == null) null
        else String.format(Locale.US, "%.0f IOPS · %.2f ms", iops, latency)
    return when (test) {
        BenchmarkTestType.SEQ_READ -> throughput(sequentialReadMbPerSec)
        BenchmarkTestType.SEQ_WRITE -> throughput(sequentialWriteMbPerSec)
        BenchmarkTestType.RAND_4K_READ -> random(random4kIops, random4kLatencyMs)
        BenchmarkTestType.RAND_4K_WRITE -> random(random4kWriteIops, random4kWriteLatencyMs)
    }
}

@Composable
private fun BenchmarkItemCard(
    title: String,
    subtitle: String,
    isSelected: Boolean,
    isReadOnlyRestricted: Boolean,
    isRunning: Boolean,
    valueText: String?,
    onToggleSelect: () -> Unit,
    onRunSingle: () -> Unit
) {
    val effectiveSelected = isSelected && !isReadOnlyRestricted

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (effectiveSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.15f)
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f),
        border = BorderStroke(
            1.dp,
            if (effectiveSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = !isRunning && !isReadOnlyRestricted) { onToggleSelect() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(
                    checked = effectiveSelected,
                    onCheckedChange = { onToggleSelect() },
                    enabled = !isRunning && !isReadOnlyRestricted,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Column {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isReadOnlyRestricted) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                                    else MaterialTheme.colorScheme.onSurface
                        )
                        if (isReadOnlyRestricted) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            ) {
                                Text(
                                    text = stringResource(R.string.benchmark_readonly_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                    )
                }

                // Single-run test button
                OutlinedButton(
                    onClick = onRunSingle,
                    enabled = !isRunning && !isReadOnlyRestricted,
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.height(30.dp)
                ) {
                    Text(
                        text = stringResource(R.string.benchmark_item_run_single),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // Metric Value Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 32.dp, top = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = valueText ?: "--",
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold
                    ),
                    color = when {
                        valueText == null -> MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
                        else -> MaterialTheme.colorScheme.primary
                    }
                )
            }
        }
    }
}

