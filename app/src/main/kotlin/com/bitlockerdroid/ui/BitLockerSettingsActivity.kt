package com.bitlockerdroid.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.bitlockerdroid.R
import com.bitlockerdroid.provider.BitLockerDocumentsProvider
import com.bitlockerdroid.service.BitLockerDetector
import com.bitlockerdroid.service.AdbCommandAccess
import com.bitlockerdroid.service.DetectedVolume
import com.bitlockerdroid.service.SavedCredentialAccess
import com.bitlockerdroid.service.EjectStatus
import com.bitlockerdroid.service.UnencryptedVolume
import com.bitlockerdroid.service.UnlockManager
import com.bitlockerdroid.service.UsbTakeover
import com.bitlockerdroid.service.UnlockedVolume
import com.bitlockerdroid.service.VirtualStorageMountManager
import com.bitlockerdroid.ui.dialogs.ConnectionAuthorizationDialog
import com.bitlockerdroid.ui.dialogs.SystemDiagnosticsDialog
import com.bitlockerdroid.ui.dialogs.SwitchModeConfirmDialog
import com.bitlockerdroid.ui.dialogs.CredentialsManagerDialog
import com.bitlockerdroid.ui.dialogs.LogViewerDialog
import com.bitlockerdroid.ui.dialogs.ShowPasswordDialog
import com.bitlockerdroid.ui.settings.SettingsTabContent
import com.bitlockerdroid.ui.theme.BitLockerTheme
import com.bitlockerdroid.ui.theme.ThemeMode
import com.bitlockerdroid.ui.volumes.VolumesTabContent
import com.bitlockerdroid.util.LogFile
import com.bitlockerdroid.util.LogExportReport
import com.bitlockerdroid.util.LogExportRedactor
import com.bitlockerdroid.util.DeviceIdentity
import com.bitlockerdroid.util.PreferenceHelper
import com.bitlockerdroid.util.RootAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Modern Jetpack Compose Material 3 Management and Settings Center.
 * Features:
 * - Unified Drive Management & Scanning (merged Refresh & Scan).
 * - Comprehensive Standardized Settings Tab (auto-unlock, credentials, read-only mode, system diagnostics).
 * - Live reactivity to device plug/unplug events.
 */
class BitLockerSettingsActivity : FragmentActivity() {

