package com.bitlockerdroid.service

import android.content.Context
import android.hardware.usb.UsbManager
import com.bitlockerdroid.util.RootAccess
import org.json.JSONArray
import org.json.JSONObject

/** Read-only observations for the authorized disk. Never start su or claim a USB interface. */
internal object AdbDiagnostics {
    fun auth(context: Context, grant: AdbCommandAccess.Authorization): JSONObject {
        val root = grant.connection.root
        val usbPermission = if (root) null else usbPermission(context, grant.deviceId)
        return JSONObject()
            .put("device_id", grant.deviceId)
            .put("mode", if (root) "root" else "non-root")
            .put("authorized", true)
            .put("capabilities", JSONArray(grant.capabilities.map { it.name }))
            .put("su_cached", if (root) RootAccess.cachedHasSu ?: JSONObject.NULL else JSONObject.NULL)
            .put("usb_host", usbPermission ?: JSONObject.NULL)
    }

    private fun usbPermission(context: Context, deviceId: String): Boolean? {
        val manager = context.getSystemService(UsbManager::class.java) ?: return null
        return try {
            val targetId = deviceId.removePrefix("usb://").substringBefore('/').toIntOrNull()
            val device = targetId?.let { id -> manager.deviceList.values.singleOrNull { it.deviceId == id } }
            device?.let { manager.hasPermission(it) }
        } catch (_: SecurityException) {
            null
        }
    }

    fun doctor(
        context: Context,
        grant: AdbCommandAccess.Authorization,
        volumes: List<AdbCommandAccess.VolumeTarget>
    ): JSONObject {
        val authorization = auth(context, grant)
        val selected = volumes.filter { it.deviceId == grant.deviceId }
        val paths = selected.mapTo(mutableSetOf()) { it.path }
        val sessions = UnlockManager.activeSessions.count { it.devicePath in paths && !it.isClosed }
        val unlocked = selected.count { it.unlocked }
        val diagnosis = JSONArray()
        fun report(code: String, message: String) {
            diagnosis.put(JSONObject().put("code", code).put("message", message))
        }

        if (grant.connection.root) {
            when (authorization.opt("su_cached")) {
                false -> report("SU_CHECK_FAILED", "The last root check failed. Check the app grant in your root manager.")
                true -> Unit
                else -> report("SU_STATUS_UNKNOWN", "Open Connection and authorization in the app to check root access.")
            }
        } else {
            when (authorization.opt("usb_host")) {
                false -> report("USB_PERMISSION_MISSING", "Grant USB access to the selected device in the app.")
                true -> Unit
                else -> report("USB_STATUS_UNKNOWN", "Check the USB connection and device authorization in the app.")
            }
        }
        if (selected.isEmpty()) {
            report("NO_KNOWN_VOLUMES", "No BitLocker volumes are listed for this device. Check access and run device scan.")
        } else if (sessions != unlocked) {
            report("SESSION_COUNT_MISMATCH", "Volume and session counts differ. Retry after any pending operation finishes.")
        }
        return JSONObject()
            .put("authorization", authorization)
            .put("device", JSONObject().put("id", grant.deviceId).put("label", grant.deviceLabel))
            .put("storage", JSONObject()
                .put("volume_count", selected.size)
                .put("unlocked_volumes", unlocked)
                .put("active_sessions", sessions))
            .put("diagnosis", diagnosis)
    }
}
