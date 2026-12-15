package com.bitlockerdroid.service

import android.content.Context
import android.os.Bundle
import android.os.Process
import android.util.Base64
import android.util.Log
import com.bitlockerdroid.BuildConfig
import com.bitlockerdroid.service.AdbCommandAccess.Capability
import com.bitlockerdroid.service.AdbCommandAccess.VolumeTarget
import com.bitlockerdroid.util.BenchmarkPlan
import com.bitlockerdroid.util.PreferenceHelper
import org.json.JSONArray
import org.json.JSONObject

/** App command protocol shared by both builds. */
internal object AdbCommands {
    const val METHOD = "adb_command"
    private const val TAG = "AdbCommands"
    private const val API_VERSION = 1
    private val operationLock = Any()
    private val diagnosticQueries = setOf("doctor", "device.info", "volume.info")
    private val commands = listOf(
        "status", "device.list", "device.scan", "volume.list", "volume.unlock", "volume.close", "device.eject",
        "doctor", "auth.status", "device.info", "volume.info", "log.export",
        "config.get", "config.set", "bench.crypto", "bench.run", "bench.status", "bench.cancel", "bench.export"
    )

    private class CommandFailure(val code: String, message: String, val data: JSONObject? = null) : Exception(message)

    fun call(context: Context, callingUid: Int, command: String?, args: Bundle?): Bundle {
        val response = try {
            requireCommand(isAdbCaller(callingUid),
                "CALLER_NOT_ALLOWED", "This command interface is available to ADB shell callers")
            val operation = command?.takeIf { it in commands }
                ?: throw CommandFailure("UNKNOWN_COMMAND", "Unknown command. Use status for the API version and available commands.")
            val identity = android.os.Binder.clearCallingIdentity()
            try {
                val data = when (operation) {
                    "status" -> status(context)
                    "device.scan", "volume.close", "device.eject", "bench.run", "config.set", "bench.crypto" ->
                        synchronized(operationLock) {
                            execute(context, operation, args ?: Bundle.EMPTY)
                        }
                    else -> execute(context, operation, args ?: Bundle.EMPTY)
                }
                JSONObject().put("ok", true).put("data", data)
            } finally {
                android.os.Binder.restoreCallingIdentity(identity)
            }
        } catch (error: CommandFailure) {
            failure(error.code, error.message.orEmpty()).also { result ->
                error.data?.let { result.put("data", it) }
            }
        } catch (error: IllegalArgumentException) {
            failure("INVALID_ARGUMENT", "Invalid command arguments or unknown benchmark job")
        } catch (error: IllegalStateException) {
            Log.w(TAG, "Command rejected: $command", error)
            failure("OPERATION_UNAVAILABLE", "The operation could not complete in its current state. Check the app and command status.")
        } catch (error: Exception) {
            Log.w(TAG, "Command failed: $command", error)
            failure("OPERATION_FAILED", "The operation failed. Check the app diagnostics.")
        }
        return Bundle().apply {
            putString("json_base64", Base64.encodeToString(response.toString().toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP))
        }
    }

    private fun status(context: Context): JSONObject {
        val grant = AdbCommandAccess.current(context)
        return JSONObject()
            .put("api_version", API_VERSION)
            .put("benchmark_version", BenchmarkPlan.VERSION)
            .put("version", BuildConfig.VERSION_NAME)
            .put("version_code", BuildConfig.VERSION_CODE)
            .put("build_type", BuildConfig.BUILD_TYPE)
            .put("authorized", grant != null)
            .put("commands", JSONArray(if (grant != null) commands else listOf("status")))
            .put("mode", if (PreferenceHelper.useRootAccess) "root" else "non-root")
            .apply {
                grant?.let {
                    put("device_id", it.deviceId)
                    put("capabilities", JSONArray(it.capabilities.map(Capability::name)))
                }
            }
    }

