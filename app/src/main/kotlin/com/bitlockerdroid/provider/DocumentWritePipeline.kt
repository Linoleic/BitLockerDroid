package com.bitlockerdroid.provider

import com.bitlockerdroid.ntfs.VolumeWriter
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Copies a SAF stream without treating queued bytes or failed flushes as committed data. */
object DocumentWritePipeline {
    fun copy(
        input: InputStream,
        writer: VolumeWriter,
        path: String,
        startOffset: Long,
        truncate: Boolean,
        doubleBuffered: Boolean,
        abortInput: (Throwable) -> Unit = {},
        bufferSize: Int = UsbNtfsWriteBatch.DEFAULT,
        usbNtfsCapacity: (() -> Int)? = null,
        beforeSync: () -> Unit = {}
    ): Long {
        require(bufferSize > 0)
        val first = ByteArray(bufferSize)
        // SAF does not supply the final length. Probe only eligible streams and
        // keep the prefix in the first batch so large writes stay aligned.
        val prefix = if (usbNtfsCapacity == null) 0 else readChunk(input, first)
        fun transfer(capacity: Int): Long {
            val buffers = if (capacity > bufferSize) {
                try {
                    Array(if (doubleBuffered) 2 else 1) { ByteArray(capacity) }
                        .also { first.copyInto(it[0]) }
                } catch (_: OutOfMemoryError) {
                    // No I/O has been submitted yet. Never retry a writer failure.
                    null
                }
            } else null
            val buffer = buffers?.get(0) ?: first
            if (doubleBuffered) {
                return copyBuffered(input, writer, path, startOffset, abortInput,
                    buffer, buffers?.get(1) ?: ByteArray(bufferSize), prefix)
            }
            var offset = startOffset
            var filled = prefix
            while (true) {
                val count = readChunk(input, buffer, filled)
                filled = 0
                if (count < 0) break
                if (count == 0) continue
                writeFully(writer, path, offset, buffer, count)
                offset += count
            }
            return offset
        }
        val endOffset = when {
            usbNtfsCapacity == null -> transfer(bufferSize)
            prefix < bufferSize -> {
                if (prefix > 0) writeFully(writer, path, startOffset, first, prefix)
                startOffset + prefix.coerceAtLeast(0)
            }
            else -> UsbNtfsWriteBatch.withCapacity(usbNtfsCapacity, ::transfer)
        }
        if (truncate && !writer.truncate(path, endOffset)) throw IOException("Could not finalize file size")
        beforeSync()
        if (!writer.sync()) throw IOException("Could not flush file data to the drive")
        return endOffset
    }

    internal fun writeFully(writer: VolumeWriter, path: String, offset: Long, data: ByteArray, count: Int) {
        var done = 0
        while (done < count) {
            val remaining = count - done
            val bytes = if (done == 0) data else data.copyOfRange(done, count)
            val written = writer.write(path, offset + done, bytes, remaining)
            if (written <= 0 || written > remaining) throw IOException("Drive could not complete the file write")
            done += written.toInt()
        }
    }

    private class Slot(val data: ByteArray, var count: Int = 0)

    private fun readChunk(input: InputStream, data: ByteArray, filled: Int = 0): Int {
        var count = filled
        while (count < data.size) {
            val n = input.read(data, count, data.size - count)
            if (n < 0) break
            count += n
        }
        return if (count == 0) -1 else count
    }

    private fun copyBuffered(
        input: InputStream, writer: VolumeWriter, path: String, start: Long,
        abortInput: (Throwable) -> Unit, first: ByteArray, second: ByteArray, prefix: Int
    ): Long {
        val empty = ArrayBlockingQueue<Slot>(2)
        val ready = ArrayBlockingQueue<Slot>(2)
        empty.add(Slot(first))
        empty.add(Slot(second))
        val end = Slot(ByteArray(0), -1)
        val failure = AtomicReference<Throwable?>()
        var committedOffset = start
        fun fail(t: Throwable) {
            if (failure.compareAndSet(null, t)) {
                try { abortInput(t) } catch (_: Throwable) {}
            }
        }
        val consumer = Thread({
            try {
                while (failure.get() == null) {
                    val slot = ready.take()
                    if (slot === end) break
                    writeFully(writer, path, committedOffset, slot.data, slot.count)
                    committedOffset += slot.count
                    empty.put(slot)
                }
            } catch (t: Throwable) {
                fail(t)
            }
        }, "saf-disk-writer").apply { isDaemon = true }
        var filled = prefix
        consumer.start()
        try {
            while (failure.get() == null) {
                val slot = empty.poll(100, TimeUnit.MILLISECONDS) ?: continue
                val count = readChunk(input, slot.data, filled)
                filled = 0
                if (count < 0) break
                if (count == 0) {
                    empty.put(slot)
                    continue
                }
                slot.count = count
                while (failure.get() == null && !ready.offer(slot, 100, TimeUnit.MILLISECONDS)) { }
            }
        } catch (t: Throwable) {
            fail(t)
        } finally {
            try {
                if (failure.get() == null) {
                    while (failure.get() == null && !ready.offer(end, 100, TimeUnit.MILLISECONDS)) { }
                }
            } catch (t: Throwable) {
                fail(t)
            }
            if (failure.get() != null) consumer.interrupt()
            // Keep the owning write ticket alive until all native writes really stop.
            // Eject has its own bounded wait and must not close this session on timeout.
            var interrupted = false
            while (consumer.isAlive) {
                try { consumer.join() } catch (e: InterruptedException) {
                    interrupted = true
                    fail(e)
                    consumer.interrupt()
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
        failure.get()?.let { throw IOException("File transfer did not complete", it) }
        return committedOffset
    }
}
