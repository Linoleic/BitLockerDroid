package com.bitlockerdroid.util

import android.content.Context
import com.bitlockerdroid.R
import com.bitlockerdroid.ntfs.VolumeWriter
import com.bitlockerdroid.service.DislockerCore
import com.bitlockerdroid.service.VolumeWriteState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlinx.coroutines.ensureActive

enum class BenchmarkTestType(val id: String, val isWrite: Boolean) {
    SEQ_READ("seq_read", false),
    SEQ_WRITE("seq_write", true),
    RAND_4K_READ("rand_4k_read", false),
    RAND_4K_WRITE("rand_4k_write", true);

    companion object {
        fun fromId(id: String): BenchmarkTestType? {
            val clean = id.trim().lowercase()
            return when (clean) {
                "seq_read", "read" -> SEQ_READ
                "seq_write", "write" -> SEQ_WRITE
                "rand_read", "rand_4k_read", "4k_read" -> RAND_4K_READ
                "rand_write", "rand_4k_write", "4k_write" -> RAND_4K_WRITE
                else -> values().find { it.id.equals(clean, ignoreCase = true) }
            }
        }

        val ALL = setOf(SEQ_READ, SEQ_WRITE, RAND_4K_READ, RAND_4K_WRITE)
        val READ_ONLY = setOf(SEQ_READ, RAND_4K_READ)
        val WRITE_ONLY = setOf(SEQ_WRITE, RAND_4K_WRITE)
    }
}

data class BenchmarkResult(
    val sequentialReadMbPerSec: Double? = null,
    val peakReadMbPerSec: Double? = null,
    val sequentialWriteMbPerSec: Double? = null,
    val peakWriteMbPerSec: Double? = null,
    val random4kLatencyMs: Double? = null, // Read latency
    val random4kIops: Double? = null,      // Read IOPS
    val random4kWriteLatencyMs: Double? = null,
    val random4kWriteIops: Double? = null,
    val usbLink: com.bitlockerdroid.usb.UsbLink? = null,
    val usbLinkSpeedMbps: Int? = null,
    val usbSpeedDesc: String = "",
    val assessment: String = ""
)

/** A rerun invalidates its own rows immediately, even if it later fails or is cancelled. */
internal data class BenchmarkRows(private val results: Map<BenchmarkTestType, BenchmarkResult> = emptyMap()) {
    operator fun get(test: BenchmarkTestType) = results[test]
    fun starting(tests: Set<BenchmarkTestType>) = BenchmarkRows(results - tests)
    fun completed(tests: Set<BenchmarkTestType>, result: BenchmarkResult) =
        BenchmarkRows(results + tests.associateWith { result })
}

object BenchmarkEngine {
    private val benchmarkLock = Mutex()

    // Also exclude process-wide crypto changes and mode handoffs during UI benchmarks.
    internal fun <T> whileIdle(block: () -> T): T {
        check(benchmarkLock.tryLock()) { "A benchmark is already running" }
        try {
            return block()
        } finally {
            benchmarkLock.unlock()
        }
    }

    fun detectUsbSpeed(devicePath: String): Int? {
        return DeviceIdentity.detectUsbSpeed(devicePath)
    }

    internal fun <T> withTemporaryWriteFile(
        writer: VolumeWriter,
        writes: VolumeWriteState,
        name: String,
        measure: (VolumeWriteState.Ticket) -> T
    ): T? {
        val path = "/$name"
        val ticket = try {
            writes.begin(path)
        } catch (_: IOException) {
            return null
        }
        var created = false
        var failure: Exception? = null
        var cleanupFailure: Exception? = null
        try {
            if (writer.createFile("/", name, false) < 0) return null
            created = true
            return measure(ticket)
        } catch (error: Exception) {
            failure = error
            throw error
        } finally {
            try {
                if (created) {
                    writes.syncing(ticket)
                    if (!writer.delete(path)) throw BenchmarkFailure("cleanup_failed", "Could not remove the benchmark file")
                    if (!writer.sync()) throw BenchmarkFailure("cleanup_failed", "Could not sync removal of the benchmark file")
                }
            } catch (error: Exception) {
                cleanupFailure = error
                if (failure == null) throw error
                failure.addSuppressed(error)
            } finally {
                // Once removal is synced, measurement errors belong only to the benchmark.
                val pendingError = if (created) cleanupFailure else failure?.takeUnless { it is CancellationException }
                writes.finish(ticket, pendingError)
            }
        }
    }

