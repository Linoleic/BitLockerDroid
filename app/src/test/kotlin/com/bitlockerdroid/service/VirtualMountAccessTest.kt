package com.bitlockerdroid.service

import com.bitlockerdroid.service.VirtualMountPermission.READ_ONLY
import com.bitlockerdroid.service.VirtualMountPermission.READ_WRITE
import org.junit.Assert.*
import org.junit.Test

class VirtualMountAccessTest {
    @Test fun globalNeedsNoPackageLookup() {
        assertNull(VirtualMountAccess.option(null) { error("unexpected lookup") })
    }

    @Test fun fullProfileIdsAreSortedAndResolvedAtEachMount() {
        val apps = mapOf("editor" to READ_WRITE, "viewer" to READ_ONLY)
        assertEquals("--access=10010:ro,110010:rw", VirtualMountAccess.option(apps) {
            if (it == "editor") 110010 else 10010
        })
        assertEquals("--access=10010:ro,10011:rw", VirtualMountAccess.option(apps) {
            if (it == "editor") 10011 else 10010
        })
    }

    @Test fun unusableSelectionNeverFallsBackToGlobal() {
        val app = mapOf("viewer" to READ_ONLY)
        assertThrows(IllegalArgumentException::class.java) { VirtualMountAccess.option(emptyMap()) { 10001 } }
        for (uid in listOf(-1, 0, 1013, 2000, 20000, 101013)) {
            assertThrows(IllegalArgumentException::class.java) { VirtualMountAccess.option(app) { uid } }
        }
        assertThrows(IllegalStateException::class.java) { VirtualMountAccess.option(app) { error("missing") } }
        assertThrows(IllegalArgumentException::class.java) {
            VirtualMountAccess.option(app + ("another" to READ_WRITE)) { 10000 }
        }
        assertThrows(IllegalArgumentException::class.java) {
            VirtualMountAccess.option((1..65).associate { "$it" to READ_ONLY }) { 10000 + it.toInt() }
        }
    }
}
