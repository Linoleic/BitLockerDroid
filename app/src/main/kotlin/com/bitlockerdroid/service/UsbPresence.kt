package com.bitlockerdroid.service

import java.io.IOException

/** A successful probe can discover volumes even while the bus is settling.
 * Only a complete snapshot may discard older sessions. */
internal data class UsbPresence(
    val nodes: List<String>,
    val devices: Set<String>,
    val parents: Set<String>
) {
    companion object {
        // Return a framed inventory. An unmatched glob is normal, a failed read is not.
        val command = """
            set -e
            [ -r /sys/block ] && [ -x /sys/block ] || exit 1
            if [ -d /dev/block/vold ]; then
                [ -r /dev/block/vold ] && [ -x /dev/block/vold ] || exit 1
                for n in /dev/block/vold/public:* /dev/block/vold/disk:*; do
                    [ -b "${'$'}n" ] || continue
                    echo "${'$'}n"
                done
            fi
            for d in /sys/block/sd*; do
                [ -e "${'$'}d" ] || continue
                link=$(readlink -f "${'$'}d")
                case "${'$'}link" in */usb*/*) ;; *) continue;; esac
                iface=${'$'}{link%%/host*}
                usb=${'$'}{iface%/*}
                base=${'$'}{d##*/}
                if bus=$(cat "${'$'}usb/busnum" 2>/dev/null) && dev=$(cat "${'$'}usb/devnum" 2>/dev/null); then
                    printf "disk /dev/block/%s /dev/bus/usb/%03d/%03d\n" "${'$'}base" "${'$'}bus" "${'$'}dev"
                else
                    # Vendor kernels can expose the block node without standard USB ancestry.
                    echo "disk /dev/block/${'$'}base unknown"
                fi
                parts=0
                for p in "${'$'}d"/"${'$'}base"[0-9]*; do
                    [ -e "${'$'}p" ] || continue
                    id=$(cat "${'$'}p/dev")
                    echo "node /dev/block/${'$'}{p##*/} ${'$'}id"
                    parts=1
                done
                if [ "${'$'}parts" = 0 ]; then
                    id=$(cat "${'$'}d/dev")
                    echo "node /dev/block/${'$'}base ${'$'}id"
                fi
            done
            echo END
        """.trimIndent()

        private val alias = Regex("/dev/block/vold/(public|disk):[0-9]+,[0-9]+")
        private val disk = Regex("disk (/dev/block/sd[a-z]+) (/dev/bus/usb/[0-9]+/[0-9]+|unknown)")
        private val node = Regex("node (/dev/block/sd[a-z]+[0-9]*) ([0-9]+:[0-9]+)")

        fun hostNodes(nodes: List<String>, online: Set<Int>, tracked: Collection<String>): List<String> =
            nodes + tracked.filter {
                it.startsWith("usb://") && it.removePrefix("usb://").substringBefore('/').toIntOrNull() in online
            }

        fun parse(result: Pair<Int, String>?): UsbPresence {
            fun failed(): Nothing = throw IOException("Incomplete Root block inventory")
            if (result == null || result.first != 0) failed()
            val lines = result.second.trim().lines()
            if (lines.last() != "END") failed()
            val aliases = mutableListOf<String>()
            val nodes = mutableListOf<Pair<String, String>>()
            val parents = mutableSetOf<String>()
            val devices = mutableSetOf<String>()
            for (line in lines.dropLast(1)) {
                when {
                    alias.matches(line) -> aliases.add(line)
                    disk.matches(line) -> {
                        val (path, device) = disk.matchEntire(line)!!.destructured
                        parents.add(path)
                        devices.add(device)
                    }
                    node.matches(line) -> {
                        val (path, id) = node.matchEntire(line)!!.destructured
                        if (path.trimEnd(Char::isDigit) !in parents) failed()
                        nodes.add(path to id)
                    }
                    else -> failed()
                }
            }
            if (parents != nodes.map { it.first.trimEnd(Char::isDigit) }.toSet()) failed()
            val merged = RootBlockNodes.merge(aliases.filter { "/public:" in it }, nodes)
            return UsbPresence(merged.ifEmpty { aliases.filter { "/disk:" in it } }, devices, parents)
        }
    }

    fun confirmedNodes(online: Set<String>, tracked: Collection<String>): List<String> {
        if ("unknown" in devices || online != devices) throw IOException("USB block nodes are still settling")
        // A temporary partition gap is not evidence that its parent disk disappeared.
        return nodes + tracked.filter {
            it.trimEnd(Char::isDigit) in parents || (online.isNotEmpty() && alias.matches(it))
        }
    }
}
