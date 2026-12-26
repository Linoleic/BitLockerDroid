package com.bitlockerdroid.service

import android.content.Context
import android.util.Log
import com.bitlockerdroid.util.LogFile
import com.bitlockerdroid.util.RootAccess

/**
 * Detects BitLocker volumes on mounted / connected block devices.
 *
 * Reads block devices via `su` (KernelSU/Magisk) because SELinux blocks both
 * unprivileged apps and system_server from opening block_device nodes.
 */
object BitLockerDetector {

    private val recovery = RootScanRecovery()
    internal val rootScanIncomplete = recovery.incomplete
    internal fun onUsbTopologyChanged() {
        recovery.invalidate()
        com.bitlockerdroid.util.DeviceIdentity.clearUsbLinks()
    }

    internal data class ScanResult(val found: Int, val retry: RootScanRecovery.Ticket? = null)

    private fun rootScan() = RootHeaderScan(
        read = { path, offset, count ->
            // Never flush block buffers to probe a live partition.
            val cmd = "dd if='$path' bs=512 skip=${offset / 512} count=${count / 512} 2>/dev/null"
            RootAccess.execBytes(cmd, RootHeaderScan.TIMEOUT_MS)
        },
        clockMs = android.os.SystemClock::elapsedRealtime,
        failed = { path, stage, ms ->
            LogFile.write("app", "Root scan: $stage read failed on $path after ${ms}ms")
        }
    )

    private const val TAG = "BitLockerDetector"

    /**
     * App-side scan via su: enumerates /dev/block/vold and reads signatures as
     * root, then triggers the unlock flow for BitLocker matches.
     * Returns the number of BitLocker volumes found.
     */
    data class BitLockerHeaderInfo(
        val signature: String,
        val guid: String?,
        val recoveryKeyId: String? = null,
        val verifiedMetadata: Boolean = false
    )

    data class MetadataGuids(
        val volumeGuid: String?,
        val recoveryKeyId: String?,
        val verifiedMetadata: Boolean = false
    )

    /**
     * App-side scan via su: enumerates /dev/block/vold and reads signatures & volume GUIDs as
     * root, then triggers the unlock flow for BitLocker matches.
     * Returns the number of BitLocker volumes found.
     */
    fun scanAndDetect(context: Context, allowAutomaticUnlock: Boolean = true): Int =
        scan(context, allowAutomaticUnlock, foreground = false, retry = null).found

    internal fun scanForUi(context: Context, retry: RootScanRecovery.Ticket? = null): ScanResult =
        scan(context, allowAutomaticUnlock = true, foreground = true, retry = retry)

    @Synchronized
    private fun scan(context: Context, allowAutomaticUnlock: Boolean, foreground: Boolean,
                     retry: RootScanRecovery.Ticket?): ScanResult {
        return when (val admission = ProcessSessionTransition.gate.admit {
            val epoch = recovery.generation()
            val useRoot = com.bitlockerdroid.util.PreferenceHelper.useRootAccess && RootAccess.hasSu()
            val devices = if (useRoot && foreground) {
                // A failed USB inventory must disable delayed retries, not normal Root detection.
                runCatching { storageDeviceIds(context) }.getOrDefault(emptySet())
            } else null
            if (retry != null && (devices == null || !UnlockManager.isEmpty ||
                    !recovery.consume(retry, devices))) return@admit ScanResult(0)
            if (!recovery.current(epoch)) return@admit ScanResult(0)
            scanAndDetectAdmitted(context, allowAutomaticUnlock, useRoot, epoch, devices.takeIf { retry == null })
        }) {
            is SessionTransitionGate.Admission.Accepted -> admission.value
            SessionTransitionGate.Admission.Rejected -> ScanResult(0)
        }
    }

