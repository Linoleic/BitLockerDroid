package com.bitlockerdroid.provider

import com.bitlockerdroid.ntfs.VolumeWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class DocumentWritePipelineTest {
    @Test fun memoryBudgetRequiresBothHeapAndSystemHeadroom() {
        val mib = 1024L * 1024
        fun size(low: Boolean, heap: Int, system: Int) =
            UsbNtfsWriteBatch.select(low, heap * mib, system * mib)
        assertEquals(4 * mib.toInt(), size(false, 32, 64))
        assertEquals(2 * mib.toInt(), size(false, 31, 64))
        assertEquals(2 * mib.toInt(), size(false, 32, 32))
        for (actual in listOf(size(true, 256, 256), size(false, 15, 64), size(false, 32, 31), size(false, 64, -1))) {
            assertEquals(512 * 1024, actual)
        }
    }

    @Test fun smallAndEmptyUsbFilesSkipLargeBuffers() {
        for (buffered in listOf(false, true)) for (size in listOf(0, 1, 4096, 524287)) {
            val data = ByteArray(size) { it.toByte() }
            val writer = Writer()
            DocumentWritePipeline.copy(ByteArrayInputStream(data), writer, "/file", 0, true, buffered,
                usbNtfsCapacity = { error("unexpected promotion") })
            assertArrayEquals(data, writer.bytes.toByteArray())
            assertEquals(size.toLong(), writer.truncated)
            assertEquals(1, writer.syncCalls)
        }
    }

    @Test fun promotionPreservesPrefixTailAndShortWrites() {
        val batch = 4 * 1024 * 1024
        for (buffered in listOf(false, true)) {
            val data = ByteArray(batch + 37) { (it % 251).toByte() }
            val writer = Writer().apply { maxWrite = batch - 13 }
            val end = DocumentWritePipeline.copy(ByteArrayInputStream(data), writer, "/file", 0,
                true, buffered, usbNtfsCapacity = { batch })
            assertEquals(listOf(batch, 13, 37), writer.requests)
            assertArrayEquals(data, writer.bytes.toByteArray())
            assertEquals(data.size.toLong(), end)
            assertEquals(end, writer.truncated)
            assertEquals(1, writer.syncCalls)
        }
    }

    @Test(timeout = 10000) fun concurrentWriteFallsBackAndFailureReleasesCapacity() {
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failed = Writer()
        val blocked = object : VolumeWriter by failed {
            override fun write(path: String, offset: Long, data: ByteArray, count: Int): Long {
                ready.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return -1
            }
        }
        val data = ByteArray(UsbNtfsWriteBatch.DEFAULT + 11) { it.toByte() }
        fun runWrite(writer: VolumeWriter, capacity: () -> Int) =
            DocumentWritePipeline.copy(ByteArrayInputStream(data), writer, "/file", 0, true, true,
                usbNtfsCapacity = capacity)
        val task = java.util.concurrent.FutureTask {
            runWrite(blocked) { 4 * 1024 * 1024 }
        }
        Thread(task).start()
        try {
            assertTrue(ready.await(3, TimeUnit.SECONDS))
            val other = Writer()
            runWrite(other) { error("second large allocation") }
            assertEquals(listOf(UsbNtfsWriteBatch.DEFAULT, 11), other.requests)
            assertArrayEquals(data, other.bytes.toByteArray())
        } finally {
            release.countDown()
        }
        val error = assertThrows(java.util.concurrent.ExecutionException::class.java) { task.get() }
        assertTrue(error.cause is IOException)
        assertNull(failed.truncated)
        assertEquals(0, failed.syncCalls)
        val next = Writer()
        runWrite(next) { 2 * 1024 * 1024 }
        assertEquals(listOf(data.size), next.requests)
    }

    @Test fun exactPrefixAndAppendStillPropagateFinalizationErrors() {
        val data = ByteArray(UsbNtfsWriteBatch.DEFAULT) { it.toByte() }
        for (buffered in listOf(false, true)) {
            val writer = Writer().apply { bytes.write(42); syncOk = false }
            assertThrows(IOException::class.java) {
                DocumentWritePipeline.copy(ByteArrayInputStream(data), writer, "/file", 1, false,
                    buffered, usbNtfsCapacity = { UsbNtfsWriteBatch.DEFAULT })
            }
            assertArrayEquals(byteArrayOf(42) + data, writer.bytes.toByteArray())
            assertNull(writer.truncated)
            assertEquals(1, writer.syncCalls)
            val overwrite = Writer().apply { truncateOk = false }
            assertThrows(IOException::class.java) {
                DocumentWritePipeline.copy(ByteArrayInputStream(data), overwrite, "/file", 0, true,
                    buffered, usbNtfsCapacity = { 2 * 1024 * 1024 })
            }
            assertEquals(0, overwrite.syncCalls)
        }
    }

    @Test fun syncIsReportedOnlyAfterRealWritesAndTruncateForBothPipelines() {
        for (buffered in listOf(false, true)) {
            val state = com.bitlockerdroid.service.VolumeWriteState()
            val ticket = state.begin("/file")
            val storage = Writer()
            val writer = object : VolumeWriter by storage {
                override fun sync(): Boolean {
                    assertEquals(513, storage.bytes.size())
                    assertEquals(513L, storage.truncated)
                    assertEquals(1, state.state.value.activeCount)
                    assertEquals(1, state.state.value.syncingCount)
                    return false
                }
            }
            val failure = assertThrows(IOException::class.java) {
                DocumentWritePipeline.copy(ByteArrayInputStream(ByteArray(513)), writer, "/file", 0,
                    true, buffered, bufferSize = 128, beforeSync = { state.syncing(ticket) })
            }
            state.finish(ticket, failure)
            assertEquals(0, state.state.value.activeCount)
            assertEquals(0, state.state.value.syncingCount)
            assertNotNull(state.state.value.failure)
        }
    }

    @Test fun failedWritesNeverReportCacheSync() {
        for (buffered in listOf(false, true)) {
            var reported = false
            assertThrows(IOException::class.java) {
                DocumentWritePipeline.copy(ByteArrayInputStream(ByteArray(10)),
                    Writer().apply { maxWrite = 0 }, "/file", 0, true, buffered,
                    beforeSync = { reported = true })
            }
            assertFalse(reported)
        }
    }

    private class Writer : VolumeWriter {
        val requests = mutableListOf<Int>()
        val bytes = ByteArrayOutputStream()
        var maxWrite = Int.MAX_VALUE
        var syncOk = true
        var truncateOk = true
        var truncated: Long? = null
        var syncCalls = 0
        override val isMounted = true
        override fun createFile(parentPath: String?, name: String, isDirectory: Boolean) = 1L
        override fun delete(path: String) = true
        override fun rename(oldPath: String, newPath: String) = true
        override fun write(path: String, offset: Long, data: ByteArray, count: Int): Long {
            requests.add(count)
            if (maxWrite <= 0) return maxWrite.toLong()
            assertEquals(bytes.size().toLong(), offset)
            val n = minOf(count, maxWrite)
            bytes.write(data, 0, n)
            return n.toLong()
        }
        override fun truncate(path: String, newSize: Long): Boolean {
            truncated = newSize
            return truncateOk
        }
        override fun sync(): Boolean { syncCalls++; return syncOk }
        override fun close() {}
    }

    @Test fun shortWritesAreRetriedWithoutLosingOrDuplicatingBytes() {
        for (buffered in listOf(false, true)) {
            val data = ByteArray(4097) { (it % 251).toByte() }
            val writer = Writer().apply { maxWrite = 7 }
            val written = DocumentWritePipeline.copy(ByteArrayInputStream(data), writer, "/file", 0, true, buffered, bufferSize = 128)
            assertEquals(data.size.toLong(), written)
            assertArrayEquals(data, writer.bytes.toByteArray())
            assertEquals(data.size.toLong(), writer.truncated)
            assertEquals(1, writer.syncCalls)
        }
    }

    @Test fun zeroAndNegativeWritesAbortBothPipelinesBeforeTruncateOrSync() {
        for (buffered in listOf(false, true)) for (result in listOf(0, -1)) {
            val writer = Writer().apply { maxWrite = result }
            assertThrows(IOException::class.java) {
                DocumentWritePipeline.copy(ByteArrayInputStream(ByteArray(100)), writer, "/file", 0, true, buffered, bufferSize = 16)
            }
            assertNull(writer.truncated)
            assertEquals(0, writer.syncCalls)
        }
    }

    @Test fun syncAndTruncateFailuresAreReported() {
        for (buffered in listOf(false, true)) {
            assertThrows(IOException::class.java) {
                DocumentWritePipeline.copy(ByteArrayInputStream(byteArrayOf(1)), Writer().apply { syncOk = false }, "/file", 0, true, buffered)
            }
            val writer = Writer().apply { truncateOk = false }
            assertThrows(IOException::class.java) {
                DocumentWritePipeline.copy(ByteArrayInputStream(byteArrayOf(1)), writer, "/file", 0, true, buffered)
            }
            assertEquals(0, writer.syncCalls)
        }
    }

    @Test fun emptyOverwriteTruncatesButReadWriteModePreservesFileLength() {
        for (buffered in listOf(false, true)) {
            val overwrite = Writer()
            DocumentWritePipeline.copy(ByteArrayInputStream(byteArrayOf()), overwrite, "/file", 0, true, buffered)
            assertEquals(0L, overwrite.truncated)
            val readWrite = Writer()
            DocumentWritePipeline.copy(ByteArrayInputStream(byteArrayOf()), readWrite, "/file", 0, false, buffered)
            assertNull(readWrite.truncated)
        }
    }

    @Test(timeout = 3000) fun failedProducerStopsBufferedConsumerWithoutFinalizingPartialData() {
        val writer = Writer()
        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("source disconnected")
        }
        assertThrows(IOException::class.java) {
            DocumentWritePipeline.copy(broken, writer, "/file", 0, true, true)
        }
        assertNull(writer.truncated)
        assertEquals(0, writer.syncCalls)
    }

    @Test(timeout = 3000) fun diskFailureClosesTheSourceAndUnblocksTheProducer() {
        val released = CountDownLatch(1)
        val source = object : InputStream() {
            var first = true
            override fun read(): Int = error("bulk read expected")
            override fun read(data: ByteArray, off: Int, len: Int): Int {
                if (first) {
                    first = false
                    data.fill(1, off, off + len)
                    return len
                }
                if (!released.await(2, TimeUnit.SECONDS)) throw AssertionError("producer was not aborted")
                throw IOException("source closed by disk failure")
            }
        }
        val writer = Writer().apply { maxWrite = -1 }
        assertThrows(IOException::class.java) {
            DocumentWritePipeline.copy(source, writer, "/file", 0, true, true,
                abortInput = { released.countDown() }, bufferSize = 16)
        }
        assertEquals(0L, released.count)
        assertNull(writer.truncated)
        assertEquals(0, writer.syncCalls)
    }
}