    private fun execute(context: Context, operation: String, args: Bundle): JSONObject {
        val grant = AdbCommandAccess.current(context)
            ?: throw CommandFailure("AUTHORIZATION_REQUIRED", "Enable ADB command access for the device in app settings")
        val owner = grant.id

        fun checkCapability(capability: Capability) {
            requireCommand(capability in grant.capabilities, "CAPABILITY_REQUIRED",
                "This operation was not included in the authorization on the device")
        }

        fun allowedVolumes(): List<VolumeTarget> = AdbCommandAccess.volumes(context, cachedOnly = operation in diagnosticQueries)
            .filter { AdbCommandAccess.isVolumeAllowed(grant, it) }

        fun volume(): VolumeTarget {
            val id = requiredTarget(args)
            return allowedVolumes().singleOrNull { it.id == id }
                ?: throw CommandFailure("VOLUME_NOT_FOUND", "The target volume is unavailable. Refresh volume list and check the device authorization.")
        }

        return when (operation) {
            "auth.status" -> AdbDiagnostics.auth(context, grant)
            "doctor" -> AdbDiagnostics.doctor(context, grant, allowedVolumes())
            "volume.info" -> AdbStorageInfo.volume(context, volume())
            "device.info" -> {
                requireCommand(requiredTarget(args) == grant.deviceId, "DEVICE_NOT_FOUND",
                    "Select the authorized device from device list")
                val device = AdbCommandAccess.DeviceTarget(grant.deviceId, grant.deviceLabel)
                AdbStorageInfo.device(context, device, allowedVolumes())
            }
            "log.export" -> {
                checkCapability(Capability.EXPORT_LOG)
                val page = AdbLogExport.page(owner, strictString(args, "snapshot_id"), strictInt(args, "offset", 0))
                requireCommand(AdbCommandAccess.current(context)?.id == owner,
                    "AUTHORIZATION_REQUIRED", "ADB command access has ended")
                JSONObject().put("snapshot_id", page.id).put("text", page.text)
                    .put("next_offset", page.nextOffset ?: JSONObject.NULL)
            }
            "device.list" -> JSONObject().put("devices", JSONArray(AdbCommandAccess.devices(allowedVolumes()).map {
                JSONObject().put("id", it.id).put("label", it.label)
            }))
            "volume.list" -> JSONObject().put("volumes", JSONArray(allowedVolumes().map {
                JSONObject().put("id", it.id).put("device_id", it.deviceId).put("label", it.label)
                    .put("guid", it.guid ?: JSONObject.NULL).put("unlocked", it.unlocked)
                    .put("read_only", PreferenceHelper.isVolumeReadOnly(context, it.guid, it.path))
            }))
            "device.scan" -> {
                checkIdle()
                BitLockerDetector.scanAndDetect(context, allowAutomaticUnlock = false)
                JSONObject().put("volume_count", allowedVolumes().size)
            }
            "volume.unlock" -> {
                checkCapability(Capability.UNLOCK)
                val target = volume()
                if (target.unlocked) JSONObject().put("state", "unlocked")
                else {
                    val request = AdbCommandAccess.requestUnlock(context, owner, target)
                    JSONObject().put("state", "waiting_for_user").put("request_id", request.id)
                        .put("message", "Open BitLockerDroid on the device and confirm the unlock request")
                }
            }
            "volume.close" -> {
                checkCapability(Capability.CLOSE)
                checkIdle()
                val target = volume()
                requireCommand(target.unlocked, "VOLUME_NOT_OPEN", "The target volume is already closed")
                UnlockManager.closeUnlockedVolume(target.path).getOrThrow()
                JSONObject().put("volume_id", target.id).put("closed", true).put("safe_to_remove", false)
            }
            "device.eject" -> {
                checkCapability(Capability.EJECT)
                checkIdle()
                val id = requiredTarget(args)
                val device = AdbCommandAccess.devices(allowedVolumes()).singleOrNull { it.id == id }
                    ?: throw CommandFailure("DEVICE_NOT_FOUND", "The target device is unavailable. Refresh device list and check the device authorization.")
                val result = UnlockManager.safeEjectDevice(device.id).getOrThrow()
                val safe = result.status == EjectStatus.DISK_SPUN_DOWN
                val data = JSONObject().put("device_id", device.id).put("status", result.status.name)
                    .put("safe_to_remove", safe)
                if (!safe) throw CommandFailure(result.status.name, "Disk stop was not confirmed. Keep the device connected.", data)
                data
            }
            "config.get" -> {
                val key = if (args.containsKey("key")) AdbConfiguration.Key.from(required(args, "key")) else null
                AdbConfiguration.get(key)
            }
            "config.set" -> {
                checkCapability(Capability.CONFIGURE_APP)
                checkIdle()
                val key = AdbConfiguration.Key.from(required(args, "key"))
                AdbConfiguration.set(context, grant, key, required(args, "value"))
            }
            "bench.crypto" -> {
                checkIdle()
                val rounds = if (args.containsKey("rounds")) args.getInt("rounds", -1) else AdbConfiguration.STRETCH_ROUNDS
                val result = AdbConfiguration.stretch(rounds)
                requireCommand(AdbCommandAccess.current(context)?.id == owner,
                    "AUTHORIZATION_REQUIRED", "ADB command access has ended")
                JSONObject().put("rounds", result.rounds).put("us", result.us)
                    .put("ms", result.ms).put("hw_enabled", result.hardware)
            }
            "bench.run" -> {
                val write = strictBoolean(args, "write", false)
                if (write) checkCapability(Capability.WRITE_BENCHMARK)
                // Bundle getters otherwise silently substitute defaults for mistyped extras.
                fun integer(name: String) = if (args.containsKey(name)) strictInt(args, name, -1) else null
                val plan = BenchmarkPlan.create(
                    profile = if (args.containsKey("profile")) required(args, "profile") else "quick",
                    warmup = integer("warmup"),
                    samples = integer("samples"),
                    seed = integer("seed") ?: 42
                )
                val target = volume()
                if (write) requireCommand(!PreferenceHelper.isVolumeReadOnly(context, target.guid, target.path),
                    "VOLUME_READ_ONLY", "The selected volume is protected as read-only")
                val core = UnlockManager.get(target.path)
                    ?: throw CommandFailure("VOLUME_NOT_OPEN", "Unlock the selected volume before benchmarking")
                AdbBenchmarkJobs.start(context, owner, core, write, plan) {
                    AdbCommandAccess.current(context)?.id == owner &&
                        UnlockManager.get(target.path) === core &&
                        (!write || !PreferenceHelper.isVolumeReadOnly(context, target.guid, target.path))
                }
            }
            "bench.status" -> AdbBenchmarkJobs.status(owner, strictString(args, "job_id"))
            "bench.cancel" -> AdbBenchmarkJobs.cancel(owner, required(args, "job_id"))
            "bench.export" -> AdbBenchmarkJobs.export(owner, required(args, "job_id"))
            else -> error("Unrecognized command")
        }
    }

