package com.bitlockerdroid.provider

import com.bitlockerdroid.ntfs.VolumeWriter
import java.io.IOException
import java.util.ArrayDeque
import org.junit.Assert.*
import org.junit.Test

class RandomDocumentSessionTest {
    @Test fun truncateOnOpenStartsAnEmptyDocument() {
        val writer = MemoryWriter(byteArrayOf(1, 2, 3))
        val session = session(writer, 3)

        session.truncateOnOpen()

        assertEquals(0L, session.size)
        assertContent(writer, byteArrayOf())
        assertEquals(listOf(0L), writer.truncates)
        session.close()
        assertEquals(1, writer.syncCalls)
    }

    @Test fun failedTruncatePreservesLengthAndReportsFailureAtRelease() {
        val writer = MemoryWriter(byteArrayOf(1, 2)).apply { truncateOk = false }
        val session = session(writer, 2)
        val error = assertThrows(IOException::class.java) { session.truncateOnOpen() }
        assertEquals(2L, session.size)
        assertSame(error, assertThrows(IOException::class.java) { session.close() })
        assertEquals(1, writer.syncCalls)
    }

    @Test fun eofAndCleanReadsDoNotForceDeviceBarriers() {
        val writer = MemoryWriter(byteArrayOf(1, 2, 3))
        val file = session(writer, 3)
        val out = ByteArray(3)
        assertEquals(1, file.read(2, 3, out))
        assertArrayEquals(byteArrayOf(3, 0, 0), out)
        assertEquals(0, file.read(3, 3, out))
        file.close()
        assertEquals(0, writer.syncCalls)
        assertThrows(IOException::class.java) { file.read(0, 1, out) }
        assertThrows(IOException::class.java) { file.write(0, 1, out) }
    }

    @Test fun syncOncePerDirtyIntervalAndFlushTheLastWritesOnRelease() {
        val writer = MemoryWriter()
        val file = session(writer, 0)
        repeat(10) { file.write(it.toLong(), 1, byteArrayOf(1)) }
        assertEquals(0, writer.syncCalls)
        file.sync()
        file.sync()
        assertEquals(1, writer.syncCalls)
        file.write(0, 1, byteArrayOf(2))
        file.close()
        assertEquals(2, writer.syncCalls)
    }

    @Test fun readFailureInsideFileIsNotReportedAsEndOfFile() {
        val file = RandomDocumentSession(MemoryWriter(), "/file", 4, { _, _, _ -> 0 }, {})
        assertThrows(IOException::class.java) { file.read(1, 1, ByteArray(1)) }
        file.close()
    }

    @Test fun shortWritesAreContinuedAtTheCorrectOffset() {
        val writer = MemoryWriter().apply { maxWrite = 2 }
        val session = session(writer, 0)

        assertEquals(5, session.write(1, 5, byteArrayOf(1, 2, 3, 4, 5, 9)))

        assertEquals(6L, session.size)
        assertContent(writer, byteArrayOf(0, 1, 2, 3, 4, 5))
        assertEquals(listOf(0L, 1L, 3L, 5L), writer.writeOffsets)
    }

    @Test fun extendingWriteZeroFillsGapAndOverwriteKeepsTheTail() {
        val writer = MemoryWriter(byteArrayOf(10, 11, 12, 13, 14))
        val session = session(writer, 5)

        session.write(2, 2, byteArrayOf(7, 8))
        assertContent(writer, byteArrayOf(10, 11, 7, 8, 14))
        session.write(7, 1, byteArrayOf(6))

        assertEquals(8L, session.size)
        assertContent(writer, byteArrayOf(10, 11, 7, 8, 14, 0, 0, 6))
    }

    @Test fun emptyWriteDoesNotChangeSizeOrTouchWriter() {
        val writer = MemoryWriter(byteArrayOf(1, 2))
        val session = session(writer, 2)

        assertEquals(0, session.write(100, 0, byteArrayOf()))

        assertEquals(2L, session.size)
        assertTrue(writer.writeOffsets.isEmpty())
    }

    @Test fun readSyncsAndRunsAfterSyncBeforeReading() {
        val events = mutableListOf<String>()
        val writer = MemoryWriter(byteArrayOf(3, 4)).apply { onSync = { events.add("sync") } }
        val session = RandomDocumentSession(writer, "/file", 2,
            { offset, data, count ->
                events.add("read")
                val n = minOf(count, writer.bytes.size - offset.toInt()).coerceAtLeast(0)
                if (n > 0) writer.bytes.copyInto(data, 0, offset.toInt(), offset.toInt() + n)
                n
            }, { events.add("afterSync") })
        session.write(1, 1, byteArrayOf(6))
        val out = ByteArray(2)

        assertEquals(2, session.read(0, 2, out))

        assertArrayEquals(byteArrayOf(3, 6), out)
        assertEquals(listOf("sync", "afterSync", "read"), events)
    }

