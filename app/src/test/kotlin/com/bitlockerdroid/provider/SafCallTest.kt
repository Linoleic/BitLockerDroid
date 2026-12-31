package com.bitlockerdroid.provider

import com.bitlockerdroid.service.VolumeWriteState
import java.io.FileNotFoundException
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class SafCallTest {
    @Test fun bothBusyPathsReachTheCallerAsStateErrors() {
        val writes = VolumeWriteState()
        val ticket = writes.begin("/dir/file")
        for (check in listOf<() -> Unit>(
            { writes.checkPathsIdle("/dir") },
            { writes.awaitPath("/dir/file", 0) }
        )) {
            val error = assertThrows(IllegalStateException::class.java) { safCall(check) }
            assertTrue(error.cause is IOException)
            assertEquals(error.cause!!.message, error.message)
        }
        writes.finish(ticket)
        assertEquals("ok", safCall { writes.checkPathsIdle("/dir"); "ok" })
    }

    @Test fun preserveFrameworkErrorsAndNullableResults() {
        for (error in listOf(FileNotFoundException(), SecurityException(), IllegalArgumentException())) {
            assertSame(error, assertThrows(error.javaClass) { safCall { throw error } })
        }
        assertNull(safCall<String?> { null })
    }
}
