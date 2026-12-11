package com.bitlockerdroid.util

import com.bitlockerdroid.ntfs.VolumeWriter
import com.bitlockerdroid.service.VolumeWriteState
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class BenchmarkWriteFileTest {
    @Test fun cancelledBenchmarkRemovesAndSyncsTheFileBeforeReleasingTheWrite() {
        val writer = TestWriter()
        val writes = VolumeWriteState()
        val cancellation = CancellationException("Authorization revoked")

        val error = assertThrows(CancellationException::class.java) {
            BenchmarkEngine.withTemporaryWriteFile(writer, writes, "test.bin") { throw cancellation }
        }

        assertSame(cancellation, error)
        assertEquals(listOf("create", "delete", "sync"), writer.operations)
        assertEquals(VolumeWriteState.Snapshot(), writes.state.value)
    }

    @Test fun failedCleanupDoesNotPublishASuccessfulBenchmark() {
        val writer = TestWriter(syncOk = false)
        val writes = VolumeWriteState()

        val error = assertThrows(IllegalStateException::class.java) {
            BenchmarkEngine.withTemporaryWriteFile(writer, writes, "test.bin") { 42 }
        }

        assertEquals("Could not sync removal of the benchmark file", error.message)
        assertEquals(VolumeWriteState.Snapshot(failure = error.message), writes.state.value)
    }

    @Test fun cancellationStillReportsFailureToRemoveTheFile() {
        val writer = TestWriter(deleteOk = false)
        val writes = VolumeWriteState()

        val error = assertThrows(CancellationException::class.java) {
            BenchmarkEngine.withTemporaryWriteFile(writer, writes, "test.bin") {
                throw CancellationException("Authorization revoked")
            }
        }

        val cleanupError = error.suppressed.single()
        assertEquals("Could not remove the benchmark file", cleanupError.message)
        assertEquals(VolumeWriteState.Snapshot(failure = cleanupError.message), writes.state.value)
    }

    @Test fun failedCreateLeavesExistingFilesAlone() {
        val writer = TestWriter(createOk = false)
        val writes = VolumeWriteState()

        assertNull(BenchmarkEngine.withTemporaryWriteFile(writer, writes, "test.bin") {
            error("A benchmark cannot write a file it failed to create")
        })
        assertEquals(listOf("create"), writer.operations)
        assertEquals(VolumeWriteState.Snapshot(), writes.state.value)
    }

    private class TestWriter(
        private val createOk: Boolean = true,
        private val deleteOk: Boolean = true,
        private val syncOk: Boolean = true
    ) : VolumeWriter {
        val operations = mutableListOf<String>()
        override val isMounted = true

        override fun createFile(parentPath: String?, name: String, isDirectory: Boolean): Long {
            operations += "create"
            return if (createOk) 1 else -1
        }

        override fun delete(path: String): Boolean {
            operations += "delete"
            return deleteOk
        }

        override fun sync(): Boolean {
            operations += "sync"
            return syncOk
        }

        override fun rename(oldPath: String, newPath: String): Boolean = error("Unexpected rename")
        override fun write(path: String, offset: Long, data: ByteArray, count: Int): Long = error("Unexpected write")
        override fun truncate(path: String, newSize: Long): Boolean = error("Unexpected truncate")
        override fun close() = Unit
    }
}