    // Legacy callers already schedule individual rounds externally.
    suspend fun runBenchmark(
        core: DislockerCore, selectedTests: Set<BenchmarkTestType> = BenchmarkTestType.ALL,
        context: Context? = null, onProgress: (String, Float) -> Unit
    ) = runPlan(core, selectedTests, context, BenchmarkPlan.create(warmup = 0, samples = 1), onProgress = onProgress)

    suspend fun runPlan(
        core: DislockerCore, selectedTests: Set<BenchmarkTestType>, context: Context?,
        plan: BenchmarkPlan, onProgress: (String, Float) -> Unit
    ) = execute(core, selectedTests, context, plan, onProgress).summary

    internal data class Report(
        val rounds: List<BenchmarkRound>, val totals: Measurements, val summary: BenchmarkResult
    )

    internal suspend fun execute(
        core: DislockerCore, tests: Set<BenchmarkTestType>, context: Context?,
        plan: BenchmarkPlan, onProgress: (String, Float) -> Unit
    ): Report = withContext(Dispatchers.IO) {
        whileIdle {
            val rounds = BenchmarkRunner(plan, tests, core.info.volumeSize, core.info.sectorSize,
                { offset, size -> NativeBridge.nativeRead(core.handle, offset, size) },
                core.pendingWrites, if (tests.any { it.isWrite }) core.writer else null,
                { core.invalidateLocalCacheOnly(); core.reader }, core::invalidateCache,
                { ensureActive(); check(!core.isClosed) { "Volume closed" } }
            ) { test, verifying, fraction ->
                val resource = if (verifying) R.string.benchmark_verifying else when (test) {
                    BenchmarkTestType.SEQ_READ -> R.string.benchmark_step_seq
                    BenchmarkTestType.SEQ_WRITE -> R.string.benchmark_step_write
                    BenchmarkTestType.RAND_4K_READ -> R.string.benchmark_step_4k
                    BenchmarkTestType.RAND_4K_WRITE -> R.string.benchmark_step_4k_write
                    null -> R.string.benchmark_preparing
                }
                onProgress(context?.getString(resource) ?: test?.id.orEmpty(), fraction)
            }.run()
            val totals = aggregate(rounds)
            val link = DeviceIdentity.detectUsbLink(core.devicePath)
            val summary = result(totals).copy(
                usbLink = link,
                usbLinkSpeedMbps = link?.speed,
                usbSpeedDesc = DeviceIdentity.formatUsbProtocol(link?.speed, context)
            )
            onProgress(context?.getString(R.string.benchmark_done) ?: "Benchmark completed", 1f)
            Report(rounds, totals, summary)
        }
    }

    internal fun result(data: Measurements) = BenchmarkResult(
        sequentialReadMbPerSec = data[BenchmarkTestType.SEQ_READ]?.mibPerSec,
        peakReadMbPerSec = data[BenchmarkTestType.SEQ_READ]?.peakMiB,
        sequentialWriteMbPerSec = data[BenchmarkTestType.SEQ_WRITE]?.mibPerSec,
        peakWriteMbPerSec = data[BenchmarkTestType.SEQ_WRITE]?.peakMiB,
        random4kLatencyMs = data[BenchmarkTestType.RAND_4K_READ]?.latencyMs,
        random4kIops = data[BenchmarkTestType.RAND_4K_READ]?.iops,
        random4kWriteLatencyMs = data[BenchmarkTestType.RAND_4K_WRITE]?.latencyMs,
        random4kWriteIops = data[BenchmarkTestType.RAND_4K_WRITE]?.iops
    )
}
