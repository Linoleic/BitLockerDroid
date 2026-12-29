package com.bitlockerdroid.provider

import com.bitlockerdroid.ntfs.VolumeWriter
import java.io.IOException

/** One seekable SAF descriptor. Proxy callbacks share a serial handler. */
internal class RandomDocumentSession(
    private val writer: VolumeWriter,
    private val path: String,
    initialSize: Long,
    private val readAt: (Long, ByteArray, Int) -> Int,
    private val afterSync: () -> Unit
) : AutoCloseable {
    @Volatile var size = initialSize
        private set
    private var dirty = false
    private var closed = false
    private var failure: IOException? = null

    private fun checkOpen() {
        if (closed) throw IOException("Document closed")
        failure?.let { throw it }
    }

    private inline fun <T> checked(block: () -> T): T {
        try {
            return block()
        } catch (e: Exception) {
            val error = e as? IOException ?: IOException("Document I/O failed", e)
            if (failure == null) failure = error
            throw error
        }
    }

    fun truncateOnOpen() {
        checkOpen()
        dirty = true
        checked {
            if (!writer.truncate(path, 0)) throw IOException("Could not truncate document")
            size = 0
        }
    }

    private fun validate(offset: Long, count: Int, data: ByteArray) {
        checkOpen()
        if (offset < 0 || count !in 0..data.size || offset > Long.MAX_VALUE - count)
            throw IllegalArgumentException("Invalid document range")
    }

    fun write(offset: Long, count: Int, data: ByteArray): Int {
        validate(offset, count, data)
        if (count == 0) return 0
        return checked {
            // FatFs can leave gaps uninitialized when seeking beyond EOF.
            if (offset > size) {
                val available = writer.getSpace()?.second
                if (available != null && offset + count - size > available)
                    throw IOException("Insufficient space for document extension")
                val zeros = ByteArray(minOf(offset - size, 64L * 1024).toInt())
                while (size < offset) {
                    val n = minOf(offset - size, zeros.size.toLong()).toInt()
                    dirty = true
                    DocumentWritePipeline.writeFully(writer, path, size, zeros, n)
                    size += n
                }
            }
            dirty = true
            DocumentWritePipeline.writeFully(writer, path, offset, data, count)
            size = maxOf(size, offset + count)
            count
        }
    }

    fun read(offset: Long, count: Int, data: ByteArray): Int {
        validate(offset, count, data)
        if (count == 0 || offset >= size) return 0
        sync()
        val wanted = minOf(count.toLong(), size - offset).toInt()
        val n = readAt(offset, data, wanted)
        if (n !in 1..wanted) throw IOException("Unexpected document read length")
        return n
    }

    private fun flushDirty() {
        if (!dirty) return
        checked {
            if (!writer.sync()) throw IOException("Could not sync document")
            afterSync()
            dirty = false
        }
    }

    fun sync() {
        checkOpen()
        flushDirty()
    }

    override fun close() {
        if (closed) return
        closed = true
        // A failed write may have changed a prefix. Flush it without losing the error.
        try {
            flushDirty()
        } finally {
            failure?.let { throw it }
        }
    }
}
