package com.bitlockerdroid.service

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FuseExitStatusTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun onlyExactSuccessfulCompletionPermitsClose() {
        for (value in listOf(null, "", "O", "ERROR", "OKextra", "OK")) {
            val file = folder.newFile()
            if (value == null) file.delete() else file.writeText(value)
            var invalidated = false
            val result = runCatching { FuseExitStatus.finish(file) { invalidated = true } }
            assertEquals(value, value == "OK", result.isSuccess)
            assertTrue(invalidated)
            assertFalse(file.exists())
        }
        assertThrows(IOException::class.java) { FuseExitStatus.finish(null) {} }
    }

    @Test fun staleWriterFailureOverridesSuccessfulDaemonExit() {
        val file = folder.newFile().apply { writeText("OK") }
        val failure = IOException("writer unmount failed")
        assertSame(failure, assertThrows(IOException::class.java) {
            FuseExitStatus.finish(file) { throw failure }
        })
        assertFalse(file.exists())
    }

    @Test fun recoveredStatusMustBeUniqueAndInOurPrivateDirectory() {
        val dir = folder.newFolder()
        val file = File.createTempFile("fuse-status-", ".status", dir)
        val arg = "--status=$file"
        assertEquals(file, FuseExitStatus.recover(dir, listOf("rw", arg)))
        assertNull(FuseExitStatus.recover(dir, listOf(arg, arg)))
        assertNull(FuseExitStatus.recover(folder.root, listOf(arg)))
        assertNull(FuseExitStatus.recover(dir, listOf("--status=$dir/other.status")))
        assertNull(FuseExitStatus.recover(dir, listOf("--status=$dir/../fuse-status-1.status")))
    }
}
