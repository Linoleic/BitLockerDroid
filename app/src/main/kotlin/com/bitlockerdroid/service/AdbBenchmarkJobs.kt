package com.bitlockerdroid.service

import android.content.Context
import com.bitlockerdroid.BuildConfig
import com.bitlockerdroid.R
import org.json.JSONArray
import org.json.JSONObject
import com.bitlockerdroid.util.BenchmarkEngine
import com.bitlockerdroid.util.BenchmarkResult
import com.bitlockerdroid.util.BenchmarkTestType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID

/** Process-wide controller for the single ADB benchmark job. */
object AdbBenchmarkJobs {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var active: JobRecord? = null
    private var latest: JobRecord? = null

    private data class Round(val index: Int, val warmup: Boolean, val result: BenchmarkResult)

    private class JobRecord(
        val id: String,
        val owner: String,
        val appName: String,
        val core: DislockerCore,
        val write: Boolean,
        val samples: Int,
        val authorized: () -> Boolean
    ) {
        @Volatile var state = "queued"
        @Volatile var phase = "Queued"
        @Volatile var progress = 0f
        @Volatile var errorCode: String? = null
        @Volatile var worker: Job? = null
        val rounds = mutableListOf<Round>()
    }

    fun start(
        context: Context,
        owner: String,
        core: DislockerCore,
        write: Boolean,
        samples: Int,
        isAuthorized: () -> Boolean
    ): JSONObject {
        require(owner.isNotBlank()) { "Invalid owner" }
        require(samples in 1..30) { "Samples must be 1..30" }
        checkAuthorized(isAuthorized)
        check(!core.isClosed) { "Session unavailable" }
        val appContext = context.applicationContext
        val record = JobRecord(UUID.randomUUID().toString(), owner, appContext.getString(R.string.app_name),
            core, write, samples, isAuthorized)
        synchronized(lock) {
            check(active == null) { "Benchmark busy" }
            active = record
            latest = record
            val worker = scope.launch(start = CoroutineStart.LAZY) { execute(record, appContext) }
            record.worker = worker
            worker.invokeOnCompletion {
                synchronized(lock) {
                    if (record.state in setOf("queued", "running", "cancelling")) {
                        record.phase = "Cancelled"
                        record.state = "cancelled"
                    }
                    if (active === record) active = null
                }
            }
            worker.start()
        }
        return snapshot(record)
    }

    fun status(owner: String, jobId: String?): JSONObject {
        if (jobId != null) return snapshot(find(owner, jobId))
        val record = synchronized(lock) { latest?.takeIf { it.owner == owner } }
        return record?.let(::snapshot) ?: JSONObject().put("state", "idle")
    }

    fun cancel(owner: String, jobId: String): JSONObject {
        val record = find(owner, jobId)
        synchronized(lock) {
            if (record.state == "queued" || record.state == "running") {
                record.state = "cancelling"
                record.phase = "Cancelling"
                record.worker?.cancel()
            }
        }
        return snapshot(record)
    }

    fun export(owner: String, jobId: String): JSONObject {
        val record = find(owner, jobId)
        check(record.state == "succeeded") { "Benchmark incomplete" }
        val roundsJson = JSONArray()
        synchronized(record.rounds) {
            record.rounds.forEach { roundsJson.put(resultJson(it)) }
        }
        return JSONObject()
            .put("job_id", record.id)
            .put("state", record.state)
            .put("mode", if (record.core.devicePath.startsWith("usb://")) "non-root" else "root")
            .put("write", record.write)
            .put("page_cache", "preserve")
            .put("throughput_unit", "MiB/s")
            .put("app_name", record.appName)
            .put("app_version", BuildConfig.VERSION_NAME)
            .put("app_version_code", BuildConfig.VERSION_CODE)
            .put("build_type", BuildConfig.BUILD_TYPE)
            .put("warmup_rounds", 1)
            .put("samples", record.samples)
            .put("volume_path", record.core.devicePath)
            .put("volume_guid", runCatching { record.core.volumeGuid }.getOrNull() ?: JSONObject.NULL)
            .put("volume_offset", record.core.offset)
            .put("volume_size_bytes", record.core.info.volumeSize)
            .put("rounds", roundsJson)
    }

    fun revoke(owner: String) {
        val record = synchronized(lock) { active?.takeIf { it.owner == owner } } ?: return
        synchronized(lock) {
            if (active === record && (record.state == "queued" || record.state == "running")) {
                record.state = "cancelling"
                record.phase = "Cancelling"
                record.worker?.cancel()
            }
        }
    }