    @Test fun invalidRangesAndOverflowAreRejected() {
        val session = session(MemoryWriter(), 0)
        assertThrows(IllegalArgumentException::class.java) { session.write(-1, 1, byteArrayOf(1)) }
        assertThrows(IllegalArgumentException::class.java) { session.write(0, -1, byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { session.write(0, 2, byteArrayOf(1)) }
        assertThrows(IllegalArgumentException::class.java) { session.read(0, 2, ByteArray(1)) }
        assertThrows(IllegalArgumentException::class.java) { session.read(-1, 0, ByteArray(0)) }
        assertThrows(IllegalArgumentException::class.java) {
            session.write(Long.MAX_VALUE, 1, byteArrayOf(1))
        }
    }

    @Test fun failedWritePoisonsSessionAndCloseRetriesSyncButReportsFirstFailure() {
        val writer = MemoryWriter().apply {
            maxWrite = 0
            syncResults.add(false)
            syncResults.add(true)
        }
        val session = session(writer, 0)
        val first = assertThrows(IOException::class.java) {
            session.write(0, 1, byteArrayOf(1))
        }
        assertThrows(IOException::class.java) { session.write(0, 1, byteArrayOf(2)) }

        val closeFailure = assertThrows(IOException::class.java) { session.close() }
        assertSame(first, closeFailure)
        assertEquals(1, writer.writeOffsets.size)
        assertEquals(1, writer.syncCalls)
        session.close()
        assertEquals(1, writer.syncCalls)
    }

    @Test fun syncFailureIsReportedAndCloseCanRetryIt() {
        val writer = MemoryWriter().apply {
            syncResults.add(false)
            syncResults.add(true)
        }
        val session = session(writer, 0)
        session.write(0, 1, byteArrayOf(3))
        val first = assertThrows(IOException::class.java) { session.sync() }

        val closeFailure = assertThrows(IOException::class.java) { session.close() }

        assertSame(first, closeFailure)
        assertEquals(2, writer.syncCalls)
        session.close()
        assertEquals(2, writer.syncCalls)
    }

    @Test fun closeIsIdempotentAfterSuccessfulSync() {
        val writer = MemoryWriter()
        val session = session(writer, 0)

        session.write(0, 1, byteArrayOf(2))
        session.close()
        session.close()

        assertEquals(1, writer.syncCalls)
    }

    private fun session(writer: MemoryWriter, initialSize: Long) =
        RandomDocumentSession(writer, "/file", initialSize,
            { offset, data, count ->
                val start = offset.toInt()
                val n = minOf(count, (writer.bytes.size - start).coerceAtLeast(0))
                if (n > 0) writer.bytes.copyInto(data, 0, start, start + n)
                n
            }, {})

    private fun assertContent(writer: MemoryWriter, expected: ByteArray) {
        assertArrayEquals(expected, writer.bytes)
    }

    private class MemoryWriter(initial: ByteArray = byteArrayOf()) : VolumeWriter {
        var bytes = initial.copyOf()
        var maxWrite = Int.MAX_VALUE
        var truncateOk = true
        val writeOffsets = mutableListOf<Long>()
        val truncates = mutableListOf<Long>()
        val syncResults = ArrayDeque<Boolean>()
        var syncCalls = 0
        var onSync: (() -> Unit)? = null
        override val isMounted = true
        override fun createFile(parentPath: String?, name: String, isDirectory: Boolean) = 1L
        override fun delete(path: String) = true
        override fun rename(oldPath: String, newPath: String) = true
        override fun truncate(path: String, newSize: Long): Boolean {
            truncates.add(newSize)
            if (!truncateOk) return false
            require(newSize in 0..Int.MAX_VALUE.toLong())
            bytes = bytes.copyOf(newSize.toInt())
            return true
        }
        override fun write(path: String, offset: Long, data: ByteArray, count: Int): Long {
            writeOffsets.add(offset)
            if (maxWrite <= 0) return maxWrite.toLong()
            val n = minOf(count, maxWrite)
            val end = offset.toInt() + n
            if (end > bytes.size) bytes = bytes.copyOf(end)
            data.copyInto(bytes, offset.toInt(), 0, n)
            return n.toLong()
        }
        override fun sync(): Boolean {
            syncCalls++
            onSync?.invoke()
            return if (syncResults.isEmpty()) true else syncResults.removeFirst()
        }
        override fun close() {}
    }
}
