package com.bitlockerdroid.ui.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import android.widget.Toast
import com.bitlockerdroid.BuildConfig
import com.bitlockerdroid.R
import com.bitlockerdroid.service.AdbCommandAccess
import com.bitlockerdroid.service.AdbCommandAccess.Capability
import com.bitlockerdroid.service.BitLockerCoreService
import com.bitlockerdroid.service.UnlockManager
import com.bitlockerdroid.ui.dialogs.SingleChoiceDialog
import com.bitlockerdroid.ui.theme.SuccessGreen
import com.bitlockerdroid.ui.theme.ThemeMode
import com.bitlockerdroid.util.BiometricAuthHelper
import com.bitlockerdroid.util.PreferenceHelper
import com.bitlockerdroid.util.findFragmentActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Content for Tab 1: Comprehensive standardized settings */
@Composable
fun SettingsTabContent(
    rememberedCredentials: List<PreferenceHelper.SavedCredential>,
    themeMode: ThemeMode,
    currentLanguage: String,
    onOpenCredentialsManager: () -> Unit,
    onOpenSystemDiagnostics: () -> Unit = {},
    onThemeModeChange: (ThemeMode) -> Unit,
    onLanguageChange: (String) -> Unit
) {
    @OptIn(ExperimentalFoundationApi::class)
    CompositionLocalProvider(
        LocalOverscrollConfiguration provides null
    ) {
        val scrollState = rememberScrollState()
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .widthIn(max = 720.dp)
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                // Group 1: Device Credentials & Biometric Protection
                SettingsGroup(title = stringResource(R.string.settings_header_unlock)) {
                    val context = LocalContext.current
                    val totalCount = rememberedCredentials.size
                    val autoUnlockCount = remember(rememberedCredentials) {
                        rememberedCredentials.count { it.autoUnlock }
                    }
                    val subtitleText = when {
                        totalCount == 0 -> stringResource(R.string.settings_creds_desc_none)
                        autoUnlockCount == 0 -> stringResource(R.string.settings_creds_desc_no_auto, totalCount)
                        autoUnlockCount == totalCount -> stringResource(R.string.settings_creds_desc_all_auto, totalCount)
                        else -> stringResource(R.string.settings_creds_desc_partial_auto, totalCount, autoUnlockCount)
                    }
                SettingsClickableItem(
                    title = stringResource(R.string.settings_creds_item_title),
                    description = subtitleText,
                    badgeText = if (totalCount > 0) stringResource(R.string.settings_creds_badge_devices, totalCount) else stringResource(R.string.settings_creds_badge_empty),
                    badgeColor = if (totalCount > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    onClick = onOpenCredentialsManager
                )

                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                )

                var biometricVaultEnabled by remember {
                    mutableStateOf(PreferenceHelper.isBiometricVaultEnabled(context))
                }
                SettingsSwitchItem(
                    title = stringResource(R.string.biometric_protection_switch),
                    description = stringResource(R.string.biometric_protection_switch_desc),
                    checked = biometricVaultEnabled,
                    onCheckedChange = { targetChecked ->
                        val activity = context.findFragmentActivity()
                        if (activity != null && BiometricAuthHelper.canAuthenticate(activity)) {
                            BiometricAuthHelper.authenticate(
                                activity = activity,
                                title = context.getString(R.string.auth_title),
                                subtitle = context.getString(R.string.biometric_auth_for_vault_toggle),
                                onSuccess = {
                                    biometricVaultEnabled = targetChecked
                                    PreferenceHelper.setBiometricVaultEnabled(context, targetChecked)
                                    Toast.makeText(
                                        context,
                                        R.string.biometric_vault_settings_changed,
                                        Toast.LENGTH_SHORT
                                    ).show()
                                },
                                onError = { err ->
                                    Toast.makeText(context, err, Toast.LENGTH_SHORT).show()
                                }
                            )
                        } else {
                            Toast.makeText(
                                context,
                                R.string.biometric_not_supported,
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                )
            }

            // Group 2: General & Mount Protection
            SettingsGroup(title = stringResource(R.string.settings_header_mount)) {
                val context = LocalContext.current
                var silentAutoMount by remember { mutableStateOf(PreferenceHelper.otgSilentAutoMount) }
                SettingsSwitchItem(
                    title = stringResource(R.string.settings_otg_silent_automount),
                    description = stringResource(R.string.settings_otg_silent_automount_desc),
                    checked = silentAutoMount,
                    onCheckedChange = {
                        silentAutoMount = it
                        PreferenceHelper.otgSilentAutoMount = it
                    }
                )
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                )
                var feedbackVibration by remember { mutableStateOf(PreferenceHelper.otgFeedbackVibration) }
                SettingsSwitchItem(
                    title = stringResource(R.string.settings_otg_feedback_vibration),
                    description = stringResource(R.string.settings_otg_feedback_vibration_desc),
                    checked = feedbackVibration,
                    onCheckedChange = {
                        feedbackVibration = it
                        PreferenceHelper.otgFeedbackVibration = it
                    }
                )
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                )
                var hideSvi by remember { mutableStateOf(PreferenceHelper.hideSviFolder) }
                SettingsSwitchItem(
                    title = stringResource(R.string.settings_hide_svi),
                    description = stringResource(R.string.settings_hide_svi_desc),
                    checked = hideSvi,
                    onCheckedChange = {
                        hideSvi = it
                        PreferenceHelper.hideSviFolder = it
                        UnlockManager.activeSessions.forEach { s ->
                            s.invalidateCache()
                        }
                        com.bitlockerdroid.provider.BitLockerDocumentsProvider.notifyRootsChanged(context)
                    }
                )
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                )
                var notificationsEnabled by remember { mutableStateOf(PreferenceHelper.notificationsEnabled) }
                SettingsSwitchItem(
                    title = stringResource(R.string.settings_show_notification),
                    description = stringResource(R.string.settings_show_notification_desc),
                    checked = notificationsEnabled,
                    onCheckedChange = {
                        notificationsEnabled = it
                        PreferenceHelper.notificationsEnabled = it
                        BitLockerCoreService.updateForegroundState(context)
                    }
                )
            }

            // Group 3: Personalization (Theme & Language)
            SettingsGroup(title = stringResource(R.string.settings_header_appearance)) {
                val context = LocalContext.current
                val widthDp = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
                var compactCards by remember(context, widthDp) {
                    mutableStateOf(PreferenceHelper.compactVolumeCards(context, widthDp))
                }
                SettingsSwitchItem(
                    title = stringResource(R.string.compact_volume_cards),
                    description = stringResource(R.string.compact_volume_cards_desc),
                    checked = compactCards,
                    onCheckedChange = {
                        compactCards = it
                        PreferenceHelper.setCompactVolumeCards(context, it)
                    }
                )
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                )
                var showThemeDialog by remember { mutableStateOf(false) }
                var showLanguageDialog by remember { mutableStateOf(false) }

                val themeBadge = when (themeMode) {
                    ThemeMode.SYSTEM -> stringResource(R.string.settings_theme_system)
                    ThemeMode.LIGHT -> stringResource(R.string.settings_theme_light)
                    ThemeMode.DARK -> stringResource(R.string.settings_theme_dark)
                }
                SettingsClickableItem(
                    title = stringResource(R.string.settings_theme),
                    description = stringResource(R.string.settings_theme_desc),
                    badgeText = themeBadge,
                    badgeColor = MaterialTheme.colorScheme.primary,
                    onClick = { showThemeDialog = true }
                )

                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                )

                val langBadge = when (currentLanguage) {
                    PreferenceHelper.LANG_ZH -> stringResource(R.string.settings_lang_zh)
                    PreferenceHelper.LANG_EN -> stringResource(R.string.settings_lang_en)
                    else -> stringResource(R.string.settings_lang_system)
                }
                SettingsClickableItem(
                    title = stringResource(R.string.settings_language),
                    description = stringResource(R.string.settings_language_desc),
                    badgeText = langBadge,
                    badgeColor = MaterialTheme.colorScheme.primary,
                    onClick = { showLanguageDialog = true }
                )

                if (showThemeDialog) {
                    SingleChoiceDialog(
                        title = stringResource(R.string.settings_theme),
                        options = listOf(
                            ThemeMode.SYSTEM to stringResource(R.string.settings_theme_system),
                            ThemeMode.LIGHT to stringResource(R.string.settings_theme_light),
                            ThemeMode.DARK to stringResource(R.string.settings_theme_dark)
                        ),
                        selected = themeMode,
                        onSelect = onThemeModeChange,
                        onDismiss = { showThemeDialog = false }
                    )
                }

                if (showLanguageDialog) {
                    SingleChoiceDialog(
                        title = stringResource(R.string.settings_language),
                        options = listOf(
                            PreferenceHelper.LANG_SYSTEM to stringResource(R.string.settings_lang_system),
                            PreferenceHelper.LANG_ZH to stringResource(R.string.settings_lang_zh),
                            PreferenceHelper.LANG_EN to stringResource(R.string.settings_lang_en)
                        ),
                        selected = currentLanguage,
                        onSelect = onLanguageChange,
                        onDismiss = { showLanguageDialog = false }
                    )
                }
            }

            // Group 4: Advanced Options
            SettingsGroup(title = stringResource(R.string.settings_header_advanced)) {
                // 系统环境与诊断
                val selinuxStatus = remember { com.bitlockerdroid.util.RootAccess.getSelinuxStatus() }

                SettingsClickableItem(
                    title = stringResource(R.string.settings_header_diag),
                    description = stringResource(R.string.settings_diag_desc),
                    badgeText = selinuxStatus,
                    badgeColor = if (selinuxStatus == "Enforcing") SuccessGreen else MaterialTheme.colorScheme.tertiary,
                    onClick = onOpenSystemDiagnostics
                )

                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                )
                AdbCommandAccessSettings()
            }

            // Group 5: About Footer
            SettingsGroup(title = stringResource(R.string.about_title)) {
                AboutSettingsCard()
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
}

