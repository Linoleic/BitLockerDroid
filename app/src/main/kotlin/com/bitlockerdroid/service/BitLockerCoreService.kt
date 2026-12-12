package com.bitlockerdroid.service

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.bitlockerdroid.util.ContextProvider
import com.bitlockerdroid.util.LogFile
import com.bitlockerdroid.util.PreferenceHelper

/**
 * Lifecycle service that holds the application context used by the singletons
 * and listens for USB/media attach and detach broadcasts to trigger background
 * volume detection and safe teardown.
 */
class BitLockerCoreService : Service() {

    private val scanHandler = Handler(Looper.getMainLooper())
    private var scanRunnable: Runnable? = null

    private fun isMassStorageDevice(dev: android.hardware.usb.UsbDevice?): Boolean {
        if (dev == null) return true // Fallback to scanning if dev extra is omitted
        if (dev.deviceClass == android.hardware.usb.UsbConstants.USB_CLASS_MASS_STORAGE) return true
        for (i in 0 until dev.interfaceCount) {
            val iface = dev.getInterface(i)
            if (iface.interfaceClass == android.hardware.usb.UsbConstants.USB_CLASS_MASS_STORAGE) {
                return true
            }
        }
        return false
    }

    private val usbReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            val action = intent?.action ?: return
            if (action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED ||
                action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED) {
                context?.let(AdbCommandAccess::onUsbTopologyChanged)
            }
            LogFile.write("app", "usbReceiver triggered: action=$action")
            if (action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED ||
                action == Intent.ACTION_MEDIA_BAD_REMOVAL ||
                action == Intent.ACTION_MEDIA_UNMOUNTED ||
                action == Intent.ACTION_MEDIA_REMOVED ||
                action == Intent.ACTION_MEDIA_EJECT) {
                val dev = if (android.os.Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE, android.hardware.usb.UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE)
                }
                if (action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED && isMassStorageDevice(dev)) {
                    BitLockerDetector.onUsbTopologyChanged()
                }
                if (dev != null) {
                    Thread({
                        com.bitlockerdroid.usb.UsbStorageManager.onDeviceDetached(dev)
                    }, "BitLocker-UsbDetach").start()
                }
                val usbManager = context?.getSystemService(android.hardware.usb.UsbManager::class.java)
                val remainingStorage = usbManager?.deviceList?.values?.filter { isMassStorageDevice(it) } ?: emptyList()
                val allGone = remainingStorage.isEmpty()
                UnlockManager.onUsbDetached(allStorageGone = allGone)
                if (allGone) {
                    scanRunnable?.let { scanHandler.removeCallbacks(it) }
                    scanRunnable = null
                    return
                }
            } else if (action == com.bitlockerdroid.usb.UsbStorageManager.ACTION_USB_PERMISSION) {
                val granted = intent.getBooleanExtra(android.hardware.usb.UsbManager.EXTRA_PERMISSION_GRANTED, false)
                LogFile.write("app", "usbReceiver: USB permission granted=$granted")
                val dev = if (android.os.Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE, android.hardware.usb.UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE)
                }
                if (!granted) {
                    if (dev != null) {
                        com.bitlockerdroid.usb.UsbStorageManager.onPermissionDenied(dev)
                    }
                    return
                }
            } else if (action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) {
                val dev = if (android.os.Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE, android.hardware.usb.UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE)
                }
                if (dev != null && !isMassStorageDevice(dev)) {
                    LogFile.write("app", "usbReceiver: ignoring non-storage USB device (${dev.deviceName}, class=${dev.deviceClass})")
                    return
                }
                BitLockerDetector.onUsbTopologyChanged()
            }
            val delayMs = if (action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) 350L else 300L
            scanRunnable?.let { scanHandler.removeCallbacks(it) }
            val task = Runnable {
                Thread({
                    context?.let { ctx ->
                        val pm = ctx.getSystemService(android.os.PowerManager::class.java)
                        val wakeLock = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "bitlockerdroid:otg_scan")
                        try {
                            wakeLock?.acquire(5000L)
                            BitLockerDetector.scanAndDetect(ctx)
                        } catch (e: Throwable) {
                            LogFile.write("app", "Unhandled exception in BitLocker-UsbScan: ${e.message}")
                            android.util.Log.e("BitLockerCoreService", "Unhandled exception in BitLocker-UsbScan", e)
                        } finally {
                            try {
                                if (wakeLock?.isHeld == true) {
                                    wakeLock.release()
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                }, "BitLocker-UsbScan").start()
            }
            scanRunnable = task
            scanHandler.postDelayed(task, delayMs)
        }
    }

    private val usbPermissionReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            if (intent?.action != com.bitlockerdroid.usb.UsbStorageManager.ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(android.hardware.usb.UsbManager.EXTRA_PERMISSION_GRANTED, false)
            LogFile.write("app", "usbPermissionReceiver: USB permission granted=$granted")
            val dev = if (android.os.Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE, android.hardware.usb.UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE)
            }
            if (!granted) {
                if (dev != null) {
                    com.bitlockerdroid.usb.UsbStorageManager.onPermissionDenied(dev)
                }
                return
            }
            scanRunnable?.let { scanHandler.removeCallbacks(it) }
            val task = Runnable {
                Thread({
                    context?.let { ctx ->
                        val pm = ctx.getSystemService(android.os.PowerManager::class.java)
                        val wakeLock = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "bitlockerdroid:otg_scan")
                        try {
                            wakeLock?.acquire(5000L)
                            BitLockerDetector.scanAndDetect(ctx)
                        } catch (e: Throwable) {
                            LogFile.write("app", "Unhandled exception in BitLocker-UsbScan: ${e.message}")
                            android.util.Log.e("BitLockerCoreService", "Unhandled exception in BitLocker-UsbScan", e)
                        } finally {
                            try {
                                if (wakeLock?.isHeld == true) {
                                    wakeLock.release()
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                }, "BitLocker-UsbScan").start()
            }
            scanRunnable = task
            scanHandler.postDelayed(task, 300L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        ContextProvider.app = applicationContext
        LogFile.init(applicationContext)
        LogFile.write("app", "=== BitLockerCoreService started ===")
        PreferenceHelper.notifyOnInsert // initialize access
        UnlockManager.ensureChannel(this)
        Thread {
            StorageNotificationSuppressor.ensureListenerEnabled()
        }.start()

        val filter = android.content.IntentFilter().apply {
            addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        val permissionFilter = android.content.IntentFilter(com.bitlockerdroid.usb.UsbStorageManager.ACTION_USB_PERMISSION)
        val mediaFilter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_CHECKING)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addDataScheme("file")
        }
        try {
            registerReceiver(usbReceiver, filter, android.content.Context.RECEIVER_EXPORTED)
            registerReceiver(usbPermissionReceiver, permissionFilter, android.content.Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(usbReceiver, mediaFilter, android.content.Context.RECEIVER_EXPORTED)
        } catch (e: Exception) {
            LogFile.write("app", "failed to register usbReceiver: ${e.message}")
        }
    }

    override fun onDestroy() {
        scanRunnable?.let { scanHandler.removeCallbacks(it) }
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Exception) {}
        try {
            unregisterReceiver(usbPermissionReceiver)
        } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SAFE_EJECT) {
            val devPath = intent.getStringExtra(EXTRA_DEVICE_PATH)
            LogFile.write("app", "Notification ACTION_SAFE_EJECT received: devPath=$devPath")
            Thread {
                try {
                    if (devPath != null) {
                        val res = UnlockManager.safeEject(devPath)
                        val ejectRes = res.getOrNull()
                        val label = ejectRes?.label ?: getString(com.bitlockerdroid.R.string.notification_drive_title)
                        val msg = if (res.isFailure) {
                            getString(com.bitlockerdroid.R.string.safe_eject_failed, res.exceptionOrNull()?.message ?: "")
                        } else when (ejectRes?.status) {
                            EjectStatus.DISK_SPUN_DOWN ->
                                getString(com.bitlockerdroid.R.string.safe_eject_success, label)
                            EjectStatus.VOLUME_CLOSED_DISK_BUSY ->
                                getString(com.bitlockerdroid.R.string.safe_eject_part_success, label)
                            EjectStatus.VOLUME_CLOSED_SPINDOWN_FAILED, null ->
                                getString(com.bitlockerdroid.R.string.safe_eject_spindown_warning, label)
                        }
                        Handler(Looper.getMainLooper()).post {
                            android.widget.Toast.makeText(
                                applicationContext,
                                msg,
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                    } else {
                        val failure = UnlockManager.safeEjectAll().firstOrNull { it.isFailure }
                        Handler(Looper.getMainLooper()).post {
                            android.widget.Toast.makeText(
                                applicationContext,
                                if (failure == null) getString(com.bitlockerdroid.R.string.notification_eject_finished)
                                else getString(com.bitlockerdroid.R.string.safe_eject_failed, failure.exceptionOrNull()?.message ?: ""),
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                } catch (e: Exception) {
                    LogFile.write("app", "Safe eject failed: ${e.message}")
                }
            }.start()
            return START_NOT_STICKY
        }

        val volumes = UnlockManager.unlockedVolumes
        val fromFgs = intent?.getBooleanExtra(EXTRA_FROM_FGS, false) == true
        val notificationsAllowed = PreferenceHelper.isNotificationsEnabled(this)
        if (volumes.isNotEmpty() && notificationsAllowed) {
            updateForegroundNotification(volumes)
        } else {
            if (fromFgs) {
                // Must satisfy startForeground contract if launched via startForegroundService
                val notification = androidx.core.app.NotificationCompat.Builder(this, UnlockManager.CHANNEL_ID)
                    .setSmallIcon(com.bitlockerdroid.R.drawable.ic_notification)
                    .setContentTitle(getString(com.bitlockerdroid.R.string.app_name))
                    .setContentText(getString(com.bitlockerdroid.R.string.notification_service_channel))
                    .setPriority(androidx.core.app.NotificationCompat.PRIORITY_MIN)
                    .build()
                try {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        startForeground(
                            NOTIFICATION_ID,
                            notification,
                            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                        )
                    } else {
                        startForeground(NOTIFICATION_ID, notification)
                    }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Exception) {}
            } else {
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Exception) {}
            }
        }
        return START_NOT_STICKY
    }

    private fun updateForegroundNotification(volumes: List<UnlockedVolume> = UnlockManager.unlockedVolumes) {
        if (!PreferenceHelper.isNotificationsEnabled(this) || volumes.isEmpty()) {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {}
            return
        }

        val firstVol = volumes.first()
        val firstLabel = firstVol.label.ifBlank { firstVol.deviceName.ifBlank { getString(com.bitlockerdroid.R.string.notification_drives_title) } }
        val title = if (volumes.size == 1) firstLabel else getString(com.bitlockerdroid.R.string.app_name)
        val text = if (volumes.size == 1) getString(com.bitlockerdroid.R.string.notification_drive_ready_single) else getString(com.bitlockerdroid.R.string.notification_drives_ready_multi, volumes.size)

        // File manager intent for the first volume
        val filesIntent = com.bitlockerdroid.provider.BitLockerDocumentsProvider.createOpenVolumeIntent(
            this, firstVol.devicePath, firstVol.volumeSerial
        )
        val filesPendingIntent = android.app.PendingIntent.getActivity(
            this,
            (firstVol.devicePath.hashCode() and 0x7FFFFFFF),
            filesIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )

        val appSettingsIntent = Intent(this, com.bitlockerdroid.ui.BitLockerSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val appSettingsPendingIntent = android.app.PendingIntent.getActivity(
            this, 0, appSettingsIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )

        // Safe Eject PendingIntent
        val ejectIntent = Intent(this, BitLockerCoreService::class.java).apply {
            action = ACTION_SAFE_EJECT
            if (volumes.size == 1) {
                putExtra(EXTRA_DEVICE_PATH, firstVol.devicePath)
            }
        }
        val ejectPendingIntent = android.app.PendingIntent.getService(
            this, 101, ejectIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val ejectTitle = if (volumes.size == 1) getString(com.bitlockerdroid.R.string.safe_eject) else getString(com.bitlockerdroid.R.string.notification_eject_all)

        val notification = androidx.core.app.NotificationCompat.Builder(this, UnlockManager.CHANNEL_ID)
            .setSmallIcon(com.bitlockerdroid.R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(if (volumes.size == 1) filesPendingIntent else appSettingsPendingIntent)
            .setOngoing(true)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
            .addAction(
                com.bitlockerdroid.R.drawable.ic_drive_bitlocker,
                getString(com.bitlockerdroid.R.string.notification_browse_files),
                filesPendingIntent
            )
            .addAction(
                com.bitlockerdroid.R.drawable.ic_eject,
                ejectTitle,
                ejectPendingIntent
            )
            .build()

        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            LogFile.write("app", "startForeground failed: ${e.message}")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_SAFE_EJECT = "com.bitlockerdroid.action.SAFE_EJECT"
        const val EXTRA_DEVICE_PATH = "extra_device_path"

        private const val NOTIFICATION_ID = 2001
        private const val EXTRA_FROM_FGS = "extra_from_fgs"

        fun updateForegroundState(context: android.content.Context) {
            val hasVolumes = UnlockManager.unlockedVolumes.isNotEmpty()
            val showNotification = hasVolumes && PreferenceHelper.isNotificationsEnabled(context)
            val intent = Intent(context, BitLockerCoreService::class.java).apply {
                action = "com.bitlockerdroid.action.UPDATE_FOREGROUND"
                putExtra(EXTRA_FROM_FGS, showNotification)
            }
            try {
                if (showNotification) {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        context.startForegroundService(intent)
                    } else {
                        context.startService(intent)
                    }
                } else {
                    // When no notification needed or no volumes unlocked, use startService to avoid FGS timeout crash
                    context.startService(intent)
                }
            } catch (e: Exception) {
                LogFile.write("app", "updateForegroundState failed: ${e.message}")
            }
        }
    }
}
