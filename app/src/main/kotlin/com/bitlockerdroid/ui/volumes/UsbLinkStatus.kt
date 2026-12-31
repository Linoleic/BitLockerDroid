package com.bitlockerdroid.ui.volumes

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import com.bitlockerdroid.R
import com.bitlockerdroid.util.DeviceIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun rate(mbps: Int) =
    if (mbps % 1000 == 0) "${mbps / 1000} Gbps" else "$mbps Mbps"

@Composable
internal fun UsbLinkStatus(path: String, showCapability: Boolean = false) {
    val version by DeviceIdentity.usbLinkVersion.collectAsState()
    key(path, version) {
        val snapshot by produceState(DeviceIdentity.cachedUsbLink(path)) {
            value = withContext(Dispatchers.IO) { DeviceIdentity.detectUsbLink(path) }
        }
        snapshot?.let { UsbLinkText(it, showCapability) }
    }
}

@Composable
private fun UsbLinkText(link: com.bitlockerdroid.usb.UsbLink, showCapability: Boolean) {
    val current = link.speed ?: return
    val label = when (current) {
        480 -> "USB 2.0"
        5000 -> "USB 3.0"
        10000, 20000 -> "USB 3.2"
        else -> "USB"
    }
    val actual = if (link.estimated) stringResource(R.string.usb_speed_estimated, rate(current)) else rate(current)
    val maximum = link.maximum
    val expected = link.effectiveMaximum
    val description = listOfNotNull(label, actual, link.transport,
        if (showCapability && maximum != null && link.limited != true)
            stringResource(R.string.usb_speed_max, rate(maximum)) else null
    ).joinToString(" · ")
    val canExpand = !showCapability && LocalConfiguration.current.screenWidthDp < 600 &&
        link.hostCapped && link.limited != true
    var expanded by remember(link) { mutableStateOf(false) }
    if (canExpand) {
        val action = stringResource(if (expanded) R.string.collapse else R.string.expand)
        val limit = stringResource(R.string.usb_host_limit_short)
        Text(
            "$description · $limit " + if (expanded) "▴" else "▾",
            modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = action) {
                expanded = !expanded
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary
        )
    } else {
        Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (link.limited == true && expected != null) {
        Text(stringResource(R.string.usb_speed_limited, rate(expected)),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    } else if (link.hostCapped && link.hostMaximum != null && maximum != null && (!canExpand || expanded)) {
        Text(stringResource(R.string.usb_speed_host_limited, rate(link.hostMaximum), rate(maximum)),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
