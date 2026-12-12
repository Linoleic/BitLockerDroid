package com.bitlockerdroid.util

import com.bitlockerdroid.ntfs.*
import com.bitlockerdroid.service.VolumeWriteState
import com.bitlockerdroid.util.BenchmarkTestType.*
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class BenchmarkRunnerTest {
    private val plan = BenchmarkPlan.create(warmup = 0, samples = 2)

    @Test fun limitsAndWorkload() {
        assertEquals(4, BenchmarkPlan.create().totalRounds)
        val standard = BenchmarkPlan.create("standard")
        assertEquals(13, standard.totalRounds)
        assertEquals(0L, standard.writeBytes(BenchmarkTestType.READ_ONLY))
        assertEquals(960L * MIB + 13 * 250 * BLOCK, standard.writeBytes(BenchmarkTestType.ALL))
        assertEquals(192L * MIB, standard.requiredSpace(BenchmarkTestType.ALL))
        assertThrows(IllegalArgumentException::class.java) { BenchmarkPlan.create("large") }
        assertThrows(IllegalArgumentException::class.java) { BenchmarkPlan.create(samples = 0) }
        assertThrows(IllegalArgumentException::class.java) { BenchmarkPlan.create(warmup = 9) }
        assertThrows(IllegalArgumentException::class.java) { BenchmarkPlan.create(seed = -1) }
    }

    @Test fun deterministicBoundedWindowsAndOffsets() {
        val base = 64L * BLOCK
        val size = 32L * MIB
        val p = BenchmarkPlan.create(seed = 0)
        assertEquals(base, p.window(base + 2 * size, BLOCK, 0, false))
        assertEquals(base + size, p.window(base + 2 * size, BLOCK, 1, false))
        assertEquals(base, p.window(base + 2 * size, BLOCK, 2, false))
        assertThrows(IllegalArgumentException::class.java) { p.window(base + size - 1, BLOCK, 0, false) }
        val offsets = p.offsets(0, false)
        assertTrue(offsets.all { it % BLOCK == 0 && it in 0 until p.regionBytes })
        assertArrayEquals(offsets, BenchmarkPlan.create(seed = 0).offsets(0, false))
        assertFalse(offsets.contentEquals(p.offsets(1, false)))
        assertFalse(offsets.contentEquals(plan.offsets(0, false)))
    }

    @Test fun aggregateByWorkAndTimeExcludingWarmup() {
        fun round(index: Int, seconds: Long) = BenchmarkRound(index, index == 0,
            mapOf(SEQ_READ to Measurement(100L * MIB, seconds * 1000000000)))
        val total = aggregate(listOf(round(0, 30), round(1, 1), round(2, 10))).getValue(SEQ_READ)
        assertEquals(200.0 / 11, total.mibPerSec, 1e-8)
    }

    @Test fun percentilesUseIndividualOperationsNotRoundAverages() {
        fun round(i: Int) = BenchmarkRound(i, false, mapOf(RAND_4K_WRITE to
            LongArray(50) { it + 1L + i * 50 }.let { Measurement(50L * BLOCK, it.sum(), 5, it) }))
        assertFalse(round(0).data.getValue(RAND_4K_WRITE).percentiles().containsKey("p99"))
        val total = aggregate(listOf(round(0), round(1))).getValue(RAND_4K_WRITE)
        assertEquals(mapOf("p50" to 50L, "p95" to 95L, "p99" to 99L, "max" to 100L), total.percentiles())
        assertEquals(10L, total.syncNs)
        assertEquals(100e9 / 5050, total.iops, 0.001)
    }

    private class MemoryFile : VolumeWriter, VolumeReader {
        override val rootRef = 0L
        override val isMounted = true
        var free = 128L * MIB
        var name: String? = null
        var corrupt = false
        var created = 0
        var written = 0L
        val bytes = ByteArray(16 * MIB)
        override fun getSpace() = free to free
        override fun createFile(parentPath: String?, name: String, isDirectory: Boolean): Long {
            check(this.name == null)
            this.name = name
            created++
            return 1L
        }
        override fun write(path: String, offset: Long, data: ByteArray, count: Int): Long {
            data.copyInto(bytes, offset.toInt(), 0, count)
            written += count
            return count.toLong()
        }
        override fun delete(path: String): Boolean {
            check(path == "/$name")
            name = null
            return true
        }
        override fun listDirectory(ref: Long) = listOf(VolumeDirEntry(name!!, 1, false, bytes.size.toLong()))
        override fun readFile(ref: Long, offset: Long, dst: ByteArray, dstPos: Int, len: Int): Int {
            val n = minOf(2048, len)
            bytes.copyInto(dst, dstPos, offset.toInt(), offset.toInt() + n)
            if (corrupt) dst[dstPos] = dst[dstPos].inc()
            return n
        }
        override fun readEntry(ref: Long) = null
        override fun volumeLabel() = null
        override fun volumeSerial() = 0L
        override fun truncate(path: String, newSize: Long) = false
        override fun rename(oldPath: String, newPath: String) = false
        override fun close() = Unit
    }

    private fun run(file: MemoryFile, test: BenchmarkTestType, check: () -> Unit = {}) =
        BenchmarkRunner(plan, setOf(test), 128L * MIB, 512, { _, _ -> ByteArray(1) },
            VolumeWriteState(), file, { file }, {}, check) { _, _, _ -> }.run()

    @Test fun randomFileReusedAndVerifiedWithPartialReads() {
        val file = MemoryFile()
        val results = run(file, RAND_4K_WRITE)
        assertEquals(2, results.size)
        assertEquals(1, file.created)
        assertEquals(plan.writeBytes(setOf(RAND_4K_WRITE)), file.written)
        assertNull(file.name)
    }

    @Test fun verificationFailureRemovesFile() {
        val file = MemoryFile().apply { corrupt = true }
        val failure = assertThrows(IllegalStateException::class.java) { run(file, SEQ_WRITE) }
        assertEquals("Benchmark data mismatch", failure.message)
        assertNull(file.name)
    }

    @Test fun shortReadAndLowSpaceCannotPublishResults() {
        val file = MemoryFile().apply { free = 0 }
        assertThrows(IllegalStateException::class.java) { run(file, SEQ_READ) }
        assertThrows(IllegalStateException::class.java) { run(file, SEQ_WRITE) }
        assertEquals(0, file.created)
    }

    @Test fun shortReadDuringRandomWriteSetupDoesNotBlockClosingAfterCleanup() {
        val file = MemoryFile()
        val writes = VolumeWriteState()
        val failure = assertThrows(IllegalStateException::class.java) {
            BenchmarkRunner(plan, setOf(SEQ_READ, RAND_4K_WRITE), 128L * MIB, 512,
                { _, _ -> ByteArray(1) }, writes, file, { file }, {}, {}) { _, _, _ -> }.run()
        }
        assertEquals("Short sequential read", failure.message)
        assertEquals(1, file.created)
        assertNull(file.name)
        assertEquals(VolumeWriteState.Snapshot(), writes.state.value)
        writes.pauseAndDrain(timeoutMs = 0)
    }

    @Test fun rerunClearsOnlyRequestedRowsUntilSuccess() {
        val previous = BenchmarkResult(sequentialReadMbPerSec = 10.0, sequentialWriteMbPerSec = 12.0)
        val rows = BenchmarkRows().completed(BenchmarkTestType.ALL, previous)
        val interrupted = rows.starting(setOf(SEQ_READ))
        assertNull(interrupted[SEQ_READ])
        assertSame(previous, interrupted[SEQ_WRITE])
        val updated = BenchmarkResult(sequentialReadMbPerSec = 20.0)
        val completed = interrupted.completed(setOf(SEQ_READ), updated)
        assertSame(updated, completed[SEQ_READ])
        assertSame(previous, completed[SEQ_WRITE])
        val writeRerun = completed.starting(BenchmarkTestType.WRITE_ONLY)
        assertNull(writeRerun[SEQ_WRITE])
        assertNull(writeRerun[RAND_4K_WRITE])
        assertSame(updated, writeRerun[SEQ_READ])
        assertEquals(BenchmarkRows(), writeRerun.starting(BenchmarkTestType.ALL))
    }

    @Test fun cancelDuringAllocationCleansUp() {
        val file = MemoryFile()
        assertThrows(CancellationException::class.java) {
            run(file, RAND_4K_WRITE) { if (file.written > 0) throw CancellationException() }
        }
        assertTrue(file.written < plan.regionBytes)
        assertNull(file.name)
    }
}
