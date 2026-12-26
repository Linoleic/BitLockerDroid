package com.bitlockerdroid.ui.volumes

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bitlockerdroid.R
import com.bitlockerdroid.service.UnlockedVolume
import com.bitlockerdroid.service.VirtualStorageMountManager.VirtualMountInfo
import com.bitlockerdroid.share.LanShareState
import com.bitlockerdroid.util.DeviceIdentity

internal fun UnlockedVolume.findMount(mounts: Map<String, VirtualMountInfo>): VirtualMountInfo? =
    mounts[devicePath] ?: mounts.values.firstOrNull {
        !guid.isNullOrBlank() && it.volumeGuid.equals(guid, ignoreCase = true)
    }

private data class PartitionRow(
    val id: String,
    val index: Int,
    val title: String,
    val size: Long,
    val summary: String,
    val services: String = "",
    val dirty: Boolean = false
)

/** The card receives its pane width, which can be much narrower than the app window. */
@Composable
internal fun VolumePanels(
    group: DeviceVolumeGroup,
    activeMounts: Map<String, VirtualMountInfo>,
    shareStates: Map<String, LanShareState>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    content: @Composable (selection: String?, compact: Boolean) -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val compactWidth = 600.dp * fontScale
        if (maxWidth < 808.dp || group.totalVolumeCount < 2) {
            val compact = maxWidth < compactWidth
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                content(null, compact)
            }
            return@BoxWithConstraints
        }

        val rows = partitionRows(group, activeMounts, shareStates)
        val selected = rows.firstOrNull { it.id == selectedId } ?: rows.first()
        val listWidth = (maxWidth * 0.32f).coerceIn(260.dp, 340.dp)
        val gap = 16.dp
        val compactDetail = maxWidth - listWidth - gap < compactWidth
        val listLimit = (LocalConfiguration.current.screenHeightDp.dp * 0.62f).coerceAtLeast(220.dp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            Column(
                Modifier.width(listWidth)
                    .heightIn(max = listLimit)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp))
                    .padding(6.dp)
                    .verticalScroll(rememberScrollState())
                    .selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                rows.forEach { row ->
                    key(row.id) {
                        PartitionChoice(row, row.id == selected.id) { onSelect(row.id) }
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                content(selected.id, compactDetail)
            }
        }
    }
}

@Composable
private fun partitionRows(
    group: DeviceVolumeGroup,
    activeMounts: Map<String, VirtualMountInfo>,
    shareStates: Map<String, LanShareState>
): List<PartitionRow> {
    val rows = mutableListOf<PartitionRow>()
    for (volume in group.unlockedVolumes) {
        val title = DeviceIdentity.getDisplayName(volume.label, volume.deviceName, volume.guid)
        val partition = if (volume.partitionIndex > 0) {
            stringResource(R.string.partition_number_format, volume.partitionIndex)
        } else volume.partitionName
        val summary = listOf(partition, volume.fsType, stringResource(R.string.mounted))
            .filter { it.isNotBlank() }.joinToString(" · ")
        val services = mutableListOf<String>()
        if (volume.findMount(activeMounts) != null) services += stringResource(R.string.partition_system_mounted)
        if (shareStates[volume.guid ?: volume.devicePath]?.isRunning == true) {
            services += stringResource(R.string.partition_shared)
        }
        rows += PartitionRow(volume.devicePath, volume.partitionIndex, title, volume.size, summary,
            services.joinToString(" · "), dirty = volume.isDirty)
    }
    for (volume in group.detectedVolumes) {
        val title = if (volume.partitionIndex > 0) {
            stringResource(R.string.partition_number_format, volume.partitionIndex)
        } else volume.partitionName.ifBlank { volume.devicePath }
        rows += PartitionRow(volume.devicePath, volume.partitionIndex, title, volume.capacity,
            stringResource(R.string.locked_status))
    }
    for (volume in group.unencryptedVolumes) {
        val title = volume.label.ifBlank { volume.mountPath }
        val partition = if (volume.partitionIndex > 0) {
            stringResource(R.string.partition_number_format, volume.partitionIndex)
        } else volume.partitionName
        val status = stringResource(if (volume.readOnly) R.string.system_mounted_read_only else R.string.unencrypted_volume_status)
        val summary = listOf(partition, volume.fsType, status).filter { it.isNotBlank() }.joinToString(" · ")
        rows += PartitionRow(volume.id, volume.partitionIndex, title, volume.totalBytes, summary)
    }
    for (part in group.unidentified) {
        rows += PartitionRow(part.node, part.index,
            stringResource(R.string.partition_number_format, part.index), part.bytes,
            stringResource(if (part.previouslyBitLocker) R.string.partition_system_bitlocker else R.string.partition_unidentified))
    }
    // A locked partition changes lists during unlock but keeps its place and selection.
    return rows.sortedWith(compareBy<PartitionRow> { if (it.index > 0) it.index else Int.MAX_VALUE }.thenBy { it.id })
}

@Composable
private fun PartitionChoice(row: PartitionRow, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val titleColor = if (selected) colors.onPrimaryContainer else colors.onSurface
    val bodyColor = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) colors.primaryContainer else colors.surface)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(row.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                color = titleColor, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (row.size > 0) {
                Text(DeviceIdentity.formatSize(row.size), style = MaterialTheme.typography.labelMedium, color = bodyColor)
            }
        }
        Text(row.summary, style = MaterialTheme.typography.bodySmall, color = bodyColor)
        if (row.dirty) {
            Text(stringResource(R.string.dirty_volume_warning_chip), style = MaterialTheme.typography.labelMedium,
                color = colors.error)
        }
        if (row.services.isNotBlank()) {
            Text(row.services, style = MaterialTheme.typography.labelMedium, color = titleColor)
        }
    }
}
