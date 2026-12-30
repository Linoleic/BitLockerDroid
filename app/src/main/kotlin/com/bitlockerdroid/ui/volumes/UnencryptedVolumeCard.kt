package com.bitlockerdroid.ui.volumes

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bitlockerdroid.R
import com.bitlockerdroid.disaster.FveMetadataContainer
import com.bitlockerdroid.service.UnencryptedVolume
import com.bitlockerdroid.ui.theme.SuccessGreen

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UnencryptedVolumeCard(
    volume: UnencryptedVolume,
    onOpen: () -> Unit,
    isCompact: Boolean = false,
    modifier: Modifier = Modifier
) {
    val outlineColor = MaterialTheme.colorScheme.outlineVariant

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
            .border(1.dp, outlineColor.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
    ) {
        Column(modifier = Modifier.padding(if (isCompact) 12.dp else 18.dp)) {
            // Header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .size(if (isCompact) 32.dp else 44.dp)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f), RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = volume.label.ifBlank { stringResource(R.string.unencrypted_volumes_header) },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    val partPrefix = when {
                        volume.partitionIndex > 0 && volume.partitionName.isNotBlank() ->
                            stringResource(R.string.partition_number_with_node, volume.partitionIndex, volume.partitionName) + " · "
                        volume.partitionIndex > 0 ->
                            stringResource(R.string.partition_number_format, volume.partitionIndex) + " · "
                        else -> ""
                    }
                    Text(
                        text = "$partPrefix${volume.mountPath}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (isCompact) 2 else 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Text(
                    text = stringResource(if (volume.readOnly) R.string.system_mounted_read_only else R.string.unencrypted_volume_status),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = SuccessGreen,
                    modifier = Modifier
                        .background(SuccessGreen.copy(alpha = 0.12f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Chips
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                MetaChip(text = volume.fsType.ifBlank { stringResource(R.string.mounted_format_unknown) })
                if (volume.totalBytes > 0) {
                    MetaChip(text = FveMetadataContainer.formatBytes(volume.totalBytes))
                }
                if (!volume.uuid.isNullOrBlank()) {
                    MetaChip(text = "UUID: ${volume.uuid}")
                }
            }

            // Capacity indicator if totalBytes > 0
            if (volume.totalBytes > 0) {
                Spacer(modifier = Modifier.height(12.dp))
                val usedBytes = (volume.totalBytes - volume.freeBytes).coerceAtLeast(0L)
                val progress = (usedBytes.toFloat() / volume.totalBytes.toFloat()).coerceIn(0f, 1f)

                VolumeCapacityBar(
                    progress = progress,
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )

                Spacer(modifier = Modifier.height(6.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(
                            R.string.storage_available,
                            FveMetadataContainer.formatBytes(volume.freeBytes),
                            FveMetadataContainer.formatBytes(volume.totalBytes)
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Hint
            Text(
                text = stringResource(R.string.unencrypted_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(14.dp))

            // Actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                AppButton(
                    onClick = onOpen,
                    modifier = if (isCompact) Modifier.fillMaxWidth() else Modifier,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp)
                ) {
                    Text(text = stringResource(R.string.open_in_file_manager))
                }
            }
        }
    }
}
