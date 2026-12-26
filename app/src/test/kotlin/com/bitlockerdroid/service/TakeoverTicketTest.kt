package com.bitlockerdroid.service

import com.bitlockerdroid.usb.UsbDiskLayout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TakeoverTicketTest {
    // P202 uses an extended partition with logical partitions 5..13. UUIDs and
    // device identifiers here are representative fixtures, not live device IDs.
    private val p202Layout = UsbDiskLayout(
        blocks = 1_953_525_168L, sectorSize = 512, extendedIndex = 1,
        entries = (5..13).map {
            UsbDiskLayout.Entry(it, 4096L + (it - 5) * 2_099_200L, 2_097_152L,
                it <= 10, if (it > 10) "NTFS" else null)
        }
    )
    private val p202 = TakeoverTicket(
        target = ShizukuVolumes.Target("/dev/block/sdi", "HIKSEMI P202", listOf("Data"), 1234L,
            mapOf("public:8,145" to "1234-ABCD", "public:8,146" to "5678-ABCD", "public:8,147" to "9012-ABCD")),
        address = "/dev/bus/usb/001/002", id = 1002, usbInode = 5678L, boot = 12,
        original = mapOf(11 to "1234-ABCD", 12 to "5678-ABCD", 13 to "9012-ABCD"),
        claimStarted = true, layout = p202Layout
    )

    @Test fun p202ExtendedLayoutAndRecoveryMetadataRoundTripWithoutLabels() {
        val raw = p202.encode()
        val json = JSONObject(raw)
        assertEquals(p202.target.disk, json.getString("disk"))
        assertEquals(p202.target.name, json.getString("name"))
        assertEquals(p202.target.inode, json.getLong("inode"))
        assertEquals("1234-ABCD", json.getJSONObject("volumes").getString("public:8,145"))
        assertEquals("1234-ABCD", json.getJSONObject("original").getString("11"))
        assertTrue(json.getBoolean("claimStarted"))
        assertEquals(9, json.getJSONObject("layout").getJSONArray("entries").length())
        assertFalse(json.has("labels"))
        assertEquals(p202.copy(target = p202.target.copy(labels = emptyList())), TakeoverTicket.decode(raw))
    }

    @Test fun gptWithFourKiBSectorsRoundTrips() {
        val layout = UsbDiskLayout(100_000L, 4096, listOf(
            UsbDiskLayout.Entry(1, 256L, 4096L, true),
            UsbDiskLayout.Entry(2, 8192L, 4096L, false, "exFAT")
        ))
        val ticket = p202.copy(layout = layout, original = mapOf(2 to "1234-ABCD"),
            target = p202.target.copy(labels = emptyList(), volumes = mapOf("public:8,2" to "1234-ABCD")))
        assertEquals(ticket, TakeoverTicket.decode(ticket.encode()))
    }

    private fun legacy() = JSONObject().put("disk", "/dev/block/sdi").put("name", "HIKSEMI P202")
        .put("inode", 1234L).put("volumes", JSONObject().put("public:8,145", "1234-ABCD"))
        .put("address", "/dev/bus/usb/001/002").put("id", 1002).put("usb", 5678L).put("boot", 12)

    @Test fun legacyRecordRetainsCoreIdentityAndDefaultsOptionalFields() {
        val ticket = TakeoverTicket.decode(legacy().toString())
        assertEquals(p202.target.copy(labels = emptyList(), volumes = mapOf("public:8,145" to "1234-ABCD")), ticket.target)
        assertEquals(p202.address, ticket.address)
        assertEquals(p202.id, ticket.id)
        assertEquals(p202.usbInode, ticket.usbInode)
        assertEquals(p202.boot, ticket.boot)
        assertTrue(ticket.original.isEmpty())
        assertFalse(ticket.claimStarted)
        assertNull(ticket.layout)
    }

    @Test fun damagedOptionalMetadataDoesNotPreventCoreRecovery() {
        val valid = JSONObject(p202.encode())
        val badLayout = JSONObject(valid.toString()).put("layout", JSONObject().put("entries", "bad"))
        val badOriginal = JSONObject(valid.toString()).put("original", JSONObject().put("not-a-partition", ""))
        val malformed = JSONObject(valid.toString()).put("layout", JSONArray()).put("original", JSONArray())
        for (raw in listOf(badLayout, badOriginal, malformed)) {
            val ticket = TakeoverTicket.decode(raw.toString())
            assertEquals(p202.target.copy(labels = emptyList()), ticket.target)
            assertEquals(p202.address, ticket.address)
            assertEquals(p202.usbInode, ticket.usbInode)
            assertNull(ticket.layout)
        }
    }

    @Test fun rejectsEmptyOrDuplicateTargetUuids() {
        val invalid = listOf(
            JSONObject(),
            JSONObject().put("public:8,1", ""),
            JSONObject().put("public:8,1", "  "),
            JSONObject().put("public:8,1", "1234-ABCD").put("public:8,2", "1234-ABCD")
        )
        for (volumes in invalid) {
            assertThrows(Exception::class.java) { TakeoverTicket.decode(legacy().put("volumes", volumes).toString()) }
        }
    }

    @Test fun rejectsInvalidCoreIdentity() {
        val invalid = listOf("disk" to "", "address" to "", "inode" to 0L,
            "usb" to 0L, "id" to 0, "boot" to -1)
        for ((key, value) in invalid) {
            assertThrows("Invalid $key", Exception::class.java) {
                TakeoverTicket.decode(legacy().put(key, value).toString())
            }
        }
        for (key in listOf("disk", "address", "inode", "usb", "id", "boot", "volumes")) {
            assertThrows("Missing $key", Exception::class.java) {
                TakeoverTicket.decode(legacy().also { it.remove(key) }.toString())
            }
        }
    }

    @Test fun restartRebuildsDisplayOnlyForOriginalVolumesOnTheNewKernelNodes() {
        val ticket = TakeoverTicket.decode(p202.encode())
        val mounted = ticket.original.map { (index, uuid) ->
            UnencryptedVolume(id = uuid, uuid = uuid, label = "", partitionIndex = index,
                partitionName = "sdg$index", fsType = "fuseblk")
        }
        val nodes = listOf("sdg1") + (5..13).map { "sdg$it" }
        fun rebuild(volumes: List<UnencryptedVolume>) = SystemDiskInventory.returnedSnapshot(
            "sdg", requireNotNull(ticket.layout), volumes, ticket.original, nodes, "new")
        val live = SystemDiskInventory("/dev/block/sdg", "P202", 0, emptyList())
        val saved = requireNotNull(rebuild(mounted))
        val inventory = SystemDiskInventory.combine(live, nodes, "new", saved)
        assertEquals(9, inventory.partitions.size)
        assertEquals(6, inventory.partitions.count { it.previouslyBitLocker })
        assertEquals(live, SystemDiskInventory.combine(live, nodes, "other", saved))
        assertNull(rebuild(mounted.dropLast(1)))
        assertNull(rebuild(mounted.map { if (it.partitionIndex == 11) it.copy(uuid = "other") else it }))
    }

    @Test fun releaseAndClaimCheckpointsRemainRecoverableBeforeLayoutIsAvailable() {
        for (started in listOf(false, true)) {
            val ticket = TakeoverTicket.decode(p202.copy(claimStarted = started, layout = null).encode())
            assertEquals(started, ticket.claimStarted)
            assertEquals(p202.original, ticket.original)
            assertNull(ticket.layout)
        }
    }
}
