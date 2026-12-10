package com.bitlockerdroid.ntfs

import com.bitlockerdroid.ntfs.NtfsVolume.BootSector
import com.bitlockerdroid.ntfs.NtfsVolume.le16
import com.bitlockerdroid.ntfs.NtfsVolume.le32
import com.bitlockerdroid.ntfs.NtfsVolume.le64

/**
 * Read-only NTFS volume navigator. Reads $MFT records via a [NtfsBlockSource],
 * resolves directory indexes through the MFT, and streams file data through
 * data runs.
 */
class NtfsReader(
    private val source: NtfsBlockSource,
    private val boot: BootSector
) : VolumeReader {

    companion object {
        const val MFT_RECORD_SIZE = 1024
        const val ROOT_DIR_RECORD = 5L // $MFT entry 5 is the root directory "\"
    }

    override val rootRef: Long get() = ROOT_DIR_RECORD

    override fun volumeSerial(): Long {
        // The NTFS volume serial lives in the boot sector at 0x48 (8 bytes
        // LE). $Volume's $VOLUME_INFORMATION (0x70) only carries version and
        // flags — it has no serial, so the old MFT scan always returned 0.
        return boot.serial
    }

    private var cachedVolumeInfo: Pair<String?, Boolean>? = null

    override fun volumeLabel(): String? = readVolumeInformation().first

    override val isDirty: Boolean get() = readVolumeInformation().second

    private fun readVolumeInformation(): Pair<String?, Boolean> {
        cachedVolumeInfo?.let { return it }
        val rec = readMftRecordBytes(3L)
        if (rec == null) {
            val res = Pair<String?, Boolean>(null, false)
            cachedVolumeInfo = res
            return res
        }
        if (!NtfsFileRecordParser.applyUpdateSequenceArray(rec, 0x04, boot.bytesPerSector)) {
            val res = Pair<String?, Boolean>(null, false)
            cachedVolumeInfo = res
            return res
        }

        var label: String? = null
        var isDirty = false

        var attrOff = le16(rec, 20).toLong()
        while (attrOff > 0 && attrOff < rec.size - 16) {
            val type = le32(rec, attrOff.toInt())
            if (type == 0xffffffffL) break
            val length = le32(rec, attrOff.toInt() + 4).toInt()
            if (length < 16 || attrOff + length > rec.size) break
            val nonResident = rec[attrOff.toInt() + 8].toInt() and 0xff
            if (nonResident == 0) {
                val valueLen = le32(rec, attrOff.toInt() + 16).toInt()
                val valueOff = le16(rec, attrOff.toInt() + 20)
                val start = attrOff.toInt() + valueOff

                if (type == 0x60L) { // $VOLUME_NAME
                    if (start + valueLen <= rec.size && valueLen >= 2) {
                        var end = start + valueLen
                        if (rec[end - 2].toInt() == 0 && rec[end - 1].toInt() == 0) end -= 2
                        label = String(rec, start, end - start, Charsets.UTF_16LE)
                    }
                } else if (type == 0x70L) { // $VOLUME_INFORMATION
                    // Offset 8: major_ver (u8), 9: minor_ver (u8), 10: flags (u16 LE)
                    // Flags: 0x0001 = VOLUME_IS_DIRTY, 0x4000 = VOLUME_CHKDSK_UNDERWAY
                    if (start + 12 <= rec.size) {
                        val flags = le16(rec, start + 10)
                        if ((flags and 0x0001) != 0 || (flags and 0x4000) != 0) {
                            isDirty = true
                        }
                    }
                }
            }
            attrOff += length
        }
        val res = Pair(label, isDirty)
        cachedVolumeInfo = res
        return res
    }

    override fun readEntry(ref: Long): VolumeEntry? {
        val rec = readRecord(ref) ?: return null
        return VolumeEntry(
            ref = ref,
            isDirectory = rec.isDirectory,
            fileName = rec.fileName,
            fileSize = resolveFileSize(rec),
            lastModified = rec.lastModified
        )
    }

    /** Resolve unnamed $DATA extents by VCN and attribute id, including non-resident lists. */
    private fun resolveDataRuns(record: NtfsFileRecord): List<DataRun>? {
        val extents = java.util.TreeMap<Long, NonResidentDataAttribute>()
        fun add(attr: NonResidentDataAttribute): Boolean {
            if (!validExtent(attr.runs, attr.lowestVcn, attr.highestVcn, allowSparse = true)) return false
            extents[attr.lowestVcn]?.let { return it.highestVcn == attr.highestVcn && it.runs == attr.runs }
            val previous = extents.floorEntry(attr.lowestVcn)?.value
            val next = extents.ceilingEntry(attr.lowestVcn)?.value
            if ((previous != null && previous.highestVcn >= attr.lowestVcn) ||
                (next != null && attr.highestVcn >= next.lowestVcn)) return false
            extents[attr.lowestVcn] = attr
            return true
        }
        for (attr in record.attributes.filterIsInstance<NonResidentDataAttribute>().filter { it.name.isEmpty() }) {
            if (!add(attr)) return null
        }
        for (entry in loadAttributeList(record).orEmpty().filter { it.type == NtfsFileRecord.TYPE_DATA && it.name.isEmpty() }) {
            val number = entry.mftReference and 0x0000FFFFFFFFFFFFL
            val child = if (number == record.recordNumber) record else readRecord(number) ?: continue
            val attr = child.attributes.filterIsInstance<NonResidentDataAttribute>().firstOrNull {
                it.name.isEmpty() && it.lowestVcn == entry.lowestVcn && it.instance == entry.instance
            } ?: return null
            if (!add(attr)) return null
        }
        val runs = ArrayList<DataRun>()
        var nextVcn = 0L
        for (extent in extents.values) {
            if (extent.lowestVcn != nextVcn) break
            runs.addAll(extent.runs)
            nextVcn = extent.highestVcn + 1L
        }
        return runs.takeIf { it.isNotEmpty() }
    }

    /** Resolves the effective file size, following $ATTRIBUTE_LIST if primary size is 0. */
    private fun resolveFileSize(record: NtfsFileRecord): Long {
        val directSize = record.fileSize
        if (directSize > 0L) return directSize
        val attrList = loadAttributeList(record) ?: return directSize
        var maxSize = directSize
        for (entry in attrList) {
            if (entry.type == NtfsFileRecord.TYPE_DATA && entry.name.isEmpty()) {
                val childRecNum = entry.mftReference and 0x0000FFFFFFFFFFFFL
                if (childRecNum != record.recordNumber) {
                    val childRec = readRecord(childRecNum)
                    if (childRec != null && childRec.fileSize > maxSize) {
                        maxSize = childRec.fileSize
                    }
                }
            }
        }
        return maxSize
    }

    private val cache = HashMap<Long, NtfsFileRecord?>()
    @Volatile
    private var cachedMftMapping: MftMapping? = null

    private data class MftMapping(val runs: List<DataRun>, val size: Long)

    override fun invalidateCache() {
        cachedVolumeInfo = null
        cachedMftMapping = null
        synchronized(cache) {
            cache.clear()
        }
    }

    override fun diagnose(): VolumeDiagnostic {
        val items = mutableListOf<DiagnosticItem>()
        var structuralError = false

        // 1. Boot sector validation
        val bsValid = boot.bytesPerSector in listOf(512, 1024, 2048, 4096) &&
            boot.sectorsPerCluster > 0 &&
            boot.totalClusters > 0 &&
            boot.mftLcn > 0
        items.add(DiagnosticItem(
            name = "NTFS 主引导扇区参数",
            passed = bsValid,
            detail = if (bsValid) "参数有效 (扇区 ${boot.bytesPerSector}B, 簇大小 ${boot.clusterSize}B, MFT簇 ${boot.mftLcn})"
                     else "NTFS 引导扇区损坏或参数异常"
        ))
        if (!bsValid) structuralError = true

        // 2. Core MFT system records fixup validation
        val sysRecords = listOf(
            0L to "\$MFT (元文件索引表)",
            3L to "\$Volume (卷信息属性)",
            5L to "根目录 (Record 5)",
            6L to "\$Bitmap (簇分配位图)"
        )
        var mftFixupOk = true
        var mftFixupMsg = "关键系统记录校验序列号 (Fixup) 全部通过"
        for ((recNum, desc) in sysRecords) {
            val buf = readMftRecordBytes(recNum)
            if (buf == null || le32(buf, 0) != NtfsFileRecord.FILE_RECORD_MAGIC) {
                mftFixupOk = false
                mftFixupMsg = "系统记录 $desc 读取失败或 Magic 无效"
                break
            }
            if (!NtfsFileRecordParser.applyUpdateSequenceArray(buf, 0x04, boot.bytesPerSector)) {
                mftFixupOk = false
                mftFixupMsg = "系统记录 $desc USN 更新序列校验失败，存在扇区写入撕裂"
                break
            }
        }
        items.add(DiagnosticItem(
            name = "MFT 核心系统记录完整性 (Fixup)",
            passed = mftFixupOk,
            detail = mftFixupMsg
        ))
        if (!mftFixupOk) structuralError = true

        // 3. $MFTMirr consistency
        var mirrOk = true
        var mirrMsg = "镜像文件表 (\$MFTMirr) 结构有效"
        if (boot.mftMirrorLcn > 0) {
            val mirrBytePos = boot.mftMirrorLcn * boot.clusterSize
            val mirrBuf = ByteArray(MFT_RECORD_SIZE)
            val n = source.read(mirrBytePos, mirrBuf, 0, MFT_RECORD_SIZE)
            if (n < 56 || le32(mirrBuf, 0) != NtfsFileRecord.FILE_RECORD_MAGIC ||
                !NtfsFileRecordParser.applyUpdateSequenceArray(mirrBuf, 0x04, boot.bytesPerSector)) {
                mirrOk = false
                mirrMsg = "镜像记录 0 (\$MFTMirr) 损坏或校验失败"
            }
        }
        items.add(DiagnosticItem(
            name = "MFT 镜像备份比对 (\$MFTMirr)",
            passed = mirrOk,
            detail = mirrMsg
        ))
        if (!mirrOk) structuralError = true

        // 4. Root Directory ($INDEX_ROOT) readability
        var rootOk = true
        var rootMsg = "根目录索引可正常读取"
        try {
            listDirectory(rootRef)
        } catch (e: Exception) {
            rootOk = false
            rootMsg = "根目录索引解析失败: ${e.message}"
        }
        items.add(DiagnosticItem(
            name = "根目录 B-Tree 索引树",
            passed = rootOk,
            detail = rootMsg
        ))
        if (!rootOk) structuralError = true

        val dirty = isDirty
        return VolumeDiagnostic(
            fsName = "NTFS",
            isClean = !dirty && !structuralError,
            isDirty = dirty,
            hasStructuralErrors = structuralError,
            items = items
        )
    }

    /** Validate one complete, allocated extent without overflowing physical or logical offsets. */
    private fun validExtent(runs: List<DataRun>, lowestVcn: Long, highestVcn: Long, allowSparse: Boolean = false): Boolean {
        val clusterSize = boot.clusterSize
        if (clusterSize <= 0L || lowestVcn < 0L || highestVcn < lowestVcn ||
            highestVcn >= Long.MAX_VALUE / clusterSize || runs.isEmpty()) return false
        var clusters = 0L
        for (run in runs) {
            if (run.clusterCount <= 0L || run.clusterCount > Long.MAX_VALUE - clusters) return false
            if (!(allowSparse && run.clusterOffset == 0L) &&
                (run.clusterOffset <= 0L || run.clusterOffset >= boot.totalClusters ||
                    run.clusterCount > boot.totalClusters - run.clusterOffset ||
                    run.clusterOffset > source.size / clusterSize ||
                    run.clusterCount > source.size / clusterSize - run.clusterOffset)) return false
            clusters += run.clusterCount
        }
        return clusters == highestVcn - lowestVcn + 1L
    }

    /** Read a stream across run boundaries; an unmapped or short read is a failure. */
    private fun readMappedBytes(runs: List<DataRun>, offset: Long, dst: ByteArray): Boolean {
        if (boot.clusterSize <= 0L || offset < 0L || dst.size.toLong() > Long.MAX_VALUE - offset) return false
        var streamStart = 0L
        var position = offset
        var written = 0
        for (run in runs) {
            if (run.clusterCount <= 0L || run.clusterCount > Long.MAX_VALUE / boot.clusterSize) return false
            val bytes = run.clusterCount * boot.clusterSize
            if (bytes > Long.MAX_VALUE - streamStart) return false
            val streamEnd = streamStart + bytes
            if (position < streamEnd) {
                if (run.clusterOffset <= 0L || run.clusterOffset > Long.MAX_VALUE / boot.clusterSize) return false
                val within = position - streamStart
                val count = minOf((dst.size - written).toLong(), bytes - within).toInt()
                val physical = run.clusterOffset * boot.clusterSize
                if (within < 0L || within > source.size - physical || count > source.size - physical - within) return false
                if (source.read(physical + within, dst, written, count) != count) return false
                position += count
                written += count
                if (written == dst.size) return true
            }
            streamStart = streamEnd
        }
        return written == dst.size
    }

    /** Non-resident lists are streams too; read individual entries rather than allocating their declared size. */
    private fun loadAttributeList(record: NtfsFileRecord): List<AttributeListEntry>? {
        record.attributeList?.let { return it }
        val attr = record.attributes.filterIsInstance<NonResidentAttributeListAttribute>().firstOrNull() ?: return null
        if (attr.lowestVcn != 0L || attr.size < 0L || attr.size > source.size ||
            !validExtent(attr.runs, attr.lowestVcn, attr.highestVcn)) return null
        val allocatedBytes = (attr.highestVcn + 1L) * boot.clusterSize
        if (attr.size > allocatedBytes) return null
        val entries = ArrayList<AttributeListEntry>()
        val header = ByteArray(26)
        var offset = 0L
        while (offset < attr.size) {
            if (attr.size - offset < header.size || !readMappedBytes(attr.runs, offset, header)) return null
            val length = le16(header, 4)
            if (length < header.size || length > attr.size - offset) return null
            val entry = ByteArray(length)
            if (!readMappedBytes(attr.runs, offset, entry)) return null
            val parsed = NtfsFileRecordParser.parseAttributeList(entry, 0, length) ?: return null
            entries.addAll(parsed)
            offset += length
        }
        return entries
    }

    private fun getMftMapping(): MftMapping? {
        cachedMftMapping?.let { return it }
        val rec0 = readRecordAtPhysical(0L, boot.mftStartByte) ?: return null
        val extents = java.util.TreeMap<Long, NonResidentDataAttribute>()
        fun addExtent(attr: NonResidentDataAttribute): Boolean {
            if (attr.name.isNotEmpty() || !validExtent(attr.runs, attr.lowestVcn, attr.highestVcn)) return false
            extents[attr.lowestVcn]?.let { return it.highestVcn == attr.highestVcn && it.runs == attr.runs }
            val previous = extents.floorEntry(attr.lowestVcn)?.value
            val next = extents.ceilingEntry(attr.lowestVcn)?.value
            if ((previous != null && previous.highestVcn >= attr.lowestVcn) ||
                (next != null && attr.highestVcn >= next.lowestVcn)) return false
            extents[attr.lowestVcn] = attr
            return true
        }
        for (attr in rec0.attributes.filterIsInstance<NonResidentDataAttribute>().filter { it.name.isEmpty() }) {
            if (!addExtent(attr)) return null
        }
        val base = extents[0L] ?: return null
        if (base.size < MFT_RECORD_SIZE || base.size > source.size || base.runs.first().clusterOffset != boot.mftLcn) return null
        fun prefixRuns(): List<DataRun> {
            val runs = ArrayList<DataRun>()
            var nextVcn = 0L
            for (extent in extents.values) {
                if (extent.lowestVcn != nextVcn) break
                runs.addAll(extent.runs)
                nextVcn = extent.highestVcn + 1L
            }
            return runs
        }
        val pending = loadAttributeList(rec0).orEmpty()
            .filter { it.type == NtfsFileRecord.TYPE_DATA && it.name.isEmpty() }
            .distinctBy { Triple(it.lowestVcn, it.mftReference, it.instance) }
            .sortedBy { it.lowestVcn }.toMutableList()
        var progressed: Boolean
        do {
            progressed = false
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val childNumber = entry.mftReference and 0x0000FFFFFFFFFFFFL
                val child = if (childNumber == 0L) rec0 else {
                    readRecordFromRuns(childNumber, prefixRuns(), base.size) ?: continue
                }
                val attr = child.attributes.filterIsInstance<NonResidentDataAttribute>().firstOrNull {
                    it.name.isEmpty() && it.lowestVcn == entry.lowestVcn && it.instance == entry.instance
                } ?: return null
                if (!addExtent(attr)) return null
                iterator.remove()
                progressed = true
            }
        } while (progressed && pending.isNotEmpty())
        // A partial, validated prefix is safe to read. Never invent addresses for an unresolved VCN.
        return MftMapping(prefixRuns(), base.size).also { cachedMftMapping = it }
    }

    private fun parseRecord(recordNumber: Long, rec: ByteArray): NtfsFileRecord? {
        if (!NtfsFileRecordParser.applyUpdateSequenceArray(rec, 0x04, boot.bytesPerSector)) return null
        return NtfsFileRecordParser.parse(recordNumber, rec)
    }

    private fun readRecordAtPhysical(recordNumber: Long, bytePos: Long): NtfsFileRecord? {
        if (bytePos < 0L || bytePos > source.size - MFT_RECORD_SIZE) return null
        val rec = ByteArray(MFT_RECORD_SIZE)
        if (source.read(bytePos, rec, 0, rec.size) != rec.size) return null
        return parseRecord(recordNumber, rec)
    }

    private fun readRecordFromRuns(recordNumber: Long, runs: List<DataRun>, size: Long): NtfsFileRecord? {
        if (recordNumber < 0L || size < MFT_RECORD_SIZE || recordNumber > (size - MFT_RECORD_SIZE) / MFT_RECORD_SIZE) return null
        val rec = ByteArray(MFT_RECORD_SIZE)
        if (!readMappedBytes(runs, recordNumber * MFT_RECORD_SIZE, rec)) return null
        return parseRecord(recordNumber, rec)
    }

    private fun readMftRecordBytes(recordNumber: Long): ByteArray? {
        val rec = ByteArray(MFT_RECORD_SIZE)
        if (recordNumber == 0L) {
            if (boot.mftStartByte < 0L || boot.mftStartByte > source.size - rec.size ||
                source.read(boot.mftStartByte, rec, 0, rec.size) != rec.size) return null
        } else {
            val mapping = getMftMapping() ?: return null
            if (recordNumber < 0L || recordNumber > (mapping.size - rec.size) / rec.size ||
                !readMappedBytes(mapping.runs, recordNumber * rec.size, rec)) return null
        }
        return rec
    }

    private fun readRecord(recordNumber: Long): NtfsFileRecord? {
        if (recordNumber < 0L) return null
        synchronized(cache) {
            if (cache.containsKey(recordNumber)) return cache[recordNumber]
        }
        val record = if (recordNumber == 0L) {
            readRecordAtPhysical(0L, boot.mftStartByte)
        } else {
            getMftMapping()?.let { readRecordFromRuns(recordNumber, it.runs, it.size) }
        }
        synchronized(cache) { cache[recordNumber] = record }
        return record
    }

    /** Public accessor used by the DocumentsProvider. */
    fun readFileRecord(recordNumber: Long): NtfsFileRecord? = readRecord(recordNumber)

    /**
     * Reconstructs the full path from the root directory to [recordNumber].
     * Returns null when the parent chain cannot be walked (unreadable record)
     * so callers can fall back to a directory search — returning "/" here
     * would silently route writes into the volume root.
     */
    fun resolvePath(recordNumber: Long): String? {
        if (recordNumber == ROOT_DIR_RECORD) return "/"
        val parts = ArrayList<String>()
        var cur = recordNumber
        var depth = 0
        while (cur != ROOT_DIR_RECORD && depth < 32) {
            val rec = readRecord(cur) ?: return null
            val name = rec.fileName ?: return null
            parts.add(0, name)
            cur = rec.parentRecord
            depth++
        }
        if (cur != ROOT_DIR_RECORD) return null
        return "/" + parts.joinToString("/")
    }

    /**
     * Lists directory entries for the MFT record [dirRecord].
     *
     * Parses the resident $INDEX_ROOT attribute (the B-tree root node), then
     * follows sub-node pointers breadth-first into the $INDEX_ALLOCATION
     * blocks (INDX records). Stream offsets map through the attribute's data
     * runs, so multi-block and multi-run allocations are both handled.
     */
    override fun listDirectory(dirRecord: Long): List<VolumeDirEntry> {
        val out = LinkedHashMap<String, VolumeDirEntry>()
        val record = readRecord(dirRecord) ?: return emptyList()

        // $INDEX_ROOT attribute value layout (resident):
        //   0x00: attribute type (u32) = $FILE_NAME (0x30)
        //   0x04: collation rule (u32)
        //   0x08: index block size (u32)
        //   0x0c: clusters per index block (u8)
        //   0x10: INDEX_HEADER (16 bytes)
        //   then index entries
        val root = record.attributes.firstOrNull { it.type == NtfsFileRecord.TYPE_INDEX_ROOT } as? IndexRootAttribute
            ?: run {
                android.util.Log.w("NtfsReader", "record $dirRecord has no INDEX_ROOT; attrs=${record.attributes.map { "0x%02x".format(it.type) }}")
                return emptyList()
            }
        val value = root.value
        if (value.size < 32) return emptyList()

        val indexBlockSize = le32(value, 8).toInt()
        if (indexBlockSize < 32 || indexBlockSize > 65536) return emptyList()

        // INDEX_HEADER at offset 0x10: first_entry_offset (u32), total entry
        // slots (u32), allocated (u32), not-allocated (u32)
        val entriesStart = 0x10 + le32(value, 0x10).toInt()
        if (entriesStart < 0x10 || entriesStart >= value.size) return emptyList()
        // Sub-node VCNs discovered while parsing, queued for BFS below.
        val pendingBlocks = ArrayDeque<Long>()
        parseIndexEntries(value, entriesStart, value.size, out, pendingBlocks)

        // Follow $INDEX_ALLOCATION for large directories.
        for (a in record.attributes) {
            if (a !is IndexAllocationAttribute || a.runs.isEmpty()) continue
            val clusterSize = boot.clusterSize
            val visitedBlocks = HashSet<Long>()
            val block = ByteArray(indexBlockSize)

            while (pendingBlocks.isNotEmpty()) {
                val vcn = pendingBlocks.removeFirst()
                // A sub-node VCN addresses one cluster of the index stream;
                // the INDX record starts at the containing index-block boundary.
                val streamByte = vcn * clusterSize
                val blockStart = streamByte / indexBlockSize * indexBlockSize
                if (!visitedBlocks.add(blockStart)) continue

                val phys = resolveStreamOffset(a.runs, blockStart, clusterSize) ?: continue
                val n = source.read(phys, block, 0, block.size)
                if (n < indexBlockSize) continue
                if (le32(block, 0) != 0x58444e49L) continue
                // INDX blocks are fixup-protected too (USA offset field at 0x04).
                if (!NtfsFileRecordParser.applyUpdateSequenceArray(block, 0x04, boot.bytesPerSector)) continue
                val firstEntry = 0x18 + le32(block, 0x18).toInt()
                val entriesEnd = (0x18L + le32(block, 0x1c)).coerceAtMost(block.size.toLong()).toInt()
                if (firstEntry < 0x18 || firstEntry >= entriesEnd) continue
                parseIndexEntries(block, firstEntry, entriesEnd, out, pendingBlocks)
            }
        }

        return out.values.toList()
    }

    /**
     * Resolves a byte offset within the $INDEX_ALLOCATION stream to a physical
     * volume offset by walking the attribute's data runs. Sparse runs resolve
     * to null (no INDX record lives in a hole). Returns null when [streamByte]
     * lies beyond the stream.
     */
    private fun resolveStreamOffset(runs: List<DataRun>, streamByte: Long, clusterSize: Long): Long? {
        if (streamByte < 0L || clusterSize <= 0L) return null
        var streamPos = 0L
        for (run in runs) {
            if (run.clusterCount <= 0L) continue
            val runBytes = run.clusterCount * clusterSize
            if (streamByte < streamPos + runBytes) {
                if (run.clusterOffset == 0L) return null
                return run.clusterOffset * clusterSize + (streamByte - streamPos)
            }
            streamPos += runBytes
        }
        return null
    }

    /**
     * Parses index entries in [buf] from [start] to [end] into [out] (deduped
     * by case-insensitive name — a separator entry also appears as the real
     * entry inside its sub-node). Entries carrying a sub-node pointer push the
     * pointed-to VCN onto [subNodes] for B-tree traversal.
     */
    private fun parseIndexEntries(
        buf: ByteArray,
        start: Int,
        end: Int,
        out: LinkedHashMap<String, VolumeDirEntry>,
        subNodes: MutableList<Long>
    ) {
        var pos = start
        while (pos + 16 <= end) {
            // INDEX_ENTRY: file reference (u64) | entry length (u16) |
            // key length (u16) | flags (u16) | reserved (u16) | key (FILE_NAME)
            val fileRef = le64(buf, pos)
            val entryLength = le16(buf, pos + 8)
            if (entryLength < 16 || pos + entryLength > end) break
            val keyLength = le16(buf, pos + 10)
            val flags = le16(buf, pos + 12)

            // 0x01 = has sub-node (B-tree child); 0x02 = last entry.
            if (flags and 0x01 != 0 && entryLength >= 24) {
                // Sub-node VCN occupies the trailing 8 bytes of the entry.
                subNodes.add(le64(buf, pos + entryLength - 8))
            }
            val isLast = flags and 0x02 != 0
            if (keyLength > 0) {
                val keyStart = pos + 16
                // $FILE_NAME key is at least 66 bytes (10 header + 56 fixed + name)
                if (keyStart + 66 <= end) {
                    val fileNameLen = buf[keyStart + 64].toInt() and 0xff
                    val nameType = buf[keyStart + 65].toInt() and 0xff
                    // nameType: 0=POSIX, 1=Win32, 2=DOS, 3=Win32 & DOS.
                    // Skip 2 (DOS 8.3 alias) to avoid duplicate entries for long filenames.
                    if (fileNameLen > 0 && nameType != 2 &&
                        keyStart + 66 + fileNameLen * 2 <= end) {
                        val nb = buf.copyOfRange(keyStart + 66, keyStart + 66 + fileNameLen * 2)
                        val name = String(nb, Charsets.UTF_16LE)
                        if (name != "." && name != "..") {
                            // file reference: low 48 bits = MFT record number
                            val recNum = fileRef and 0x0000FFFFFFFFFFFFL
                            // Hide NTFS internal system metadata files (MFT 0..15, $*, System Volume Information)
                            val hideSvi = try { com.bitlockerdroid.util.PreferenceHelper.hideSviFolder } catch (_: Throwable) { true }
                            val isSystemMeta = recNum < 16L || name.startsWith("$") || (hideSvi && name.equals("System Volume Information", ignoreCase = true))
                            if (!isSystemMeta) {
                                val dedupeKey = name.lowercase()
                                if (!out.containsKey(dedupeKey)) {
                                    // determine if directory by reading the record
                                    val child = readRecord(recNum)
                                    val isDir = child?.isDirectory ?: false
                                    val idxTime = if (keyStart + 24 <= end) VolumeTimestampUtil.filetimeToMillis(le64(buf, keyStart + 16)) else 0L
                                    val childTime = child?.lastModified ?: 0L
                                    val modTime = if (childTime > 0L) childTime else idxTime
                                    val effectiveSize = child?.let { resolveFileSize(it) } ?: 0L
                                    out[dedupeKey] = VolumeDirEntry(name, recNum, isDir, effectiveSize, modTime)
                                }
                            }
                        }
                    }
                }
            }
            if (isLast) break
            pos += entryLength
        }
    }

    /**
     * Reads a file's bytes into [dst] at [dstPos]. Supports resident data and
     * non-resident data runs. Returns the number of bytes read.
     */
    override fun readFile(recordNumber: Long, offset: Long, dst: ByteArray, dstPos: Int, len: Int): Int {
        if (offset < 0L || len <= 0 || dstPos < 0 || dstPos >= dst.size) return 0
        val safeLen = minOf(len, dst.size - dstPos)
        val record = readRecord(recordNumber) ?: return 0
        val clusterSize = boot.clusterSize

        // Resident content
        record.residentData()?.let { data ->
            if (offset >= data.size) return 0
            val n = minOf(safeLen.toLong(), data.size - offset).toInt()
            System.arraycopy(data, offset.toInt(), dst, dstPos, n)
            return n
        }

        // Non-resident: walk data runs. Supports fragmented data runs distributed across $ATTRIBUTE_LIST.
        val fileSize = resolveFileSize(record)
        if (fileSize <= 0L || offset >= fileSize) return 0
        val runs = resolveDataRuns(record) ?: return 0
        var filePos = offset
        val targetRead = minOf(safeLen.toLong(), fileSize - offset)
        var remaining = targetRead
        var runFileStart = 0L

        for (run in runs) {
            if (remaining <= 0) break
            if (run.clusterCount <= 0) {
                continue
            }
            val runBytes = run.clusterCount * clusterSize
            val runFileEnd = runFileStart + runBytes

            if (filePos >= runFileEnd) {
                runFileStart = runFileEnd
                continue
            }
            if (filePos + remaining <= runFileStart) break

            val within = filePos - runFileStart
            val toRead = minOf(remaining, runBytes - within)

            if (run.clusterOffset == 0L) {
                // Sparse run: logical zeros
                val dstOff = dstPos + (filePos - offset)
                java.util.Arrays.fill(dst, dstOff.toInt(), (dstOff + toRead).toInt(), 0.toByte())
                filePos += toRead
                remaining -= toRead
            } else {
                val diskOffset = run.clusterOffset * clusterSize + within
                val dstOff = (dstPos + (filePos - offset)).toInt()
                val n = source.read(diskOffset, dst, dstOff, toRead.toInt())
                if (n <= 0) break
                filePos += n
                remaining -= n
                if (n < toRead) break
            }
            runFileStart = runFileEnd
        }

        return (targetRead - remaining).toInt()
    }
}
