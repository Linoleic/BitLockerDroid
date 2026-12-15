package com.bitlockerdroid.service

import android.content.Context
import com.bitlockerdroid.BuildConfig
import com.bitlockerdroid.R
import org.json.JSONArray
import org.json.JSONObject
import com.bitlockerdroid.util.BenchmarkEngine
import com.bitlockerdroid.util.BenchmarkResult
import com.bitlockerdroid.util.BenchmarkPlan
import com.bitlockerdroid.util.BenchmarkFailure
import com.bitlockerdroid.util.Measurements
import com.bitlockerdroid.util.BENCH_READ_CHUNK
import com.bitlockerdroid.util.BENCH_WRITE_CHUNK
import com.bitlockerdroid.util.BLOCK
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


    private class JobRecord(
        val id: String,
        val owner: String,
        val appName: String,
        val core: DislockerCore,
        val write: Boolean,
        val plan: BenchmarkPlan,
        val authorized: () -> Boolean
    ) {
        @Volatile var state = "queued"
        @Volatile var phase = "Queued"
        @Volatile var progress = 0f
        @Volatile var errorCode: String? = null
        @Volatile var worker: Job? = null
        @Volatile var report: BenchmarkEngine.Report? = null
    }

    fun start(
        context: Context,
        owner: String,
        core: DislockerCore,
        write: Boolean,
        plan: BenchmarkPlan,
        isAuthorized: () -> Boolean
    ): JSONObject {
        require(owner.isNotBlank()) { "Invalid owner" }
        checkAuthorized(isAuthorized)
        check(!core.isClosed) { "Session unavailable" }
        val appContext = context.applicationContext
        val record = JobRecord(UUID.randomUUID().toString(), owner, appContext.getString(R.string.app_name),
            core, write, plan, isAuthorized)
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
        val report = checkNotNull(record.report)
        val plan = record.plan
        val roundsJson = JSONArray()
        for (round in report.rounds) {
            roundsJson.put(resultJson(BenchmarkEngine.result(round.data), report.summary)
                .put("round", round.index).put("warmup", round.warmup)
                .put("measurements", raw(round.data, true)))
        }
        return JSONObject()
            .put("schema_version", 2)
            .put("benchmark_version", BenchmarkPlan.VERSION)
            .put("profile", plan.profile)
            .put("seed", plan.seed)
            .put("read_pattern", "rotating")
            .put("random_region_bytes", plan.regionBytes)
            .put("queue_depth", 1)
            .put("sector_bytes", record.core.info.sectorSize)
            .put("sequential_read_chunk_bytes", BENCH_READ_CHUNK)
            .put("sequential_write_chunk_bytes", BENCH_WRITE_CHUNK)
            .put("random_block_bytes", BLOCK)
            .put("verification", if (record.write) "passed" else "not_applicable")
            .put("setup_write_bytes", if (record.write) plan.regionBytes else 0)
            .put("summary", resultJson(report.summary, report.summary).put("measurements", raw(report.totals, false)))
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
            .put("warmup_rounds", plan.warmup)
            .put("samples", plan.samples)
            .put("volume_path", record.core.devicePath)
            .put("volume_guid", runCatching { record.core.volumeGuid }.getOrNull() ?: JSONObject.NULL)
            .put("volume_offset", record.core.offset)
            .put("volume_size_bytes", record.core.info.volumeSize)
            .put("rounds", roundsJson)
    }

    fun revoke(owner: String) {
        val record = synchronized(lock) {
            if (active?.owner != owner && latest?.owner == owner) latest = null
            active?.takeIf { it.owner == owner }
        } ?: return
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
            synchronized(lock) {
                if (record.state == "cancelling") throw CancellationException()
                record.state = "running"
            }
            val tests = if (record.write) BenchmarkTestType.ALL else BenchmarkTestType.READ_ONLY
            val report = BenchmarkEngine.execute(record.core, tests, context, record.plan) { phase, fraction ->
                checkAuthorized(record.authorized)
                record.phase = phase
                record.progress = fraction
            }
            checkAuthorized(record.authorized)
            check(!record.core.isClosed) { "Session unavailable" }
            synchronized(lock) {
                if (record.state == "cancelling") throw CancellationException()
                record.report = report
                record.progress = 1f
                record.phase = "Complete"
                record.state = "succeeded"
            }
        } catch (error: Exception) {
            synchronized(lock) {
                val code = when {
                    error.suppressed.isNotEmpty() -> "cleanup_failed"
                    error is BenchmarkFailure -> error.code
                    error is CancellationException -> "cancelled"
                    error is IllegalStateException -> "unavailable"
                    else -> "benchmark_failed"
                }
                record.errorCode = code
                record.phase = if (code == "cancelled") "Cancelled" else "Failed"
                record.state = if (code == "cancelled") "cancelled" else "failed"
            }
        }
    }

    private fun raw(data: Measurements, offsets: Boolean) = JSONObject().apply {
        for ((test, m) in data) {
            put(test.id, JSONObject().apply {
                put("bytes", m.bytes)
                put("elapsed_ns", m.elapsedNs)
                put("sync_ns", m.syncNs)
                if (offsets) put("offset_bytes", m.offset)
                if (m.latenciesNs.isNotEmpty()) {
                    put("operations", m.latenciesNs.size)
                    put("latency_ns", JSONObject(m.percentiles()))
                }
            })
        }
    }

    private fun resultJson(result: BenchmarkResult, link: BenchmarkResult) = JSONObject()
        .put("sequential_read_mb_s", result.sequentialReadMbPerSec)
        .put("peak_read_mb_s", result.peakReadMbPerSec)
        .put("random_4k_read_latency_ms", result.random4kLatencyMs)
        .put("random_4k_read_iops", result.random4kIops)
        .put("sequential_write_mb_s", result.sequentialWriteMbPerSec ?: JSONObject.NULL)
        .put("peak_write_mb_s", result.peakWriteMbPerSec ?: JSONObject.NULL)
        .put("random_4k_write_latency_ms", result.random4kWriteLatencyMs ?: JSONObject.NULL)
        .put("random_4k_write_iops", result.random4kWriteIops ?: JSONObject.NULL)
        .put("usb_link_speed_mbps", link.usbLinkSpeedMbps ?: JSONObject.NULL)
        .put("usb_max_speed_mbps", link.usbLink?.maximum ?: JSONObject.NULL)
        .put("usb_speed_limited", link.usbLink?.limited ?: JSONObject.NULL)
        .put("usb_speed_estimated", link.usbLink?.estimated ?: JSONObject.NULL)
        .put("usb_transport", link.usbLink?.transport ?: JSONObject.NULL)
        .put("usb_speed", link.usbSpeedDesc)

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