    private fun scanAndDetectAdmitted(context: Context, allowAutomaticUnlock: Boolean, useRoot: Boolean,
                                     epoch: Long, uiDevices: Set<String>?): ScanResult {
        var found = 0
        val presentBlockNodes = mutableListOf<String>()
        var ticket: RootScanRecovery.Ticket? = null
        val detectedGuids = mutableSetOf<String>()

        var fileSystems: Map<String, String> = emptyMap()
        if (useRoot) {
            VirtualStorageMountManager.ensureUsbStorageBound()
            val nodes = enumerateVoldNodes()
            presentBlockNodes.addAll(nodes)
            LogFile.write("app", "scanAndDetect (Root): ${nodes.size} block nodes")

            val scan = rootScan()
            fileSystems = scan.fileSystems
            for (node in nodes) {
                if (!recovery.current(epoch)) return ScanResult(found)
                scan.probe(node) { headerInfo ->
                    if (!recovery.current(epoch)) return@probe
                    val signature = headerInfo?.signature
                    val guid = headerInfo?.guid
                    val recoveryKeyId = headerInfo?.recoveryKeyId
                    LogFile.write("app", "  node $node sig=$signature guid=$guid rkId=$recoveryKeyId verified=${headerInfo?.verifiedMetadata}")
                    if (signature == "-FVE-FS-" || (signature == "MSWIN4.1" && headerInfo.verifiedMetadata)) {
                        if (!guid.isNullOrBlank() && !detectedGuids.add(guid.lowercase())) {
                            LogFile.write("app", "  node $node duplicate GUID $guid, skipping duplicate registration")
                            return@probe
                        }
                        LogFile.write("app", "  >>> BitLocker DETECTED (Root): $node (guid=$guid, rkId=$recoveryKeyId)")
                        found++
                        StorageNotificationSuppressor.suppressForVolume(context, node)
                        UnlockManager.onDeviceDetected(context, node, 0, guid, recoveryKeyId, allowAutomaticUnlock)
                    } else {
                        UnlockManager.forgetDetected(node)
                        UnlockManager.closeSessionIfPresent(node)
                    }
                }
            }
            if (!recovery.current(epoch)) return ScanResult(found)
            ticket = recovery.finish(epoch, scan.incomplete, uiDevices)
        } else {
            recovery.finish(epoch, false, null)
            LogFile.write("app", "scanAndDetect: running in non-root USB Host mode (useRoot=$useRoot)")
        }

        // Only scan USB devices via non-root USB Host stack if Root is disabled
        val presentUsbNodes = mutableListOf<String>()
        if (!useRoot) {
            try {
                val usbParts = com.bitlockerdroid.usb.UsbStorageManager.scanUsbDevices(
                    context, requestPermissions = allowAutomaticUnlock
                )
                for (p in usbParts) {
                    presentUsbNodes.add(p.devicePath)
                    if (!p.guid.isNullOrBlank() && !detectedGuids.add(p.guid.lowercase())) {
                        LogFile.write("app", "  USB partition ${p.devicePath} duplicate GUID ${p.guid}, skipping duplicate")
                        continue
                    }
                    LogFile.write("app", "  >>> BitLocker DETECTED (USB Host): ${p.devicePath} (guid=${p.guid}, rkId=${p.recoveryKeyId})")
                    found++
                    UnlockManager.onDeviceDetected(context, p.devicePath, 0, p.guid, p.recoveryKeyId, allowAutomaticUnlock)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error in scanUsbDevices", e)
            }
        }

        // Drop detected-but-unlocked or active volumes that are no longer present on ANY bus
        val allPresentNodes = presentBlockNodes + presentUsbNodes
        UnlockManager.forgetDetectedMissing(allPresentNodes)

        // Scan for unencrypted volumes mounted natively by Android OS
        val mounted = scanUnencryptedVolumes(context, fileSystems)
        val unencryptedVols = if (useRoot) mounted else SystemDiskInventory.attach(context, mounted)
        UnlockManager.updateUnencryptedVolumes(unencryptedVols)

        LogFile.write("app", "scanAndDetect done, BitLocker found=$found, unencrypted found=${unencryptedVols.size}")
        return ScanResult(found, ticket)
    }

    /** Lists partition nodes under /dev/block/vold and USB SCSI nodes as root. */
    fun enumerateVoldNodes(): List<String> {
        val out = LinkedHashSet<String>()
        val usbNodes = mutableListOf<Pair<String, String?>>()

        // 1. Retain public partition nodes for devices without a USB kernel path.
        val public = RootAccess.exec("ls -d /dev/block/vold/public:* 2>/dev/null")
        public?.second?.lines()?.forEach { line ->
            val l = line.trim()
            if (l.isNotEmpty()) {
                out.add(l)
            }
        }

        // 2. Check kernel SCSI block devices that belong to USB (sysfs link contains /usb)
        // Resolves device major:minor and checks for subpartitions entirely inside root shell
        // to bypass untrusted_app SELinux restrictions on /sys/class/block.
        try {
            val script = "for d in /sys/block/sd*; do " +
                    "[ -e \"\$d\" ] || continue; " +
                    "if readlink \"\$d\" 2>/dev/null | grep -q '/usb'; then " +
                    "base=\$(basename \"\$d\"); " +
                    "has_parts=0; " +
                    "for p in /sys/block/\$base/\$base*; do " +
                    "if [ -e \"\$p\" ] && [ \"\$p\" != \"/sys/block/\$base/\$base\" ]; then " +
                    "has_parts=1; pname=\$(basename \"\$p\"); majmin=\$(cat \"\$p/dev\" 2>/dev/null); " +
                    "echo \"/dev/block/\$pname \$majmin\"; fi; done; " +
                    "if [ \"\$has_parts\" = \"0\" ]; then " +
                    "majmin=\$(cat \"\$d/dev\" 2>/dev/null); echo \"/dev/block/\$base \$majmin\"; fi; fi; done"
            val usbDisks = RootAccess.exec(script)
            usbDisks?.second?.lines()?.forEach { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.isNotEmpty() && parts[0].isNotEmpty()) {
                    val nodePath = parts[0]
                    val majMin = parts.getOrNull(1)
                    usbNodes.add(nodePath to majMin)
                }
            }
        } catch (_: Throwable) {}

        // vold aliases can appear after auto-unlock starts. Always keep the kernel
        // path for USB partitions so a later scan does not close healthy sessions.
        val stableNodes = RootBlockNodes.merge(out.toList(), usbNodes)
        out.clear()
        out.addAll(stableNodes)

        // Only fall back to disk:* nodes if NO partition nodes exist
        // (rare whole-disk encryption without partition table).
        if (out.isEmpty()) {
            val disk = RootAccess.exec("ls -d /dev/block/vold/disk:* 2>/dev/null")
            disk?.second?.lines()?.forEach { line ->
                val l = line.trim()
                if (l.isNotEmpty()) out.add(l)
            }
        }

        return out.toList()
    }

