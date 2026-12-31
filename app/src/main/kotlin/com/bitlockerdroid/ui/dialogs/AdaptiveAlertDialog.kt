package com.bitlockerdroid.ui.dialogs

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun useShortDialog(): Boolean {
    val height = LocalConfiguration.current.screenHeightDp
    val scale = LocalDensity.current.fontScale
    return height < 400 || (height < 480 && scale >= 1.3f)
}

/** Keep actions reachable while the title and long reports share one scroll area on short screens. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AdaptiveAlertDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    properties: DialogProperties = DialogProperties(),
    bodyLimit: Dp = Dp.Unspecified
) {
    val scroll = rememberScrollState()
    if (!useShortDialog()) {
        AlertDialog(
            onDismissRequest = onDismissRequest,
            title = title,
            icon = icon,
            modifier = modifier,
            properties = properties,
            text = {
                Box(Modifier.fillMaxWidth().heightIn(max = bodyLimit).verticalScroll(scroll)) { text() }
            },
            confirmButton = confirmButton,
            dismissButton = dismissButton
        )
        return
    }
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(0.96f).fillMaxHeight(0.96f),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                Column(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    ProvideTextStyle(MaterialTheme.typography.titleMedium) { title() }
                    ProvideTextStyle(MaterialTheme.typography.bodyMedium) { text() }
                }
                HorizontalDivider()
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End)
                ) {
                    dismissButton?.invoke()
                    confirmButton()
                }
            }
        }
    }
}
