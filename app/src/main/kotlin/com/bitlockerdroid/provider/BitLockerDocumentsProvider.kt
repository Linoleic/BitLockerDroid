package com.bitlockerdroid.provider

import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Point
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.util.Log
import com.bitlockerdroid.R
import com.bitlockerdroid.util.DeviceIdentity
import com.bitlockerdroid.ntfs.VolumeDirEntry
import com.bitlockerdroid.ntfs.VolumeReader
import com.bitlockerdroid.service.AdbCommandAccess
import com.bitlockerdroid.service.AdbCommandAccess.Capability
import com.bitlockerdroid.service.AdbCommands
import com.bitlockerdroid.service.AdbConfiguration
import com.bitlockerdroid.util.BenchmarkEngine
import com.bitlockerdroid.service.DislockerCore
import com.bitlockerdroid.service.UnlockManager
import com.bitlockerdroid.util.LogFile
import com.bitlockerdroid.util.PreferenceHelper
import java.io.BufferedInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException

// A raw IOException cannot cross the ContentProvider.call Binder boundary.
// A missing reply can look like a successful rename or deletion to DocumentsContract.
internal inline fun <T> safCall(block: () -> T): T = try {
    block()
} catch (e: FileNotFoundException) {
    throw e
} catch (e: IOException) {
    throw IllegalStateException(e.message ?: "Document operation failed", e)
}

/**
 * DocumentsProvider exposing unlocked BitLocker volumes to the system file
 * manager. Each unlocked volume appears as a root; directories and files map
 * to MFT record numbers via the NTFS reader.
 *
 * Document IDs are "<devicePathHash>:<mftRecord>" with the root record being 5.
 */
class BitLockerDocumentsProvider : DocumentsProvider() {

    /** Listing documents must not mount a writable filesystem just to advertise capability. */
    private fun canAdvertiseWrites(core: DislockerCore?): Boolean {
        val reader = core?.reader ?: return false
        return core.canWriteWithoutInitializingWriter(
            reader is com.bitlockerdroid.ntfs.NtfsReader ||
                reader is com.bitlockerdroid.ntfs.ExFatReader ||
                reader is com.bitlockerdroid.ntfs.Fat32Reader
        )
    }

