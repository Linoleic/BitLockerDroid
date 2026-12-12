package com.bitlockerdroid.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.bitlockerdroid.util.AppRestarter
import com.bitlockerdroid.util.BenchmarkEngine
import com.bitlockerdroid.util.DeviceIdentity
import com.bitlockerdroid.util.NativeBridge
import com.bitlockerdroid.util.PreferenceHelper
import com.bitlockerdroid.util.RootAccess
import org.json.JSONObject

/** Common backend for the JSON command protocol and the legacy Bundle provider. */
internal object AdbConfiguration {
    const val STRETCH_ROUNDS = 1_048_576

    enum class Key(val id: String) {
        MODE("mode"), AES("hardware-aes"), SHA("hardware-sha");

        fun parse(value: String): Boolean = when (value) {
            render(true) -> true
            render(false) -> false
            else -> throw IllegalArgumentException("Invalid value for $id")
        }

        fun render(enabled: Boolean): String = when (this) {
            MODE -> if (enabled) "root" else "non-root"
            else -> if (enabled) "on" else "off"
        }

        fun enabled(): Boolean = when (this) {
            MODE -> PreferenceHelper.useRootAccess
            AES -> NativeBridge.nativeIsHardwareAesEnabled()
            SHA -> NativeBridge.nativeIsHardwareSha2Enabled()
        }

        fun supported(): Boolean = when (this) {
            MODE -> error("Mode has no hardware toggle")
            AES -> NativeBridge.nativeIsHardwareAesSupported()
            SHA -> NativeBridge.nativeIsHardwareSha2Supported()
        }

        companion object {
            fun from(id: String) = requireNotNull(entries.find { it.id == id }) { "Unknown setting" }
        }
    }

    fun get(key: Key?): JSONObject {
        if (key == null) return JSONObject()
            .put("mode", Key.MODE.render(Key.MODE.enabled()))
            .put("aes_supported", Key.AES.supported()).put("aes_enabled", Key.AES.enabled())
            .put("sha2_supported", Key.SHA.supported()).put("sha2_enabled", Key.SHA.enabled())
        val enabled = key.enabled()
        return JSONObject().put("key", key.id).put("value", key.render(enabled)).apply {
            if (key != Key.MODE) put("supported", key.supported()).put("enabled", enabled)
        }
    }

    // Hardware switches last for this process. Application startup re-enables supported hardware.
    fun setHardware(key: Key, enabled: Boolean) {
        when (key) {
            Key.AES -> NativeBridge.nativeSetHardwareAesEnabled(enabled)
            Key.SHA -> NativeBridge.nativeSetHardwareSha2Enabled(enabled)
            Key.MODE -> error("Mode changes require a session handoff")
        }
    }

    fun set(context: Context, grant: AdbCommandAccess.Authorization, key: Key, value: String): JSONObject {
        val target = key.parse(value)
        if (key == Key.MODE) {
            val changed = switchMode(context, grant, target)
            return get(key).put("changed", changed).put("restarting", changed)
        }
        val changed = key.enabled() != target
        if (changed) {
            check(!target || key.supported()) { "Hardware acceleration is unavailable" }
            BenchmarkEngine.whileIdle {
                check(AdbCommandAccess.current(context)?.id == grant.id)
                setHardware(key, target)
                check(key.enabled() == target) { "Hardware switch was not applied" }
            }
        }
        return get(key).put("changed", changed).put("restarting", false)
    }

    fun shouldRestart(currentRoot: Boolean, targetRoot: Boolean, forceRestart: Boolean): Boolean =
        forceRestart || currentRoot != targetRoot

    /** Returns whether a restart was scheduled. Only switch_mode_and_restart forces a restart. */
    fun switchMode(
        context: Context, grant: AdbCommandAccess.Authorization?, root: Boolean, forceRestart: Boolean = false
    ): Boolean {
        if (!shouldRestart(PreferenceHelper.useRootAccess, root, forceRestart)) return false
        BenchmarkEngine.whileIdle {
            UnlockManager.prepareForModeSwitch(root) {
                if (grant != null) {
                    // Switching can unmount every volume and release all USB storage interfaces.
                    val paths = UnlockManager.activeSessions.map { it.devicePath } +
                        VirtualStorageMountManager.getAllMounts().map { it.devicePath }
                    check(grant.connection.usbDevices.size <= 1 &&
                        paths.all { DeviceIdentity.resolveParentDiskNode(it) == grant.deviceId }) {
                        "Disconnect other storage devices before switching mode"
                    }
                    check(AdbCommandAccess.current(context)?.id == grant.id)
                }
            }.getOrThrow()
            AdbCommandAccess.disable()
            try {
                // As in the UI, let USB Host claim the selected interface after
                // checking system mounts and USB permission. Never unbind every disk.
                check(PreferenceHelper.setUseRootAccess(context, root)) { "Could not save access mode" }
                RootAccess.invalidateCache()
            } finally {
                // The prepared gate remains closed until restart. Give Binder time to deliver the reply.
                Handler(Looper.getMainLooper()).postDelayed({ AppRestarter.restartApp(context) }, 300L)
            }
        }
        return true
    }

    data class StretchResult(val rounds: Int, val us: Long, val hardware: Boolean) {
        val ms get() = us / 1_000.0
    }

    fun stretch(rounds: Int): StretchResult {
        require(rounds in 1..STRETCH_ROUNDS)
        return BenchmarkEngine.whileIdle {
            val hardware = Key.SHA.enabled()
            StretchResult(rounds, NativeBridge.nativeBenchmarkKeyStretching(rounds), hardware)
        }
    }
}