    private var unlockedVolumesState = mutableStateOf<List<UnlockedVolume>>(emptyList())
    private var detectedVolumesState = mutableStateOf<List<DetectedVolume>>(emptyList())
    private var unencryptedVolumesState = mutableStateOf<List<UnencryptedVolume>>(emptyList())
    private var isRefreshingState = mutableStateOf(false)
    private var ejectingPathsState = mutableStateOf<Set<String>>(emptySet())
    private var showLogDialogState = mutableStateOf(false)
    private var logContentState = mutableStateOf("")
    private var isExportingLogState = mutableStateOf(false)
    private var isLogPickerOpen = false
    private val logExportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        isLogPickerOpen = false
        if (uri == null) {
            isExportingLogState.value = false
        } else {
            exportLogTo(uri)
        }
    }
    private var rememberedCredentialsState = mutableStateOf<List<PreferenceHelper.SavedCredential>>(emptyList())
    private var vaultProtectedState = mutableStateOf(false)

    private var mountReadOnlyState = mutableStateOf(false)
    private var useRootAccessState = mutableStateOf(true)
    private var virtualMountState = mutableStateOf(false)
    private var rootSolutionState = mutableStateOf(RootAccess.RootSolutionInfo(hasRoot = false, isDeviceRooted = false, solutionName = "", version = null, summary = ""))
    private var showSystemDiagnosticsDialogState = mutableStateOf(false)
    private var pendingRootSwitchTargetState = mutableStateOf<Boolean?>(null)
    private var isSwitchingModeProcessingState = mutableStateOf(false)

    private var lastScanTimestamp = 0L
    private var themeModeState = mutableStateOf(com.bitlockerdroid.ui.theme.ThemeMode.fromString(PreferenceHelper.themeMode))
    private var currentLanguageState = mutableStateOf(PreferenceHelper.appLanguage)

    // Stable action references to prevent recomposition leaks
    private val onThemeModeChangeAction: (ThemeMode) -> Unit = { newMode ->
        themeModeState.value = newMode
        PreferenceHelper.themeMode = newMode.name.lowercase()
    }
    private val onLanguageChangeAction: (String) -> Unit = { newLang ->
        currentLanguageState.value = newLang
        com.bitlockerdroid.util.LocaleHelper.applyLanguage(newLang)
        recreate()
    }
    private val onToggleAutoUnlockAction: (String, Boolean) -> Unit = { id, enabled ->
        PreferenceHelper.setAutoUnlockEnabled(this, id, enabled)
        refreshRememberedCredentials()
    }
    private val onMountReadOnlyChangeAction: (Boolean) -> Unit = { _ ->
        refreshData()
        BitLockerDocumentsProvider.notifyRootsChanged(this)
    }
    private val onUseRootAccessChangeAction: (Boolean) -> Unit = { target ->
        if (target != useRootAccessState.value) {
            pendingRootSwitchTargetState.value = target
        }
    }
    private val onConfirmSwitchModeAction: () -> Unit = {
        val target = pendingRootSwitchTargetState.value
        if (target != null) {
            isSwitchingModeProcessingState.value = true
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    UnlockManager.prepareForModeSwitch(target).getOrThrow()
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        isSwitchingModeProcessingState.value = false
                        Toast.makeText(this@BitLockerSettingsActivity,
                            getString(R.string.switch_mode_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }
                PreferenceHelper.useRootAccess = target
                RootAccess.invalidateCache()
                withContext(Dispatchers.Main) {
                    com.bitlockerdroid.util.AppRestarter.restartApp(this@BitLockerSettingsActivity)
                }
            }
        }
    }
    private val onDismissSwitchModeAction: () -> Unit = {
        if (!isSwitchingModeProcessingState.value) {
            pendingRootSwitchTargetState.value = null
        }
    }
    private val onOpenSystemDiagnosticsAction: () -> Unit = { showSystemDiagnosticsDialogState.value = true }
    private val onCloseSystemDiagnosticsAction: () -> Unit = { showSystemDiagnosticsDialogState.value = false }
    private val onRefreshAndScanAction: () -> Unit = { refreshAndScan(showToast = true) }
    private val onOpenLogAction: () -> Unit = { openLogViewer() }
    private val onCloseLogAction: () -> Unit = { showLogDialogState.value = false }
    private val onClearLogAction: () -> Unit = { clearLogFile() }
    private val onExportLogAction: () -> Unit = { chooseLogExportDestination() }
    private val onDeleteCredentialAction: (String) -> Unit = { id ->
        PreferenceHelper.clearRememberedPassword(this, id)
        refreshRememberedCredentials()
        Toast.makeText(this, R.string.credential_cleared_toast, Toast.LENGTH_SHORT).show()
    }
    private val onClearAllCredentialsAction: () -> Unit = {
        PreferenceHelper.clearAllRememberedPasswords(this)
        refreshRememberedCredentials()
        Toast.makeText(this, R.string.settings_credentials_cleared, Toast.LENGTH_SHORT).show()
    }
    private val onOpenVolumeAction: (String) -> Unit = { path -> openVolumeInFiles(path) }
    private val onOpenUnencryptedAction: (UnencryptedVolume) -> Unit = { vol -> openUnencryptedVolumeInFiles(vol) }
    private val onCloseVolumeAction: (String) -> Unit = { path -> closeVolume(path) }
    private val onUnlockDetectedAction: (String) -> Unit = { path -> promptUnlock(path) }
    private val onBiometricUnlockDetectedAction: (String) -> Unit = { path -> biometricUnlock(path) }
    private val onEjectVolumesAction: (String, List<String>) -> Unit = { device, paths -> ejectVolumes(device, paths) }
    private val onCloseVolumesAction: (String, List<String>) -> Unit = { path, volumePaths ->
        lifecycleScope.launch {
            val result = closeDeviceVolumesTracked(path, volumePaths)
            withContext(Dispatchers.Main) {
                if (result.isSuccess) {
                    val closed = result.getOrNull() ?: 0
                    Toast.makeText(
                        this@BitLockerSettingsActivity,
                        if (closed == 0) getString(R.string.volume_close_none) else getString(R.string.volume_close_success, closed),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this@BitLockerSettingsActivity,
                        getString(R.string.volume_close_failed, result.exceptionOrNull()?.message ?: ""),
                        Toast.LENGTH_LONG
                    ).show()
                }
                refreshData()
            }
        }
    }
    private val onSmartCloseVolumesAction: suspend (String) -> Result<Int> = { path ->
        val result = closeDeviceVolumesTracked(path, listOf(path))
        withContext(Dispatchers.Main) { refreshData() }
        result
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(com.bitlockerdroid.util.LocaleHelper.wrapContext(newBase))
    }

    private val stateChangeListener = object : UnlockManager.StateChangeListener {
        override fun onUnlockManagerStateChanged() {
            refreshData()
            refreshRememberedCredentials()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isLogPickerOpen = savedInstanceState?.getBoolean("log_export_picker_open") == true
        isExportingLogState.value = isLogPickerOpen
        // Saved passwords are shown here — block screenshots / screen recording in release builds.
        val isDebuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!isDebuggable) {
            window.setFlags(
                android.view.WindowManager.LayoutParams.FLAG_SECURE,
                android.view.WindowManager.LayoutParams.FLAG_SECURE
            )
        }
        UnlockManager.addListener(stateChangeListener)

        // Request notification permission (Android 13+)
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }

        // Ensure Core Service is running
        try {
            startService(Intent(this, com.bitlockerdroid.service.BitLockerCoreService::class.java))
        } catch (_: Exception) {}

        PreferenceHelper.purgeLegacyNodeKeys(this)
        syncPreferences()

        setContent {
            val pendingAdbUnlock by AdbCommandAccess.pendingUnlock.collectAsState()
            val currentTheme by themeModeState
            val currentLang by currentLanguageState
            val unlockedVolumes by unlockedVolumesState
            val detectedVolumes by detectedVolumesState
            val unencryptedVolumes by unencryptedVolumesState
            val isRefreshing by isRefreshingState
            val showLogDialog by showLogDialogState
            val logContent by logContentState
            val isExportingLog by isExportingLogState
            val rememberedCredentials by rememberedCredentialsState
            val vaultProtected by vaultProtectedState
            val ejectingPaths by ejectingPathsState
            val useRootAccess by useRootAccessState
            val rootSolution by rootSolutionState
            val showSystemDiagnosticsDialog by showSystemDiagnosticsDialogState
            val pendingRootSwitchTarget by pendingRootSwitchTargetState
            val isSwitchingModeProcessing by isSwitchingModeProcessingState

            BitLockerTheme(themeMode = currentTheme) {
                MainAppScreen(
                    initialTab = intent?.getIntExtra("tab", 0) ?: 0,
                    unlockedVolumes = unlockedVolumes,
                    detectedVolumes = detectedVolumes,
                    unencryptedVolumes = unencryptedVolumes,
                    isRefreshing = isRefreshing,
                    showLogDialog = showLogDialog,
                    logContent = logContent,
                    isExportingLog = isExportingLog,
                    rememberedCredentials = rememberedCredentials,
                    vaultProtected = vaultProtected,
                    onHomeTabSelected = { vaultProtectedState.value = PreferenceHelper.isBiometricVaultEnabled(this@BitLockerSettingsActivity) },
                    themeMode = currentTheme,
                    currentLanguage = currentLang,
                    useRootAccess = useRootAccess,
                    rootSolution = rootSolution,
                    onRefreshRootEnvironment = { refreshRootSolution(force = true) },
                    showSystemDiagnosticsDialog = showSystemDiagnosticsDialog,
                    onThemeModeChange = onThemeModeChangeAction,
                    onLanguageChange = onLanguageChangeAction,
                    onToggleAutoUnlock = onToggleAutoUnlockAction,
                    onMountReadOnlyChange = onMountReadOnlyChangeAction,
                    pendingRootSwitchTarget = pendingRootSwitchTarget,
                    isSwitchingModeProcessing = isSwitchingModeProcessing,
                    onUseRootAccessChange = onUseRootAccessChangeAction,
                    onOpenSystemDiagnostics = onOpenSystemDiagnosticsAction,
                    onCloseSystemDiagnostics = onCloseSystemDiagnosticsAction,
                    onConfirmSwitchMode = onConfirmSwitchModeAction,
                    onDismissSwitchMode = onDismissSwitchModeAction,
                    onRefreshAndScan = onRefreshAndScanAction,
                    onOpenLog = onOpenLogAction,
                    onCloseLog = onCloseLogAction,
                    onClearLog = onClearLogAction,
                    onExportLog = onExportLogAction,
                    onDeleteCredential = onDeleteCredentialAction,
                    onClearAllCredentials = onClearAllCredentialsAction,
                    onOpenVolume = onOpenVolumeAction,
                    onOpenUnencrypted = onOpenUnencryptedAction,
                    onCloseVolume = onCloseVolumeAction,
                    onUnlockDetected = onUnlockDetectedAction,
                    onBiometricUnlockDetected = onBiometricUnlockDetectedAction,
                    onEjectVolumes = onEjectVolumesAction,
                    onCloseVolumes = onCloseVolumesAction,
                    onSmartCloseVolumes = onSmartCloseVolumesAction,
                    ejectingPaths = ejectingPaths
                )

                pendingAdbUnlock?.let { request ->
                    AlertDialog(
                        onDismissRequest = { AdbCommandAccess.dismissUnlock(request.id) },
                        title = { Text(getString(R.string.adb_unlock_request_title)) },
                        text = { Text(getString(R.string.adb_unlock_request_message, request.label)) },
                        confirmButton = {
                            TextButton(onClick = {
                                lifecycleScope.launch {
                                    val path = withContext(Dispatchers.IO) {
                                        AdbCommandAccess.takeUnlock(this@BitLockerSettingsActivity, request.id)
                                    }
                                    if (path != null) biometricUnlock(path)
                                }
                            }) { Text(getString(R.string.adb_unlock_request_confirm)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { AdbCommandAccess.dismissUnlock(request.id) }) {
                                Text(getString(R.string.adb_unlock_request_dismiss))
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        UnlockManager.removeListener(stateChangeListener)
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Handled smoothly by Compose without Activity recreation or page reload
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            refreshAndScan(showToast = false)
        }
    }

    override fun onResume() {
        super.onResume()
        syncPreferences()
        refreshData()
        val now = System.currentTimeMillis()
        if (now - lastScanTimestamp >= RESUME_SCAN_THROTTLE_MS) {
            lastScanTimestamp = now
            refreshAndScan(showToast = false)
        }
    }

    private fun syncPreferences() {
        vaultProtectedState.value = PreferenceHelper.isBiometricVaultEnabled(this)
        mountReadOnlyState.value = PreferenceHelper.mountReadOnly
        useRootAccessState.value = PreferenceHelper.useRootAccess
        virtualMountState.value = PreferenceHelper.virtualMountEnabled
        refreshRememberedCredentials()
        refreshRootSolution()
    }

    private fun refreshRootSolution(force: Boolean = false) {
        lifecycleScope.launch(Dispatchers.IO) {
            val sol = RootAccess.getRootSolution(force)
            withContext(Dispatchers.Main) {
                rootSolutionState.value = sol
            }
        }
    }

    private fun refreshRememberedCredentials() {
        lifecycleScope.launch(Dispatchers.IO) {
            val creds = PreferenceHelper.getRememberedCredentials(this@BitLockerSettingsActivity)
            withContext(Dispatchers.Main) {
                if (rememberedCredentialsState.value != creds) {
                    rememberedCredentialsState.value = creds
                }
            }
        }
    }

    private var refreshJob: kotlinx.coroutines.Job? = null
    private fun refreshData() {
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (!UnlockManager.isEmpty) {
                    kotlinx.coroutines.delay(60)
                }
                val currentUnlocked = UnlockManager.unlockedVolumes
                val currentDetected = UnlockManager.detectedVolumes
                val currentUnencrypted = UnlockManager.unencryptedVolumes
                withContext(Dispatchers.Main) {
                    if (unlockedVolumesState.value != currentUnlocked) {
                        unlockedVolumesState.value = currentUnlocked
                    }
                    if (detectedVolumesState.value != currentDetected) {
                        detectedVolumesState.value = currentDetected
                    }
                    if (unencryptedVolumesState.value != currentUnencrypted) {
                        unencryptedVolumesState.value = currentUnencrypted
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LogFile.write("app", "refreshData: could not refresh volume snapshot: ${e.message}")
                withContext(Dispatchers.Main) {
                    // Fail closed: do not keep presenting a stale snapshot as
                    // a currently readable unlocked volume.
                    unlockedVolumesState.value = emptyList()
                }
            }
        }
    }

    private var recoveryScan: kotlinx.coroutines.Job? = null

    private fun refreshAndScan(showToast: Boolean, retry: com.bitlockerdroid.service.RootScanRecovery.Ticket? = null) {
        if (isRefreshingState.value) return
        recoveryScan?.cancel()
        recoveryScan = null
        isRefreshingState.value = true
        lastScanTimestamp = System.currentTimeMillis()
        if (showToast) {
            Toast.makeText(this, R.string.scanning_and_refreshing, Toast.LENGTH_SHORT).show()
        }

        lifecycleScope.launch(Dispatchers.IO) {
            var result: BitLockerDetector.ScanResult? = null
            try {
                if (retry == null) {
                    if (showToast) {
                        UnlockManager.clearManualLockSuppression()
                        com.bitlockerdroid.usb.UsbStorageManager.onManualRescan()
                    }
                    com.bitlockerdroid.util.DeviceIdentity.clearCache()
                    com.bitlockerdroid.smart.SmartHealthManager.clearCache()
                    // FUSE daemon may have written to the volume behind our back:
                    // drop every active session's block/FS caches so the refreshed
                    // listing reflects the on-volume truth.
                    UnlockManager.activeSessions.forEach { core ->
                        try { core.invalidateCache() } catch (_: Throwable) {}
                    }
                    // And tell the daemons to rebuild their view in turn (SAF→FUSE).
                    VirtualStorageMountManager.notifyAllDataChanged()
                }
                result = BitLockerDetector.scanForUi(this@BitLockerSettingsActivity, retry)
                // If auto-unlock was triggered for any volume, wait up to 6s so UI immediately shows it
                UnlockManager.awaitPendingUnlocks(6000)
                LogFile.write("app", "refresh & scan result: found=${result.found}")
            } catch (e: Throwable) {
                LogFile.write("app", "refreshAndScan error: ${e.message}")
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    isRefreshingState.value = false
                    refreshData()
                    refreshRememberedCredentials()
                    val unreadable = BitLockerDetector.rootScanIncomplete.value
                    val ticket = result?.retry
                    if (unreadable && ticket != null && UnlockManager.isEmpty) {
                        // Give the kernel time to finish its SCSI error recovery. Never reset the USB bus.
                        recoveryScan = lifecycleScope.launch {
                            kotlinx.coroutines.delay(40_000)
                            recoveryScan = null
                            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                                PreferenceHelper.useRootAccess && BitLockerDetector.rootScanIncomplete.value &&
                                UnlockManager.isEmpty && ejectingPathsState.value.isEmpty()) {
                                refreshAndScan(showToast = false, retry = ticket)
                            }
                        }
                    }
                    if (showToast && !unreadable) {
                        Toast.makeText(
                            this@BitLockerSettingsActivity,
                            getString(R.string.scan_and_refresh_done, result?.found ?: 0),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    private fun promptUnlock(devicePath: String) {
        val detectedVol = UnlockManager.detectedVolumes.firstOrNull { it.devicePath == devicePath }
        if (detectedVol?.guid != null) {
            LogFile.write("app", "manual unlock requested for $devicePath (guid=${detectedVol.guid}, rkId=${detectedVol.recoveryKeyId})")
            UnlockManager.showUnlockDialog(this, devicePath, 0, detectedVol.guid, detectedVol.recoveryKeyId)
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val guid = BitLockerDetector.getVolumeGuid(devicePath)
            val recoveryKeyId = BitLockerDetector.getRecoveryKeyId(devicePath)
            withContext(Dispatchers.Main) {
                LogFile.write("app", "manual unlock requested for $devicePath (guid=$guid, rkId=$recoveryKeyId)")
                UnlockManager.showUnlockDialog(this@BitLockerSettingsActivity, devicePath, 0, guid, recoveryKeyId)
            }
        }
    }

    private fun biometricUnlock(devicePath: String) {
        val detectedVol = UnlockManager.detectedVolumes.firstOrNull { it.devicePath == devicePath }
        if (detectedVol != null) {
            startBiometricUnlock(devicePath, detectedVol.guid, detectedVol.deviceName)
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val guid = BitLockerDetector.getVolumeGuid(devicePath)
            withContext(Dispatchers.Main) {
                startBiometricUnlock(devicePath, guid, null)
            }
        }
    }

    private fun startBiometricUnlock(devicePath: String, guid: String?, deviceName: String?) {
        if (guid.isNullOrBlank()) {
            promptUnlock(devicePath)
            return
        }
        val friendlyName = deviceName?.ifBlank { guid } ?: guid

        val targetPath = devicePath
        val targetGuid = guid
        SavedCredentialAccess.readForUserAction(
            activity = this,
            volumeGuid = targetGuid,
            title = getString(R.string.biometric_unlock_prompt_title),
            subtitle = getString(R.string.biometric_unlock_prompt_subtitle, friendlyName),
            onSuccess = { raw ->
                val stillDetected = UnlockManager.detectedVolumes.any {
                    it.devicePath == targetPath && it.guid.equals(targetGuid, ignoreCase = true)
                }
                if (!stillDetected) return@readForUserAction
                val isRecovery = raw.startsWith(UnlockManager.RECOVERY_PREFIX)
                val cleanKey = if (isRecovery) raw.removePrefix(UnlockManager.RECOVERY_PREFIX) else raw
                Toast.makeText(this, R.string.biometric_unlocking, Toast.LENGTH_SHORT).show()
                lifecycleScope.launch(Dispatchers.IO) {
                    val result = UnlockManager.unlockWithCredential(
                        this@BitLockerSettingsActivity,
                        targetPath,
                        0L,
                        cleanKey,
                        isRecovery,
                        remember = null,
                        expectedGuid = targetGuid
                    )
                    withContext(Dispatchers.Main) {
                        // Successful publication removes the target from detectedVolumes.
                        // Validate the published session instead of suppressing success feedback.
                        val stillTarget = if (result.isSuccess) {
                            UnlockManager.get(targetPath) === result.getOrNull()
                        } else {
                            UnlockManager.detectedVolumes.any {
                                it.devicePath == targetPath && it.guid.equals(targetGuid, ignoreCase = true)
                            }
                        }
                        if (!stillTarget) return@withContext
                        if (result.isSuccess) {
                            Toast.makeText(this@BitLockerSettingsActivity, R.string.unlock_success, Toast.LENGTH_SHORT).show()
                            refreshData()
                        } else {
                            val err = result.exceptionOrNull()?.message ?: getString(R.string.unlock_failed)
                            Toast.makeText(this@BitLockerSettingsActivity, err, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            },
            onError = { err ->
                if (UnlockManager.detectedVolumes.any {
                        it.devicePath == targetPath && it.guid.equals(targetGuid, ignoreCase = true)
                    }) Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun closeVolume(devicePath: String) {
        LogFile.write("app", "close volume requested for $devicePath")
        lifecycleScope.launch {
            val result = closeDeviceVolumesTracked(devicePath, listOf(devicePath), singleVolume = true)
            val message = if (result.isSuccess) getString(R.string.volume_close_success, 1)
                else getString(R.string.volume_close_failed, result.exceptionOrNull()?.message.orEmpty())
            Toast.makeText(this@BitLockerSettingsActivity, message, Toast.LENGTH_LONG).show()
            refreshData()
        }
    }

    private suspend fun closeDeviceVolumesTracked(
        devicePath: String,
        affectedPaths: List<String>,
        singleVolume: Boolean = false
    ): Result<Int> {
        val parentDisk = runCatching { DeviceIdentity.resolveParentDiskNode(devicePath) }.getOrDefault(devicePath)
        val sameDiskVolumePaths = unlockedVolumesState.value.filter { volume ->
            runCatching { DeviceIdentity.resolveParentDiskNode(volume.devicePath) }.getOrDefault(volume.devicePath) == parentDisk
        }.map { it.devicePath }
        val paths = (affectedPaths + sameDiskVolumePaths + devicePath).filter { it.isNotBlank() }.toSet()
        val claimed = withContext(Dispatchers.Main) {
            if (paths.any { it in ejectingPathsState.value }) false
            else {
                ejectingPathsState.value = ejectingPathsState.value + paths
                true
            }
        }
        if (!claimed) return Result.failure(IllegalStateException(getString(R.string.volume_close_in_progress)))
        return try {
            withContext(Dispatchers.IO) {
                if (singleVolume) UnlockManager.closeUnlockedVolume(devicePath).map { 1 }
                else UnlockManager.closeDeviceVolumes(devicePath)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                ejectingPathsState.value = ejectingPathsState.value - paths
            }
        }
    }

    private fun ejectVolumes(devicePath: String, paths: List<String>) {
        val targets = (paths + devicePath).toSet()
        if (targets.any { it in ejectingPathsState.value }) return
        ejectingPathsState.value = ejectingPathsState.value + targets
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { UnlockManager.safeEjectDevice(devicePath) }
                val value = result.getOrNull()
                val message = if (value != null) when (value.status) {
                    EjectStatus.DISK_SPUN_DOWN -> getString(R.string.safe_eject_success, value.label)
                    EjectStatus.VOLUME_CLOSED_DISK_BUSY -> getString(R.string.safe_eject_part_success, value.label)
                    EjectStatus.VOLUME_CLOSED_SPINDOWN_FAILED -> getString(R.string.safe_eject_spindown_warning, value.label)
                } else getString(R.string.safe_eject_failed, result.exceptionOrNull()?.message.orEmpty())
                Toast.makeText(this@BitLockerSettingsActivity, message, Toast.LENGTH_LONG).show()
                refreshData()
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    ejectingPathsState.value = ejectingPathsState.value - targets
                }
            }
        }
    }

    private fun openVolumeInFiles(devicePath: String) {
        LogFile.write("app", "open requested for $devicePath")
        val core = UnlockManager.get(devicePath)
        if (core == null) {
            Toast.makeText(this, R.string.open_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val serial = try { core.reader.volumeSerial() } catch (_: Exception) { 0L }
        try {
            val intent = BitLockerDocumentsProvider.createOpenVolumeIntent(this, devicePath, serial)
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, R.string.open_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openUnencryptedVolumeInFiles(volume: UnencryptedVolume) {
        LogFile.write("app", "open unencrypted volume requested for ${volume.mountPath} (uuid=${volume.uuid})")
        val sm = getSystemService(Context.STORAGE_SERVICE) as? android.os.storage.StorageManager
        val vol = sm?.storageVolumes?.singleOrNull {
            volume.uuid != null && it.uuid == volume.uuid && it.isRemovable &&
                it.state in setOf(android.os.Environment.MEDIA_MOUNTED, android.os.Environment.MEDIA_MOUNTED_READ_ONLY)
        }
        if (vol != null) {
            val root = DocumentsContract.buildRootUri("com.android.externalstorage.documents", volume.uuid!!)
            // Browse the selected volume directly. Do not send its URI to arbitrary VIEW handlers.
            for (pkg in listOf("com.google.android.documentsui", "com.android.documentsui")) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW).apply {
                        setPackage(pkg)
                        setDataAndType(root, DocumentsContract.Root.MIME_TYPE_ITEM)
                    })
                    return
                } catch (_: android.content.ActivityNotFoundException) {
                    continue
                } catch (_: SecurityException) {
                    continue
                }
            }
            try {
                startActivity(vol.createOpenDocumentTreeIntent())
                return
            } catch (e: Exception) {
                LogFile.write("app", "Open mounted volume failed: ${e.javaClass.simpleName}")
            }
        }
        Toast.makeText(this, R.string.open_failed, Toast.LENGTH_SHORT).show()
    }

    private fun formatLogForDisplay(rawText: String): String {
        if (rawText.isBlank()) return ""
        val lines = rawText.lines()
        val entries = ArrayList<String>()
        var currentEntry = StringBuilder()
        val headerRegex = Regex("""^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}""")

        for (line in lines) {
            if (line.isEmpty()) continue
            if (headerRegex.containsMatchIn(line)) {
                if (currentEntry.isNotEmpty()) {
                    entries.add(currentEntry.toString().trimEnd())
                    currentEntry = StringBuilder()
                }
                currentEntry.append(line)
            } else {
                if (currentEntry.isNotEmpty()) {
                    currentEntry.append("\n").append(line)
                } else {
                    currentEntry.append(line)
                }
            }
        }
        if (currentEntry.isNotEmpty()) {
            entries.add(currentEntry.toString().trimEnd())
        }

        return entries.asReversed().joinToString("\n")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("log_export_picker_open", isLogPickerOpen)
        super.onSaveInstanceState(outState)
    }

    private fun chooseLogExportDestination() {
        if (isExportingLogState.value) return
        isExportingLogState.value = true
        isLogPickerOpen = true
        try {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
            logExportLauncher.launch("BitUnlocker-log-$stamp.txt")
        } catch (e: Exception) {
            isLogPickerOpen = false
            isExportingLogState.value = false
            Toast.makeText(this, R.string.log_export_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun exportLogTo(uri: android.net.Uri) {
        isExportingLogState.value = true
        lifecycleScope.launch {
            var completed = false
            try {
                withContext(Dispatchers.IO) {
                    val report = LogExportReport.capture()
                    contentResolver.openOutputStream(uri, "wt")?.use {
                        it.write(report.toByteArray(Charsets.UTF_8))
                        it.flush()
                    } ?: throw java.io.IOException("Cannot open the selected document")
                    completed = true
                }
                Toast.makeText(this@BitLockerSettingsActivity, R.string.log_export_success, Toast.LENGTH_SHORT).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                val reason = LogExportRedactor().redact(e.message ?: e.javaClass.simpleName)
                Toast.makeText(this@BitLockerSettingsActivity, getString(R.string.log_export_failed, reason), Toast.LENGTH_LONG).show()
            } finally {
                if (!completed) withContext(NonCancellable + Dispatchers.IO) {
                    // CreateDocument creates a new document; do not leave a misleading partial report.
                    try { DocumentsContract.deleteDocument(contentResolver, uri) } catch (_: Exception) {}
                }
                isExportingLogState.value = false
            }
        }
    }

    private fun openLogViewer() {
        lifecycleScope.launch(Dispatchers.IO) {
            val text = try {
                val raw = LogFile.readApplication()?.let(::formatLogForDisplay)
                if (raw != null) LogExportRedactor().redact(raw) else getString(R.string.no_app_log)
            } catch (e: Exception) {
                getString(R.string.read_log_failed, LogExportRedactor().redact(e.message ?: ""))
            }
            withContext(Dispatchers.Main) {
                logContentState.value = text
                showLogDialogState.value = true
            }
        }
    }

    private fun clearLogFile() {
        lifecycleScope.launch(Dispatchers.IO) {
            try { LogFile.clear() } catch (_: Exception) {}
            withContext(Dispatchers.Main) {
                logContentState.value = ""
                Toast.makeText(this@BitLockerSettingsActivity, R.string.log_cleared, Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        private const val RESUME_SCAN_THROTTLE_MS = 3500L
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainAppScreen(
    unlockedVolumes: List<UnlockedVolume>,
    detectedVolumes: List<DetectedVolume>,
    unencryptedVolumes: List<UnencryptedVolume> = emptyList(),
    isRefreshing: Boolean,
    showLogDialog: Boolean,
    logContent: String,
    isExportingLog: Boolean,
    rememberedCredentials: List<PreferenceHelper.SavedCredential>,
    vaultProtected: Boolean = false,
    onHomeTabSelected: () -> Unit = {},
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    currentLanguage: String = PreferenceHelper.LANG_SYSTEM,
    useRootAccess: Boolean = true,
    showSystemDiagnosticsDialog: Boolean = false,
    rootSolution: RootAccess.RootSolutionInfo,
    onRefreshRootEnvironment: () -> Unit = {},
    onThemeModeChange: (ThemeMode) -> Unit = {},
    onLanguageChange: (String) -> Unit = {},
    onToggleAutoUnlock: (String, Boolean) -> Unit,
    onMountReadOnlyChange: (Boolean) -> Unit = {},
    pendingRootSwitchTarget: Boolean? = null,
    isSwitchingModeProcessing: Boolean = false,
    onUseRootAccessChange: (Boolean) -> Unit = {},
    onOpenSystemDiagnostics: () -> Unit = {},
    onCloseSystemDiagnostics: () -> Unit = {},
    onConfirmSwitchMode: () -> Unit = {},
    onDismissSwitchMode: () -> Unit = {},
    onRefreshAndScan: () -> Unit,
    onOpenLog: () -> Unit,
    onCloseLog: () -> Unit,
    onClearLog: () -> Unit,
    onExportLog: () -> Unit,
    onDeleteCredential: (String) -> Unit,
    onClearAllCredentials: () -> Unit,
    onOpenVolume: (String) -> Unit,
    onOpenUnencrypted: (UnencryptedVolume) -> Unit = {},
    onCloseVolume: (String) -> Unit,
    onUnlockDetected: (String) -> Unit,
    onBiometricUnlockDetected: ((String) -> Unit)? = null,
    onEjectVolumes: ((String, List<String>) -> Unit)? = null,
    onCloseVolumes: ((String, List<String>) -> Unit)? = null,
    onSmartCloseVolumes: suspend (String) -> Result<Int> = { Result.failure(IllegalStateException("Not available")) },
    ejectingPaths: Set<String> = emptySet(),
    initialTab: Int = 0
) {
    var selectedTab by rememberSaveable { mutableStateOf(initialTab) }
    var showCredentialsDialog by rememberSaveable { mutableStateOf(false) }
    var credentialForPasswordDialog by remember { mutableStateOf<PreferenceHelper.SavedCredential?>(null) }
    var showConnectionAuthorizationDialog by rememberSaveable { mutableStateOf(false) }
    val authorization = rememberAuthorizationStatus(useRootAccess)
    val configuration = LocalConfiguration.current
    val compactHomeHeader = selectedTab == 0 &&
        configuration.screenWidthDp < 420 * configuration.fontScale.coerceAtLeast(1f)
    val openConnectionAuthorization = {
        authorization.recheck()
        if (useRootAccess) onRefreshRootEnvironment()
        showConnectionAuthorizationDialog = true
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (!compactHomeHeader) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier.size(38.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = if (selectedTab == 0) Icons.Default.Lock else Icons.Default.Settings,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                        }
                        Column {
                            Text(
                                text = if (selectedTab == 0) stringResource(R.string.app_name) else stringResource(R.string.tab_settings),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (selectedTab == 0 && !compactHomeHeader) {
                                Text(
                                    text = stringResource(R.string.app_subtitle),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                },
                actions = {
                    if (selectedTab == 0) {
                        AuthorizationIndicator(useRootAccess = useRootAccess, status = authorization,
                            onClick = openConnectionAuthorization)
                        // Unified Refresh & Scan Button
                        IconButton(onClick = onRefreshAndScan, enabled = !isRefreshing) {
                            if (isRefreshing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = stringResource(R.string.scan_and_refresh)
                                )
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        bottomBar = {
            NavigationBar(
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = {
                        selectedTab = 0
                        onHomeTabSelected()
                    },
                    icon = {
                        Icon(
                            imageVector = Icons.Default.Home,
                            contentDescription = stringResource(R.string.tab_drives)
                        )
                    },
                    label = { Text(stringResource(R.string.tab_drives)) }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = stringResource(R.string.tab_settings)
                        )
                    },
                    label = { Text(stringResource(R.string.tab_settings)) }
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (selectedTab == 0) {
                val savedCredentialGuids = remember(rememberedCredentials) {
                    rememberedCredentials.mapNotNull { it.id.takeIf { id -> id.isNotBlank() }?.lowercase() }.toSet()
                }
                val takeover by UsbTakeover.state.collectAsState()
                Column(Modifier.fillMaxSize()) {
                    if (takeover.phase == UsbTakeover.Phase.RECOVERY) {
                        Surface(color = MaterialTheme.colorScheme.errorContainer) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.takeover_recovery, takeover.name),
                                    Modifier.weight(1f).padding(vertical = 8.dp))
                                TextButton(onClick = openConnectionAuthorization) {
                                    Text(stringResource(R.string.connection_authorization_title))
                                }
                            }
                        }
                    } else if (authorization.blockedCount > 0 || authorization.state == AuthorizationState.REQUIRED || authorization.state == AuthorizationState.ERROR) {
                        AccessNotice(useRootAccess, authorization, openConnectionAuthorization)
                    }
                    VolumesTabContent(
                        unlockedVolumes = unlockedVolumes,
                        detectedVolumes = detectedVolumes,
                        unencryptedVolumes = unencryptedVolumes,
                        isRefreshing = isRefreshing,
                        ejectingPaths = ejectingPaths,
                        isVirtualMountSupported = useRootAccess && (rootSolution.isDeviceRooted || RootAccess.cachedHasSu == true),
                        canBiometric = vaultProtected,
                        savedCredentialGuids = savedCredentialGuids,
                        onMountReadOnlyChange = onMountReadOnlyChange,
                        onRefreshAndScan = onRefreshAndScan,
                        onOpenVolume = onOpenVolume,
                        onOpenUnencrypted = onOpenUnencrypted,
                        onCloseVolume = onCloseVolume,
                        onUnlockDetected = onUnlockDetected,
                        onBiometricUnlockDetected = onBiometricUnlockDetected,
                        onEjectGroup = onEjectVolumes,
                        onCloseGroup = onCloseVolumes,
                        onSmartCloseVolumes = onSmartCloseVolumes
                    )
                }
            } else {
                SettingsTabContent(
                    rememberedCredentials = rememberedCredentials,
                    themeMode = themeMode,
                    currentLanguage = currentLanguage,
                    onOpenCredentialsManager = remember { { showCredentialsDialog = true } },
                    onOpenSystemDiagnostics = onOpenSystemDiagnostics,
                    onThemeModeChange = onThemeModeChange,
                    onLanguageChange = onLanguageChange
                )
            }
        }

        // Canceling the safe-switch confirmation returns to the same panel.
        if (showConnectionAuthorizationDialog && pendingRootSwitchTarget == null) {
            ConnectionAuthorizationDialog(
                volumes = unencryptedVolumes,
                useRootAccess = useRootAccess,
                status = authorization,
                unlockedCount = unlockedVolumes.size,
                volumeCount = unlockedVolumes.size + detectedVolumes.size,
                onDiagnostics = {
                    showConnectionAuthorizationDialog = false
                    onOpenSystemDiagnostics()
                },
                rootSolution = rootSolution,
                onRecheck = {
                    authorization.recheck()
                    if (useRootAccess) onRefreshRootEnvironment()
                },
                onUseRootAccessChange = onUseRootAccessChange,
                onDismiss = { showConnectionAuthorizationDialog = false }
            )
        }

        // System Diagnostics Dialog
        if (showSystemDiagnosticsDialog) {
            SystemDiagnosticsDialog(
                onOpenLog = onOpenLog,
                onDismiss = onCloseSystemDiagnostics
            )
        }

        // Mode Switch Confirmation & Restart Dialog
        pendingRootSwitchTarget?.let {
            SwitchModeConfirmDialog(
                activeVolumeCount = unlockedVolumes.size,
                isProcessing = isSwitchingModeProcessing,
                onConfirm = onConfirmSwitchMode,
                onDismiss = onDismissSwitchMode
            )
        }

        // Diagnostic Log Dialog
        if (showLogDialog) {
            LogViewerDialog(
                logContent = logContent,
                onClose = onCloseLog,
                onClear = onClearLog,
                onExport = onExportLog,
                isExporting = isExportingLog,
                onRefresh = onOpenLog
            )
        }

        // Credentials Management Dialog
        if (showCredentialsDialog) {
            CredentialsManagerDialog(
                credentials = rememberedCredentials,
                onToggleAutoUnlock = onToggleAutoUnlock,
                onShowPassword = { credentialForPasswordDialog = it },
                onDeleteCredential = onDeleteCredential,
                onClearAllCredentials = onClearAllCredentials,
                onDismiss = { showCredentialsDialog = false }
            )
        }

        // Show Saved Password Dialog
        credentialForPasswordDialog?.let { cred ->
            ShowPasswordDialog(
                credential = cred,
                onDismiss = { credentialForPasswordDialog = null }
            )
        }
    }
}
