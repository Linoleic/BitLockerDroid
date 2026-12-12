package com.bitlockerdroid.cli

import org.json.JSONObject
import java.util.Base64
import kotlin.system.exitProcess

/** Runs under app_process as the caller, outside the Android application process. */
object Bld {
    private const val HELP = """Usage: bld COMMAND
  help | version | status | doctor | auth status
  device list | scan | info DEVICE_ID | eject DEVICE_ID
  volume list | info VOLUME_ID | unlock VOLUME_ID | close VOLUME_ID
  config get [mode|hardware-aes|hardware-sha]
  config set mode root|non-root
  config set hardware-aes|hardware-sha on|off
  bench run VOLUME_ID [--profile quick|standard] [--warmup 0..8] [--samples 1..30] [--seed N] [--write]
  bench status [JOB_ID] | cancel JOB_ID | export JOB_ID
  bench crypto [--rounds 1..1048576]
  log export

Use exact IDs from list commands. Benchmarks are read-only unless --write is present.
Changing mode restarts the app and revokes access. Hardware switches last until the app restarts.
Output: JSON, except help and plain text log export. Redirect stdout to save a report."""

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            val output = execute(args.toList(), ::request)
            print(output)
            if (!output.endsWith('\n') && args.firstOrNull() != "log") println()
            // Flush stdout and exit this standalone process promptly. Returning from main
            // can leave app_process waiting for runtime threads after the response.
            exitProcess(if (System.out.checkError()) 1 else 0)
        } catch (e: IllegalArgumentException) {
            System.err.println("Invalid arguments. Run bld help for usage.")
            exitProcess(2)
        } catch (e: Exception) {
            System.err.println(e.message ?: "Command failed")
            exitProcess(1)
        }
    }

    internal fun execute(args: List<String>, call: (String, List<String>) -> JSONObject): String {
        if (args.isEmpty() || args == listOf("help") || args == listOf("--help")) return HELP
        if (args == listOf("version")) {
            val status = call("status", emptyList())
            return JSONObject().put("version", status.getString("version"))
                .put("version_code", status.getInt("version_code"))
                .put("api_version", status.getInt("api_version")).toString()
        }
        if (args == listOf("log", "export")) return exportLog(call)
        require(args.none { it.isBlank() } && '.' !in args.first())
        val command = args.take(2).joinToString(".")
        val params = args.drop(2)
        val extras = mutableListOf<String>()
        fun target() {
            val id = params.firstOrNull()
            require(!id.isNullOrBlank() && !id.startsWith("-"))
            extras += "target_base64:s:" + Base64.getUrlEncoder().encodeToString(id.toByteArray())
        }
        when (command) {
            "status", "doctor", "auth.status", "device.list", "device.scan", "volume.list" -> require(params.isEmpty())
            "volume.info", "volume.unlock", "volume.close", "device.info", "device.eject" -> {
                require(params.size == 1)
                target()
            }
            "config.get", "config.set" -> {
                val set = command == "config.set"
                require(if (set) params.size == 2 else params.size <= 1)
                params.firstOrNull()?.let { key ->
                    val values = when (key) {
                        "mode" -> setOf("root", "non-root")
                        "hardware-aes", "hardware-sha" -> setOf("on", "off")
                        else -> throw IllegalArgumentException()
                    }
                    extras += "key:s:$key"
                    if (set) {
                        require(params[1] in values)
                        extras += "value:s:${params[1]}"
                    }
                }
            }
            "bench.run" -> {
                target()
                val rest = params.drop(1).iterator()
                val seen = mutableSetOf<String>()
                while (rest.hasNext()) {
                    val flag = rest.next()
                    require(seen.add(flag))
                    if (flag == "--write") {
                        extras += "write:b:true"
                        continue
                    }
                    require(rest.hasNext())
                    val value = rest.next()
                    extras += when (flag) {
                        "--profile" -> {
                            require(value == "quick" || value == "standard")
                            "profile:s:$value"
                        }
                        "--samples" -> integer("samples", value, 1..30)
                        "--warmup" -> integer("warmup", value, 0..8)
                        "--seed" -> integer("seed", value, 0..Int.MAX_VALUE)
                        else -> throw IllegalArgumentException()
                    }
                }
            }
            "bench.crypto" -> if (params.isNotEmpty()) {
                require(params.size == 2 && params.first() == "--rounds")
                extras += integer("rounds", params.last(), 1..1048576)
            }
            "bench.status", "bench.cancel", "bench.export" -> {
                require(params.size == 1 || (params.isEmpty() && command == "bench.status"))
                params.firstOrNull()?.let {
                    require(it.matches(Regex("[a-zA-Z0-9_-]+")))
                    extras += "job_id:s:$it"
                }
            }
            else -> throw IllegalArgumentException()
        }
        return call(command, extras).toString()
    }

    private fun integer(key: String, text: String, range: IntRange): String {
        val value = text.toIntOrNull()
        require(value != null && value in range)
        return "$key:i:$value"
    }

    private fun exportLog(call: (String, List<String>) -> JSONObject): String = buildString {
        var snapshot: String? = null
        while (true) {
            val extras = mutableListOf("offset:i:$length")
            snapshot?.let { extras += "snapshot_id:s:$it" }
            val page = call("log.export", extras)
            val id = page.getString("snapshot_id")
            check(snapshot == null || id == snapshot) { "Log snapshot changed" }
            snapshot = id
            val text = page.getString("text")
            append(text)
            if (page.isNull("next_offset")) break
            check(text.isNotEmpty() && page.getInt("next_offset") == length) { "Invalid log page" }
        }
    }

    private fun request(command: String, extras: List<String>): JSONObject {
        // Pass arguments directly, never through a shell interpreter. The provider enforces
        // the caller UID, device scope and capabilities on every invocation.
        val argv = mutableListOf("/system/bin/timeout", "120", "/system/bin/content", "call",
            "--uri", "content://com.bitlockerdroid.commands", "--method", "adb_command", "--arg", command)
        for (extra in extras) argv.addAll(listOf("--extra", extra))
        val builder = ProcessBuilder(argv).redirectError(ProcessBuilder.Redirect.INHERIT)
        builder.environment().apply {
            remove("CLASSPATH")
            put("PATH", "/system/bin")
        }
        val process = builder.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { "ADB provider call failed or timed out" }
        return decode(output.trim())
    }

    internal fun decode(output: String): JSONObject {
        val prefix = "Result: Bundle[{json_base64="
        check(output.startsWith(prefix) && output.endsWith("}]")) { "Missing command response" }
        val response = try {
            val bytes = Base64.getUrlDecoder().decode(output.substring(prefix.length, output.length - 2))
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
            error("Invalid command response")
        }
        if (!response.getBoolean("ok")) error(response.toString())
        return response.getJSONObject("data")
    }
}
