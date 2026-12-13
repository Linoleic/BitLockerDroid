package com.bitlockerdroid.usb

/** Negotiated rate and independently advertised USB capability, in decimal Mbps. */
data class UsbLink(
    val speed: Int?,
    val maximum: Int?,
    val transport: String?,
    val estimated: Boolean = false
) {
    // A 1024-byte bulk endpoint alone cannot distinguish 5, 10 and 20 Gbps.
    val limited: Boolean? get() = when {
        speed == null || maximum == null || estimated && speed >= 5000 -> null
        else -> speed < maximum
    }

    companion object {
        fun fromHost(kernelSpeed: Int, packetSize: Int, bos: ByteArray?): UsbLink {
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
            return UsbLink(speed, UsbBos.maximum(bos, speed), "BOT", kernelSpeed !in setOf(2, 3, 5))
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
                        val rate = b.u8(pos + 2) * when ((attr ushr 4) and 3) {
                            3 -> 1000
                            2 -> 1
                            else -> 0
                        }
                        val pair = (attr and 15) to rate
                        when (attr ushr 6) {
                            0 -> rx.add(pair)
                            2 -> tx.add(pair)
                        }
                    }
                    plus = rx.intersect(tx).maxOfOrNull { it.second }?.takeIf { it == 10000 } ?: return null
                }
            }
            at += len
        }
        if (!ss || at != b.size) return null
        return (plus ?: 5000).takeIf { current == null || it >= current }
    }
}