private val adbPermissionGroups = listOf(
    R.string.adb_access_volumes to listOf(
        Capability.UNLOCK to R.string.adb_access_unlock,
        Capability.CLOSE to R.string.adb_access_close,
        Capability.EJECT to R.string.adb_access_eject,
        Capability.UNLOCK_WITH_CREDENTIAL to R.string.adb_access_unlock_with_credential
    ),
    R.string.adb_access_files to listOf(
        Capability.FILE_WRITE to R.string.adb_access_file_write,
        Capability.WRITE_BENCHMARK to R.string.adb_access_write_benchmark
    ),
    R.string.adb_access_app to listOf(
        Capability.CONFIGURE_APP to R.string.adb_access_configure_app,
        Capability.EXPORT_LOG to R.string.adb_access_export_log
    )
)

@Composable
private fun AdbCommandAccessSettings() {
    val authorization by AdbCommandAccess.authorization.collectAsState()
    // An editor belongs to the exact grant it was opened for.
    var showSetup by remember(authorization?.id) { mutableStateOf(false) }
    SettingsClickableItem(
        title = stringResource(R.string.adb_access_title),
        description = if (authorization == null) stringResource(R.string.adb_access_disabled_desc)
            else stringResource(R.string.adb_access_enabled_desc, authorization?.deviceLabel.orEmpty()),
        badgeText = stringResource(if (authorization == null) R.string.adb_access_disabled else R.string.adb_access_enabled),
        badgeColor = if (authorization == null) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary,
        onClick = { showSetup = true }
    )
    if (showSetup) {
        AdbAccessDialog(authorization, onDismiss = { showSetup = false })
    }
}

