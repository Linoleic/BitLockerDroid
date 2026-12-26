package com.bitlockerdroid.service

import com.bitlockerdroid.service.ShizukuVolumes.Access
import org.junit.Assert.*
import org.junit.Test

class ShizukuVolumesTest {
    @Test fun requiresShellAndExplicitAuthorization() {
        for (uid in listOf(0, -1, 1000)) {
            assertEquals(Access.NOT_SHELL, ShizukuVolumes.connectedAccess(uid, { error("not Shell") }, { true }))
        }
        assertEquals(Access.REQUIRED, ShizukuVolumes.connectedAccess(2000, { false }, { false }))
        assertEquals(Access.DENIED, ShizukuVolumes.connectedAccess(2000, { false }, { true }))
        assertEquals(Access.GRANTED, ShizukuVolumes.connectedAccess(2000, { true }, { false }))
    }

    private val disk = SystemDiskInventory("/dev/block/sdg", "P202", 0, emptyList())
    private val np = UnencryptedVolume("NP", "NP", uuid = "NP", blockDevice = "/dev/block/vold/public:8,107", systemDisk = disk)

    @Test fun neverOffersPartialOrAmbiguousRemounts() {
        for (other in listOf(np.copy(readOnly = true), np.copy(uuid = null), np.copy(blockDevice = null),
            np.copy(blockDevice = "/dev/block/sdg11"), np.copy(id = "duplicate"))) {
            assertTrue(ShizukuVolumes.targets(listOf(np, other)) { 123L }.isEmpty())
        }
        assertTrue(ShizukuVolumes.targets(listOf(np)) { error("no inode") }.isEmpty())
        assertTrue(ShizukuVolumes.targets(listOf(np.copy(systemDisk = null))) { 123L }.isEmpty())
        assertEquals(mapOf("public:8,107" to "NP"), ShizukuVolumes.targets(listOf(np)) { 123L }.single().volumes)
    }
}
