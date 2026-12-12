package com.example.javbrowser

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

data class VideoDownloadRecord(
    val id: String,
    val title: String,
    val sourceUrl: String,
    val status: String,
    val progress: Int,
    val speedBytesPerSecond: Long,
    val message: String,
    val fileName: String?,
    val fileUri: String?,
    val fileSizeBytes: Long,
    val javCode: String?,
    val mimeType: String?,
    val storageLocation: String,
    val createdAt: Long,
    val completedAt: Long?,
    val referer: String,
    val cookieSourceUrl: String,
    val subtitleSources: String = "[]",
    val subtitleError: String? = null,
    val packagingRevision: Int = 0
)

object DownloadRepository {
    const val ACTION_DOWNLOADS_CHANGED = "com.example.javbrowser.DOWNLOADS_CHANGED"
    const val STATUS_PENDING = "pending"
    const val STATUS_DOWNLOADING = "downloading"
    const val STATUS_COMPLETED = "completed"
    const val STATUS_FAILED = "failed"
    const val STATUS_CANCELED = "canceled"
    const val STATUS_MISSING = "missing"

    private const val PREFS_NAME = "video_downloads"
    private const val KEY_RECORDS = "records"
    private const val KEY_STORAGE_TREE_URI = "storage_tree_uri"
    private const val KEY_STORAGE_NAME = "storage_name"

    @Synchronized
    fun create(
        context: Context,
        title: String,
        sourceUrl: String,
        referer: String = "",
        cookieSourceUrl: String = ""
    ): VideoDownloadRecord {
        val record = VideoDownloadRecord(
            id = UUID.randomUUID().toString(),
            title = title.ifBlank { "video" },
            sourceUrl = sourceUrl,
            status = STATUS_PENDING,
            progress = 0,
            speedBytesPerSecond = 0L,
            message = "等待下載",
            fileName = null,
            fileUri = null,
            fileSizeBytes = 0L,
            javCode = LocalVideoRepository.extractJavCode(title),
            mimeType = null,
            storageLocation = storageDisplayName(context),
            createdAt = System.currentTimeMillis(),
            completedAt = null,
            referer = referer,
            cookieSourceUrl = cookieSourceUrl
        )
        saveRecords(context, (list(context) + record).takeLast(100))
        notifyChanged(context)
        return record
    }

    @Synchronized
    fun update(context: Context, id: String, transform: (VideoDownloadRecord) -> VideoDownloadRecord) {
        val records = list(context).toMutableList()
        val index = records.indexOfFirst { it.id == id }
        if (index < 0) return
        records[index] = transform(records[index])
        saveRecords(context, records)
        notifyChanged(context)
    }

    @Synchronized
    fun remove(context: Context, id: String) {
        saveRecords(context, list(context).filterNot { it.id == id })
        notifyChanged(context)
    }

    @Synchronized
    fun clearFinished(context: Context) {
        saveRecords(
            context,
            list(context).filter { it.status == STATUS_PENDING || it.status == STATUS_DOWNLOADING }
        )
        notifyChanged(context)
    }

