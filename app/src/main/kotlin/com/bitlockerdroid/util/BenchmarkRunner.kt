package com.bitlockerdroid.util

import com.bitlockerdroid.ntfs.VolumeReader
import com.bitlockerdroid.ntfs.VolumeWriter
import com.bitlockerdroid.service.VolumeWriteState
import com.bitlockerdroid.util.BenchmarkTestType.*
import java.util.Random
import java.util.UUID

internal class BenchmarkFailure(val code: String, message: String) : IllegalStateException(message)

internal class BenchmarkRunner(
    private val plan: BenchmarkPlan,
    private val tests: Set<BenchmarkTestType>,
    private val volumeBytes: Long,
    private val sector: Int,
    private val read: (Long, Int) -> ByteArray?,
    private val writes: VolumeWriteState,
    private val writer: VolumeWriter?,
    private val reader: () -> VolumeReader,
    private val invalidate: () -> Unit,
    private val checkpoint: () -> Unit,
    private val progress: (BenchmarkTestType?, Boolean, Float) -> Unit
) {
    private val rounds = mutableListOf<BenchmarkRound>()
    private var stage = 0

    private fun update(test: BenchmarkTestType?, fraction: Float, verifying: Boolean = false) {
        checkpoint()
        progress(test, verifying, (stage + fraction) / (tests.size * plan.totalRounds))
    }

    fun run(): List<BenchmarkRound> {
        require(tests.isNotEmpty())
        update(null, 0f)
        if (SEQ_READ in tests) plan.window(volumeBytes, sector, 0, false)
        if (RAND_4K_READ in tests) plan.window(volumeBytes, sector, 0, true)
        if (tests.any { it.isWrite }) {
            check(writer != null && writer.isMounted) { "Volume not writable" }
            if ((writer.getSpace()?.second ?: 0L) < plan.requiredSpace(tests) + MIB) {
                throw BenchmarkFailure("space_unavailable", "Insufficient or unknown free space")
            }
        }
        if (RAND_4K_WRITE in tests) {
            temporary { file ->
                val zeros = ByteArray(BENCH_WRITE_CHUNK)
                for (offset in 0 until plan.regionBytes step zeros.size) {
                    checkpoint()
                    if (offset % (4 * MIB) == 0) update(null, 0f)
                    file.write(offset, zeros)
                }
                file.sync()
                measure(file)
            }
        } else measure(null)
        checkpoint()
        return rounds
    }

    private fun measure(randomFile: TestFile?) {
        repeat(plan.totalRounds) { round ->
            val data = linkedMapOf<BenchmarkTestType, Measurement>()
            for (test in BenchmarkTestType.entries) {
                if (test !in tests) continue
                update(test, 0f)
                data[test] = when (test) {
                    SEQ_READ -> sequential(round, null)
                    SEQ_WRITE -> temporary { sequential(round, it) }
                    RAND_4K_READ -> random(round, null)
                    RAND_4K_WRITE -> random(round, checkNotNull(randomFile))
                }
                stage++
            }
            rounds += BenchmarkRound(round, round < plan.warmup, data)
        }
    }

    private fun <T : Any> temporary(block: (TestFile) -> T): T {
        checkpoint()
        val file = TestFile(checkNotNull(writer), ".benchmark_tmp_${UUID.randomUUID()}.bin")
        try {
            return checkNotNull(BenchmarkEngine.withTemporaryWriteFile(file.writer, writes, file.name) {
                block(file)
            }) { "Could not create benchmark file" }
        } finally {
            invalidate()
        }
    }

    // Only the actual I/O calls and required sync are timed. Data generation, callbacks,
    // file setup, verification and cleanup must not affect the measured intervals.
    private fun sequential(round: Int, file: TestFile?): Measurement {
        val test = if (file == null) SEQ_READ else SEQ_WRITE
        val start = if (file == null) plan.window(volumeBytes, sector, round, false) else 0L
        val bytes = (if (file == null) plan.readMiB else plan.writeMiB) * MIB
        val chunk = if (file == null) BENCH_READ_CHUNK else BENCH_WRITE_CHUNK
        val seed = (plan.seed.toLong() shl 8) + round
        val payload = ByteArray(chunk)
        val rng = Random(seed)
        var elapsed = 0L
        var fastest = Long.MAX_VALUE
        for (off in 0 until bytes step chunk) {
            checkpoint()
            if (off % (4 * MIB) == 0) update(test, off.toFloat() / bytes * if (file == null) 1f else 0.75f)
            if (file != null) rng.nextBytes(payload)
            val t = System.nanoTime()
            if (file == null) check(read(start + off, chunk)?.size == chunk) { "Short sequential read" }
            else file.write(off, payload)
            val ns = System.nanoTime() - t
            elapsed += ns
            if (ns > 0) fastest = minOf(fastest, ns)
        }
        val sync = file?.sync() ?: 0L
        if (file != null) {
            update(test, 0.75f, true)
            val verify = verifier(file, bytes, chunk)
            rng.setSeed(seed)
            for (off in 0 until bytes step chunk) {
                checkpoint()
                rng.nextBytes(payload)
                verify(off, payload)
            }
        }
        return Measurement(bytes.toLong(), elapsed + sync, sync, peakMiB = chunk * 1e9 / fastest / MIB, offset = start)
    }

    private fun random(round: Int, file: TestFile?): Measurement {
        val test = if (file == null) RAND_4K_READ else RAND_4K_WRITE
        val start = if (file == null) plan.window(volumeBytes, sector, round, true) else 0L
        val offsets = plan.offsets(round, file != null)
        val latency = LongArray(offsets.size)
        val payload = ByteArray(BLOCK)
        val lastWrite = mutableMapOf<Int, Int>()
        fun fill(index: Int) = Random((plan.seed.toLong() shl 16) + round * 1024 + index).nextBytes(payload)
        var sync = 0L
        for ((i, off) in offsets.withIndex()) {
            checkpoint()
            if (i % 16 == 0) update(test, i.toFloat() / offsets.size * if (file == null) 1f else 0.8f)
            if (file != null) {
                fill(i)
                lastWrite[off] = i
            }
            val t = System.nanoTime()
            if (file == null) check(read(start + off, BLOCK)?.size == BLOCK) { "Short random read" }
            else {
                file.write(off, payload)
                sync += file.sync()
            }
            latency[i] = System.nanoTime() - t
        }
        if (file != null) {
            update(test, 0.8f, true)
            val verify = verifier(file, plan.regionBytes, BLOCK)
            for ((off, index) in lastWrite) {
                checkpoint()
                fill(index)
                verify(off, payload)
            }
        }
        return Measurement(offsets.size.toLong() * BLOCK, latency.sum(), sync, latency, offset = start)
    }

    private fun verifier(file: TestFile, size: Int, chunk: Int): (Int, ByteArray) -> Unit {
        val source = reader()
        val ref = source.listDirectory(source.rootRef).singleOrNull {
            !it.isDirectory && it.name == file.name && it.size == size.toLong()
        }?.ref ?: throw BenchmarkFailure("verification_failed", "Benchmark file missing or wrong size")
        val actual = ByteArray(chunk)
        return { off, expected ->
            var done = 0
            while (done < chunk) {
                val count = source.readFile(ref, off.toLong() + done, actual, done, chunk - done)
                if (count !in 1..(chunk - done)) throw BenchmarkFailure("verification_failed", "Short verification read")
                done += count
            }
            if (!actual.contentEquals(expected)) throw BenchmarkFailure("verification_failed", "Benchmark data mismatch")
        }
    }

    private class TestFile(val writer: VolumeWriter, val name: String) {
        private val path = "/$name"
        fun write(off: Int, payload: ByteArray) {
            check(writer.write(path, off.toLong(), payload) == payload.size.toLong()) { "Short benchmark write" }
        }
        fun sync(): Long {
            val start = System.nanoTime()
            check(writer.sync()) { "Benchmark sync failed" }
            return System.nanoTime() - start
        }
    }
}