@Composable
private fun AdbAccessDialog(authorization: AdbCommandAccess.Authorization?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val targets by produceState<List<AdbCommandAccess.DeviceTarget>?>(null) {
        value = try {
            withContext(Dispatchers.IO) {
                AdbCommandAccess.current(context)
                AdbCommandAccess.targets(context)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Toast.makeText(context, R.string.adb_access_enable_failed, Toast.LENGTH_LONG).show()
            emptyList()
        }
    }
    val devices = targets.orEmpty()
    var selectedId by remember(targets) {
        mutableStateOf(authorization?.deviceId ?: devices.firstOrNull()?.id)
    }
    val selected = devices.singleOrNull { it.id == selectedId }
    // Never carry an unsaved set of additional permissions over to another disk.
    var permissions by remember(selectedId) {
        mutableStateOf(authorization?.takeIf { it.deviceId == selectedId }?.capabilities.orEmpty())
    }
    var saving by remember { mutableStateOf(false) }
    val changed = authorization == null || selectedId != authorization.deviceId ||
        permissions != authorization.capabilities

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.adb_access_title), modifier = Modifier.weight(1f))
                if (authorization != null) {
                    IconButton(onClick = onDismiss, enabled = !saving) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.close))
                    }
                }
            }
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (targets == null || saving) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (targets != null && devices.isEmpty()) {
                    Text(stringResource(R.string.adb_access_no_devices))
                } else if (devices.isNotEmpty()) {
                    if (!BuildConfig.DEBUG) {
                        Text(
                            stringResource(R.string.adb_access_warning),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    AdbSectionTitle(stringResource(R.string.adb_access_choose_device))
                    Column(modifier = Modifier.selectableGroup()) {
                        devices.forEach { device ->
                            val checked = selectedId == device.id
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .selectable(checked, enabled = !saving, role = Role.RadioButton) {
                                        selectedId = device.id
                                    }
                                    .heightIn(min = 48.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(selected = checked, onClick = null, enabled = !saving)
                                Column(modifier = Modifier.padding(start = 12.dp)) {
                                    Text(device.label, fontWeight = FontWeight.Medium)
                                    if (devices.size > 1 && device.label != device.id) {
                                        Text(device.id, style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                    Text(stringResource(R.string.adb_access_permissions), style = MaterialTheme.typography.bodySmall)
                    if (selected != null) {
                        adbPermissionGroups.forEach { (title, items) ->
                            AdbSectionTitle(stringResource(title))
                            items.forEach { (capability, label) ->
                                val checked = capability in permissions
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .toggleable(checked, enabled = !saving, role = Role.Checkbox) { allow ->
                                            permissions = if (allow) permissions + capability else permissions - capability
                                        }
                                        .heightIn(min = 48.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Checkbox(checked = checked, onCheckedChange = null, enabled = !saving)
                                    Text(stringResource(label), modifier = Modifier.padding(start = 12.dp))
                                }
                            }
                        }
                    }
                    Text(
                        stringResource(R.string.adb_access_duration),
                        modifier = Modifier.padding(top = 8.dp),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = selected != null && changed && !saving,
                onClick = {
                    val target = selected ?: return@TextButton
                    val requested = permissions
                    saving = true
                    scope.launch {
                        val saved = try {
                            withContext(Dispatchers.IO) {
                                AdbCommandAccess.enable(context, target, requested, authorization?.id)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            false
                        }
                        if (!saved) {
                            Toast.makeText(context, R.string.adb_access_enable_failed, Toast.LENGTH_LONG).show()
                        }
                        onDismiss()
                    }
                }
            ) {
                Text(stringResource(if (authorization == null) R.string.adb_access_enable else R.string.adb_access_save))
            }
        },
        dismissButton = {
            if (authorization == null) {
                TextButton(onClick = onDismiss, enabled = !saving) { Text(stringResource(R.string.cancel)) }
            } else {
                TextButton(
                    enabled = !saving,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        AdbCommandAccess.disableIfCurrent(authorization.id)
                        onDismiss()
                    }
                ) { Text(stringResource(R.string.adb_access_revoke)) }
            }
        }
    )
}

@Composable
private fun AdbSectionTitle(title: String) {
    Text(
        title,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.titleSmall
    )
}
