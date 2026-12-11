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
import kotlin.random.Random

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
    val usbLinkSpeedMbps: Int? = null,
    val usbSpeedDesc: String = "",
    val assessment: String = ""
) {
    fun mergeWith(newer: BenchmarkResult): BenchmarkResult {
        return BenchmarkResult(
            sequentialReadMbPerSec = newer.sequentialReadMbPerSec ?: this.sequentialReadMbPerSec,
            peakReadMbPerSec = newer.peakReadMbPerSec ?: this.peakReadMbPerSec,
            sequentialWriteMbPerSec = newer.sequentialWriteMbPerSec ?: this.sequentialWriteMbPerSec,
            peakWriteMbPerSec = newer.peakWriteMbPerSec ?: this.peakWriteMbPerSec,
            random4kLatencyMs = newer.random4kLatencyMs ?: this.random4kLatencyMs,
            random4kIops = newer.random4kIops ?: this.random4kIops,
            random4kWriteLatencyMs = newer.random4kWriteLatencyMs ?: this.random4kWriteLatencyMs,
            random4kWriteIops = newer.random4kWriteIops ?: this.random4kWriteIops,
            usbLinkSpeedMbps = newer.usbLinkSpeedMbps ?: this.usbLinkSpeedMbps,
            usbSpeedDesc = if (newer.usbSpeedDesc.isNotEmpty()) newer.usbSpeedDesc else this.usbSpeedDesc,
            assessment = if (newer.assessment.isNotEmpty()) newer.assessment else this.assessment
        )
    }
}

object BenchmarkEngine {
    private val benchmarkLock = Mutex()

    fun detectUsbSpeed(devicePath: String): Int? {
        return DeviceIdentity.detectUsbSpeed(devicePath)
    }

    suspend fun testSequentialRead(
        core: DislockerCore,
        context: Context? = null,
        onProgress: (phase: String, progress: Float) -> Unit
    ): Pair<Double, Double> = withContext(Dispatchers.IO) {
        val volumeSize = core.info.volumeSize
        val sectorSize = core.info.sectorSize.coerceAtLeast(512)
        val stepSeq = context?.getString(R.string.benchmark_step_seq) ?: "Testing sequential read…"
        onProgress(stepSeq, 0.05f)
        val chunkSize = 512 * 1024
        val numChunks = 32 // 16 MB total
        var totalBytesRead = 0L
        val startOffset = 64L * sectorSize
        var peakChunkMbPerSec = 0.0

        val seqStartNano = System.nanoTime()
        for (i in 0 until numChunks) {
            val offset = startOffset + (i.toLong() * chunkSize)
            if (offset + chunkSize > volumeSize) break
            val chunkStart = System.nanoTime()
            val buf = NativeBridge.nativeRead(core.handle, offset, chunkSize)
            val chunkElapsedSec = (System.nanoTime() - chunkStart) / 1_000_000_000.0
            if (buf != null) {
                totalBytesRead += buf.size
                if (chunkElapsedSec > 0) {
                    val rate = (buf.size.toDouble() / (1024.0 * 1024.0)) / chunkElapsedSec
                    if (rate > peakChunkMbPerSec) peakChunkMbPerSec = rate
                }
            }
            if ((i + 1) % 8 == 0 || i == numChunks - 1) {
                val curProgress = 0.05f + (0.90f * (i + 1) / numChunks)
                val readMb = (i + 1) * 512 / 1024
                val seqProgressMsg = context?.getString(R.string.benchmark_step_seq_progress, readMb, 16)
                    ?: "Testing sequential read ($readMb MB / 16 MB)…"
                onProgress(seqProgressMsg, curProgress)
            }
        }
        val seqElapsedSec = (System.nanoTime() - seqStartNano) / 1_000_000_000.0
        val avgSpeed = if (seqElapsedSec > 0 && totalBytesRead > 0) {
            (totalBytesRead.toDouble() / (1024.0 * 1024.0)) / seqElapsedSec
        } else 0.0
        val peakSpeed = maxOf(avgSpeed, peakChunkMbPerSec)
        Pair(avgSpeed, peakSpeed)
    }