    const val STATIC_BDE_GUID_FIXED = "4967d63b-2e29-4ad8-8399-f6a339e3d000"
    const val STATIC_BDE_GUID_TOGO = "4967d63b-2e29-4ad8-8399-f6a339e3d001"

    /** Reads sector 0 (512 bytes) and extracts signature and true persistent Volume GUID and Recovery Key ID. */
    fun readHeaderInfo(path: String): BitLockerHeaderInfo? {
        var result: BitLockerHeaderInfo? = null
        rootScan().probe(path) { result = it }
        return result
    }

    /**
     * Extracts the real unique persistent Volume GUID and Recovery Key Identifier from the BitLocker metadata block.
     * Note: Sector 0 offset 0xa0/0x1a8 only stores the static Microsoft specification GUID
     * (4967d63b-2e29-4ad8-8399-f6a339e3d001), which is identical across ALL BitLocker drives.
     * The actual unique per-volume GUID is located in the dataset header (offset 0x50 of metadata block).
     * The 48-digit Recovery Key Identifier is in the DATUMS_ENTRY_VMK datum with nonce range 0x0800..0x0fff.
     */
    fun extractMetadataGuids(path: String, sig: String, sector0: ByteArray): MetadataGuids {
        if (!com.bitlockerdroid.util.DevicePathSecurity.isValid(path)) {
            return MetadataGuids(null, null)
        }
        return extractMetadataGuidsFromReader(sig, sector0) { offBytes, cntBytes ->
            val skipSectors = offBytes / 512L
            val countSectors = cntBytes / 512
            val metaCmd = "dd if='$path' bs=512 skip=$skipSectors count=$countSectors 2>/dev/null"
            RootAccess.execBytes(metaCmd, 2500)
        }
    }