    fun isRunning(): Boolean = synchronized(lock) { active != null }

    private suspend fun execute(record: JobRecord, context: Context) {
        try {
            checkAuthorized(record.authorized)
            check(!record.core.isClosed) { "Session unavailable" }
            record.state = "running"
            val tests = if (record.write) BenchmarkTestType.ALL else BenchmarkTestType.READ_ONLY
            for (index in 0..record.samples) {
                checkAuthorized(record.authorized)
                check(!record.core.isClosed) { "Session unavailable" }
                val warmup = index == 0
                record.phase = if (warmup) "Warmup" else "Sample $index/${record.samples}"
                val result = BenchmarkEngine.runBenchmark(record.core, tests, context) { phase, fraction ->
                    record.worker?.let { if (!it.isActive) throw CancellationException("Benchmark cancelled") }
                    checkAuthorized(record.authorized)
                    check(!record.core.isClosed) { "Session unavailable" }
                    record.phase = phase
                    record.progress = ((index + fraction.coerceIn(0f, 1f)) / (record.samples + 1)).coerceIn(0f, 1f)
                }
                checkAuthorized(record.authorized)
                check(!record.core.isClosed) { "Session unavailable" }
                check(valid(result, record.write)) { "Benchmark result incomplete" }
                synchronized(record.rounds) { record.rounds.add(Round(index, warmup, result)) }
            }
            record.progress = 1f
            record.phase = "Complete"
            record.state = "succeeded"
        } catch (_: CancellationException) {
            record.state = "cancelled"
            record.phase = "Cancelled"
        } catch (e: IllegalStateException) {
            record.errorCode = if (record.state == "cancelling") "cancelled" else "unavailable"
            record.state = if (record.state == "cancelling") "cancelled" else "failed"
            record.phase = if (record.state == "cancelled") "Cancelled" else "Failed"
        } catch (_: Exception) {
            record.errorCode = "benchmark_failed"
            record.state = "failed"
            record.phase = "Failed"
        }
    }

    private fun valid(result: BenchmarkResult, write: Boolean): Boolean {
        fun ok(value: Double?) = value != null && value.isFinite() && value > 0.0
        return ok(result.sequentialReadMbPerSec) && ok(result.peakReadMbPerSec) &&
            ok(result.random4kLatencyMs) && ok(result.random4kIops) &&
            (!write || (ok(result.sequentialWriteMbPerSec) && ok(result.peakWriteMbPerSec) &&
                ok(result.random4kWriteLatencyMs) && ok(result.random4kWriteIops)))
    }

    private fun resultJson(round: Round) = JSONObject()
        .put("round", round.index)
        .put("warmup", round.warmup)
        .put("sequential_read_mb_s", round.result.sequentialReadMbPerSec)
        .put("peak_read_mb_s", round.result.peakReadMbPerSec)
        .put("random_4k_read_latency_ms", round.result.random4kLatencyMs)
        .put("random_4k_read_iops", round.result.random4kIops)
        .put("sequential_write_mb_s", round.result.sequentialWriteMbPerSec ?: JSONObject.NULL)
        .put("peak_write_mb_s", round.result.peakWriteMbPerSec ?: JSONObject.NULL)
        .put("random_4k_write_latency_ms", round.result.random4kWriteLatencyMs ?: JSONObject.NULL)
        .put("random_4k_write_iops", round.result.random4kWriteIops ?: JSONObject.NULL)
        .put("usb_link_speed_mbps", round.result.usbLinkSpeedMbps ?: JSONObject.NULL)
        .put("usb_speed", round.result.usbSpeedDesc)

    private fun find(owner: String, jobId: String): JobRecord = synchronized(lock) {
        (active?.takeIf { it.id == jobId && it.owner == owner }
            ?: latest?.takeIf { it.id == jobId && it.owner == owner })
            ?: throw IllegalArgumentException("Benchmark job not found")
    }

    private fun snapshot(record: JobRecord): JSONObject = JSONObject()
        .put("job_id", record.id)
        .put("state", record.state)
        .put("phase", record.phase)
        .put("progress", record.progress.toDouble())
        .also { record.errorCode?.let { code -> it.put("error", code) } }

    private fun checkAuthorized(check: () -> Boolean) {
        if (!runCatching(check).getOrDefault(false)) throw IllegalStateException("Authorization or session unavailable")
    }
}