    private fun checkIdle() = requireCommand(!AdbBenchmarkJobs.isRunning(), "BENCHMARK_RUNNING",
        "Wait for the benchmark or cancel it before changing device state")

    internal fun isAdbCaller(uid: Int): Boolean = uid == Process.SHELL_UID || uid == 0

    internal fun <T> runLegacy(
        context: Context, callerUid: Int, exclusive: Boolean,
        action: (AdbCommandAccess.Authorization) -> T
    ): T {
        if (!isAdbCaller(callerUid)) throw SecurityException("Unauthorized provider call")
        val identity = android.os.Binder.clearCallingIdentity()
        try {
            val grant = AdbCommandAccess.current(context)
                ?: throw SecurityException("Enable ADB command access for the device in app settings")
            if (!exclusive) return action(grant)
            return synchronized(operationLock) {
                if (AdbCommandAccess.current(context)?.id != grant.id) {
                    throw SecurityException("ADB command authorization is no longer active")
                }
                check(!AdbBenchmarkJobs.isRunning()) { "Wait for the active benchmark or cancel it before using legacy commands" }
                action(grant)
            }
        } finally {
            android.os.Binder.restoreCallingIdentity(identity)
        }
    }

    private fun strictBoolean(args: Bundle, key: String, default: Boolean): Boolean {
        if (!args.containsKey(key)) return default
        require(args.getBoolean(key, true) == args.getBoolean(key, false))
        return args.getBoolean(key, default)
    }

    private fun strictInt(args: Bundle, key: String, default: Int): Int {
        if (!args.containsKey(key)) return default
        require(args.getInt(key, Int.MIN_VALUE) == args.getInt(key, Int.MAX_VALUE))
        return args.getInt(key, default)
    }

    private fun strictString(args: Bundle, key: String): String? {
        if (!args.containsKey(key)) return null
        return requireNotNull(args.getString(key))
    }

    private fun requiredTarget(args: Bundle): String {
        val encoded = args.getString("target_base64") ?: return required(args, "target")
        val target = java.util.Base64.getUrlDecoder().decode(encoded).toString(Charsets.UTF_8)
        if (target.isBlank()) throw CommandFailure("INVALID_ARGUMENT", "Missing target")
        return target
    }

    private fun required(args: Bundle, name: String): String = args.getString(name)?.takeIf { it.isNotBlank() }
        ?: throw CommandFailure("INVALID_ARGUMENT", "Missing $name")

    private fun requireCommand(condition: Boolean, code: String, message: String) {
        if (!condition) throw CommandFailure(code, message)
    }

    private fun failure(code: String, message: String): JSONObject = JSONObject().put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))
}
