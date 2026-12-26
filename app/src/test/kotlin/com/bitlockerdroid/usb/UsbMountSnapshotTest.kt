package com.bitlockerdroid.usb

import com.bitlockerdroid.usb.UsbMountSnapshot.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class UsbMountSnapshotTest {
    private val p202 = "/dev/bus/usb/002/003"
    private val lexar = "/dev/bus/usb/002/004"
    private val usb = "../../devices/platform/xhci/usb2/2-1"
    private val disk = "$usb/2-1.2/2-1.2:1.0/host1/target1:0:0/1:0:0:0/block/sdg"
    private val links = mapOf(
        "/sys/dev/char/189:130" to "$usb/2-1.2",
        "/sys/dev/char/189:131" to "$usb/2-1.4",
        "/sys/dev/block/8:107" to "$disk/sdg11",
        "/sys/dev/block/8:108" to "$disk/sdg12",
        "/sys/dev/block/8:109" to "$disk/sdg13",
        "/sys/class/block/sdg11" to "$disk/sdg11",
        "/sys/dev/block/179:1" to "../../devices/platform/soc/mmc_host/mmc0/mmc0:0001/block/mmcblk0/mmcblk0p1"
    )
    private val mounts = listOf(
        "/dev/block/vold/public:8,107 /mnt/media_rw/NT fuseblk rw 0 0",
        "/dev/block/vold/public:8,108 /mnt/media_rw/EX exfat rw 0 0",
        "/dev/block/vold/public:8,109 /mnt/media_rw/FP vfat ro 0 0"
    )
    private fun snapshot(ids: List<String?>, vararg lines: String) =
        UsbMountSnapshot.parse(ids, lines.asSequence(), links::get)

    @Test fun mixedDiskBlocksAllItsPartitionsButNotTheOtherHubPort() {
        val view = snapshot(listOf("nt", "EX", "FP"), *mounts.toTypedArray())
        assertEquals(setOf("/dev/block/sdg"), view.mountedDisks)
        assertEquals(true, view.ownsDisk(p202, "/dev/block/sdg", links::get))
        assertEquals(false, view.ownsDisk(lexar, "/dev/block/sdg", links::get))
        assertEquals(false, view.ownsDisk(p202, "/dev/block/sdh", links::get))
        assertEquals(State.MOUNTED, view.state(p202, links::get))
        assertEquals(State.FREE, view.state(lexar, links::get))
    }

    @Test fun oneReadOnlySiblingOrDirectBlockMountIsEnough() {
        assertEquals(State.MOUNTED, snapshot(emptyList(), mounts.last()).state(p202, links::get))
        val direct = snapshot(listOf("NT"), "/dev/block/sdg11 /storage/NT fuseblk rw 0 0")
        assertEquals(State.MOUNTED, direct.state(p202, links::get))
    }

    @Test fun unknownVolumeOrHiddenSysfsNeverAuthorizesAClaim() {
        val visible = snapshot(listOf("EX"), mounts[1])
        assertEquals(State.UNKNOWN, visible.state(p202) { null })
        assertEquals(State.UNKNOWN, visible.state("bogus", links::get))
        assertEquals(State.UNKNOWN, snapshot(listOf(null)).state(p202, links::get))
        assertEquals(State.UNKNOWN, snapshot(listOf("EX"), "/dev/fuse /storage/EX fuse rw 0 0").state(p202, links::get))
        assertEquals(State.UNKNOWN, snapshot(emptyList(), "/dev/block/vold/public:8,250 /mnt/media_rw/X vfat rw 0 0").state(p202, links::get))
        val partial = snapshot(listOf("EX", "OTHER"), mounts[1])
        assertEquals(State.MOUNTED, partial.state(p202, links::get))
        assertEquals(State.UNKNOWN, partial.state(lexar, links::get))
    }

    @Test fun builtInSdSlotAndEmulatedStorageAreNotUsbSiblings() {
        val view = snapshot(listOf("SD"), "/dev/block/vold/public:179,1 /mnt/media_rw/SD vfat rw 0 0",
            "/dev/fuse /storage/emulated fuse rw 0 0")
        assertEquals(State.FREE, view.state(p202, links::get))
    }

    @Test fun delayedGrantAndResetRecheckOwnershipAndUnmountAllowsRetry() {
        var current = snapshot(emptyList())
        val guard = UsbClaimGuard { current.state(p202, links::get) }
        var claims = 0
        guard.checkAvailable()
        current = snapshot(listOf("EX"), mounts[1])
        assertThrows(IOException::class.java) { guard.claim { claims++; true } }
        current = snapshot(emptyList())
        assertEquals(0, claims)
        guard.claim { claims++; true }
        current = snapshot(listOf("EX"))
        assertThrows(IOException::class.java) { guard.claim { claims++; true } }
        assertEquals(1, claims)
    }

    @Test fun remountHoldBlocksClaimsEvenAfterLastMountDisappears() {
        val held = UsbMountSnapshot.parse(emptyList(), emptySequence(), links::get, setOf(p202))
        assertEquals(State.UNKNOWN, held.state(p202, links::get))
        assertEquals(State.FREE, held.state(lexar, links::get))
        assertEquals(State.FREE, held.ownership(p202, links::get))
        val mounted = UsbMountSnapshot.parse(listOf("NT"), sequenceOf(mounts.first()), links::get, setOf(p202))
        assertEquals(State.MOUNTED, mounted.ownership(p202, links::get))
        val unknown = UsbMountSnapshot.parse(listOf(null), emptySequence(), links::get, setOf(p202))
        assertEquals(State.UNKNOWN, unknown.ownership(p202, links::get))
        val guard = UsbClaimGuard { held.state(p202, links::get) }
        assertThrows(IOException::class.java) { guard.claim { error("must not claim") } }
        assertEquals(State.FREE, snapshot(emptyList()).state(p202, links::get))
    }

    @Test fun remountHoldSurvivesProcessDeathButNotDeviceReboot() {
        val addresses = mapOf(p202 to 123, lexar to 122)
        assertEquals(setOf(p202), UsbMountSnapshot.heldAddresses(addresses, 123))
        assertEquals(emptySet<String>(), UsbMountSnapshot.heldAddresses(addresses, 124))
        assertEquals(addresses.keys, UsbMountSnapshot.heldAddresses(addresses, -1))
    }
}
