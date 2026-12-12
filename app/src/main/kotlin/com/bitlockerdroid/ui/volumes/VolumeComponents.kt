package com.bitlockerdroid.ui.volumes

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.bitlockerdroid.R
import com.bitlockerdroid.ui.theme.WarningAmber

@Composable
fun SectionHeader(title: String, count: Int, isWarning: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (isWarning) WarningAmber else MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = if (isWarning) WarningAmber else MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier
                .background(
                    if (isWarning) WarningAmber.copy(alpha = 0.15f) else MaterialTheme.colorScheme.primaryContainer,
                    RoundedCornerShape(12.dp)
                )
                .padding(horizontal = 8.dp, vertical = 2.dp)
        )
    }
}

@Composable
fun MetaChip(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium,
        color = color,
        modifier = Modifier
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
    )
}

@Composable
fun VolumeCapacityBar(
    progress: Float,
    color: Color,
    trackColor: Color = MaterialTheme.colorScheme.surfaceVariant,
    modifier: Modifier = Modifier
) {
    val clampedProgress = progress.coerceIn(0f, 1f)
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(6.dp)
    ) {
        val cornerRadius = CornerRadius(size.height / 2f, size.height / 2f)
        drawRoundRect(
            color = trackColor,
            size = size,
            cornerRadius = cornerRadius
        )
        if (clampedProgress > 0f) {
            drawRoundRect(
                color = color,
                size = Size(size.width * clampedProgress, size.height),
                cornerRadius = cornerRadius
            )
        }
    }
}

@Composable
fun EmptyStateView(
    incomplete: Boolean,
    isRefreshing: Boolean,
    onRefreshClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                modifier = Modifier.size(80.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(40.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = stringResource(if (incomplete) R.string.scan_read_failed else R.string.no_unlocked_volumes_empty),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = stringResource(if (incomplete) R.string.scan_read_failed_hint else R.string.no_volumes),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(24.dp))

            Button(
                onClick = onRefreshClick,
                enabled = !isRefreshing,
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp)
            ) {
                if (isRefreshing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = stringResource(R.string.scanning_and_refreshing))
                } else {
                    Icon(imageVector = Icons.Default.Refresh, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = stringResource(R.string.scan_and_refresh))
                }
            }
        }
    }
}

/** Pre-cached painters bundle to avoid looking up VectorDrawables during list scrolling */
@androidx.compose.runtime.Immutable
data class VolumeCardPainters(
    val copy: androidx.compose.ui.graphics.painter.Painter,
    val eject: androidx.compose.ui.graphics.painter.Painter,
    val lanShare: androidx.compose.ui.graphics.painter.Painter,
    val repair: androidx.compose.ui.graphics.painter.Painter,
    val shieldCheck: androidx.compose.ui.graphics.painter.Painter,
    val fingerprint: androidx.compose.ui.graphics.painter.Painter
)

@Composable
fun rememberVolumeCardPainters(): VolumeCardPainters {
    val copy = androidx.compose.ui.res.painterResource(id = R.drawable.ic_content_copy)
    val eject = androidx.compose.ui.res.painterResource(id = R.drawable.ic_eject)
    val lanShare = androidx.compose.ui.res.painterResource(id = R.drawable.ic_lan_share)
    val repair = androidx.compose.ui.res.painterResource(id = R.drawable.ic_repair)
    val shieldCheck = androidx.compose.ui.res.painterResource(id = R.drawable.ic_shield_check)
    val fingerprint = androidx.compose.ui.res.painterResource(id = R.drawable.ic_fingerprint)
    return androidx.compose.runtime.remember {
        VolumeCardPainters(
            copy = copy,
            eject = eject,
            lanShare = lanShare,
            repair = repair,
            shieldCheck = shieldCheck,
            fingerprint = fingerprint
        )
    }
}

/**
 * Lightweight, zero-Surface button component.
 * Avoids GraphicsLayerOwnerLayer and offscreen clipping overhead during scroll.
 */
@Composable
fun AppButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerColor: Color = MaterialTheme.colorScheme.primary,
    contentColor: Color = MaterialTheme.colorScheme.onPrimary,
    borderColor: Color? = null,
    shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(12.dp),
    contentPadding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
    content: @Composable RowScope.() -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val clickModifier = if (enabled) {
        Modifier.clickable(
            interactionSource = interactionSource,
            indication = ripple(),
            onClick = onClick,
            role = Role.Button
        )
    } else Modifier

    val borderModifier = if (borderColor != null) {
        Modifier.border(1.dp, borderColor, shape)
    } else Modifier

    val bg = if (enabled) containerColor else containerColor.copy(alpha = 0.38f)
    val fg = if (enabled) contentColor else contentColor.copy(alpha = 0.38f)

    Box(
        modifier = modifier
            .background(bg, shape)
            .then(borderModifier)
            .then(clickModifier)
            .padding(contentPadding),
        contentAlignment = Alignment.Center
    ) {
        androidx.compose.runtime.CompositionLocalProvider(LocalContentColor provides fg) {
            ProvideTextStyle(
                value = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                    content = content
                )
            }
        }
    }
}

@Composable
fun AppIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String? = null,
    content: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val clickModifier = if (enabled) {
        Modifier.clickable(
            interactionSource = interactionSource,
            indication = ripple(bounded = false, radius = 18.dp),
            onClick = onClick,
            role = Role.Button
        )
    } else Modifier

    Box(
        modifier = modifier.then(clickModifier),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