    companion object {
        private const val TAG = "BitLockerProvider"
        // A single queue avoids simultaneous bitmap scans on sibling USB partitions.
        private val spaceQueries = java.util.concurrent.Executors.newSingleThreadExecutor()

        const val AUTHORITY = "com.bitlockerdroid.provider"
        const val COLUMN_FLAGS = "flags"

        /** Segment separator for document IDs. */
        private const val SEP = ":"

        @Volatile
        private var activeInstance: BitLockerDocumentsProvider? = null

        /**
         * Validates a single document filename segment before joining it onto a
         * parent directory path. Rejects traversal segments, path separators,
         * control characters/NUL, and root-level NTFS metadata / hidden SVI names.
         */
        internal fun isSafeDocumentSegment(
            name: String,
            hideSvi: Boolean = true,
            isVolumeRoot: Boolean = false
        ): Boolean {
            if (name.isEmpty() || name == "." || name == "..") return false
            for (c in name) {
                if (c == '/' || c == '\\' || c == '\u0000' || c.code < 0x20 || c.code == 0x7F) {
                    return false
                }
            }
            if (isVolumeRoot) {
                if (name.startsWith('$')) return false
                if (hideSvi && name.equals("System Volume Information", ignoreCase = true)) return false
            }
            return true
        }

        /**
         * Waits (bounded) for all in-flight SAF pipe writes to finish.
         * Safe-eject step: call before closing/locking a session so a write
         * pipeline is never cut off mid-transaction.
         */
        fun drainActiveWrites(core: DislockerCore, timeoutMs: Long = 8000) {
            core.pendingWrites.pauseAndDrain(timeoutMs)
        }

        /**
         * Stable per-volume root id. DocumentsUI opens a root Uri
         * (content://authority/root/<rootId>) without calling findDocumentPath,
         * so the Open button can jump straight into a volume. The id must be
         * unique per volume because multiple drives can be unlocked at once.
         */
        fun rootIdFor(devicePath: String, serial: Long): String {
            val b64 = android.util.Base64.encodeToString(
                devicePath.toByteArray(Charsets.UTF_8),
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
            )
            return "$b64$SEP$serial"
        }

        /**
         * Creates an Intent to open the unlocked volume in the system DocumentsUI
         * or preferred file manager.
         */
        fun createOpenVolumeIntent(context: Context, devicePath: String, serial: Long): Intent {
            val rootId = rootIdFor(devicePath, serial)
            val rootUri = DocumentsContract.buildRootUri(AUTHORITY, rootId)
            val pm = context.packageManager

            // Preferred DocumentsUI packages in order
            val knownPackages = listOf("com.google.android.documentsui", "com.android.documentsui")
            for (pkg in knownPackages) {
                val candidateIntent = Intent(Intent.ACTION_VIEW).apply {
                    setPackage(pkg)
                    setDataAndType(rootUri, DocumentsContract.Document.MIME_TYPE_DIR)
                    addCategory(Intent.CATEGORY_DEFAULT)
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_ACTIVITY_NEW_TASK
                    )
                }
                if (candidateIntent.resolveActivity(pm) != null) {
                    return candidateIntent
                }
            }

            // Fallback 1: Implicit intent with MIME_TYPE_DIR
            val implicitDirIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(rootUri, DocumentsContract.Document.MIME_TYPE_DIR)
                addCategory(Intent.CATEGORY_DEFAULT)
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK
                )
            }
            if (implicitDirIntent.resolveActivity(pm) != null) {
                return implicitDirIntent
            }

            // Fallback 2: Implicit intent with root URI
            val implicitRootIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(rootUri, DocumentsContract.Root.MIME_TYPE_ITEM)
                addCategory(Intent.CATEGORY_DEFAULT)
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK
                )
            }
            if (implicitRootIntent.resolveActivity(pm) != null) {
                return implicitRootIntent
            }

            // Fallback 3: Generic implicit view intent
            return Intent(Intent.ACTION_VIEW, rootUri).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK
                )
            }
        }

        /** Encode the device path + volume serial into the docId so the
         *  provider can resolve it even if this process was killed and the
         *  session map is empty. The serial distinguishes volumes that reuse
         *  the same vold node path (e.g. after swapping the USB drive), so the
         *  file manager treats a new drive as a fresh root and reloads. */
        fun docIdFor(devicePath: String, serial: Long, record: Long): String {
            val b64 = android.util.Base64.encodeToString(
                devicePath.toByteArray(Charsets.UTF_8),
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
            )
            return "$b64$SEP$serial$SEP$record"
        }

        private fun devicePathFrom(docId: String): String? {
            val b64 = docId.substringBefore(SEP)
            return try {
                val raw = android.util.Base64.decode(
                    b64, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
                )
                String(raw, Charsets.UTF_8)
            } catch (e: Exception) {
                null
            }
        }

        private fun recordFrom(docId: String): Long {
            // docId = b64path : serial : record
            val parts = docId.split(SEP)
            if (parts.size >= 3) {
                val lastPart = parts[2]
                if (lastPart.contains('/')) {
                    val parentRecord = lastPart.substringBefore('/').toLongOrNull() ?: -1L
                    val subPath = lastPart.substringAfter('/')
                    val dev = devicePathFrom(docId)
                    val core = dev?.let { UnlockManager.get(it) }
                    if (core != null && parentRecord != -1L) {
                        val parentPath = core.resolvePath(parentRecord) ?: "/"
                        val fullPath = if (parentPath == "/") "/$subPath" else "$parentPath/$subPath"
                        val existing = core.getRecordForPath(fullPath)
                        if (existing != null) return existing
                        val entries = try { core.reader.listDirectory(parentRecord) } catch (_: Exception) { emptyList() }
                        val found = entries.find { it.name.equals(subPath, ignoreCase = true) }
                        if (found != null) {
                            core.registerPath(found.ref, fullPath, parentRecord)
                            return found.ref
                        }
                        return -1L
                    }
                }
                return lastPart.toLongOrNull() ?: -1L
            }
            return -1L
        }

        fun notifyRootsChanged(context: android.content.Context) {
            try {
                val resolver = context.contentResolver
                val rootsUri = DocumentsContract.buildRootsUri(AUTHORITY)
                resolver.notifyChange(rootsUri, null)
                for (v in UnlockManager.unlockedVolumes) {
                    val core = UnlockManager.get(v.devicePath)
                    val rootRef = core?.reader?.rootRef ?: 0L
                    val serial = try { core?.reader?.volumeSerial() ?: 0L } catch (_: Exception) { 0L }
                    val rootDocId = docIdFor(v.devicePath, serial, rootRef)
                    resolver.notifyChange(DocumentsContract.buildDocumentUri(AUTHORITY, rootDocId), null)
                    resolver.notifyChange(DocumentsContract.buildChildDocumentsUri(AUTHORITY, rootDocId), null)
                }
                Log.i(TAG, "notifyRootsChanged: notified system that roots and root documents changed")
            } catch (e: Exception) {
                Log.w(TAG, "notifyRootsChanged failed", e)
            }
        }

        internal fun notifyAllDocumentsChanged(context: Context) {
            try {
                // External filesystem changes may affect open subdirectories and tree URIs.
                context.contentResolver.notifyChange(Uri.parse("content://$AUTHORITY"), null, 0)
            } catch (e: Exception) {
                Log.w(TAG, "notifyAllDocumentsChanged failed", e)
            }
        }
    }

    override fun onCreate(): Boolean {
        activeInstance = this
        return true
    }

    override fun shutdown() {
        if (activeInstance === this) activeInstance = null
        super.shutdown()
    }

    private val appContext: android.content.Context
        get() = super.getContext() ?: com.bitlockerdroid.util.ContextProvider.app

    data class PendingSync(val file: java.io.File, val path: String, val record: Long)
    private val pendingWrites = java.util.concurrent.ConcurrentHashMap<Long, PendingSync>()

    private val syncThread = android.os.HandlerThread("SafSyncThread").apply { start() }
    private val syncHandler = android.os.Handler(syncThread.looper)

    private val randomHandler by lazy {
        android.os.Handler(android.os.HandlerThread("SafRandomIO").apply { start() }.looper)
    }

    private val adbScope = ThreadLocal<LegacyAdbScope>()

    private inner class LegacyAdbScope(val grant: AdbCommandAccess.Authorization) {
        fun isCurrent(): Boolean = AdbCommandAccess.current(appContext)?.id == grant.id

        fun volumes(): List<AdbCommandAccess.VolumeTarget> {
            if (!isCurrent()) throw SecurityException("ADB command authorization is no longer active")
            return AdbCommandAccess.volumes(appContext).filter { AdbCommandAccess.isVolumeAllowed(grant, it) }
        }

        fun volume(path: String): AdbCommandAccess.VolumeTarget =
            volumes().singleOrNull { it.path == path }
                ?: throw SecurityException("Volume is outside the ADB device authorization")

        fun require(capability: Capability) {
            if (capability !in grant.capabilities) throw SecurityException("ADB authorization requires ${capability.name}")
        }

        fun document(docId: String): DislockerCore {
            val path = devicePathFrom(docId) ?: throw SecurityException("Invalid document ID")
            volume(path)
            return UnlockManager.get(path) ?: throw FileNotFoundException("Authorized volume is locked")
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method.startsWith("android:")) return safCall { super.call(method, arg, extras) }
        val callerUid = android.os.Binder.getCallingUid()
        if (callerUid == android.os.Process.myUid()) {
            return callAuthorized(method, arg, extras, null)
        }
        if (!AdbCommands.isAdbCaller(callerUid)) throw SecurityException("Unauthorized provider call: $method")
        val capability = when (method) {
            "create_document", "delete_document", "rename_document", "copy_document", "move_document", "search_documents" ->
                Capability.FILE_WRITE
            "unlock_volume" -> Capability.UNLOCK_WITH_CREDENTIAL
            "lock_volume" -> Capability.CLOSE
            "set_mount_read_only", "switch_mode_and_restart", "set_hardware_crypto", "set_hardware_accel",
            "set_hardware_aes", "set_hardware_sha2" -> Capability.CONFIGURE_APP
            "get_volumes_info", "refresh_scan", "run_benchmark", "get_hardware_crypto",
            "get_hardware_accel", "get_hardware_aes", "get_hardware_sha2", "benchmark_key_stretching" -> null
            else -> throw SecurityException("Unauthorized provider call: $method")
        }
        val exclusive = capability != null || method in setOf("refresh_scan", "run_benchmark", "benchmark_key_stretching")
        return AdbCommands.runLegacy(appContext, callerUid, exclusive) { grant ->
            val scope = LegacyAdbScope(grant)
            capability?.let(scope::require)
            adbScope.set(scope)
            try {
                callAuthorized(method, arg, extras, scope)
            } finally {
                adbScope.remove()
            }
        }
    }

    private fun callAuthorized(method: String, arg: String?, extras: Bundle?, scope: LegacyAdbScope?): Bundle? {
        LogFile.write("provider", "call method=$method")
        if (method == "create_document") {
            val parentDocId = arg ?: extras?.getString("parent_doc_id") ?: return null
            val mimeType = extras?.getString("mime_type") ?: "text/plain"
            val displayName = extras?.getString("display_name") ?: "test.txt"
            val newDocId = createDocument(parentDocId, mimeType, displayName)
            val out = Bundle()
            out.putString("document_id", newDocId)
            out.putString("uri", "content://$AUTHORITY/document/$newDocId")
            return out
        }
        if (method == "delete_document") {
            val docId = arg ?: extras?.getString("document_id") ?: return null
            deleteDocument(docId)
            val out = Bundle()
            out.putBoolean("success", true)
            return out
        }
        if (method == "rename_document") {
            val docId = if (arg != null && arg.contains('|')) arg.substringBefore('|') else (arg ?: extras?.getString("document_id") ?: return null)
            val newName = if (arg != null && arg.contains('|')) arg.substringAfter('|') else (extras?.getString("display_name") ?: return null)
            val resId = renameDocument(docId, newName)
            val out = Bundle()
            out.putString("document_id", resId)
            return out
        }
        if (method == "copy_document") {
            val srcId = extras?.getString("source_document_id") ?: (if (arg != null && arg.contains('|')) arg.substringBefore('|') else return null)
            val targetParentId = extras?.getString("target_parent_document_id") ?: (if (arg != null && arg.contains('|')) arg.substringAfter('|') else return null)
            val newDocId = copyDocument(srcId, targetParentId)
            val out = Bundle()
            out.putString("document_id", newDocId)
            return out
        }
        if (method == "unlock_volume") {
            val dev = arg ?: extras?.getString("device_path") ?: return null
            val target = scope?.volume(dev)
            val password = extras?.getString("password")
            val recoveryKey = extras?.getString("recovery_key")
            // Omitting this option must not erase an already saved credential.
            val remember = extras?.takeIf { it.containsKey("remember") }?.getBoolean("remember")
            val offset = extras?.getLong("offset", 0L) ?: 0L
            if (scope != null && offset != 0L) throw IllegalArgumentException("Use the detected partition path with offset zero")
            val out = Bundle()
            val res = if (!recoveryKey.isNullOrBlank()) {
                UnlockManager.unlockWithRecoveryKey(appContext, dev, offset, recoveryKey, remember, target?.guid)
            } else if (!password.isNullOrBlank()) {
                UnlockManager.unlockWithPassword(appContext, dev, offset, password, remember, target?.guid)
            } else {
                kotlin.Result.failure(IllegalArgumentException("Neither password nor recovery_key provided"))
            }
            if (res.isSuccess) {
                out.putBoolean("success", true)
                out.putString("guid", res.getOrNull()?.volumeGuid)
            } else {
                out.putBoolean("success", false)
                out.putString("error", res.exceptionOrNull()?.message ?: "Unlock failed")
            }
            return out
        }
        if (method == "get_volumes_info") {
            val permitted = scope?.volumes()?.map { it.path }?.toSet()
            val out = Bundle()
            val unlockedPaths = ArrayList<String>()
            val unlockedGuids = ArrayList<String>()
            val unlockedLabels = ArrayList<String>()
            for (v in UnlockManager.unlockedVolumes) {
                if (permitted != null && v.devicePath !in permitted) continue
                unlockedPaths.add(v.devicePath)
                unlockedGuids.add(v.guid ?: "")
                unlockedLabels.add(v.label)
            }
            val detectedPaths = ArrayList<String>()
            val detectedGuids = ArrayList<String>()
            for (d in UnlockManager.detectedVolumes) {
                if (permitted != null && d.devicePath !in permitted) continue
                detectedPaths.add(d.devicePath)
                detectedGuids.add(d.guid ?: "")
            }
            out.putStringArrayList("unlocked_paths", unlockedPaths)
            out.putStringArrayList("unlocked_guids", unlockedGuids)
            out.putStringArrayList("unlocked_labels", unlockedLabels)
            out.putStringArrayList("detected_paths", detectedPaths)
            out.putStringArrayList("detected_guids", detectedGuids)
            out.putInt("unlocked_count", unlockedPaths.size)
            out.putInt("detected_count", detectedPaths.size)
            return out
        }
        if (method == "lock_volume") {
            val dev = arg ?: extras?.getString("device_path") ?: return null
            if (scope != null) {
                scope.volume(dev)
                val result = UnlockManager.closeUnlockedVolume(dev)
                return Bundle().apply {
                    putBoolean("success", result.isSuccess)
                    if (result.isSuccess) putString("status", "VOLUME_CLOSED")
                    result.exceptionOrNull()?.let { putString("error", it.message) }
                }
            }
            val result = UnlockManager.lock(dev)
            val out = Bundle()
            out.putBoolean("success", result.isSuccess)
            result.exceptionOrNull()?.let { out.putString("error", it.message) }
            result.getOrNull()?.let { out.putString("status", it.status.name) }
            return out
        }
        if (method == "refresh_scan") {
            if (scope == null) UnlockManager.clearManualLockSuppression()
            com.bitlockerdroid.service.BitLockerDetector.scanAndDetect(appContext, allowAutomaticUnlock = scope == null)
            val out = Bundle()
            out.putBoolean("success", true)
            return out
        }
        if (method == "move_document") {
            val parts = arg?.split('|') ?: emptyList()
            val srcId = extras?.getString("source_document_id") ?: (if (parts.size >= 3) parts[0] else return null)
            val srcParentId = extras?.getString("source_parent_document_id") ?: (if (parts.size >= 3) parts[1] else return null)
            val targetParentId = extras?.getString("target_parent_document_id") ?: (if (parts.size >= 3) parts[2] else return null)
            scope?.document(srcParentId)
            val newDocId = moveDocument(srcId, srcParentId, targetParentId)
            val out = Bundle()
            out.putString("document_id", newDocId)
            return out
        }
        if (method == "search_documents") {
            if (scope == null && UnlockManager.unlockedVolumes.isEmpty()) {
                UnlockManager.restoreRemembered(appContext)
            }
            val permitted = scope?.volumes()?.map { it.path }?.toSet()
            val rootId = extras?.getString("root_id")
                ?: UnlockManager.unlockedVolumes.firstOrNull { permitted == null || it.devicePath in permitted }?.let {
                    val core = UnlockManager.get(it.devicePath)
                    val serial = try { core?.reader?.volumeSerial() ?: 0L } catch (_: Exception) { 0L }
                    rootIdFor(it.devicePath, serial)
                } ?: return null
            val query = arg ?: extras?.getString("query") ?: ""
            val cursor = querySearchDocuments(rootId, query, null)
            val names = ArrayList<String>()
            val paths = ArrayList<String>()
            val docIds = ArrayList<String>()
            val nameIdx = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
            val summaryIdx = cursor.getColumnIndex(Document.COLUMN_SUMMARY)
            val idIdx = cursor.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
            while (cursor.moveToNext()) {
                if (nameIdx >= 0) names.add(cursor.getString(nameIdx))
                if (summaryIdx >= 0) paths.add(cursor.getString(summaryIdx) ?: "")
                if (idIdx >= 0) docIds.add(cursor.getString(idIdx))
            }
            cursor.close()
            val out = Bundle()
            out.putStringArrayList("names", names)
            out.putStringArrayList("paths", paths)
            out.putStringArrayList("doc_ids", docIds)
            out.putInt("count", names.size)
            return out
        }
        if (method == "run_benchmark") {
            val dev = arg ?: extras?.getString("device_path") ?: ""
            val core = if (scope != null) {
                val target = if (dev.isNotEmpty()) scope.volume(dev) else scope.volumes().firstOrNull { it.unlocked }
                target?.let { UnlockManager.get(it.path) }
            } else {
                val existing = UnlockManager.get(dev) ?: UnlockManager.activeSessions.firstOrNull()
                if (existing != null) existing else {
                    UnlockManager.restoreRemembered(appContext)
                    UnlockManager.get(dev) ?: UnlockManager.activeSessions.firstOrNull()
                }
            }
            if (core == null) throw FileNotFoundException("Unlock the authorized volume before benchmarking")

            val testTypeArg = extras?.getString("test_type") ?: extras?.getString("options")
                ?: if (scope == null) "all" else "read_only"
            val selectedTests = when (testTypeArg.lowercase()) {
                "seq_read" -> setOf(com.bitlockerdroid.util.BenchmarkTestType.SEQ_READ)
                "seq_write" -> setOf(com.bitlockerdroid.util.BenchmarkTestType.SEQ_WRITE)
                "rand_read", "rand_4k_read" -> setOf(com.bitlockerdroid.util.BenchmarkTestType.RAND_4K_READ)
                "rand_write", "rand_4k_write" -> setOf(com.bitlockerdroid.util.BenchmarkTestType.RAND_4K_WRITE)
                "all" -> com.bitlockerdroid.util.BenchmarkTestType.ALL
                "read_only" -> com.bitlockerdroid.util.BenchmarkTestType.READ_ONLY
                "write_only" -> com.bitlockerdroid.util.BenchmarkTestType.WRITE_ONLY
                else -> {
                    testTypeArg.split(',').map {
                        requireNotNull(com.bitlockerdroid.util.BenchmarkTestType.fromId(it)) { "Unknown benchmark test" }
                    }.toSet()
                }
            }

            val writes = selectedTests.any { it.isWrite }
            if (scope != null && writes) {
                scope.require(Capability.WRITE_BENCHMARK)
                requireWritable(core, useSecurityException = true)
            }
            val res = kotlinx.coroutines.runBlocking {
                com.bitlockerdroid.util.BenchmarkEngine.runBenchmark(core, selectedTests, appContext) { _, _ ->
                    if (scope != null && (!scope.isCurrent() || UnlockManager.get(core.devicePath) !== core ||
                            (writes && PreferenceHelper.isVolumeReadOnly(appContext, core.volumeGuid, core.devicePath)))) {
                        throw CancellationException("ADB authorization or volume is no longer available")
                    }
                }
            }
            val out = Bundle()
            if (res.sequentialReadMbPerSec != null) {
                out.putDouble("seq_mb_s", res.sequentialReadMbPerSec!!)
                out.putDouble("seq_read_mbps", res.sequentialReadMbPerSec!!)
            }
            if (res.peakReadMbPerSec != null) {
                out.putDouble("peak_read_mbps", res.peakReadMbPerSec!!)
                out.putDouble("peak_read_mb_s", res.peakReadMbPerSec!!)
            }
            if (res.sequentialWriteMbPerSec != null) {
                out.putDouble("seq_write_mb_s", res.sequentialWriteMbPerSec!!)
                out.putDouble("seq_write_mbps", res.sequentialWriteMbPerSec!!)
            }
            if (res.peakWriteMbPerSec != null) {
                out.putDouble("peak_write_mbps", res.peakWriteMbPerSec!!)
                out.putDouble("peak_write_mb_s", res.peakWriteMbPerSec!!)
            }
            if (res.random4kLatencyMs != null) {
                out.putDouble("random_4k_ms", res.random4kLatencyMs!!)
                out.putDouble("random_4k_latency_ms", res.random4kLatencyMs!!)
                out.putDouble("random_4k_iops", res.random4kIops ?: 0.0)
                out.putDouble("random_4k_read_ms", res.random4kLatencyMs!!)
                out.putDouble("random_4k_read_iops", res.random4kIops ?: 0.0)
            }
            if (res.random4kWriteLatencyMs != null) {
                out.putDouble("random_4k_write_ms", res.random4kWriteLatencyMs!!)
                out.putDouble("random_4k_write_latency_ms", res.random4kWriteLatencyMs!!)
                out.putDouble("random_4k_write_iops", res.random4kWriteIops ?: 0.0)
            }
            out.putInt("usb_speed_mbps", res.usbLinkSpeedMbps ?: 0)
            out.putString("usb_speed_desc", res.usbSpeedDesc)
            out.putString("assessment", res.assessment)
            out.putBoolean("success", true)
            return out
        }
        fun booleanArgument(key: String): Boolean {
            if (extras?.containsKey(key) != true) return requireNotNull(arg?.toBooleanStrictOrNull())
            // Android's typed Bundle getter silently returns the default on a type mismatch.
            require(extras.getBoolean(key, true) == extras.getBoolean(key, false))
            return extras.getBoolean(key)
        }
        if (method == "set_mount_read_only") {
            val devPath = extras?.getString("device_path") ?: arg?.takeUnless { it == "true" || it == "false" }
            val guid = extras?.getString("guid")
            val ro = booleanArgument("read_only")
            if (!devPath.isNullOrBlank() || !guid.isNullOrBlank()) {
                if (scope != null) {
                    val target = scope.volumes().singleOrNull {
                        (devPath.isNullOrBlank() || it.path == devPath) &&
                            (guid.isNullOrBlank() || it.guid.equals(guid, ignoreCase = true))
                    } ?: throw SecurityException("Volume is outside the ADB device authorization")
                    UnlockManager.setVolumeReadOnly(appContext, target.path, target.guid, ro).getOrThrow()
                } else {
                    val path = devPath?.takeIf { it.isNotBlank() } ?: (
                        UnlockManager.activeSessions.filter { it.volumeGuid.equals(guid, true) }.map { it.devicePath } +
                            UnlockManager.detectedVolumes.filter { it.guid.equals(guid, true) }.map { it.devicePath }
                        ).single()
                    UnlockManager.setVolumeReadOnly(appContext, path, guid, ro).getOrThrow()
                }
            } else {
                if (scope != null) throw SecurityException("Target volume is required for ADB read-only changes")
                com.bitlockerdroid.service.ProcessSessionTransition.gate.withAdmissionsPaused {
                    check(UnlockManager.activeSessions.isEmpty()) { "Change protection per active volume" }
                    PreferenceHelper.mountReadOnly = ro
                }
            }
            notifyRootsChanged(appContext)
            val out = Bundle()
            out.putBoolean("read_only", ro)
            return out
        }
        if (method == "switch_mode_and_restart") {
            val target = booleanArgument("target_root")
            return try {
                AdbConfiguration.switchMode(appContext, scope?.grant, target, forceRestart = true)
                Bundle().apply { putBoolean("success", true) }
            } catch (e: Exception) {
                Bundle().apply {
                    putBoolean("success", false)
                    putString("error", e.message)
                }
            }
        }
        if (method == "benchmark_key_stretching") {
            val rounds = when {
                arg != null -> arg.toInt()
                extras?.containsKey("rounds") == true -> extras.getInt("rounds", -1)
                else -> AdbConfiguration.STRETCH_ROUNDS
            }
            val result = AdbConfiguration.stretch(rounds)
            return Bundle().apply {
                putLong("us", result.us)
                putDouble("ms", result.ms)
                putInt("rounds", result.rounds)
                putBoolean("hw_enabled", result.hardware)
            }
        }
        val hardware = when (method) {
            "get_hardware_crypto", "get_hardware_accel", "set_hardware_crypto", "set_hardware_accel" ->
                listOf(AdbConfiguration.Key.AES, AdbConfiguration.Key.SHA)
            "get_hardware_aes", "set_hardware_aes" -> listOf(AdbConfiguration.Key.AES)
            "get_hardware_sha2", "set_hardware_sha2" -> listOf(AdbConfiguration.Key.SHA)
            else -> null
        }
        if (hardware != null) {
            val setting = method.startsWith("set_")
            if (setting) {
                val target = booleanArgument("enabled")
                BenchmarkEngine.whileIdle {
                    check(scope == null || scope.isCurrent())
                    hardware.forEach { AdbConfiguration.setHardware(it, target) }
                }
            }
            val enabled = hardware.all { it.enabled() }
            return Bundle().apply {
                putBoolean("enabled", enabled)
                putBoolean("pref", enabled)
                if (!setting) {
                    putBoolean("supported", hardware.all { it.supported() })
                    if (hardware.size == 2) {
                        putBoolean("aes_supported", AdbConfiguration.Key.AES.supported())
                        putBoolean("sha2_supported", AdbConfiguration.Key.SHA.supported())
                        putBoolean("aes_enabled", AdbConfiguration.Key.AES.enabled())
                        putBoolean("sha2_enabled", AdbConfiguration.Key.SHA.enabled())
                    }
                }
            }
        }
        try {
            val res = super.call(method, arg, extras)
            LogFile.write("provider", "call SUCCESS method=$method arg=$arg")
            return res
        } catch (t: Throwable) {
            LogFile.write("provider", "call EXCEPTION method=$method arg=$arg: ${Log.getStackTraceString(t)}")
            throw t
        }
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val columns = resolveRootProjection(projection)
        val result = MatrixCursor(columns)
        val wantsSpace = Root.COLUMN_AVAILABLE_BYTES in columns || Root.COLUMN_CAPACITY_BYTES in columns ||
            Root.COLUMN_SUMMARY in columns
        val rootsUri = DocumentsContract.buildRootsUri(AUTHORITY)
        result.setNotificationUri(appContext.contentResolver, rootsUri)
        // If this process was killed since unlock, restore saved volumes.
        if (UnlockManager.unlockedVolumes.isEmpty()) {
            val n = UnlockManager.restoreRemembered(appContext)
            Log.i(TAG, "queryRoots: restored $n remembered volumes")
        }
        val volumes = UnlockManager.unlockedVolumes
        for (v in volumes) {
            val core = UnlockManager.get(v.devicePath)
            val rootRef = core?.reader?.rootRef ?: 0L
            val serial = try { core?.reader?.volumeSerial() ?: 0L } catch (e: Exception) { 0L }
            val row = result.newRow()
            row.add(Root.COLUMN_ROOT_ID, rootIdFor(v.devicePath, serial))
            row.add(Root.COLUMN_DOCUMENT_ID, docIdFor(v.devicePath, serial, rootRef))
            row.add(Root.COLUMN_QUERY_ARGS, Bundle())
            row.add(Root.COLUMN_TITLE, v.label)
            // DocumentsUI gives an explicit summary precedence over its own space label.
            if (v.size > 0L && v.freeBytes in 0L..v.size) {
                row.add(Root.COLUMN_SUMMARY, appContext.getString(
                    R.string.storage_available, DeviceIdentity.formatSize(v.freeBytes), DeviceIdentity.formatSize(v.size)
                ))
            }
            row.add(Root.COLUMN_MIME_TYPES, "*/*")
            row.add(Root.COLUMN_ICON, com.bitlockerdroid.R.drawable.ic_storage_device)
            if (v.freeBytes >= 0L) {
                row.add(Root.COLUMN_AVAILABLE_BYTES, v.freeBytes)
            }
            if (v.size > 0L) {
                row.add(Root.COLUMN_CAPACITY_BYTES, v.size)
            }
            val isRo = PreferenceHelper.isVolumeReadOnly(appContext, core?.volumeGuid, v.devicePath)
            val canWrite = canAdvertiseWrites(core) && !isRo
            var rootFlags = Root.FLAG_LOCAL_ONLY or Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_SUPPORTS_SEARCH
            if (canWrite) {
                rootFlags = rootFlags or Root.FLAG_SUPPORTS_CREATE
            }
            row.add(Root.COLUMN_FLAGS, rootFlags)
            if (wantsSpace) core?.refreshRootSpace(spaceQueries) {
                appContext.contentResolver.notifyChange(rootsUri, null, 0)
            }
        }
        return result
    }

    override fun getDocumentType(documentId: String): String {
        val core = coreFor(documentId) ?: return Document.MIME_TYPE_DIR
        val rec = try { core.getEntry(recordFrom(documentId)) } catch (e: Exception) { null }
        if (rec?.isDirectory == true) return Document.MIME_TYPE_DIR
        val name = rec?.fileName ?: if (documentId.contains('/')) documentId.substringAfterLast('/') else ""
        val ext = name.substringAfterLast('.', "")
        if (ext.isNotEmpty()) {
            val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase())
            if (mime != null) return mime
        }
        return "application/octet-stream"
    }

    private fun refreshIfVirtuallyMounted(core: DislockerCore) {
        if (com.bitlockerdroid.service.VirtualStorageMountManager.getMount(core.devicePath) != null &&
            core.pendingWrites.state.value.activeCount == 0
        ) {
            core.invalidateLocalCacheOnly()
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        LogFile.write("provider", "queryDocument: docId=$documentId proj=${projection?.joinToString()}")
        try {
            coreFor(documentId)?.let { refreshIfVirtuallyMounted(it) }
            val result = MatrixCursor(resolveDocumentProjection(projection))
            addDocumentRow(result, documentId)
            if (result.count == 0) {
                LogFile.write("provider", "queryDocument: WARNING 0 rows returned for $documentId")
            } else {
                LogFile.write("provider", "queryDocument: SUCCESS for $documentId (1 row)")
            }
            result.setNotificationUri(appContext.contentResolver, DocumentsContract.buildDocumentUri(AUTHORITY, documentId))
            return result
        } catch (t: Throwable) {
            LogFile.write("provider", "queryDocument EXCEPTION docId=$documentId: ${Log.getStackTraceString(t)}")
            throw t
        }
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        LogFile.write("provider", "queryChildDocuments: parent=$parentDocumentId")
        try {
            val result = MatrixCursor(resolveDocumentProjection(projection))
            val core = coreFor(parentDocumentId)
            if (core == null) {
                LogFile.write("provider", "queryChildDocuments: coreFor returned null for $parentDocumentId")
                return result
            }
            refreshIfVirtuallyMounted(core)
            val record = recordFrom(parentDocumentId)
            val parentPath = core.resolvePath(record) ?: "/"
            val entries = core.reader.listDirectory(record)
            LogFile.write("provider", "queryChildDocuments: listDirectory returned ${entries.size} entries for $parentPath")
            val serial = try { core.reader.volumeSerial() } catch (e: Exception) { 0L }
            val hideSvi = try { PreferenceHelper.hideSviFolder } catch (_: Throwable) { true }
            for (e in entries) {
                if (hideSvi && e.name.equals("System Volume Information", ignoreCase = true)) {
                    continue
                }
                val childPath = if (parentPath == "/") "/${e.name}" else "$parentPath/${e.name}"
                core.registerPath(e.ref, childPath, record)
                addDocumentRow(result, docIdFor(core.devicePath, serial, e.ref), e)
            }
            result.setNotificationUri(appContext.contentResolver, DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId))
            return result
        } catch (t: Throwable) {
            LogFile.write("provider", "queryChildDocuments EXCEPTION parent=$parentDocumentId: ${Log.getStackTraceString(t)}")
            throw t
        }
    }

    override fun querySearchDocuments(
        rootId: String,
        projection: Array<out String>?,
        queryArgs: Bundle
    ): Cursor {
        val q = queryArgs.getString(DocumentsContract.QUERY_ARG_DISPLAY_NAME)
            ?: queryArgs.getString("android:query-arg-display-name")
            ?: queryArgs.getString("query")
            ?: queryArgs.getString(Intent.EXTRA_CONTENT_QUERY)
            ?: ""
        LogFile.write("provider", "querySearchDocuments (queryArgs): rootId=$rootId query='$q'")
        return querySearchDocuments(rootId, q, projection)
    }

    override fun querySearchDocuments(
        rootId: String,
        query: String,
        projection: Array<out String>?
    ): Cursor {
        LogFile.write("provider", "querySearchDocuments: rootId=$rootId query='$query'")
        val result = MatrixCursor(resolveDocumentProjection(projection))
        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty()) {
            return result
        }

        val core = coreFor(rootId)
            ?: (if (UnlockManager.activeSessions.size == 1) UnlockManager.activeSessions.first() else null)
            ?: run {
                LogFile.write("provider", "querySearchDocuments: core not found for $rootId")
                return result
            }

        val rootRef = core.reader.rootRef
        val serial = try { core.reader.volumeSerial() } catch (_: Exception) { 0L }
        val hideSvi = try { PreferenceHelper.hideSviFolder } catch (_: Throwable) { true }

        val maxResults = 500
        val maxDirs = 2000
        val timeLimitMs = 4000L
        val startTime = System.currentTimeMillis()

        val queue = ArrayDeque<Pair<Long, String>>() // (dirRecord, dirPath)
        val visited = HashSet<Long>()
        queue.add(Pair(rootRef, "/"))
        visited.add(rootRef)
        var dirsScanned = 0

        try {
            while (queue.isNotEmpty() && result.count < maxResults) {
                if (System.currentTimeMillis() - startTime > timeLimitMs) {
                    LogFile.write("provider", "querySearchDocuments: search reached time limit of ${timeLimitMs}ms")
                    break
                }
                if (dirsScanned++ >= maxDirs) {
                    LogFile.write("provider", "querySearchDocuments: search reached dir limit of $maxDirs")
                    break
                }

                val (parentRecord, parentPath) = queue.removeFirst()
                val entries = try {
                    core.reader.listDirectory(parentRecord)
                } catch (e: Exception) {
                    LogFile.write("provider", "querySearchDocuments: listDirectory failed for $parentPath: ${e.message}")
                    emptyList()
                }

                for (e in entries) {
                    if (hideSvi && e.name.equals("System Volume Information", ignoreCase = true)) {
                        continue
                    }
                    val childPath = if (parentPath == "/") "/${e.name}" else "$parentPath/${e.name}"
                    core.registerPath(e.ref, childPath, parentRecord)

                    if (matchesSearchQuery(e.name, trimmedQuery)) {
                        val docId = docIdFor(core.devicePath, serial, e.ref)
                        val parentDisplay = if (parentPath == "/") "/" else parentPath
                        addDocumentRow(result, docId, e, summary = parentDisplay)
                        if (result.count >= maxResults) break
                    }

                    if (e.isDirectory && visited.add(e.ref)) {
                        queue.add(Pair(e.ref, childPath))
                    }
                }
            }
            LogFile.write("provider", "querySearchDocuments: found ${result.count} matches in $dirsScanned dirs (${System.currentTimeMillis() - startTime}ms)")
            result.setNotificationUri(
                appContext.contentResolver,
                DocumentsContract.buildSearchDocumentsUri(AUTHORITY, rootId, query)
            )
            return result
        } catch (t: Throwable) {
            LogFile.write("provider", "querySearchDocuments EXCEPTION rootId=$rootId query='$query': ${Log.getStackTraceString(t)}")
            throw t
        }
    }

    private fun matchesSearchQuery(fileName: String, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return false

        // Exact or substring match (case-insensitive)
        if (fileName.contains(q, ignoreCase = true)) return true

        // Wildcard pattern match (e.g. *.txt, report*2026, test?.doc)
        if (q.contains('*') || q.contains('?')) {
            try {
                val sb = java.lang.StringBuilder("^")
                for (ch in q) {
                    when (ch) {
                        '*' -> sb.append(".*")
                        '?' -> sb.append(".")
                        '$', '^', '[', ']', '(', ')', '{', '}', '|', '\\', '.', '+', '-' -> {
                            sb.append('\\').append(ch)
                        }
                        else -> sb.append(ch)
                    }
                }
                sb.append("$")
                if (Regex(sb.toString(), RegexOption.IGNORE_CASE).containsMatchIn(fileName)) {
                    return true
                }
            } catch (_: Exception) {}
        }

        // Multi-keyword match (all keywords present)
        val tokens = q.split("\\s+".toRegex()).filter { it.isNotEmpty() }
        if (tokens.size > 1) {
            return tokens.all { fileName.contains(it, ignoreCase = true) }
        }

        return false
    }

    private fun requireWritable(core: DislockerCore, useSecurityException: Boolean = false) {
        if (PreferenceHelper.isVolumeReadOnly(appContext, core.volumeGuid, core.devicePath)) {
            if (useSecurityException) {
                throw SecurityException("Volume is mounted in read-only mode")
            } else {
                throw UnsupportedOperationException("Volume mounted in read-only mode")
            }
        }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        LogFile.write("provider", "isChildDocument: parent=$parentDocumentId child=$documentId")
        try {
            val core = coreFor(parentDocumentId) ?: return false
            val childCore = coreFor(documentId) ?: return false
            if (core !== childCore) {
                LogFile.write("provider", "isChildDocument: false (cross-volume mismatch)")
                return false
            }
            val parentRecord = recordFrom(parentDocumentId)
            val record = recordFrom(documentId)
            if (parentRecord == -1L || record == -1L || record == parentRecord) return false
            if (parentRecord == core.reader.rootRef) {
                LogFile.write("provider", "isChildDocument: true (parent is volume root)")
                return true
            }

            val childPath = core.resolvePath(record)
            val parentPath = core.resolvePath(parentRecord)
            if (childPath != null && parentPath != null) {
                val prefix = if (parentPath == "/") "/" else "$parentPath/"
                if (childPath.startsWith(prefix)) {
                    LogFile.write("provider", "isChildDocument: true by path prefix ($childPath in $parentPath)")
                    return true
                }
            }

            var cur = record
            var depth = 0
            while (cur != core.reader.rootRef && depth < 32) {
                val p = core.parentOf(cur)
                if (p == cur) break
                cur = p
                if (cur == parentRecord) {
                    LogFile.write("provider", "isChildDocument: true by parentOf chain")
                    return true
                }
                depth++
            }
            LogFile.write("provider", "isChildDocument: false for parent=$parentDocumentId child=$documentId")
            return false
        } catch (t: Throwable) {
            LogFile.write("provider", "isChildDocument EXCEPTION: ${Log.getStackTraceString(t)}")
            throw t
        }
    }

    private fun buildUniqueDisplayName(dirEntries: List<com.bitlockerdroid.ntfs.VolumeDirEntry>, name: String, isDir: Boolean): String {
        if (dirEntries.none { it.name.equals(name, ignoreCase = true) }) {
            return name
        }
        val dotIndex = name.lastIndexOf('.')
        val nameBase = if (dotIndex > 0 && !isDir) name.substring(0, dotIndex) else name
        val ext = if (dotIndex > 0 && !isDir) name.substring(dotIndex) else ""
        var counter = 1
        while (dirEntries.any { it.name.equals("$nameBase ($counter)$ext", ignoreCase = true) }) {
            counter++
        }
        return "$nameBase ($counter)$ext"
    }

    override fun createDocument(
        parentDocumentId: String,
        mimeType: String,
        displayName: String
    ): String? {
        Log.i(TAG, "createDocument: parent=$parentDocumentId, mime=$mimeType, name=$displayName")
        val core = coreFor(parentDocumentId) ?: throw SecurityException("Volume is locked")
        return core.pendingWrites.withMutation {
            requireWritable(core)
            createDocumentWithWriter(core, parentDocumentId, mimeType, displayName)
        }
    }

    private fun createDocumentWithWriter(
        core: DislockerCore, parentDocumentId: String, mimeType: String, displayName: String
    ): String? {
        val writer = core.writer ?: throw UnsupportedOperationException("Writing not supported on this volume")
        val parentRecord = recordFrom(parentDocumentId)
        val parentPath = core.resolvePath(parentRecord) ?: "/"
        if (!isSafeDocumentSegment(displayName, PreferenceHelper.hideSviFolder, isVolumeRoot = (parentPath == "/"))) {
            throw IllegalArgumentException("Invalid document name: $displayName")
        }

        val isDir = (mimeType == Document.MIME_TYPE_DIR)
        val existingEntries = try { core.reader.listDirectory(parentRecord) } catch (_: Exception) { emptyList() }
        val actualName = buildUniqueDisplayName(existingEntries, displayName, isDir)

        val createdRef = writer.createFile(parentPath, actualName, isDir)
        if (createdRef < 0) {
            throw IllegalStateException("Failed to create $actualName in $parentPath: error=$createdRef")
        }

        val newPath = if (parentPath == "/") "/$actualName" else "$parentPath/$actualName"
        core.invalidateCache()

        val dirEntries = try { core.reader.listDirectory(parentRecord) } catch (_: Exception) { emptyList() }
        val found = dirEntries.find { it.name.equals(actualName, ignoreCase = true) && it.isDirectory == isDir }
        val newRecord = found?.ref ?: if (createdRef > 0) createdRef else (0x80000000L or (System.nanoTime() and 0x7FFFFFFFL))

        core.registerPath(newRecord, newPath, parentRecord)
        if (found != null && found.ref != newRecord) {
            core.setRecordAlias(newRecord, found.ref)
        }
        core.registerCreatedEntry(
            com.bitlockerdroid.ntfs.VolumeEntry(
                ref = newRecord,
                isDirectory = isDir,
                fileName = actualName,
                fileSize = 0L,
                lastModified = System.currentTimeMillis()
            )
        )
        notifyChange(parentDocumentId)

        val serial = try { core.reader.volumeSerial() } catch (e: Exception) { 0L }
        val newDocId = docIdFor(core.devicePath, serial, newRecord)
        notifyChange(newDocId)
        Log.i(TAG, "createDocument succeeded: newDocId=$newDocId, ref=$newRecord, path=$newPath")
        return newDocId
    }

    override fun deleteDocument(documentId: String) {
        LogFile.write("provider", "deleteDocument: docId=$documentId")
        val core = coreFor(documentId) ?: throw SecurityException("Volume is locked")
        return core.pendingWrites.withPathMutation {
            requireWritable(core)
            deleteDocumentWithWriter(core, documentId)
        }
    }

    private fun deleteDocumentWithWriter(
        core: DislockerCore, documentId: String
    ) {
        val writer = core.writer ?: throw UnsupportedOperationException("Writing not supported on this volume")
        val record = recordFrom(documentId)
        val parentRecord = if (record != -1L) core.parentOf(record) else {
            val parts = documentId.split(SEP)
            if (parts.size >= 3 && parts[2].contains('/')) {
                parts[2].substringBefore('/').toLongOrNull() ?: core.reader.rootRef
            } else core.reader.rootRef
        }
        val path = if (record != -1L) core.resolvePath(record) else {
            val parts = documentId.split(SEP)
            if (parts.size >= 3 && parts[2].contains('/')) {
                val pRec = parts[2].substringBefore('/').toLongOrNull() ?: core.reader.rootRef
                val sub = parts[2].substringAfter('/')
                val pPath = core.resolvePath(pRec) ?: "/"
                if (!isSafeDocumentSegment(sub, PreferenceHelper.hideSviFolder, isVolumeRoot = (pPath == "/"))) {
                    throw SecurityException("Invalid synthetic document path: $sub")
                }
                if (pPath == "/") "/$sub" else "$pPath/$sub"
            } else null
        }

        if (path == null) {
            LogFile.write("provider", "deleteDocument: unresolvable docId=$documentId — refusing silent success")
            throw java.io.FileNotFoundException("Document id is not resolvable: $documentId")
        }

        // Wait for any active write on this path before deleting
        core.pendingWrites.awaitPath(path)
        core.pendingWrites.checkPathsIdle(path)

        if (path == "/" || record == core.reader.rootRef) {
            throw SecurityException("Cannot delete volume root directory")
        }

        val ok = writer.delete(path)
        if (!ok) {
            val fileName = path.substringAfterLast('/')
            val exists = try {
                core.reader.listDirectory(parentRecord).any { it.name.equals(fileName, ignoreCase = true) }
            } catch (_: Exception) { false }
            if (exists) {
                LogFile.write("provider", "Failed to delete $path")
                throw IllegalStateException("Failed to delete $path")
            } else {
                LogFile.write("provider", "deleteDocument: $path did not exist or was already deleted")
            }
        }

        if (record != -1L) {
            core.removePath(record)
        }
        core.invalidateCache()
        notifyChange(documentId)
        val serial = try { core.reader.volumeSerial() } catch (e: Exception) { 0L }
        notifyChange(docIdFor(core.devicePath, serial, parentRecord))
        LogFile.write("provider", "deleteDocument succeeded for $path")
    }

    override fun renameDocument(documentId: String, displayName: String): String? {
        LogFile.write("provider", "renameDocument: docId=$documentId, displayName=$displayName")
        val lowerName = displayName.lowercase()
        if (lowerName.endsWith(".rollback") || lowerName.endsWith(".rollback.bak") ||
            lowerName.endsWith(".force_replace_target") || lowerName.endsWith(".compress_rollback") ||
            lowerName.contains(".rollback.")) {
            LogFile.write("provider", "renameDocument: rejecting internal backup/rollback name: $displayName")
            throw UnsupportedOperationException("Atomic rollback renaming not supported for document")
        }
        val core = coreFor(documentId) ?: throw SecurityException("Volume is locked")
        return core.pendingWrites.withPathMutation {
            requireWritable(core)
            renameDocumentWithWriter(core, documentId, displayName)
        }
    }

    private fun renameDocumentWithWriter(
        core: DislockerCore, documentId: String, displayName: String
    ): String? {
        val writer = core.writer ?: throw UnsupportedOperationException("Writing not supported on this volume")
        val record = recordFrom(documentId)
        val effRecord = core.resolveRecord(record)
        val parentRecord = core.parentOf(record)
        val oldPath = core.resolvePath(record)
            ?: throw IllegalStateException("Cannot resolve path for rename")

        // Wait for any active write on oldPath before renaming
        core.pendingWrites.awaitPath(oldPath)

        val parentPath = oldPath.substringBeforeLast('/', "")
        if (!isSafeDocumentSegment(displayName, PreferenceHelper.hideSviFolder, isVolumeRoot = parentPath.isEmpty())) {
            throw IllegalArgumentException("Invalid document name: $displayName")
        }
        val newPath = if (parentPath.isEmpty()) "/$displayName" else "$parentPath/$displayName"

        if (oldPath.equals(newPath, ignoreCase = false)) {
            LogFile.write("provider", "renameDocument: oldPath == newPath ($newPath), nothing to do")
            return documentId
        }

        core.pendingWrites.checkPathsIdle(oldPath, newPath)
        val oldTargetRecord = core.getRecordForPath(newPath)
        val ok = writer.rename(oldPath, newPath)
        if (!ok) {
            LogFile.write("provider", "Failed to rename $oldPath -> $newPath")
            throw IllegalStateException("Failed to rename $oldPath -> $newPath")
        }

        core.updatePathAfterRename(oldPath, newPath, record, parentRecord)
        if (oldTargetRecord != null && oldTargetRecord != record && oldTargetRecord != effRecord) {
            core.setRecordAlias(oldTargetRecord, effRecord)
            core.updatePathAfterRename(newPath, newPath, oldTargetRecord, parentRecord)
        }
        core.invalidateCache()

        // Re-read directory to immediately prime the cache with new name and new ref
        try {
            val dirEntries = core.reader.listDirectory(parentRecord)
            val found = dirEntries.find { it.name.equals(displayName, ignoreCase = true) }
            if (found != null) {
                if (found.ref != effRecord) {
                    core.setRecordAlias(record, found.ref)
                    core.setRecordAlias(effRecord, found.ref)
                    core.updatePathAfterRename(oldPath, newPath, found.ref, parentRecord)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to re-prime dir entries after rename", e)
        }

        notifyChange(documentId)
        val serial = try { core.reader.volumeSerial() } catch (e: Exception) { 0L }
        notifyChange(docIdFor(core.devicePath, serial, parentRecord))
        LogFile.write("provider", "renameDocument succeeded for $oldPath -> $newPath")
        return documentId
    }

    override fun copyDocument(sourceDocumentId: String, targetParentDocumentId: String): String? {
        Log.i(TAG, "copyDocument: src=$sourceDocumentId, targetParent=$targetParentDocumentId")
        val sourceCore = coreFor(sourceDocumentId) ?: throw SecurityException("Source volume is locked")
        val targetCore = coreFor(targetParentDocumentId) ?: throw SecurityException("Target volume is locked")
        return targetCore.pendingWrites.withMutation {
            requireWritable(targetCore)
            copyDocumentWithWriter(targetCore, sourceCore, sourceDocumentId, targetParentDocumentId)
        }
    }

    private fun copyDocumentWithWriter(
        targetCore: DislockerCore, sourceCore: DislockerCore, sourceDocumentId: String, targetParentDocumentId: String
    ): String? {
        val writer = targetCore.writer ?: throw UnsupportedOperationException("Target volume is read-only")

        val sourceRecord = recordFrom(sourceDocumentId)
        val sourceEntry = sourceCore.getEntry(sourceRecord)
            ?: throw IllegalStateException("Cannot read source entry")
        val sourceName = sourceEntry.fileName ?: "file"
        val isDir = sourceEntry.isDirectory

        val targetParentRecord = recordFrom(targetParentDocumentId)
        val targetParentPath = targetCore.resolvePath(targetParentRecord) ?: "/"

        val existingTargetEntries = try { targetCore.reader.listDirectory(targetParentRecord) } catch (_: Exception) { emptyList() }
        val actualTargetName = buildUniqueDisplayName(existingTargetEntries, sourceName, isDir)

        val createdRef = writer.createFile(targetParentPath, actualTargetName, isDir)
        if (createdRef < 0) {
            throw IllegalStateException("Failed to create copy $actualTargetName in $targetParentPath: error=$createdRef")
        }

        val targetPath = if (targetParentPath == "/") "/$actualTargetName" else "$targetParentPath/$actualTargetName"
        val newRecord = if (createdRef > 0) createdRef else (0x80000000L or (System.nanoTime() and 0x7FFFFFFFL))
        targetCore.registerPath(newRecord, targetPath, targetParentRecord)

        if (!isDir) {
            val size = sourceEntry.fileSize
            val buf = ByteArray(64 * 1024)
            var offset = 0L
            val ticket = targetCore.pendingWrites.begin(targetPath)
            var failure: Throwable? = null
            try {
                while (offset < size) {
                    val len = minOf(buf.size.toLong(), size - offset).toInt()
                    val n = sourceCore.readFile(sourceRecord, offset, buf, 0, len)
                    if (n <= 0) throw java.io.IOException("Could not read the complete source file")
                    DocumentWritePipeline.writeFully(writer, targetPath, offset, buf, n)
                    offset += n
                }
                if (!writer.truncate(targetPath, size)) {
                    throw java.io.IOException("Could not finalize the copied file")
                }
                targetCore.pendingWrites.syncing(ticket)
                if (!writer.sync()) throw java.io.IOException("Could not flush the copied file")
            } catch (e: Throwable) {
                failure = e
                throw e
            } finally {
                targetCore.pendingWrites.finish(ticket, failure)
            }
        }

        targetCore.invalidateCache()
        notifyChange(targetParentDocumentId)

        val serial = try { targetCore.reader.volumeSerial() } catch (e: Exception) { 0L }
        val newDocId = docIdFor(targetCore.devicePath, serial, newRecord)
        notifyChange(newDocId)
        Log.i(TAG, "copyDocument succeeded: $sourceDocumentId -> $newDocId")
        return newDocId
    }

    override fun moveDocument(
        sourceDocumentId: String,
        sourceParentDocumentId: String,
        targetParentDocumentId: String
    ): String? {
        Log.i(TAG, "moveDocument: src=$sourceDocumentId, srcParent=$sourceParentDocumentId, targetParent=$targetParentDocumentId")
        val sourceCore = coreFor(sourceDocumentId) ?: throw SecurityException("Source volume is locked")
        val targetCore = coreFor(targetParentDocumentId) ?: throw SecurityException("Target volume is locked")
        requireWritable(sourceCore)
        requireWritable(targetCore)

        if (sourceCore !== targetCore) {
            return super.moveDocument(sourceDocumentId, sourceParentDocumentId, targetParentDocumentId)
        }

        return targetCore.pendingWrites.withPathMutation {
            requireWritable(targetCore)
            moveDocumentWithWriter(targetCore, sourceCore, sourceDocumentId, sourceParentDocumentId, targetParentDocumentId)
        }
    }

    private fun moveDocumentWithWriter(
        targetCore: DislockerCore, sourceCore: DislockerCore,
        sourceDocumentId: String, sourceParentDocumentId: String, targetParentDocumentId: String
    ): String? {
        val writer = targetCore.writer ?: throw UnsupportedOperationException("Volume is read-only")
        val sourceRecord = recordFrom(sourceDocumentId)
        val sourcePath = sourceCore.resolvePath(sourceRecord)
            ?: throw IllegalStateException("Cannot resolve source path for move")

        val targetParentRecord = recordFrom(targetParentDocumentId)
        val targetParentPath = targetCore.resolvePath(targetParentRecord)
            ?: throw IllegalStateException("Cannot resolve target parent path for move")

        val displayName = sourcePath.substringAfterLast('/')
        val existingTargetEntries = try { targetCore.reader.listDirectory(targetParentRecord) } catch (_: Exception) { emptyList() }
        val sourceEntry = sourceCore.getEntry(sourceRecord)
        val isDir = sourceEntry?.isDirectory ?: false
        val actualTargetName = buildUniqueDisplayName(existingTargetEntries, displayName, isDir)
        val targetPath = if (targetParentPath == "/") "/$actualTargetName" else "$targetParentPath/$actualTargetName"

        targetCore.pendingWrites.checkPathsIdle(sourcePath, targetPath)
        val ok = writer.rename(sourcePath, targetPath)
        if (!ok) {
            throw IllegalStateException("Failed to move $sourcePath -> $targetPath")
        }

        targetCore.updatePathAfterRename(sourcePath, targetPath, sourceRecord, targetParentRecord)
        sourceCore.invalidateCache()
        notifyChange(sourceDocumentId)
        notifyChange(sourceParentDocumentId)
        notifyChange(targetParentDocumentId)

        Log.i(TAG, "moveDocument succeeded: $sourcePath -> $targetPath")
        return sourceDocumentId
    }

    override fun removeDocument(documentId: String, parentDocumentId: String?) {
        Log.i(TAG, "removeDocument: docId=$documentId, parent=$parentDocumentId")
        deleteDocument(documentId)
    }

    override fun findDocumentPath(
        parentDocumentId: String?,
        childDocumentId: String
    ): DocumentsContract.Path? {
        Log.i(TAG, "findDocumentPath: parent=$parentDocumentId, child=$childDocumentId")
        val core = coreFor(childDocumentId) ?: return null
        val serial = try { core.reader.volumeSerial() } catch (e: Exception) { 0L }

        val pathList = mutableListOf<String>()
        var cur = recordFrom(childDocumentId)
        val rootRef = core.reader.rootRef
        val stopRecord = if (parentDocumentId != null) recordFrom(parentDocumentId) else rootRef

        var depth = 0
        while (depth < 64) {
            pathList.add(0, docIdFor(core.devicePath, serial, cur))
            if (cur == stopRecord || cur == rootRef) break
            val p = core.parentOf(cur)
            if (p == cur) break
            cur = p
            depth++
        }

        val rootId = rootIdFor(core.devicePath, serial)
        return DocumentsContract.Path(rootId, pathList)
    }

    private fun resolveWritePath(
        core: DislockerCore, record: Long, documentId: String, writer: com.bitlockerdroid.ntfs.VolumeWriter
    ): String {
        return (if (record != -1L) core.resolvePath(record) else null)
            ?: run {
                val parts = documentId.split(SEP)
                if (parts.size >= 3 && parts[2].contains('/')) {
                    val pRec = parts[2].substringBefore('/').toLongOrNull() ?: core.reader.rootRef
                    val sub = parts[2].substringAfter('/')
                    val pPath = core.resolvePath(pRec) ?: "/"
                    if (!isSafeDocumentSegment(sub, PreferenceHelper.hideSviFolder, isVolumeRoot = (pPath == "/"))) {
                        throw SecurityException("Invalid synthetic document path: $sub")
                    }
                    val full = if (pPath == "/") "/$sub" else "$pPath/$sub"
                    val entries = try { core.reader.listDirectory(pRec) } catch (_: Exception) { emptyList() }
                    val existing = entries.find { it.name.equals(sub, ignoreCase = true) }
                    if (existing != null) {
                        core.registerPath(existing.ref, full, pRec)
                        full
                    } else {
                        val createdRef = writer.createFile(pPath, sub, false)
                        if (createdRef >= 0) {
                            val newRec = if (createdRef > 0) createdRef else (0x80000000L or (System.nanoTime() and 0x7FFFFFFFL))
                            core.registerPath(newRec, full, pRec)
                            full
                        } else null
                    }
                } else null
            }
            ?: throw SecurityException("Cannot resolve path for document write (record=$record)")
    }

    private fun refreshWrittenDocument(
        core: DislockerCore, record: Long, effRecord: Long, documentId: String, path: String,
        writtenSize: Long?
    ) {
        core.invalidateCache()
        core.removeCreatedEntry(record)
        core.removeCreatedEntry(effRecord)
        val parentRecord = core.parentOf(record)
        val fileName = path.substringAfterLast('/')
        val found = core.reader.listDirectory(parentRecord).find {
            it.name.equals(fileName, ignoreCase = true) && !it.isDirectory
        }
        if (found != null) {
            val finalSize = writtenSize ?: found.size
            if (found.ref != record) core.setRecordAlias(record, found.ref)
            core.registerPath(found.ref, path, parentRecord)
            core.registerPath(record, path, parentRecord)
            for (ref in setOf(record, found.ref)) {
                core.registerCreatedEntry(com.bitlockerdroid.ntfs.VolumeEntry(
                    ref, false, fileName, finalSize, found.lastModified
                ))
            }
        }
        notifyChange(documentId)
        notifyChange(docIdFor(core.devicePath, core.reader.volumeSerial(), parentRecord))
    }

    private fun openRandomDocument(
        core: DislockerCore, record: Long, documentId: String, truncate: Boolean
    ): ParcelFileDescriptor {
        val sm = appContext.getSystemService(android.os.storage.StorageManager::class.java)
            ?: throw FileNotFoundException("Storage manager unavailable")
        val writer = core.writer ?: throw SecurityException("Volume is read-only")
        val path = resolveWritePath(core, record, documentId, writer)
        val ticket = core.pendingWrites.begin(path)
        var session: RandomDocumentSession? = null
        val released = java.util.concurrent.atomic.AtomicBoolean()
        fun release() {
            if (!released.compareAndSet(false, true)) return
            var failure: Throwable? = null
            try {
                core.pendingWrites.syncing(ticket)
                session?.close()
            } catch (e: Exception) {
                failure = e
                core.invalidateLocalCacheOnly()
                LogFile.write("provider", "Random write close failed: ${e.message}")
            } finally {
                core.pendingWrites.finish(ticket, failure)
            }
        }
        try {
            val parent = core.parentOf(record)
            val entry = core.reader.listDirectory(parent).firstOrNull {
                !it.isDirectory && it.name.equals(path.substringAfterLast('/'), ignoreCase = true)
            } ?: throw FileNotFoundException("Missing document")
            if (entry.ref != record) core.setRecordAlias(record, entry.ref)
            val file = RandomDocumentSession(writer, path, if (truncate) 0 else entry.size,
                readAt = { offset, data, count -> core.readFile(record, offset, data, 0, count) },
                afterSync = {
                    refreshWrittenDocument(core, record, entry.ref, documentId, path, null)
                })
            session = file
            val callback = object : android.os.ProxyFileDescriptorCallback() {
                private fun <T> io(op: String, block: () -> T): T = try {
                    block()
                } catch (e: Exception) {
                    LogFile.write("provider", "Random document $op failed: ${e.message}")
                    throw android.system.ErrnoException(op, android.system.OsConstants.EIO, e)
                }

                override fun onGetSize() = file.size
                override fun onRead(offset: Long, size: Int, data: ByteArray) =
                    io("read") { file.read(offset, size, data) }
                override fun onWrite(offset: Long, size: Int, data: ByteArray) =
                    io("write") { file.write(offset, size, data) }
                override fun onFsync() = io("fsync") { file.sync() }
                override fun onRelease() = release()
            }
            // Acquire a usable descriptor before discarding the previous contents.
            val fd = sm.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_WRITE, callback, randomHandler)
            try {
                if (truncate) file.truncateOnOpen()
                return fd
            } catch (t: Throwable) {
                fd.close()
                throw t
            }
        } catch (t: Throwable) {
            release()
            throw t
        }
    }

    private fun openWritePipe(
        core: DislockerCore, record: Long, effRecord: Long, documentId: String, mode: String
    ): ParcelFileDescriptor {
        val writer = core.writer ?: throw SecurityException("Volume is read-only")
        val path = resolveWritePath(core, record, documentId, writer)

        // Wait for any previous write on this path
        val ticket = core.pendingWrites.begin(path)

        val append = mode.contains("a")

        val pipe = try {
            ParcelFileDescriptor.createReliablePipe()
        } catch (e: Throwable) {
            core.pendingWrites.finish(ticket)
            throw e
        }
        val readFd = pipe[0]
        val writeFd = pipe[1]

        try {
            // Maximize kernel pipe capacity to 1MB to prevent client IPC stalling
            android.system.Os.fcntlInt(readFd.fileDescriptor, 1031 /* F_SETPIPE_SZ */, 1024 * 1024)
        } catch (_: Throwable) {}

        val useDoubleBuffer = PreferenceHelper.isUseSafDoubleBuffer(appContext)

        val writerThread = Thread {
            var failure: Throwable? = null
            var totalWritten = 0L
            val truncate = mode == "w" || mode.contains("t")
            val input = ParcelFileDescriptor.AutoCloseInputStream(readFd)
            try {
                val startOffset = if (append) (core.getEntry(record)?.fileSize ?: 0L) else 0L
                totalWritten = DocumentWritePipeline.copy(
                    input, writer, path, startOffset, truncate, useDoubleBuffer,
                    usbNtfsCapacity = if (core.usbSession != null && writer is com.bitlockerdroid.ntfs.NtfsWriter) {
                        { UsbNtfsWriteBatch.capacity(appContext) }
                    } else null,
                    abortInput = { error -> readFd.closeWithError(error.message ?: "File write failed") },
                    beforeSync = { core.pendingWrites.syncing(ticket) }
                )
            } catch (e: Throwable) {
                failure = e
                try { readFd.closeWithError(e.message ?: "File write failed") } catch (_: Exception) {}
                LogFile.write("provider", "File write failed for $path: ${e.message}")
            } finally {
                try { input.close() } catch (e: Exception) {
                    if (failure == null) failure = e
                }
                try {
                    refreshWrittenDocument(core, record, effRecord, documentId, path,
                        totalWritten.takeIf { failure == null && truncate })
                } catch (e: Exception) {
                    LogFile.write("provider", "Could not refresh file metadata after write: ${e.message}")
                } finally {
                    core.pendingWrites.finish(ticket, failure)
                }
            }
        }.apply { isDaemon = true; name = "saf-writer-$record" }

        try {
            writerThread.start()
        } catch (e: Throwable) {
            try { readFd.closeWithError("Could not start file write") } catch (_: Exception) {}
            writeFd.close()
            core.pendingWrites.finish(ticket, e)
            throw e
        }
        return writeFd
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        LogFile.write("provider", "openDocument docId=$documentId mode=$mode")
        try {
            val core = coreFor(documentId) ?: throw SecurityException("Volume is locked")
            val record = recordFrom(documentId)
            val effRecord = core.resolveRecord(record)

            if (mode == "rw" || mode == "rwt") {
                return core.pendingWrites.withMutation {
                    requireWritable(core, useSecurityException = true)
                    openRandomDocument(core, record, documentId, truncate = mode == "rwt")
                }
            }
            if (mode.contains("w")) {
                return core.pendingWrites.withMutation {
                    requireWritable(core, useSecurityException = true)
                    openWritePipe(core, record, effRecord, documentId, mode)
                }
            }
            // Mode is READ
            val readPath = if (record != -1L) core.resolvePath(record) else null
            if (readPath != null) core.pendingWrites.awaitPath(readPath)
            val entry = core.getEntry(record) ?: throw FileNotFoundException("Document not found: $documentId")
            var size = entry.fileSize
            if (size == 0L) {
                val p = core.resolvePath(record)
                if (p != null && p != "/") {
                    val pr = core.parentOf(record)
                    val fn = p.substringAfterLast('/')
                    val de = try { core.reader.listDirectory(pr) } catch (_: Exception) { emptyList() }
                    val f = de.find { it.name.equals(fn, ignoreCase = true) && !it.isDirectory }
                    if (f != null && f.size > 0L) {
                        size = f.size
                        core.setRecordAlias(record, f.ref)
                    }
                }
            }
            LogFile.write("provider", "openDocument read: record=$record eff=$effRecord size=$size")

            // 1. Try StorageManager.openProxyFileDescriptor for true random-access (seekable) zero-copy streaming
            val fileSize = size
            val useDoubleBuffer = PreferenceHelper.isUseSafDoubleBuffer(appContext)
            try {
                val sm = appContext.getSystemService(android.os.storage.StorageManager::class.java)
                if (sm != null) {
                    val pfdMode = ParcelFileDescriptor.parseMode(mode)
                    val pfd = sm.openProxyFileDescriptor(pfdMode, object : android.os.ProxyFileDescriptorCallback() {
                        override fun onGetSize(): Long = fileSize

                        // Read-ahead cache to pipeline sequential reads and eliminate high-frequency I/O round-trips
                        private var cacheOffset: Long = -1L
                        private var cacheLength: Int = 0
                        private val cacheBuffer = ByteArray(if (useDoubleBuffer) 2048 * 1024 else 1024 * 1024)

                        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                            if (offset >= fileSize || size <= 0) return 0
                            val maxToRead = minOf(size.toLong(), fileSize - offset).toInt()

                            // 1. Cache hit: request is completely within the prefetch window
                            if (cacheOffset >= 0L && offset >= cacheOffset && (offset + maxToRead) <= (cacheOffset + cacheLength)) {
                                val cachePos = (offset - cacheOffset).toInt()
                                System.arraycopy(cacheBuffer, cachePos, data, 0, maxToRead)
                                return maxToRead
                            }

                            // 2. Sequential prefetch trigger: for requests smaller than cacheBuffer, prefetch ahead
                            if (maxToRead < cacheBuffer.size && (fileSize - offset) > maxToRead) {
                                val toPrefetch = minOf(cacheBuffer.size.toLong(), fileSize - offset).toInt()
                                val prefetchRead = core.readFile(record, offset, cacheBuffer, 0, toPrefetch)
                                if (prefetchRead > 0) {
                                    cacheOffset = offset
                                    cacheLength = prefetchRead
                                    val copyLen = minOf(maxToRead, prefetchRead)
                                    System.arraycopy(cacheBuffer, 0, data, 0, copyLen)
                                    return copyLen
                                }
                            }

                            // 3. Fallback direct read for random seeks or large buffers
                            val n = core.readFile(record, offset, data, 0, maxToRead)
                            if (n < 0) {
                                throw android.system.ErrnoException("onRead", android.system.OsConstants.EIO)
                            }
                            return n
                        }

                        override fun onRelease() {
                            cacheOffset = -1L
                            cacheLength = 0
                        }
                    }, syncHandler)
                    LogFile.write("provider", "openDocument using StorageManager ProxyFileDescriptor (seekable zero-copy, size=$fileSize, prefBuf=${if (useDoubleBuffer) 2048 else 1024}KB)")
                    return pfd
                }
            } catch (proxyEx: Throwable) {
                LogFile.write("provider", "openProxyFileDescriptor fallback to temp/pipe: ${proxyEx.message}")
            }

            // Fallback for environments where proxy FUSE descriptor is unavailable:
            // For files <= 20MB, create a seekable temp file
            if (size <= 20 * 1024 * 1024L) {
                val readTemp = java.io.File.createTempFile("saf_read_", ".tmp", appContext.cacheDir)
                if (size > 0L) {
                    readTemp.outputStream().use { out ->
                        val buf = ByteArray(128 * 1024)
                        var offset = 0L
                        while (offset < size) {
                            val len = minOf(buf.size.toLong(), size - offset).toInt()
                            val n = core.readFile(record, offset, buf, 0, len)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            offset += n
                        }
                    }
                }
                return ParcelFileDescriptor.open(readTemp, ParcelFileDescriptor.MODE_READ_ONLY, syncHandler) {
                    readTemp.delete()
                }
            }

            // Large files (>20MB) fallback: stream through reliable pipe
            val pipe = ParcelFileDescriptor.createReliablePipe()
            val readFd = pipe[0]
            val writeFd = pipe[1]
            try {
                android.system.Os.fcntlInt(writeFd.fileDescriptor, 1031 /* F_SETPIPE_SZ */, 1024 * 1024)
            } catch (_: Throwable) {}

            Thread {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { out ->
                        val buf = ByteArray(if (useDoubleBuffer) 512 * 1024 else 128 * 1024)
                        var offset = 0L
                        while (offset < size) {
                            val len = minOf(buf.size.toLong(), size - offset).toInt()
                            val n = core.readFile(record, offset, buf, 0, len)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            offset += n
                        }
                    }
                } catch (e: Exception) {
                    LogFile.write("provider", "pipe read failed: ${e.message}")
                    try { writeFd.closeWithError("read failed") } catch (_: Exception) {}
                }
            }.apply { isDaemon = true }.start()

            return readFd
        } catch (t: Throwable) {
            LogFile.write("provider", "openDocument EXCEPTION docId=$documentId mode=$mode: ${Log.getStackTraceString(t)}")
            throw t
        }
    }

    override fun openDocumentThumbnail(
        documentId: String,
        sizeHint: Point,
        signal: CancellationSignal?
    ): AssetFileDescriptor {
        LogFile.write("provider", "openDocumentThumbnail: docId=$documentId hint=${sizeHint.x}x${sizeHint.y}")
        val core = coreFor(documentId) ?: throw FileNotFoundException("Volume is locked")
        val record = recordFrom(documentId)
        val entry = core.getEntry(record) ?: throw FileNotFoundException("Document not found: $documentId")
        val size = entry.fileSize
        if (size <= 0L) throw FileNotFoundException("Empty file")

        val thumbTemp = File.createTempFile("thumb_", ".jpg", appContext.cacheDir)
        try {
            val stream1 = CoreFileInputStream(core, record, size)
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(BufferedInputStream(stream1), null, options)
            if (options.outWidth <= 0 || options.outHeight <= 0) {
                throw FileNotFoundException("Could not decode image bounds")
            }

            val targetW = sizeHint.x.coerceAtLeast(64)
            val targetH = sizeHint.y.coerceAtLeast(64)
            var inSample = 1
            var halfW = options.outWidth / 2
            var halfH = options.outHeight / 2
            while (halfW / inSample >= targetW && halfH / inSample >= targetH) {
                inSample *= 2
            }

            val stream2 = CoreFileInputStream(core, record, size)
            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = inSample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bitmap = BitmapFactory.decodeStream(BufferedInputStream(stream2), null, decodeOptions)
                ?: throw FileNotFoundException("Failed to decode thumbnail bitmap")

            thumbTemp.outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
            }
            bitmap.recycle()

            val pfd = ParcelFileDescriptor.open(thumbTemp, ParcelFileDescriptor.MODE_READ_ONLY, syncHandler) {
                thumbTemp.delete()
            }
            return AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
        } catch (e: Exception) {
            thumbTemp.delete()
            LogFile.write("provider", "openDocumentThumbnail failed: ${e.message}")
            throw FileNotFoundException("Thumbnail decode failed: ${e.message}")
        }
    }

    // ---------------- helpers ----------------

    private fun coreFor(docId: String): DislockerCore? {
        adbScope.get()?.let { return it.document(docId) }
        val path = devicePathFrom(docId)
        if (path != null) {
            val direct = UnlockManager.get(path)
            if (direct != null) return direct
        }

        // Serial-based fallback: if device node path changed (e.g. USB re-plug),
        // match by volume serial extracted from docId (b64path:serial:record).
        val parts = docId.split(SEP)
        val serial = if (parts.size >= 2) parts[1].toLongOrNull() ?: 0L else 0L
        if (serial != 0L) {
            val matchingSession = UnlockManager.activeSessions.find {
                (try { it.reader.volumeSerial() } catch (_: Exception) { 0L }) == serial
            }
            if (matchingSession != null) {
                return matchingSession
            }
        }

        // No "single active session" fallback: handing an arbitrary docId to the
        // only unlocked core silently routes reads/writes to the WRONG volume
        // when another (locked) volume is plugged in.

        if (path != null) {
            Log.i(TAG, "coreFor: no core for $path, trying auto re-unlock")
            val core = UnlockManager.ensureUnlocked(appContext, path, 0)
            if (core != null) return core
        }

        // Also try restoreRemembered across all detected devices
        val restored = UnlockManager.restoreRemembered(appContext)
        if (restored > 0) {
            if (path != null) {
                val core = UnlockManager.get(path)
                if (core != null) return core
            }
            if (serial != 0L) {
                val matchingSession = UnlockManager.activeSessions.find {
                    (try { it.reader.volumeSerial() } catch (_: Exception) { 0L }) == serial
                }
                if (matchingSession != null) return matchingSession
            }
        }

        Log.i(TAG, "coreFor: no core found for $docId, unlocked=${UnlockManager.unlockedVolumes.map { it.devicePath }}")
        return null
    }

    private fun addDocumentRow(result: MatrixCursor, documentId: String) {
        val core = coreFor(documentId) ?: run {
            LogFile.write("provider", "addDocumentRow: coreFor returned null for $documentId")
            return
        }
        val record = recordFrom(documentId)
        val effRecord = core.resolveRecord(record)
        val pending = pendingWrites[record] ?: pendingWrites[effRecord]
        val rec = if (pending != null && pending.file.exists() && pending.file.length() > 0) {
            com.bitlockerdroid.ntfs.VolumeEntry(
                ref = record,
                isDirectory = false,
                fileName = pending.path.substringAfterLast('/'),
                fileSize = pending.file.length()
            )
        } else {
            try { core.getEntry(record) } catch (e: Exception) { null }
                ?: try { core.getEntry(effRecord) } catch (e: Exception) { null }
        } ?: run {
            if (record == core.reader.rootRef || effRecord == core.reader.rootRef) {
                com.bitlockerdroid.ntfs.VolumeEntry(record, isDirectory = true, fileName = core.volumeLabel, fileSize = 0L)
            } else {
                LogFile.write("provider", "addDocumentRow: Entry not found for $documentId (record=$record, eff=$effRecord)")
                null
            }
        } ?: return

        val isDir = rec.isDirectory
        val isRoot = (record == core.reader.rootRef)
        val name = if (isRoot) core.volumeLabel else (rec.fileName ?: "BitLocker")
        val mimeType1 = if (isDir) {
            Document.MIME_TYPE_DIR
        } else {
            val ext = name.substringAfterLast('.', "")
            if (ext.isNotEmpty()) {
                android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase())
                    ?: "application/octet-stream"
            } else "application/octet-stream"
        }

        var flags = 0
        val docDevPath = core.devicePath
        val isRo = PreferenceHelper.isVolumeReadOnly(appContext, core.volumeGuid, docDevPath)
        val canWrite = canAdvertiseWrites(core) && !isRo
        if (isDir) {
            flags = flags or Document.FLAG_DIR_PREFERS_LAST_MODIFIED
            if (canWrite) {
                flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
                if (!isRoot) {
                    flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME or
                            Document.FLAG_SUPPORTS_MOVE or Document.FLAG_SUPPORTS_COPY or Document.FLAG_SUPPORTS_REMOVE
                }
            }
        } else {
            if (canWrite) {
                flags = flags or Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME or
                        Document.FLAG_SUPPORTS_MOVE or Document.FLAG_SUPPORTS_COPY or Document.FLAG_SUPPORTS_REMOVE
            }
            if (isThumbnailSupported(mimeType1, name)) {
                flags = flags or Document.FLAG_SUPPORTS_THUMBNAIL
            }
        }

        val row = result.newRow()
        row.add(Document.COLUMN_DOCUMENT_ID, documentId)
        row.add(Document.COLUMN_DISPLAY_NAME, name)
        row.add("display_name", name)
        row.add(Document.COLUMN_MIME_TYPE, mimeType1)
        row.add(Document.COLUMN_SIZE, rec.fileSize)
        val lastModified = if (rec.lastModified > 0L) rec.lastModified else null
        row.add(Document.COLUMN_LAST_MODIFIED, lastModified)
        row.add(Document.COLUMN_FLAGS, flags)
    }

    private fun addDocumentRow(
        result: MatrixCursor,
        documentId: String,
        entry: VolumeDirEntry,
        summary: String? = null
    ) {
        val core = coreFor(documentId)
        val record = recordFrom(documentId)
        val isRoot = (record == core?.reader?.rootRef)
        val rowDevPath = core?.devicePath
        val rowRo = PreferenceHelper.isVolumeReadOnly(appContext, core?.volumeGuid, rowDevPath)
        val canWrite = canAdvertiseWrites(core) && !rowRo

        val mimeType2 = if (entry.isDirectory) {
            Document.MIME_TYPE_DIR
        } else {
            val ext = entry.name.substringAfterLast('.', "")
            if (ext.isNotEmpty()) {
                android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase())
                    ?: "application/octet-stream"
            } else "application/octet-stream"
        }

        var flags = 0
        if (entry.isDirectory) {
            flags = flags or Document.FLAG_DIR_PREFERS_LAST_MODIFIED
            if (canWrite) {
                flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
                if (!isRoot) {
                    flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME or
                            Document.FLAG_SUPPORTS_MOVE or Document.FLAG_SUPPORTS_COPY or Document.FLAG_SUPPORTS_REMOVE
                }
            }
        } else {
            if (canWrite) {
                flags = flags or Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME or
                        Document.FLAG_SUPPORTS_MOVE or Document.FLAG_SUPPORTS_COPY or Document.FLAG_SUPPORTS_REMOVE
            }
            if (isThumbnailSupported(mimeType2, entry.name)) {
                flags = flags or Document.FLAG_SUPPORTS_THUMBNAIL
            }
        }

        val row = result.newRow()
        row.add(Document.COLUMN_DOCUMENT_ID, documentId)
        row.add(Document.COLUMN_DISPLAY_NAME, entry.name)
        row.add("display_name", entry.name)
        row.add(Document.COLUMN_MIME_TYPE, mimeType2)
        row.add(Document.COLUMN_SIZE, entry.size)
        val lastModified = if (entry.lastModified > 0L) entry.lastModified else null
        row.add(Document.COLUMN_LAST_MODIFIED, lastModified)
        row.add(Document.COLUMN_FLAGS, flags)
        if (summary != null) {
            row.add(Document.COLUMN_SUMMARY, summary)
        }
    }

    private fun notifyChange(documentId: String) {
        try {
            val resolver = appContext.contentResolver
            val docUri = DocumentsContract.buildDocumentUri(AUTHORITY, documentId)
            resolver.notifyChange(docUri, null)
            val childUri = DocumentsContract.buildChildDocumentsUri(AUTHORITY, documentId)
            resolver.notifyChange(childUri, null)
        } catch (e: Exception) {
            Log.w(TAG, "notifyChange failed for $documentId", e)
        }
    }

    private fun resolveRootProjection(projection: Array<out String>?): Array<String> {
        if (projection == null) return arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_QUERY_ARGS,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_MIME_TYPES,
            Root.COLUMN_AVAILABLE_BYTES,
            Root.COLUMN_CAPACITY_BYTES,
            Root.COLUMN_ICON,
            Root.COLUMN_FLAGS
        )
        return projection.toList().toTypedArray()
    }

    private fun isThumbnailSupported(mimeType: String, fileName: String): Boolean {
        if (mimeType.startsWith("image/")) return true
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif")
    }

    private fun resolveDocumentProjection(projection: Array<out String>?): Array<String> {
        if (projection == null) return arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SUMMARY
        )
        return projection.toList().toTypedArray()
    }
}

private class CoreFileInputStream(
    private val core: DislockerCore,
    private val record: Long,
    private val totalSize: Long
) : InputStream() {
    private var pos = 0L

    override fun read(): Int {
        val b = ByteArray(1)
        val n = read(b, 0, 1)
        return if (n > 0) b[0].toInt() and 0xFF else -1
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (pos >= totalSize) return -1
        val toRead = minOf(len.toLong(), totalSize - pos).toInt()
        if (toRead <= 0) return -1
        val n = core.readFile(record, pos, b, off, toRead)
        if (n <= 0) return -1
        pos += n
        return n
    }

    override fun skip(n: Long): Long {
        if (n <= 0) return 0L
        val toSkip = minOf(n, totalSize - pos).coerceAtLeast(0L)
        pos += toSkip
        return toSkip
    }

    override fun available(): Int = (totalSize - pos).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}
