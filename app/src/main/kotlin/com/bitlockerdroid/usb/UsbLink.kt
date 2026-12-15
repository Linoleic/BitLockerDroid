package com.bitlockerdroid.usb

/** Negotiated rate and independently advertised USB capability, in decimal Mbps. */
data class UsbLink(
    val speed: Int?,
    val maximum: Int?,
    val transport: String?,
    val estimated: Boolean = false,
    val hostMaximum: Int? = null
) {
    val effectiveMaximum: Int? get() = when {
        maximum != null && hostMaximum != null -> minOf(maximum, hostMaximum)
        else -> maximum
    }

    val hostCapped: Boolean get() =
        speed != null && maximum != null && hostMaximum != null &&
            hostMaximum < maximum && speed >= hostMaximum

    // A 1024-byte bulk endpoint alone cannot distinguish 5, 10 and 20 Gbps.
    val limited: Boolean? get() {
        val expected = effectiveMaximum ?: return null
        return when {
            speed == null || (estimated && speed >= 5000 && expected > 5000) -> null
            else -> speed < expected
        }
    }

    companion object {
        fun fromHost(kernelSpeed: Int, packetSize: Int, bos: ByteArray?, hostMaximum: Int? = null): UsbLink {
            val speed = when (kernelSpeed) {
                2 -> 12
                3 -> 480
                5 -> 5000
                6 -> 10000 // USB_SPEED_SUPER_PLUS is a lower bound
                else -> when (packetSize) {
                    1024 -> 5000
                    512 -> 480
                    64 -> 12
                    else -> null
                }
            }
            return UsbLink(speed, UsbBos.maximum(bos, speed), "BOT", kernelSpeed !in setOf(2, 3, 5), hostMaximum)
        }

        internal fun parseDtMaximumSpeed(raw: String?): Int? {
            val value = raw?.trim { it == '\u0000' || it.isWhitespace() } ?: return null
            return when (value) {
                "low-speed" -> 1
                "full-speed" -> 12
                "high-speed" -> 480
                "super-speed" -> 5000
                "super-speed-plus", "super-speed-plus-gen2x1", "super-speed-plus-gen1x2" -> 10000
                "super-speed-plus-gen2x2" -> 20000
                else -> null
            }
        }

        internal fun readHostMaximumFromBusDir(
            busDir: java.io.File,
            resolvedBusDir: java.io.File? = null
        ): Int? = runCatching {
            val resolved = resolvedBusDir
                ?: runCatching { busDir.canonicalFile }.getOrNull()
                ?: busDir
            val rootParent = resolved.parentFile
            val usbRootRegex = Regex("""usb\d+""")
            var maxSpeed: Int? = null
            rootParent?.listFiles()?.forEach { child ->
                if (usbRootRegex.matches(child.name)) {
                    val s = runCatching { java.io.File(child, "speed").readText().trim().toIntOrNull() }.getOrNull()
                    if (s != null && s > 0 && (maxSpeed == null || s > maxSpeed!!)) {
                        maxSpeed = s
                    }
                }
            }
            if (maxSpeed == null) {
                for (candidate in listOf(busDir, resolved)) {
                    val s = runCatching { java.io.File(candidate, "speed").readText().trim().toIntOrNull() }.getOrNull()
                    if (s != null && s > 0 && (maxSpeed == null || s > maxSpeed!!)) {
                        maxSpeed = s
                    }
                }
            }
            var dtCap: Int? = null
            var cur: java.io.File? = rootParent
            repeat(4) {
                val dir = cur ?: return@repeat
                val dtFile = java.io.File(dir, "of_node/maximum-speed")
                val parsed = runCatching { if (dtFile.exists()) parseDtMaximumSpeed(dtFile.readText()) else null }.getOrNull()
                if (parsed != null && (dtCap == null || parsed < dtCap!!)) {
                    dtCap = parsed
                }
                cur = dir.parentFile
            }
            if (dtCap != null && (maxSpeed == null || dtCap!! < maxSpeed!!)) dtCap else maxSpeed
        }.getOrNull()

        internal fun readHostMaximum(usbDeviceName: String?): Int? {
            if (usbDeviceName.isNullOrBlank()) return null
            val parts = usbDeviceName.trimEnd('/').split('/')
            val bus = parts.getOrNull(parts.size - 2)?.toIntOrNull()?.takeIf { it in 1..999 } ?: return null
            val busDir = java.io.File("/sys/bus/usb/devices/usb$bus")
            val resolved = runCatching { busDir.canonicalFile }.getOrNull()
                ?: runCatching {
                    val linkTarget = android.system.Os.readlink(busDir.path)
                    java.io.File("/sys/bus/usb/devices", linkTarget).canonicalFile
                }.getOrNull()
            return readHostMaximumFromBusDir(busDir, resolved)
        }
    }
}

/** USB 3.x BOS device capabilities. Reject truncated or inconsistent descriptors. */
internal object UsbBos {
    const val LIMIT = 1024

    fun read(getDescriptor: (ByteArray) -> Int): ByteArray? {
        val header = ByteArray(5)
        if (getDescriptor(header) != 5 || header.u8(0) != 5 || header.u8(1) != 15) return null
        val length = header.u16(2)
        if (length !in 8..LIMIT) return null
        return ByteArray(length).takeIf { getDescriptor(it) == length }
    }

    private fun ByteArray.u8(at: Int) = this[at].toInt() and 255
    private fun ByteArray.u16(at: Int) = u8(at) or (u8(at + 1) shl 8)

    fun maximum(bytes: ByteArray?, current: Int?): Int? {
        val b = bytes ?: return null
        if (b.size !in 8..LIMIT || b.u8(0) != 5 || b.u8(1) != 15 || b.u16(2) != b.size) return null
        var at = 5
        var ss = false
        var plus: Int? = null
        repeat(b.u8(4)) {
            if (at + 3 > b.size) return null
            val len = b.u8(at)
            if (len < 3 || at + len > b.size || b.u8(at + 1) != 16) return null
            when (b.u8(at + 2)) {
                3 -> {
                    if (len != 10 || ss || b.u16(at + 4) and 8 == 0) return null
                    ss = true
                }
                10 -> {
                    if (len < 16 || plus != null) return null
                    val count = (b.u8(at + 4) and 31) + 1
                    if (len != 12 + count * 4) return null
                    // Only use matching symmetric RX/TX rates. Minimum lane counts
                    // are not evidence for an optional second lane.
                    val rx = mutableSetOf<Pair<Int, Int>>()
                    val tx = mutableSetOf<Pair<Int, Int>>()
                    repeat(count) lanes@{ index ->
                        val pos = at + 12 + index * 4
                        val attr = b.u8(pos)
                        if (b.u8(pos + 1) ushr 6 != 1) return@lanes
                        val mult = when ((attr ushr 4) and 3) {
                            3 -> 1000L
                            2 -> 1L
                            else -> 0L
                        }
                        val rateLong = b.u16(pos + 2).toLong() * mult
                        if (rateLong !in 1L..Int.MAX_VALUE.toLong()) return@lanes
                        val pair = (attr and 15) to rateLong.toInt()
                        when (attr ushr 6) {
                            0 -> rx.add(pair)
                            2 -> tx.add(pair)
                        }
                    }
                    plus = rx.intersect(tx).maxOfOrNull { it.second }?.takeIf { it in setOf(5000, 10000, 20000) } ?: return null
                }
            }
            at += len
        }
        if (!ss || at != b.size) return null
        return (plus ?: 5000).takeIf { current == null || it >= current }
    }
}