    @Synchronized
    fun list(context: Context): List<VideoDownloadRecord> {
        val raw = prefs(context).getString(KEY_RECORDS, "[]") ?: "[]"
        val records = runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) add(fromJson(array.getJSONObject(index)))
            }
        }.getOrDefault(emptyList())
        val deduplicated = deduplicateRecords(context, records)
        if (deduplicated.size != records.size) {
            saveRecords(context, deduplicated.sortedBy { it.createdAt }.takeLast(300))
        }
        return deduplicated.sortedByDescending { it.createdAt }
    }

    fun storageTreeUri(context: Context): Uri? = prefs(context)
        .getString(KEY_STORAGE_TREE_URI, null)?.let(Uri::parse)

    fun storageDisplayName(context: Context): String = prefs(context)
        .getString(KEY_STORAGE_NAME, null) ?: "系統下載/JAV Browser"

    fun isManagedRecord(record: VideoDownloadRecord): Boolean =
        record.sourceUrl.isNotBlank() || record.storageLocation != "既有下載檔案"

    fun setStorageTree(context: Context, uri: Uri?, displayName: String?) {
        prefs(context).edit().apply {
            if (uri == null) {
                remove(KEY_STORAGE_TREE_URI)
                remove(KEY_STORAGE_NAME)
            } else {
                putString(KEY_STORAGE_TREE_URI, uri.toString())
                putString(KEY_STORAGE_NAME, displayName ?: "自訂資料夾")
            }
        }.apply()
        notifyChanged(context)
    }

    @Synchronized
    fun syncLocalFiles(
        context: Context,
        files: List<LocalVideoFile>,
        markMissing: Boolean = false,
        pruneUnmanaged: Boolean = false
    ) {
        val records = deduplicateRecords(context, list(context)).toMutableList()
        if (pruneUnmanaged) records.removeAll { !isManagedRecord(it) }
        val availableUris = files.map { it.uri.toString() }.toSet()
        files.forEach { file ->
            val uri = file.uri.toString()
            val uriIndex = records.indexOfFirst { it.fileUri == uri }
            val index = if (uriIndex >= 0) {
                uriIndex
            } else {
                val targetDir = externalStoragePath(file.uri)?.substringBeforeLast('/', "")
                    ?.takeIf { it.isNotBlank() }
                    ?: storageLocationPath(context, file.storageLocation)
                records.indexOfFirst { record ->
                    record.fileName.equals(file.fileName, ignoreCase = true) &&
                        (record.status == STATUS_MISSING || record.status == STATUS_COMPLETED) &&
                        (targetDir == null ||
                            recordDirectoryKey(context, record)?.equals(targetDir, ignoreCase = true) != false)
                }
            }
            if (index >= 0) {
                if (records[index].status == STATUS_PENDING || records[index].status == STATUS_DOWNLOADING) return@forEach
                records[index] = records[index].copy(
                    status = STATUS_COMPLETED,
                    progress = 100,
                    message = localScanMessage(records[index].status, records[index].message, records[index].sourceUrl.isNotBlank()),
                    fileName = file.fileName,
                    fileUri = uri,
                    fileSizeBytes = file.sizeBytes,
                    javCode = file.javCode ?: records[index].javCode,
                    mimeType = file.mimeType,
                    storageLocation = file.storageLocation
                )
            } else {
                records.add(
                    VideoDownloadRecord(
                        id = "local-${uri.hashCode()}-${file.fileName.hashCode()}",
                        title = file.fileName.substringBeforeLast('.'),
                        sourceUrl = "",
                        status = STATUS_COMPLETED,
                        progress = 100,
                        speedBytesPerSecond = 0L,
                        message = "本地影片",
                        fileName = file.fileName,
                        fileUri = uri,
                        fileSizeBytes = file.sizeBytes,
                        javCode = file.javCode,
                        mimeType = file.mimeType,
                        storageLocation = file.storageLocation,
                        createdAt = file.modifiedAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        completedAt = file.modifiedAt.takeIf { it > 0L },
                        referer = "",
                        cookieSourceUrl = ""
                    )
                )
            }
        }
        if (markMissing) {
            records.indices.forEach { index ->
                val record = records[index]
                val uri = record.fileUri
                if (
                    record.status == STATUS_COMPLETED &&
                    !uri.isNullOrBlank() &&
                    uri !in availableUris
                ) {
                    records[index] = record.copy(
                        status = STATUS_MISSING,
                        progress = 0,
                        speedBytesPerSecond = 0L,
                        message = "檔案已移動或無法存取",
                        fileSizeBytes = 0L
                    )
                }
            }
        }
        saveRecords(context, deduplicateRecords(context, records).sortedBy { it.createdAt }.takeLast(300))
        notifyChanged(context)
    }

    internal fun localScanMessage(status: String, message: String, hasSource: Boolean): String =
        if (status == STATUS_COMPLETED && message.isNotBlank()) message
        else if (hasSource) "下載完成" else "本地影片"

    fun canRepairSubtitles(record: VideoDownloadRecord): Boolean =
        record.status == STATUS_COMPLETED && !record.fileUri.isNullOrBlank() &&
            record.subtitleSources.isNotBlank() && record.subtitleSources != "[]" &&
            (record.message != "下載完成（已內嵌字幕）" || record.packagingRevision < 2)

    private fun deduplicateRecords(
        context: Context,
        records: List<VideoDownloadRecord>
    ): List<VideoDownloadRecord> {
        val unique = LinkedHashMap<String, VideoDownloadRecord>()
        records.forEach { record ->
            val key = physicalFileKey(context, record) ?: "record:${record.id}"
            val existing = unique[key]
            unique[key] = if (existing == null) record else mergeDuplicateRecords(existing, record)
        }
        return unique.values.toList()
    }

    private fun physicalFileKey(context: Context, record: VideoDownloadRecord): String? {
        val name = record.fileName?.takeIf { it.isNotBlank() }
            ?.lowercase(Locale.ROOT) ?: return null
        val uriText = record.fileUri?.takeIf { it.isNotBlank() } ?: return null
        val directory = recordDirectoryKey(context, record) ?: return "uri:$uriText"
        // 同一目錄下不可能同時存在兩個同名檔案，不以 size 區分以避免封裝前後大小差數 bytes 造成重複列
        return "file:${directory.lowercase(Locale.ROOT)}|$name"
    }

    private fun recordDirectoryKey(context: Context, record: VideoDownloadRecord): String? {
        val uriText = record.fileUri?.takeIf { it.isNotBlank() }
        val fromUri = uriText?.let { runCatching { externalStoragePath(Uri.parse(it)) }.getOrNull() }
            ?.substringBeforeLast('/', "")
            ?.takeIf { it.isNotBlank() }
        return fromUri ?: storageLocationPath(context, record.storageLocation)
    }

    private fun storageLocationPath(context: Context, location: String): String? {
        if (location == storageDisplayName(context)) {
            storageTreeUri(context)?.let(::externalStoragePath)?.let { return it }
        }
        val relativePath = when {
            location.startsWith("媒體庫：") -> location.substringAfter("媒體庫：")
            location.startsWith("媒體庫:") -> location.substringAfter("媒體庫:")
            location.startsWith("系統下載/") -> "Download/${location.substringAfter("系統下載/")}"
            location == "既有下載檔案" -> "Download/JAV Browser"
            location.startsWith("自訂：") || location.startsWith("自訂:") -> return null
            else -> return null
        }.trim('/')
        return "primary:${relativePath.replace('\\', '/')}"
    }

    private fun externalStoragePath(uri: Uri): String? {
        val pathSegments = uri.pathSegments
        val documentIndex = pathSegments.indexOfLast { it == "document" || it == "tree" }
        if (documentIndex < 0) return null
        val documentId = pathSegments.getOrNull(documentIndex + 1) ?: return null
        if (!documentId.contains(':')) return null
        return documentId.replace('\\', '/')
    }

    internal fun mergeDuplicateRecords(
        first: VideoDownloadRecord,
        second: VideoDownloadRecord
    ): VideoDownloadRecord {
        val active = listOf(first, second).firstOrNull {
            (it.status == STATUS_PENDING || it.status == STATUS_DOWNLOADING) && !it.id.startsWith("local-")
        }
        val keep = active ?: if (recordPreference(second) > recordPreference(first)) second else first
        val other = if (keep === first) second else first
        val completed = active == null && (keep.status == STATUS_COMPLETED || other.status == STATUS_COMPLETED)
        return keep.copy(
            title = keep.title.takeIf { it.isNotBlank() } ?: other.title,
            sourceUrl = keep.sourceUrl.ifBlank { other.sourceUrl },
            status = if (completed) {
                STATUS_COMPLETED
            } else {
                keep.status
            },
            progress = if (completed) 100 else keep.progress,
            fileName = keep.fileName ?: other.fileName,
            fileUri = keep.fileUri ?: other.fileUri,
            fileSizeBytes = maxOf(keep.fileSizeBytes, other.fileSizeBytes),
            javCode = keep.javCode ?: other.javCode,
            mimeType = keep.mimeType ?: other.mimeType,
            storageLocation = keep.storageLocation.ifBlank { other.storageLocation },
            createdAt = minOf(keep.createdAt, other.createdAt),
            completedAt = listOfNotNull(keep.completedAt, other.completedAt).maxOrNull(),
            referer = keep.referer.ifBlank { other.referer },
            cookieSourceUrl = keep.cookieSourceUrl.ifBlank { other.cookieSourceUrl },
            subtitleSources = keep.subtitleSources.takeUnless { it.isBlank() || it == "[]" } ?: other.subtitleSources
        )
    }

    private fun recordPreference(record: VideoDownloadRecord): Int =
        (if (record.sourceUrl.isNotBlank()) 8 else 0) +
            (if (record.fileUri?.contains("com.android.externalstorage.documents") == true) 4 else 0) +
            (if (record.status == STATUS_COMPLETED) 2 else 0) +
            (if (record.id.startsWith("local-")) 0 else 1)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun saveRecords(context: Context, records: List<VideoDownloadRecord>) {
        val array = JSONArray()
        records.forEach { array.put(toJson(it)) }
        prefs(context).edit().putString(KEY_RECORDS, array.toString()).apply()
    }

    private fun notifyChanged(context: Context) {
        context.sendBroadcast(Intent(ACTION_DOWNLOADS_CHANGED).setPackage(context.packageName))
    }

    private fun toJson(record: VideoDownloadRecord) = JSONObject().apply {
        put("id", record.id)
        put("title", record.title)
        put("sourceUrl", record.sourceUrl)
        put("status", record.status)
        put("progress", record.progress)
        put("speedBytesPerSecond", record.speedBytesPerSecond)
        put("message", record.message)
        put("fileName", record.fileName)
        put("fileUri", record.fileUri)
        put("fileSizeBytes", record.fileSizeBytes)
        put("javCode", record.javCode)
        put("mimeType", record.mimeType)
        put("storageLocation", record.storageLocation)
        put("createdAt", record.createdAt)
        put("completedAt", record.completedAt)
        put("referer", record.referer)
        put("cookieSourceUrl", record.cookieSourceUrl)
        put("subtitleSources", record.subtitleSources)
        put("subtitleError", record.subtitleError)
        put("packagingRevision", record.packagingRevision)
    }

    private fun fromJson(json: JSONObject) = VideoDownloadRecord(
        id = json.optString("id"),
        title = json.optString("title", "video"),
        sourceUrl = json.optString("sourceUrl"),
        status = json.optString("status", STATUS_FAILED),
        progress = json.optInt("progress", 0),
        speedBytesPerSecond = json.optLong("speedBytesPerSecond", 0L),
        message = json.optString("message"),
        fileName = json.optString("fileName").takeIf { it.isNotBlank() && it != "null" },
        fileUri = json.optString("fileUri").takeIf { it.isNotBlank() && it != "null" },
        fileSizeBytes = json.optLong("fileSizeBytes", 0L),
        javCode = json.optString("javCode").takeIf { it.isNotBlank() && it != "null" },
        mimeType = json.optString("mimeType").takeIf { it.isNotBlank() && it != "null" },
        storageLocation = json.optString("storageLocation", "系統下載/JAV Browser"),
        createdAt = json.optLong("createdAt", 0L),
        completedAt = json.optLong("completedAt").takeIf { it > 0L },
        referer = json.optString("referer"),
        cookieSourceUrl = json.optString("cookieSourceUrl"),
        subtitleSources = json.optString("subtitleSources", "[]"),
        subtitleError = json.optString("subtitleError").takeIf { it.isNotBlank() && it != "null" },
        packagingRevision = json.optInt("packagingRevision", 0)
    )
}
