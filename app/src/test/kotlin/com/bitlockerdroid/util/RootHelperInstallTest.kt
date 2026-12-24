package com.bitlockerdroid.util

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RootHelperInstallTest {
    @get:Rule val temporary = TemporaryFolder()

    private val binName = "libbitlocker_fuse.so"
    private val bundled = byteArrayOf(1, 2, 3, 4)

    private fun apkWith(vararg entries: Pair<String, ByteArray>): File {
        val apk = temporary.newFile("base.apk")
        ZipOutputStream(apk.outputStream()).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return apk
    }

    private fun nativeBin(): File = File(temporary.newFolder("lib"), binName)

    @Test fun apkFallbackReplacesAnExecutableOfTheSameSizeWithDifferentBytes() {
        val apk = apkWith(
            "lib/x86_64/$binName" to bundled,
            "lib/arm64-v8a/$binName" to byteArrayOf(9, 9, 9, 9)
        )
        val target = temporary.newFile("bitlocker_fuse").apply {
            writeBytes(byteArrayOf(4, 3, 2, 1))
            assertTrue(setExecutable(true, true))
        }
        val native = nativeBin()

        assertEquals(target, RootAccess.installBundledBinary(native, apk, "x86_64", target))
        assertArrayEquals(bundled, target.readBytes())
        assertTrue(target.canExecute())

        assertTrue(target.setLastModified(1_700_000_000_000L))
        val modified = target.lastModified()
        assertEquals(target, RootAccess.installBundledBinary(native, apk, "x86_64", target))
        assertEquals(modified, target.lastModified())
    }

    @Test fun posixInstallRestrictsBothStagedAndReusedHelpersToTheirOwner() {
        val target = File(temporary.root, "bitlocker_fuse")
        if (Files.getFileAttributeView(temporary.root.toPath(), PosixFileAttributeView::class.java) == null) return
        val native = nativeBin()
        val apk = apkWith("lib/x86_64/$binName" to bundled)
        val ownerOnly = PosixFilePermissions.fromString("rwx------")
        assertEquals(target, RootAccess.installBundledBinary(native, apk, "x86_64", target))
        assertEquals(ownerOnly, Files.getPosixFilePermissions(target.toPath()))

        Files.setPosixFilePermissions(target.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
        assertEquals(target, RootAccess.installBundledBinary(native, apk, "x86_64", target))
        assertEquals(ownerOnly, Files.getPosixFilePermissions(target.toPath()))
    }

    @Test fun missingApkEntryDoesNotReuseAStaleExecutable() {
        val apk = apkWith("lib/arm64-v8a/unrelated.so" to bundled)
        val target = temporary.newFile("bitlocker_fuse").apply {
            writeBytes(bundled)
            assertTrue(setExecutable(true, true))
        }

        assertNull(RootAccess.installBundledBinary(nativeBin(), apk, "arm64-v8a", target))
    }

    @Test fun failedAtomicReplaceLeavesDestinationIntactAndCleansStagingFile() {
        val apk = apkWith("lib/arm64-v8a/$binName" to bundled)
        val target = temporary.newFolder("bitlocker_fuse")
        val marker = File(target, "keep").apply { writeText("intact") }
        val native = nativeBin()

        assertThrows(IOException::class.java) {
            RootAccess.installBundledBinary(native, apk, "arm64-v8a", target)
        }
        assertEquals("intact", marker.readText())
        assertEquals(setOf("base.apk", "lib", "bitlocker_fuse"), temporary.root.list()!!.toSet())
    }

    @Test fun executableNativeLibraryTakesPriorityOverApk() {
        val native = nativeBin().apply {
            writeBytes(bundled)
            assertTrue(setExecutable(true, true))
        }
        val apk = File(temporary.root, "missing.apk")
        val target = File(temporary.root, "bitlocker_fuse")

        assertEquals(native, RootAccess.installBundledBinary(native, apk, "arm64-v8a", target))
    }
}
