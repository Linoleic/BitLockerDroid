package com.bitlockerdroid.usb

/** Parsed identity encoded by USB Host partition paths such as `usb://2003/p5` or `usb://2003/l1/p5`. */
data class UsbPartitionPathInfo(
    val deviceKey: String,
    val partitionIndex: Int,
    val startSector: Long,
    val lun: Int = 0,
)

object UsbPartitionPathSupport {
    private val partitionSegment = Regex("(?i)^p?(\\d+)$")
    private val lunSegment = Regex("(?i)^l(\\d+)$")

    /**
     * Parses both the current `usb://<deviceId>/p<partition>` / `usb://<deviceId>/l<lun>/p<partition>`
     * forms and older multi-component forms whose final component is a numeric partition index.
     * The start sector is only known when supplied by the live partition scan.
     */
    fun parse(path: String, discoveredStartLba: Long? = null): UsbPartitionPathInfo? {
        if (!path.startsWith("usb://")) return null

        val components = path.removePrefix("usb://").split('/')
        if (components.size < 2 || components.first().isBlank()) return null

        var lun = 0
        if (components.size == 3) {
            val lunMatch = lunSegment.matchEntire(components[1])
            if (lunMatch != null) {
                val parsedLun = lunMatch.groupValues[1].toIntOrNull() ?: return null
                if (parsedLun !in 1..15) return null
                lun = parsedLun
            }
        }

        val index = partitionSegment.matchEntire(components.last())
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
            ?: return null

        return UsbPartitionPathInfo(
            deviceKey = components.first(),
            partitionIndex = index,
            startSector = discoveredStartLba?.takeIf { it >= 0L } ?: 0L,
            lun = lun,
        )
    }

    fun parseLun(path: String): Int {
        if (!path.startsWith("usb://")) return 0
        val components = path.removePrefix("usb://").split('/')
        if (components.size < 2) return 0
        val parsed = lunSegment.matchEntire(components[1])?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return 0
        return parsed.takeIf { it in 1..15 } ?: 0
    }

    fun parentDiskNode(path: String): String {
        if (!path.startsWith("usb://")) return path
        val components = path.removePrefix("usb://").split('/')
        if (components.isEmpty() || components[0].isBlank()) return path
        val lun = parseLun(path)
        return if (lun > 0) "usb://${components[0]}/l$lun" else "usb://${components[0]}"
    }

    fun format(deviceId: Int, partitionIndex: Int, lun: Int = 0): String {
        require(deviceId >= 0) { "deviceId must be non-negative" }
        require(partitionIndex > 0) { "partitionIndex must be positive" }
        require(lun in 0..15) { "lun must be in 0..15" }
        return if (lun == 0) "usb://$deviceId/p$partitionIndex" else "usb://$deviceId/l$lun/p$partitionIndex"
    }
}

object UsbLunSupport {
    fun parseMaxLun(transferResult: Int, rawByte: Byte): Int {
        if (transferResult != 1) return 0
        val maxLun = rawByte.toInt() and 0xFF
        return maxLun.takeIf { it in 0..15 } ?: 0
    }
}

/** Keeps transient read failures from being treated as proof of an unencrypted device. */
object UsbPartitionScanPolicy {
    fun isConfirmedEmpty(scanCompleted: Boolean, bitLockerPartitionCount: Int): Boolean =
        scanCompleted && bitLockerPartitionCount == 0
}