    fun extractMetadataGuidsFromReader(
        sig: String,
        sector0: ByteArray,
        readBytes: (offsetBytes: Long, countBytes: Int) -> ByteArray?
    ): MetadataGuids {
        var volumeGuid: String? = null
        var recoveryKeyId: String? = null
        var verifiedMetadata = false
        try {
            var metaOffset = 0L
            if (sig == "-FVE-FS-") {
                metaOffset = readLongLE(sector0, 0xb0)
                if (metaOffset <= 0L || metaOffset == -1L) {
                    // Vista fallback: metadata_lcn * spc * sectorSize
                    val sectorSize = readShortLE(sector0, 0x0b).toLong() and 0xffffL
                    val spc = sector0[0x0d].toLong() and 0xffL
                    val lcn = readLongLE(sector0, 0x38)
                    if (sectorSize > 0 && spc > 0 && lcn > 0) {
                        metaOffset = lcn * spc * sectorSize
                    }
                }
            } else if (sig == "MSWIN4.1") {
                if (formatGuid(sector0, 0x1a8, uppercase = false) == STATIC_BDE_GUID_TOGO) {
                    val candidate = readLongLE(sector0, 0x1b8)
                    if (candidate > 0L && candidate % 512L == 0L) {
                        metaOffset = candidate
                    }
                }
            }

            if (metaOffset > 0L) {
                // Read 4KB (8 sectors) to cover dataset header and top-level datums
                val metaSector = readBytes(metaOffset, 4096)
                if (metaSector != null && metaSector.size >= 0x60) {
                    val metaSig = String(metaSector, 0, 8, Charsets.US_ASCII)
                    if (metaSig == "-FVE-FS-") {
                        // Offset 0x40 is dataset, offset 0x10 within dataset is volume guid -> 0x50
                        val guid = formatGuid(metaSector, 0x50, uppercase = false)
                        if (!guid.isNullOrBlank() &&
                            guid != STATIC_BDE_GUID_TOGO &&
                            guid != STATIC_BDE_GUID_FIXED
                        ) {
                            volumeGuid = guid
                            verifiedMetadata = guid != "00000000-0000-0000-0000-000000000000"
                        }

                        // Walk top-level datums to extract the 48-digit Recovery Key Identifier
                        val headerSize = readShortLE(metaSector, 0x48).toInt() and 0xffff
                        val copySize = (readShortLE(metaSector, 0x4c).toInt() and 0xffff).let { if (it > 0) it else metaSector.size }
                        val maxDatumOffset = if (copySize in 0x48..metaSector.size) copySize else metaSector.size

                        var pos = 0x40 + (if (headerSize >= 0x10) headerSize else 0x30)
                        while (pos + 8 <= maxDatumOffset && pos + 8 <= metaSector.size) {
                            val datumSize = readShortLE(metaSector, pos).toInt() and 0xffff
                            if (datumSize < 8) break
                            val entryType = readShortLE(metaSector, pos + 2).toInt() and 0xffff
                            val valueType = readShortLE(metaSector, pos + 4).toInt() and 0xffff

                            // DATUMS_ENTRY_VMK (0x0002) and DATUMS_VALUE_VMK (0x0008)
                            if (entryType == 0x0002 && valueType == 0x0008 && pos + 36 <= metaSector.size) {
                                // Nonce is at offset 24; range is at nonce[10..11] (offset 34)
                                val datumRange = readShortLE(metaSector, pos + 34).toInt() and 0xffff
                                if (datumRange in 0x0800..0x0fff) {
                                    recoveryKeyId = formatGuid(metaSector, pos + 8, uppercase = true)
                                    break
                                }
                            }
                            pos += datumSize
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "failed extracting metadata GUIDs", e)
        }

        // Fallback: If metadata block could not be read, check fallback offsets but filter out static spec GUIDs
        if (volumeGuid == null) {
            val fallbackGuid = if (sig == "-FVE-FS-") formatGuid(sector0, 0xa0, uppercase = false) else formatGuid(sector0, 0x1a8, uppercase = false)
            if (!fallbackGuid.isNullOrBlank() &&
                fallbackGuid != STATIC_BDE_GUID_TOGO &&
                fallbackGuid != STATIC_BDE_GUID_FIXED
            ) {
                volumeGuid = fallbackGuid
            }
        }

        return MetadataGuids(volumeGuid, recoveryKeyId, verifiedMetadata)
    }

    /** Extracts the real unique persistent Volume GUID from the BitLocker metadata block. */
    fun extractVolumeGuid(path: String, sig: String, sector0: ByteArray): String? =
        extractMetadataGuids(path, sig, sector0).volumeGuid

    private fun readLongLE(bytes: ByteArray, offset: Int): Long {
        if (offset + 8 > bytes.size) return 0L
        var res = 0L
        for (i in 0 until 8) {
            res = res or ((bytes[offset + i].toLong() and 0xffL) shl (i * 8))
        }
        return res
    }

    private fun readShortLE(bytes: ByteArray, offset: Int): Short {
        if (offset + 2 > bytes.size) return 0
        val b0 = bytes[offset].toInt() and 0xff
        val b1 = bytes[offset + 1].toInt() and 0xff
        return ((b1 shl 8) or b0).toShort()
    }

    /** Formats a 16-byte Windows GUID into standard UUID string representation. */
    fun formatGuid(bytes: ByteArray, offset: Int, uppercase: Boolean = false): String? {
        if (offset + 16 > bytes.size) return null
        var allZero = true
        for (i in 0 until 16) {
            if (bytes[offset + i] != 0.toByte()) {
                allZero = false
                break
            }
        }
        if (allZero) return null

        val d1 = (bytes[offset].toInt() and 0xff) or
                ((bytes[offset + 1].toInt() and 0xff) shl 8) or
                ((bytes[offset + 2].toInt() and 0xff) shl 16) or
                ((bytes[offset + 3].toInt() and 0xff) shl 24)
        val d2 = (bytes[offset + 4].toInt() and 0xff) or
                ((bytes[offset + 5].toInt() and 0xff) shl 8)
        val d3 = (bytes[offset + 6].toInt() and 0xff) or
                ((bytes[offset + 7].toInt() and 0xff) shl 8)
        val formatStr = if (uppercase) {
            "%08X-%04X-%04X-%02X%02X-%02X%02X%02X%02X%02X%02X"
        } else {
            "%08x-%04x-%04x-%02x%02x-%02x%02x%02x%02x%02x%02x"
        }
        return String.format(
            java.util.Locale.US,
            formatStr,
            d1, d2, d3,
            bytes[offset + 8], bytes[offset + 9],
            bytes[offset + 10], bytes[offset + 11], bytes[offset + 12],
            bytes[offset + 13], bytes[offset + 14], bytes[offset + 15]
        )
    }

    /** Reads the 8-byte OEM signature at offset 3 of the block device, as root. */
    fun readSignature(path: String): String? = readHeaderInfo(path)?.signature

    /** Returns the persistent volume GUID of the BitLocker device at [path], if detected. */
    fun getVolumeGuid(path: String): String? = readHeaderInfo(path)?.guid

    /** Returns the 48-digit recovery key identifier (uppercase GUID) if present in metadata. */
    fun getRecoveryKeyId(path: String): String? = readHeaderInfo(path)?.recoveryKeyId

    /** Raw signature check on a byte array (first 512 bytes of a device). */
    fun hasBitLockerSignature(sector0: ByteArray): Boolean {
        if (sector0.size < 11) return false
        val sig = String(sector0, 3, 8, Charsets.US_ASCII)
        return sig == "-FVE-FS-" || sig == "MSWIN4.1"
    }

    /**
     * Scans for standard unencrypted removable volumes mounted natively by Android OS.
     */
    fun scanUnencryptedVolumes(context: android.content.Context, fileSystems: Map<String, String> = emptyMap()): List<UnencryptedVolume> {
        val results = mutableListOf<UnencryptedVolume>()
        val sm = context.getSystemService(android.content.Context.STORAGE_SERVICE) as? android.os.storage.StorageManager ?: return emptyList()

        val (mountsMap, mountDevMap) = try {
            java.io.File("/proc/mounts").useLines { parseUnencryptedMounts(it) }
        } catch (_: Exception) {
            emptyMap<String, String>() to emptyMap<String, String>()
        }

        for (vol in sm.storageVolumes) {
            if (!vol.isRemovable) continue
            if (vol.state != android.os.Environment.MEDIA_MOUNTED && vol.state != android.os.Environment.MEDIA_MOUNTED_READ_ONLY) continue

            val uuid = vol.uuid ?: continue
            val dir = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                vol.directory
            } else {
                java.io.File("/storage/$uuid")
            } ?: java.io.File("/storage/$uuid")

            val mountPath = dir.absolutePath
            val desc = vol.getDescription(context)
            val label = if (!desc.isNullOrBlank()) desc else "U盘 ($uuid)"
            val fsType = mountsMap[mountPath] ?: mountsMap["/storage/$uuid"] ?: mountsMap["/mnt/media_rw/$uuid"] ?: ""
            val blockDev = mountDevMap[mountPath] ?: mountDevMap["/storage/$uuid"] ?: mountDevMap["/mnt/media_rw/$uuid"]
            val partInfo = if (!blockDev.isNullOrBlank()) {
                com.bitlockerdroid.util.DeviceIdentity.resolvePartitionInfo(blockDev)
            } else {
                com.bitlockerdroid.util.DeviceIdentity.PartitionPhysicalInfo()
            }

            val total = try { dir.totalSpace } catch (_: Exception) { 0L }
            val free = try { dir.usableSpace } catch (_: Exception) { 0L }

            results.add(
                UnencryptedVolume(
                    id = uuid,
                    label = label,
                    fsType = MountedFileSystem.display(fsType,
                        fileSystems[blockDev] ?: fileSystems["/dev/block/${partInfo.partitionNodeName}"]),
                    readOnly = vol.state == android.os.Environment.MEDIA_MOUNTED_READ_ONLY,
                    mountPath = mountPath,
                    totalBytes = total,
                    freeBytes = free,
                    uuid = uuid,
                    blockDevice = blockDev,
                    partitionIndex = partInfo.partitionIndex,
                    partitionName = partInfo.partitionNodeName
                )
            )
            LogFile.write("app", "scanUnencryptedVolumes: found unencrypted volume -> $label ($fsType, dev=$blockDev, part=${partInfo.partitionIndex}) at $mountPath, total=$total, free=$free")
        }
        return results
    }

    internal fun parseUnencryptedMounts(lines: Sequence<String>): Pair<Map<String, String>, Map<String, String>> {
        val mountsMap = mutableMapOf<String, String>()
        val mountDevMap = mutableMapOf<String, String>()
        val ws = Regex("\\s+")
        for (line in lines) {
            val parts = line.trim().split(ws)
            if (parts.size < 3) continue
            val devNode = parts[0]
            val mountPoint = parts[1]
            val fs = parts[2]
            if (!mountPoint.startsWith("/storage/") && !mountPoint.startsWith("/mnt/media_rw/")) continue
            val uuid = mountPoint.substringAfterLast('/')
            val keys = listOf(mountPoint, "/storage/$uuid", "/mnt/media_rw/$uuid")
            for (k in keys) {
                val existingFs = mountsMap[k]
                if (existingFs == null || (existingFs.equals("fuse", ignoreCase = true) && !fs.equals("fuse", ignoreCase = true))) {
                    mountsMap[k] = fs
                }
                if (devNode.startsWith("/dev/block/") && !mountDevMap.containsKey(k)) {
                    mountDevMap[k] = devNode
                }
            }
        }
        return mountsMap to mountDevMap
    }
}