    suspend fun testSequentialWrite(
        core: DislockerCore,
        context: Context? = null,
        onProgress: (phase: String, progress: Float) -> Unit
    ): Pair<Double, Double>? = withContext(Dispatchers.IO) {
        val writer = core.writer ?: return@withContext null
        if (!writer.isMounted) return@withContext null

        val stepWrite = context?.getString(R.string.benchmark_step_write) ?: "Testing sequential write…"
        onProgress(stepWrite, 0.05f)
        val writeChunkSize = 256 * 1024
        val numWriteChunks = 32 // 8 MB total
        val testFileName = ".benchmark_tmp_seq_${System.currentTimeMillis()}.bin"
        val writePayload = ByteArray(writeChunkSize) { 0x5A }
        var peakChunkMbPerSec = 0.0

        try {
            withTemporaryWriteFile(writer, core.pendingWrites, testFileName) { ticket ->
                var totalWritten = 0L
                val writeStartNano = System.nanoTime()
                for (i in 0 until numWriteChunks) {
                    val curOff = i.toLong() * writeChunkSize
                    val chunkStart = System.nanoTime()
                    val w = writer.write("/$testFileName", curOff, writePayload, writeChunkSize)
                    val chunkElapsedSec = (System.nanoTime() - chunkStart) / 1_000_000_000.0
                    check(w == writeChunkSize.toLong()) { "Incomplete sequential benchmark write" }
                    totalWritten += w
                    if (chunkElapsedSec > 0) {
                        val rate = (w.toDouble() / (1024.0 * 1024.0)) / chunkElapsedSec
                        if (rate > peakChunkMbPerSec) peakChunkMbPerSec = rate
                    }
                    if ((i + 1) % 8 == 0 || i == numWriteChunks - 1) {
                        val curProgress = 0.05f + (0.90f * (i + 1) / numWriteChunks)
                        val writeMb = (i + 1) * 256 / 1024
                        val writeProgressMsg = context?.getString(R.string.benchmark_step_write_progress, writeMb, 8)
                            ?: "Testing sequential write ($writeMb MB / 8 MB)…"
                        onProgress(writeProgressMsg, curProgress)
                    }
                }
                core.pendingWrites.syncing(ticket)
                check(writer.sync()) { "Sequential benchmark sync failed" }
                val writeElapsedSec = (System.nanoTime() - writeStartNano) / 1_000_000_000.0
                val avgSpeed = if (writeElapsedSec > 0 && totalWritten > 0) {
                    (totalWritten.toDouble() / (1024.0 * 1024.0)) / writeElapsedSec
                } else 0.0
                val peakSpeed = maxOf(avgSpeed, peakChunkMbPerSec)
                Pair(avgSpeed, peakSpeed)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            android.util.Log.w("BenchmarkEngine", "Sequential write benchmark failed: ${e.message}")
            null
        } finally {
            core.invalidateCache()
        }
    }

    suspend fun testRandom4kRead(
        core: DislockerCore,
        context: Context? = null,
        onProgress: (phase: String, progress: Float) -> Unit
    ): Pair<Double, Double> = withContext(Dispatchers.IO) {
        val volumeSize = core.info.volumeSize
        val sectorSize = core.info.sectorSize.coerceAtLeast(512)
        val startOffset = 64L * sectorSize
        val step4k = context?.getString(R.string.benchmark_step_4k) ?: "Testing 4K random read latency…"
        onProgress(step4k, 0.05f)
        val numRandomReads = 50
        val randomChunkSize = 4096
        val maxOffset = (volumeSize - randomChunkSize).coerceAtLeast(startOffset)
        var totalRandomTimeMs = 0.0
        var successfulRandomReads = 0

        for (i in 0 until numRandomReads) {
            val randCluster = Random.nextLong(startOffset / 4096, (maxOffset / 4096).coerceAtLeast(startOffset / 4096 + 1))
            val randOffset = (randCluster * 4096).coerceIn(startOffset, maxOffset)
            val t0 = System.nanoTime()
            val buf = NativeBridge.nativeRead(core.handle, randOffset, randomChunkSize)
            val t1 = System.nanoTime()
            if (buf != null) {
                totalRandomTimeMs += (t1 - t0) / 1_000_000.0
                successfulRandomReads++
            }
            if ((i + 1) % 25 == 0 || i == numRandomReads - 1) {
                val curProgress = 0.05f + (0.90f * (i + 1) / numRandomReads)
                val randProgressMsg = context?.getString(R.string.benchmark_step_4k_progress, i + 1, numRandomReads)
                    ?: "Testing 4K random read latency (${i + 1}/$numRandomReads)…"
                onProgress(randProgressMsg, curProgress)
            }
        }

        val avgLatencyMs = if (successfulRandomReads > 0) totalRandomTimeMs / successfulRandomReads else 0.0
        val iops = if (avgLatencyMs > 0) 1000.0 / avgLatencyMs else 0.0
        Pair(avgLatencyMs, iops)
    }

    suspend fun testRandom4kWrite(
        core: DislockerCore,
        context: Context? = null,
        onProgress: (phase: String, progress: Float) -> Unit
    ): Pair<Double, Double>? = withContext(Dispatchers.IO) {
        val writer = core.writer ?: return@withContext null
        if (!writer.isMounted) return@withContext null

        val step4kWrite = context?.getString(R.string.benchmark_step_4k_write) ?: "Testing 4K random write…"
        onProgress(step4kWrite, 0.05f)

        val numRandomWrites = 25
        val randomChunkSize = 4096
        val testFileName = ".benchmark_tmp_rnd_${System.currentTimeMillis()}.bin"
        val testFileSize = 256 * 1024L // 256 KB file space
        val payload = ByteArray(randomChunkSize) { 0x3C }

        try {
            withTemporaryWriteFile(writer, core.pendingWrites, testFileName) { ticket ->
                // Pre-fill file with zeros to allocate space
                val initBuf = ByteArray(testFileSize.toInt()) { 0 }
                check(writer.write("/$testFileName", 0L, initBuf, initBuf.size) == initBuf.size.toLong()) { "Could not allocate benchmark file" }
                check(writer.sync()) { "Benchmark file allocation sync failed" }

                var totalRandomTimeMs = 0.0
                var successfulRandomWrites = 0
                val maxSlots = (testFileSize / randomChunkSize).toInt().coerceAtLeast(1)

                for (i in 0 until numRandomWrites) {
                    val randSlot = Random.nextInt(0, maxSlots)
                    val randOffset = randSlot.toLong() * randomChunkSize

                    val t0 = System.nanoTime()
                    val w = writer.write("/$testFileName", randOffset, payload, randomChunkSize)
                    check(w == randomChunkSize.toLong()) { "Incomplete random benchmark write" }
                    check(writer.sync()) { "Random benchmark sync failed" }
                    val t1 = System.nanoTime()

                    if (w > 0) {
                        totalRandomTimeMs += (t1 - t0) / 1_000_000.0
                        successfulRandomWrites++
                    }

                    if ((i + 1) % 5 == 0 || i == numRandomWrites - 1) {
                        val curProgress = 0.05f + (0.90f * (i + 1) / numRandomWrites)
                        val randProgressMsg = context?.getString(R.string.benchmark_step_4k_write_progress, i + 1, numRandomWrites)
                            ?: "Testing 4K random write (${i + 1}/$numRandomWrites)…"
                        onProgress(randProgressMsg, curProgress)
                    }
                }

                core.pendingWrites.syncing(ticket)
                check(writer.sync()) { "Final benchmark sync failed" }
                val avgLatencyMs = if (successfulRandomWrites > 0) totalRandomTimeMs / successfulRandomWrites else 0.0
                val iops = if (avgLatencyMs > 0) 1000.0 / avgLatencyMs else 0.0
                Pair(avgLatencyMs, iops)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            android.util.Log.w("BenchmarkEngine", "4K random write benchmark failed: ${e.message}")
            null
        } finally {
            core.invalidateCache()
        }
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
                    check(writer.delete(path)) { "Could not remove the benchmark file" }
                    check(writer.sync()) { "Could not sync removal of the benchmark file" }
                }
            } catch (error: Exception) {
                cleanupFailure = error
                if (failure == null) throw error
                failure.addSuppressed(error)
            } finally {
                writes.finish(ticket, cleanupFailure ?: failure?.takeUnless { it is CancellationException })
            }
        }
    }

    suspend fun runBenchmark(
        core: DislockerCore,
        selectedTests: Set<BenchmarkTestType> = BenchmarkTestType.ALL,
        context: Context? = null,
        onProgress: (phase: String, progress: Float) -> Unit
    ): BenchmarkResult {
        check(benchmarkLock.tryLock()) { "A benchmark is already running" }
        try {
            return measureBenchmark(core, selectedTests, context, onProgress)
        } finally {
            benchmarkLock.unlock()
        }
    }

    private suspend fun measureBenchmark(
        core: DislockerCore,
        selectedTests: Set<BenchmarkTestType>,
        context: Context?,
        onProgress: (phase: String, progress: Float) -> Unit
    ): BenchmarkResult = withContext(Dispatchers.IO) {
        val testsToRun = if (selectedTests.isEmpty()) BenchmarkTestType.ALL else selectedTests
        val totalStages = testsToRun.size.coerceAtLeast(1)
        var completedStages = 0

        fun stageProgress(stageProg: Float): Float {
            return (completedStages.toFloat() + stageProg.coerceIn(0f, 1f)) / totalStages.toFloat()
        }

        var seqReadMb: Double? = null
        var peakReadMb: Double? = null
        var seqWriteMb: Double? = null
        var peakWriteMb: Double? = null
        var randReadLatency: Double? = null
        var randReadIops: Double? = null
        var randWriteLatency: Double? = null
        var randWriteIops: Double? = null

        // 1. Sequential Read
        if (BenchmarkTestType.SEQ_READ in testsToRun) {
            val (readAvg, readPeak) = testSequentialRead(core, context) { msg, p ->
                onProgress(msg, stageProgress(p))
            }
            seqReadMb = readAvg
            peakReadMb = readPeak
            completedStages++
        }

        // 2. Sequential Write
        if (BenchmarkTestType.SEQ_WRITE in testsToRun) {
            val writeRes = testSequentialWrite(core, context) { msg, p ->
                onProgress(msg, stageProgress(p))
            }
            if (writeRes != null) {
                seqWriteMb = writeRes.first
                peakWriteMb = writeRes.second
            }
            completedStages++
        }

        // 3. 4K Random Read
        if (BenchmarkTestType.RAND_4K_READ in testsToRun) {
            val (lat, iops) = testRandom4kRead(core, context) { msg, p ->
                onProgress(msg, stageProgress(p))
            }
            randReadLatency = lat
            randReadIops = iops
            completedStages++
        }

        // 4. 4K Random Write
        if (BenchmarkTestType.RAND_4K_WRITE in testsToRun) {
            val res = testRandom4kWrite(core, context) { msg, p ->
                onProgress(msg, stageProgress(p))
            }
            if (res != null) {
                randWriteLatency = res.first
                randWriteIops = res.second
            }
            completedStages++
        }

        val stepDone = context?.getString(R.string.benchmark_done) ?: "Benchmark completed"
        onProgress(stepDone, 1.0f)

        val usbSpeed = DeviceIdentity.detectUsbSpeed(core.devicePath)
        val usbDesc = DeviceIdentity.getUsbProtocolDesc(core.devicePath, context)

        BenchmarkResult(
            sequentialReadMbPerSec = seqReadMb,
            peakReadMbPerSec = peakReadMb,
            sequentialWriteMbPerSec = seqWriteMb,
            peakWriteMbPerSec = peakWriteMb,
            random4kLatencyMs = randReadLatency,
            random4kIops = randReadIops,
            random4kWriteLatencyMs = randWriteLatency,
            random4kWriteIops = randWriteIops,
            usbLinkSpeedMbps = usbSpeed,
            usbSpeedDesc = usbDesc,
            assessment = ""
        )
    }
}
