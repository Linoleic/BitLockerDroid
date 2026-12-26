package com.bitlockerdroid.service

import com.bitlockerdroid.usb.UsbDiskLayout
import org.json.JSONArray
import org.json.JSONObject

/** A journal for returning a disk, never authority to unlock or access its files. */
internal data class TakeoverTicket(
    val target: ShizukuVolumes.Target, val address: String, val id: Int,
    val usbInode: Long, val boot: Int, val original: Map<Int, String> = emptyMap(),
    val claimStarted: Boolean = false, val layout: UsbDiskLayout? = null
) {
    fun encode(): String {
        val json = JSONObject().put("disk", target.disk).put("name", target.name)
            .put("inode", target.inode).put("volumes", JSONObject(target.volumes))
            .put("address", address).put("id", id).put("usb", usbInode).put("boot", boot)
            .put("claimStarted", claimStarted)
            .put("original", JSONObject(original.mapKeys { it.key.toString() }))
        layout?.let { disk ->
            val entries = JSONArray()
            for (part in disk.entries) {
                entries.put(JSONObject().put("index", part.index).put("start", part.startLba)
                    .put("count", part.sectorCount).put("encrypted", part.bitLocker)
                    .put("format", part.fsType))
            }
            json.put("layout", JSONObject().put("blocks", disk.blocks).put("sector", disk.sectorSize)
                .put("extended", disk.extendedIndex).put("entries", entries))
        }
        return json.toString()
    }

    companion object {
        fun decode(raw: String): TakeoverTicket {
            val json = JSONObject(raw)
            val volumes = json.getJSONObject("volumes")
            val ids = volumes.keys().asSequence().associateWith { volumes.get(it) as String }
            require(ids.isNotEmpty() && ids.keys.all { it.matches(Regex("public:[0-9]+,[0-9]+")) })
            require(ids.values.all { ShellSystemVolumeBackend.validUuid.matches(it) } &&
                ids.values.distinctBy { it.lowercase() }.size == ids.size)
            val target = ShizukuVolumes.Target(json.getString("disk"), json.getString("name"),
                emptyList(), json.getLong("inode"), ids)
            val address = json.getString("address")
            val id = json.getInt("id")
            val inode = json.getLong("usb")
            val boot = json.getInt("boot")
            require(target.disk.matches(Regex("/dev/block/sd[a-z]+")) && target.inode > 0)
            require(address.matches(Regex("/dev/bus/usb/[0-9]{3}/[0-9]{3}")) &&
                address.split('/').takeLast(2).all { it.toInt() > 0 })
            require(id > 0 && inode > 0 && boot >= 0)
            // A legacy ticket or corrupt optional metadata must still allow verified remount.
            val original = runCatching {
                val map = json.getJSONObject("original")
                map.keys().asSequence().associate { it.toInt() to (map.get(it) as String) }.also {
                    require(it.keys.all { index -> index > 0 } && it.size == ids.size &&
                        it.values.toSet() == ids.values.toSet())
                }
            }.getOrDefault(emptyMap())
            val layout = if (original.isEmpty()) null else runCatching {
                decodeLayout(json.getJSONObject("layout"))
            }.getOrNull()
            return TakeoverTicket(target, address, id, inode, boot, original,
                json.opt("claimStarted") == true, layout)
        }

        private fun decodeLayout(data: JSONObject): UsbDiskLayout {
            val entries = data.getJSONArray("entries")
            require(entries.length() in 1..4096)
            val parts = List(entries.length()) { i ->
                val part = entries.getJSONObject(i)
                UsbDiskLayout.Entry(part.getInt("index"), part.getLong("start"), part.getLong("count"),
                    part.get("encrypted") as Boolean, part.opt("format") as? String)
            }
            return UsbDiskLayout(data.getLong("blocks"), data.getInt("sector"), parts,
                if (data.isNull("extended")) null else data.getInt("extended"))
        }
    }
}
