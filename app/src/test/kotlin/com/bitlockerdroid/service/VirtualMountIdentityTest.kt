package com.bitlockerdroid.service

import com.bitlockerdroid.service.VirtualMountPermission.READ_ONLY
import com.bitlockerdroid.service.VirtualMountPermission.READ_WRITE
import org.junit.Assert.*
import org.junit.Test

class VirtualMountIdentityTest {
    private val signer = "ab".repeat(32)
    private val editor = MountAppIdentity(342L, signer)
    private val reader = MountAppIdentity(945L, "$signer,$signer")
    private val selection = MountSelection(
        mapOf("org.reader" to READ_ONLY, "org.editor" to READ_WRITE),
        mapOf("org.reader" to reader, "org.editor" to editor)
    )

    @Test fun stableVolumeKeysNeverUseDeviceNodesOrSharedHeaderIds() {
        val guid = "6c1ea528-4128-4a42-95bc-5ed050df0000"
        assertEquals(guid, VirtualMountIdentity.volumeKey(guid.uppercase()))
        for (bad in listOf("", "/dev/block/sdg5", "0-0-0-0-0",
            "00000000-0000-0000-0000-000000000000",
            BitLockerDetector.STATIC_BDE_GUID_FIXED, BitLockerDetector.STATIC_BDE_GUID_TOGO)) {
            assertThrows(IllegalArgumentException::class.java) { VirtualMountIdentity.volumeKey(bad) }
        }
    }

    @Test fun resolveCurrentIdsOnlyAfterVerifyingAllIdentities() {
        val saved = MountSelection.decode(selection.encode())
        assertEquals(selection, saved)
        assertEquals("--access=10001:ro,10006:rw", saved.resolve {
            if (it == "org.reader") MountApp(10001, reader) else MountApp(10006, editor)
        })
        for (other in listOf(editor.copy(firstInstall = 343L), editor.copy(signers = "cd".repeat(32)))) {
            assertThrows(IllegalArgumentException::class.java) {
                saved.resolve { if (it == "org.reader") MountApp(10001, reader) else MountApp(10006, other) }
            }
        }
        assertThrows(IllegalStateException::class.java) { saved.resolve { error("package missing") } }
    }

    @Test fun editorRequiresReselectionForMissingOrReinstalledApps() {
        val updated = MountSelection.decode(selection.copy(permissions = selection.permissions.mapValues { READ_ONLY }).encode())
        assertTrue(updated.staleApps(selection.identities).isEmpty())
        assertEquals(setOf("org.reader"), updated.staleApps(mapOf("org.editor" to editor)))
        val replaced = reader.copy(firstInstall = 946L)
        assertEquals(setOf("org.reader"), updated.staleApps(selection.identities + ("org.reader" to replaced)))
        assertThrows(IllegalArgumentException::class.java) {
            updated.resolve { if (it == "org.editor") MountApp(10001, editor) else MountApp(10002, replaced) }
        }
        val resigned = reader.copy(signers = "cd".repeat(32))
        assertEquals(setOf("org.reader"), updated.staleApps(selection.identities + ("org.reader" to resigned)))
        assertThrows(IllegalArgumentException::class.java) {
            updated.resolve { if (it == "org.editor") MountApp(10001, editor) else MountApp(10002, resigned) }
        }
    }

    @Test fun cardDistinguishesSavedAndEffectiveAccess() {
        fun lookup(name: String) = if (name == "org.reader") MountApp(10001, reader) else MountApp(10002, editor)
        val option = selection.resolve(::lookup)
        assertEquals(MountAccessStatus.Global, MountAccessStatus.check(true, null, { null }, ::lookup))
        assertEquals(MountAccessStatus.Restricted(2), MountAccessStatus.check(false, null, { selection }, ::lookup))
        assertEquals(MountAccessStatus.Restricted(2), MountAccessStatus.check(true, option, { selection }, ::lookup))
        assertEquals(MountAccessStatus.Invalid, MountAccessStatus.check(true, null, { selection }, ::lookup))
        assertEquals(MountAccessStatus.Invalid, MountAccessStatus.check(true, option, { null }, ::lookup))
        assertEquals(MountAccessStatus.Invalid, MountAccessStatus.check(true, "--access=10001:rw", { selection }, ::lookup))
    }

    @Test fun cardDoesNotAdvertiseGlobalWhenGrantsCannotBeVerified() {
        assertEquals(MountAccessStatus.Invalid, MountAccessStatus.check(false, null, { error("corrupt") }) { error(it) })
        assertEquals(MountAccessStatus.Invalid, MountAccessStatus.check(false, null, { selection }) { error("missing") })
        assertEquals(MountAccessStatus.Invalid, MountAccessStatus.check(false, null, { selection }) {
            MountApp(10001, reader.copy(firstInstall = 946L))
        })
    }

    @Test fun corruptPolicyCannotBecomeGlobalOrSilentlyDropAnEntry() {
        val valid = selection.encode()
        for (bad in listOf("", "org.editor", "$valid\n$valid", valid.replace("READ_ONLY", "any"),
            valid.replace(signer, "bad"), valid.replace("342", "0"), "$valid\n")) {
            assertThrows(IllegalArgumentException::class.java) { MountSelection.decode(bad) }
        }
    }
}
