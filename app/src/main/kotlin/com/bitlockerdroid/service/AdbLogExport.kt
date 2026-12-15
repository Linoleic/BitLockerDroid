package com.bitlockerdroid.service

import com.bitlockerdroid.util.LogExportReport
import java.util.UUID

/** Keep a single immutable report across Binder calls, even if the app log rotates. */
internal object AdbLogExport {
    private const val PAGE_CHARS = 24 * 1024
    private data class Snapshot(val owner: String, val id: String, val report: String)
    private var pending: Snapshot? = null

    data class Page(val id: String, val text: String, val nextOffset: Int?)

    @Synchronized
    fun revoke(owner: String) {
        if (pending?.owner == owner) pending = null
    }

    @Synchronized
    fun page(owner: String, id: String?, offset: Int, capture: () -> String = LogExportReport::capture): Page {
        val snapshot = if (id == null) {
            require(offset == 0)
            Snapshot(owner, UUID.randomUUID().toString(), capture())
        } else {
            requireNotNull(pending?.takeIf { it.owner == owner && it.id == id })
        }
        val report = snapshot.report
        if (report.isEmpty()) {
            require(offset == 0)
            pending = null
            return Page(snapshot.id, "", null)
        }
        require(offset in report.indices && !report[offset].isLowSurrogate())
        var end = minOf(offset + PAGE_CHARS, report.length)
        if (end < report.length && report[end].isLowSurrogate()) end--
        val next = end.takeIf { it < report.length }
        pending = snapshot.takeIf { next != null }
        return Page(snapshot.id, report.substring(offset, end), next)
    }
}
