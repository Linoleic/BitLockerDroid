package com.bitlockerdroid.service

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MountAccessLeaseTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun closeReleasesThePerMountLock() {
        val status = folder.newFile()
        val first = MountAccessFileLock(status)
        assertThrows(IllegalStateException::class.java) { MountAccessFileLock(status) }

        first.close()
        MountAccessFileLock(status).use { }
    }

    @Test fun processExitReleasesThePerMountLock() {
        val status = folder.newFile()
        val java = File(System.getProperty("java.home"), "bin/java.exe").takeIf { it.exists() }
            ?: File(System.getProperty("java.home"), "bin/java")
        val child = ProcessBuilder(
            java.absolutePath, "-cp", System.getProperty("java.class.path"),
            MountAccessLockHolder::class.java.name, status.absolutePath
        ).redirectErrorStream(true).start()

        try {
            val ready = child.inputStream.bufferedReader().readLine()
            assertEquals("READY", ready)
            assertThrows(IllegalStateException::class.java) { MountAccessFileLock(status) }

            child.destroyForcibly()
            assertTrue("lock holder process did not exit", child.waitFor(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var reacquired = false
            while (!reacquired && System.nanoTime() < deadline) {
                reacquired = runCatching { MountAccessFileLock(status).use { } }.isSuccess
                if (!reacquired) Thread.sleep(20)
            }
            assertTrue("process exit should release its file lock", reacquired)
        } finally {
            child.destroyForcibly()
            child.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test fun revocationWaitsForOpenFilesThroughTheNormalUnmountPath() {
        var openFiles = 1
        var unmountCalls = 0
        var detached = false
        var deferred: Throwable? = null
        val normalUnmount = {
            unmountCalls++
            if (openFiles > 0) throw IOException("mount is busy")
            detached = true
        }

        assertFalse(MountAccessRevocation.attemptNormalUnmount(normalUnmount) { deferred = it })
        assertFalse(detached)
        assertEquals(1, unmountCalls)
        assertEquals("mount is busy", deferred?.message)

        // The caller closes its descriptor; the next ordinary unmount succeeds.
        openFiles = 0
        assertTrue(MountAccessRevocation.attemptNormalUnmount(normalUnmount) { deferred = it })
        assertTrue(detached)
        assertEquals(2, unmountCalls)
    }
}

/** Child JVM fixture: a kernel file lock should disappear with this process. */
private object MountAccessLockHolder {
    @JvmStatic fun main(args: Array<String>) {
        MountAccessFileLock(File(args.single()))
        println("READY")
        System.out.flush()
        System.`in`.read()
    }
}
