package com.bitlockerdroid.ntfs

import com.bitlockerdroid.ntfs.Fat32Volume.BootSector
import java.util.concurrent.ConcurrentHashMap

/**
 * Read-only FAT32 volume navigator. Lists directories through the FAT cluster
 * chains and streams file data by following the same chains.
 *
 * All byte offsets are physical (see [Fat32Volume.BootSector]) and handed to
 * the block source, which decrypts at the physical address.
 *
 * Directory listings populate an entry cache keyed by first cluster, so that
 * later [readEntry] calls (single-document queries / openDocument) can resolve
 * name, type and size without re-walking the parent directory.
 */
class Fat32Reader(
    private val source: NtfsBlockSource,
    val boot: BootSector,
    private val bootBytes: ByteArray = ByteArray(0),
    private val dataOffset: Long = 0L
) : VolumeReader {

    private fun toPhysical(logical: Long): Long =
        if (dataOffset > 0 && logical < 8192L) dataOffset + logical else logical

    companion object {
        private const val DIR_ENTRY_SIZE = 32
        private const val ATTR_DIRECTORY = 0x10
        private const val ATTR_LONG_NAME = 0x0f
        private const val ATTR_VOLUME_ID = 0x08
        private const val EOF_MARK = 0x0ffffff8L
        private const val BAD_CLUSTER = 0x0ffffff7L
    }

    override val rootRef: Long get() = boot.rootCluster

    override fun volumeSerial(): Long {
        // FAT32 volume serial number lives in the boot sector at offset 0x43
        // (little-endian u32). Prefer the boot bytes captured at unlock time;
        // fall back to reading the boot sector through the block source.
        if (bootBytes.size >= 0x47) return le32(bootBytes, 0x43)
        val sector = ByteArray(512)
        if (source.read(boot.fatStartByte - boot.reservedSectors.toLong() * boot.bytesPerSector, sector, 0, 512) < 512) return 0L
        return le32(sector, 0x43)
    }

    override fun volumeLabel(): String? {
        // FAT32 volume label is the first directory entry in the root dir,
        // with attribute VOLUME_ID (0x08). The name is 11 raw ASCII bytes.
        // Read a whole sector: the block source decrypts per sector, so reads
        // must be sector-aligned (the native core rejects non-aligned lengths).
        val sector = ByteArray(512)
        if (source.read(boot.clusterByte(rootRef), sector, 0, 512) < 512) return null
        val attr = sector[11].toInt() and 0xff
        if (attr != ATTR_VOLUME_ID) return null
        val name = StringBuilder()
        for (i in 0 until 11) {
            val c = sector[i].toInt() and 0xff
            if (c == 0 || c == 0x20) break
            name.append(c.toChar())
        }
        return name.toString().ifEmpty { null }
    }

    private var cachedDirty: Boolean? = null

    override val isDirty: Boolean
        get() {
            cachedDirty?.let { return it }
            // 1. Windows fastfat dirty bit: Boot Sector offset 0x41 (0x01 = dirty, 0x00 = clean)
            var dirty = false
            if (bootBytes.size > 0x41 && (bootBytes[0x41].toInt() and 0xff) != 0) {
                dirty = true
            }
            // 2. In FAT32 spec, cluster 1 in the FAT table (offset fatStartByte + 4)
            // holds volume integrity flags in its high 2 bits:
            //   Bit 31 (0x80000000): Clean shut down bit (1 = clean, 0 = dirty)
            //   Bit 30 (0x40000000): Hard error bit (1 = clean, 0 = disk error)
            if (!dirty) {
                val sector = ByteArray(512)
                if (source.read(boot.fatStartByte, sector, 0, 512) >= 8) {
                    val fat1 = le32(sector, 4)
                    if ((fat1 and 0x80000000L) == 0L || (fat1 and 0x40000000L) == 0L) {
                        dirty = true
                    }
                }
            }
            cachedDirty = dirty
            return dirty
        }

    fun updateBootFlags(clean: Boolean) {
        if (bootBytes.size > 0x41) {
            bootBytes[0x41] = if (clean) 0 else 1
        }
        cachedDirty = !clean
        entryCache.clear()
    }

    /** first cluster -> entry metadata, filled by [listDirectory]. */
    private val entryCache = ConcurrentHashMap<Long, VolumeEntry>()

    override fun invalidateCache() {
        cachedDirty = null
        entryCache.clear()
    }

    override fun diagnose(): VolumeDiagnostic {
        val items = mutableListOf<DiagnosticItem>()
        var structuralError = false

        // 1. Boot sector validity
        val bsValid = bootBytes.size >= 512 &&
            bootBytes[510] == 0x55.toByte() && bootBytes[511] == 0xAA.toByte() &&
            boot.bytesPerSector in listOf(512, 1024, 2048, 4096) &&
            boot.sectorsPerCluster in listOf(1, 2, 4, 8, 16, 32, 64, 128) &&
            boot.reservedSectors >= 1 &&
            boot.fatCount in 1..2 &&
            boot.sectorsPerFat > 0L &&
            boot.rootCluster >= 2L
        items.add(DiagnosticItem(
            name = "主引导扇区结构",
            passed = bsValid,
            detail = if (bsValid) "参数格式正常 (扇区 ${boot.bytesPerSector}B, 簇大小 ${boot.clusterSize}B)"
                     else "主引导扇区签名或参数损坏"
        ))
        if (!bsValid) structuralError = true

        // 2. Backup boot sector comparison
        if (boot.backupBootSector in 1 until boot.reservedSectors) {
            val bkSec = ByteArray(512)
            val bkOff = toPhysical(boot.backupBootSector.toLong() * boot.bytesPerSector)
            val readOk = source.read(bkOff, bkSec, 0, 512) >= 512
            if (readOk) {
                val bkSig = bkSec[510] == 0x55.toByte() && bkSec[511] == 0xAA.toByte()
                val bkSecPerClus = bkSec[13].toInt() and 0xff
                val bkRsvd = (bkSec[14].toInt() and 0xff) or ((bkSec[15].toInt() and 0xff) shl 8)
                val bkFatSz = NtfsVolume.le32(bkSec, 0x24)
                val bkRoot = NtfsVolume.le32(bkSec, 0x2c)
                val match = bkSig && bkSecPerClus == boot.sectorsPerCluster &&
                    bkRsvd == boot.reservedSectors && bkFatSz == boot.sectorsPerFat &&
                    bkRoot == boot.rootCluster
                items.add(DiagnosticItem(
                    name = "备份引导扇区比对",
                    passed = match,
                    detail = if (match) "扇区 0 与备份扇区 ${boot.backupBootSector} 关键参数一致"
                             else "备份扇区与主引导扇区参数不匹配"
                ))
                if (!match) structuralError = true
            } else {
                items.add(DiagnosticItem(
                    name = "备份引导扇区比对",
                    passed = false,
                    detail = "无法读取备份引导扇区 (扇区 ${boot.backupBootSector})"
                ))
                structuralError = true
            }
        }

        // 3. FSInfo sector validation
        val secFsInfo = ByteArray(512)
        val fsInfoOff = toPhysical(boot.bytesPerSector.toLong())
        if (source.read(fsInfoOff, secFsInfo, 0, 512) >= 512) {
            val leadSig = NtfsVolume.le32(secFsInfo, 0)
            val structSig = NtfsVolume.le32(secFsInfo, 484)
            val trailSig = (secFsInfo[510].toInt() and 0xff) or ((secFsInfo[511].toInt() and 0xff) shl 8)
            val fsInfoValid = leadSig == 0x41615252L && structSig == 0x61417272L && trailSig == 0xAA55
            items.add(DiagnosticItem(
                name = "FSInfo 信息扇区签名",
                passed = fsInfoValid,
                detail = if (fsInfoValid) "特征签名匹配正常"
                         else "FSInfo 扇区签名无效"
            ))
            if (!fsInfoValid) structuralError = true
        }

        // 4. FAT 1 vs FAT 2 Consistency
        if (boot.fatCount >= 2) {
            val f1 = ByteArray(512)
            val f2 = ByteArray(512)
            val fat2Start = boot.fatStartByte + boot.sectorsPerFat * boot.bytesPerSector
            val r1 = source.read(boot.fatStartByte, f1, 0, 512)
            val r2 = source.read(fat2Start, f2, 0, 512)
            if (r1 >= 512 && r2 >= 512) {
                var fatMatch = true
                for (i in 8 until 512) {
                    if (f1[i] != f2[i]) {
                        fatMatch = false
                        break
                    }
                }
                items.add(DiagnosticItem(
                    name = "双分配表一致性 (FAT1 / FAT2)",
                    passed = fatMatch,
                    detail = if (fatMatch) "主/备分配表关键项一致"
                             else "FAT1 与 FAT2 数据不一致，可能存在写入中断"
                ))
                if (!fatMatch) structuralError = true
            }
        }

        // 5. Root Directory & Cluster Chain
        var rootChainOk = true
        var rootChainMsg = "根目录簇链可正常遍历"
        var cur = boot.rootCluster
        val visited = HashSet<Long>()
        var count = 0
        while (cur in 2L..0x0ffffff6L) {
            if (!visited.add(cur)) {
                rootChainOk = false
                rootChainMsg = "根目录簇链检测到循环死链 (簇 $cur)"
                break
            }
            if (++count > 256) {
                rootChainOk = false
                rootChainMsg = "根目录簇链异常超长"
                break
            }
            val next = nextCluster(cur)
            if (next == BAD_CLUSTER) {
                rootChainOk = false
                rootChainMsg = "根目录包含坏簇标记 (簇 $cur)"
                break
            }
            cur = next
        }
        if (rootChainOk) {
            try {
                listDirectory(rootRef)
            } catch (e: Exception) {
                rootChainOk = false
                rootChainMsg = "根目录项解析异常: ${e.message}"
            }
        }
        items.add(DiagnosticItem(
            name = "根目录结构与簇链",
            passed = rootChainOk,
            detail = rootChainMsg
        ))
        if (!rootChainOk) structuralError = true

        val dirty = isDirty
        return VolumeDiagnostic(
            fsName = "FAT32",
            isClean = !dirty && !structuralError,
            isDirty = dirty,
            hasStructuralErrors = structuralError,
            items = items
        )
    }

    override fun readEntry(ref: Long): VolumeEntry? {
        entryCache[ref]?.let { return it }

        // The root directory is not prefixed by a '.' entry, so special-case it.
        if (ref == rootRef) {
            val entry = VolumeEntry(ref, isDirectory = true, fileName = null, fileSize = 0L)
            entryCache[ref] = entry
            return entry
        }

        // Cache miss: directory may have been invalidated after a write. Refresh by reading root directory.
        try {
            listDirectory(rootRef)
            entryCache[ref]?.let { return it }
        } catch (_: Exception) {}

        // If this is a position-based synthetic ref (high bit 0x40):
        if ((ref and 0x4000000000000000L) != 0L) {
            val cluster = (ref ushr 30) and 0xFFFFFFFFL
            if (isValidCluster(cluster)) {
                try {
                    listDirectory(cluster)
                    entryCache[ref]?.let { return it }
                } catch (_: Exception) {}
            }
        }

        if (!isValidCluster(ref)) return null

        // Cache miss (e.g. a directory that was never listed). Detect a
        // directory by the leading '.' entry of a directory cluster; anything
        // else is treated as a file (size unknown without the parent listing).
        val first = ByteArray(DIR_ENTRY_SIZE)
        if (source.read(boot.clusterByte(ref), first, 0, DIR_ENTRY_SIZE) < DIR_ENTRY_SIZE) return null
        val isDir = (first[11].toInt() and ATTR_DIRECTORY) != 0 &&
            (first[0].toInt() and 0xff) == '.'.code
        if (isDir) {
            val entry = VolumeEntry(ref, true, null, 0L)
            entryCache[ref] = entry
            return entry
        }
        return null
    }

    /**
     * Lists children of the directory whose first cluster is [ref].
     * Directory data may span several clusters linked through the FAT.
     */
    override fun listDirectory(ref: Long): List<VolumeDirEntry> {
        val out = ArrayList<VolumeDirEntry>()
        if (!isValidCluster(ref)) return out

        val clusterSize = boot.clusterSize.toInt()
        val buf = ByteArray(clusterSize)
        var cluster = ref
        val visited = HashSet<Long>()
        while (isValidCluster(cluster)) {
            if (!visited.add(cluster)) break
            val n = source.read(boot.clusterByte(cluster), buf, 0, buf.size)
            if (n < DIR_ENTRY_SIZE) break
            val endOfDir = parseDirCluster(buf, n, out, cluster)
            if (endOfDir) break
            cluster = nextCluster(cluster)
            if (isEof(cluster)) break
        }
        return out
    }

    /** Parses one directory cluster into [out], assembling LFN entries. Returns true if 0x00 end-of-directory was hit. */
    private fun parseDirCluster(buf: ByteArray, len: Int, out: MutableList<VolumeDirEntry>, cluster: Long): Boolean {
        var pendingLfn = ArrayList<String>()
        var pos = 0
        while (pos + DIR_ENTRY_SIZE <= len) {
            val e = buf.copyOfRange(pos, pos + DIR_ENTRY_SIZE)
            val first = e[0].toInt() and 0xff
            if (first == 0x00) return true // end of directory
            if (first == 0xe5) { pendingLfn.clear(); pos += DIR_ENTRY_SIZE; continue } // deleted
            val attr = e[11].toInt() and 0xff

            if (attr == ATTR_LONG_NAME) {
                // If this is the start of a new LFN entry chain (bit 0x40 is set), reset previous fragments
                if ((first and 0x40) != 0) {
                    pendingLfn.clear()
                }
                val chunk = String(e, 1, 10, Charsets.UTF_16LE) +
                    String(e, 14, 12, Charsets.UTF_16LE) +
                    String(e, 28, 4, Charsets.UTF_16LE)
                pendingLfn.add(0, chunk)
                pos += DIR_ENTRY_SIZE
                continue
            }

            // 8.3 entry — the LFN (if any) belongs to this one.
            val short = shortName(e)
            val lfn = if (pendingLfn.isNotEmpty()) {
                val full = pendingLfn.joinToString("")
                pendingLfn.clear()
                val nullIdx = full.indexOf('\u0000')
                val s = if (nullIdx >= 0) full.substring(0, nullIdx) else full
                s.trim('\uffff', ' ')
            } else short
            val name = lfn.ifEmpty { short }

            // Skip '.' and '..' (self / parent links) like Windows Explorer.
            if (name == "." || name == "..") { pos += DIR_ENTRY_SIZE; continue }

            val clusterHi = le16(e, 20)
            val clusterLo = le16(e, 26)
            val firstCluster = (((clusterHi.toLong() shl 16) or clusterLo.toLong()) and 0x0fffffffL)
            val size = le32(e, 28)
            val isDir = (attr and ATTR_DIRECTORY) != 0

            // Skip volume-label entries (attr only VOLUME_ID, cluster 0).
            if (attr == ATTR_VOLUME_ID) { pos += DIR_ENTRY_SIZE; continue }

            val writeTime = le16(e, 22)
            val writeDate = le16(e, 24)
            val lastModified = VolumeTimestampUtil.dosDateTimeToMillis(writeDate, writeTime)

            val posRef = 0x4000000000000000L or ((cluster and 0xFFFFFFFFL) shl 30) or (pos.toLong() and 0x3FFFFFFFL)
            val ref = if (firstCluster >= 2) firstCluster else posRef
            val entry = VolumeEntry(ref, isDir, name, size, lastModified)
            entryCache[ref] = entry
            entryCache[posRef] = entry
            if (firstCluster >= 2) {
                entryCache[firstCluster] = entry
            }
            out.add(VolumeDirEntry(name, ref, isDir, size, lastModified))
            pos += DIR_ENTRY_SIZE
        }
        return false
    }

    /**
     * Reads file content for the cluster chain starting at [ref] into [dst].
     * Returns bytes copied. If the file size is not cached (e.g. the parent
     * directory was never listed in this process), reads the chain until EOF.
     */
    override fun readFile(ref: Long, offset: Long, dst: ByteArray, dstPos: Int, len: Int): Int {
        if (offset < 0L || len <= 0 || dstPos < 0 || dstPos >= dst.size) return 0
        // An empty file gets a directory-position ID before its first cluster exists.
        val firstCluster = if ((ref and 0x4000000000000000L) != 0L) {
            readEntry(ref)?.ref ?: return 0
        } else ref
        if (!isValidCluster(firstCluster)) return 0
        val safeLen = minOf(len, dst.size - dstPos)
        val clusterSize = boot.clusterSize.toInt()
        val cachedSize = entryCache[ref]?.fileSize
        // If size is known and the request starts past it, nothing to read.
        if (cachedSize != null && offset >= cachedSize) return 0
        val toRead = minOf(
            safeLen.toLong(),
            if (cachedSize != null) cachedSize - offset else safeLen.toLong()
        ).toInt()

        var filePos = 0L
        var cluster = firstCluster
        var written = 0
        var tortoise = firstCluster
        var power = 1L
        var lam = 0L
        var tempBuf: ByteArray? = null
        while (isValidCluster(cluster) && written < toRead) {
            val clusterStart = filePos
            val clusterEnd = filePos + clusterSize
            if (offset < clusterEnd) {
                val within = (offset - clusterStart).coerceAtLeast(0)
                if (within < clusterSize) {
                    val chunkLen = minOf(
                        (toRead - written).toLong(),
                        (clusterSize - within).toLong()
                    ).toInt()
                    if (within == 0L && chunkLen == clusterSize) {
                        val n = source.read(boot.clusterByte(cluster), dst, dstPos + written, clusterSize)
                        if (n <= 0) break
                        written += n
                        if (n < clusterSize) break
                    } else {
                        if (tempBuf == null) tempBuf = ByteArray(clusterSize)
                        val n = source.read(boot.clusterByte(cluster), tempBuf, 0, clusterSize)
                        if (n <= within.toInt()) break
                        val copy = minOf(chunkLen, n - within.toInt())
                        System.arraycopy(tempBuf, within.toInt(), dst, dstPos + written, copy)
                        written += copy
                        if (copy < chunkLen) break
                    }
                }
            }
            filePos = clusterEnd
            cluster = nextCluster(cluster)
            if (isEof(cluster)) break
            if (cluster == tortoise) break
            if (++lam == power) {
                tortoise = cluster
                power = power shl 1
                lam = 0L
            }
        }
        return written
    }

    /** FAT entry for [cluster], advancing the chain. */
    private fun nextCluster(cluster: Long): Long {
        val fatByte = boot.fatStartByte + cluster * 4
        val e = ByteArray(4)
        if (source.read(fatByte, e, 0, 4) < 4) return BAD_CLUSTER
        return le32(e, 0) and 0x0fffffffL
    }

    private fun isEof(v: Long): Boolean = v >= EOF_MARK || v == BAD_CLUSTER
    private fun isValidCluster(c: Long): Boolean = c >= 2 && c < 0x0ffffff0L

    /** 8.3 short name, respecting Windows NT / FatFs case flags in DIR_NTRes (byte 12). */
    private fun shortName(e: ByteArray): String {
        val baseRaw = String(e, 0, 8, Charsets.US_ASCII).trimEnd(' ', '\u0000')
        val extRaw = String(e, 8, 3, Charsets.US_ASCII).trimEnd(' ', '\u0000')
        // In FAT, 0x05 in first byte indicates actual character 0xE5 (Kanji lead byte)
        val baseAdjusted = if ((e[0].toInt() and 0xff) == 0x05 && baseRaw.isNotEmpty()) {
            "\u00e5" + baseRaw.substring(1)
        } else baseRaw
        val ntRes = e[12].toInt() and 0xff
        val base = if ((ntRes and 0x08) != 0) baseAdjusted.lowercase(java.util.Locale.ROOT) else baseAdjusted
        val ext = if ((ntRes and 0x10) != 0) extRaw.lowercase(java.util.Locale.ROOT) else extRaw
        return if (ext.isEmpty()) base else "$base.$ext"
    }

    private fun le16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

    private fun le32(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 4) v = v or (((b[off + i].toLong() and 0xff) shl (8 * i)))
        return v
    }
}
