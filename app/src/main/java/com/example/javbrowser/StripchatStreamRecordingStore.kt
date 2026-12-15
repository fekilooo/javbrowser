package com.example.javbrowser

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.widget.Toast
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class StripchatStreamRecordingStore(private val context: Context) {

    data class FinishResult(val completed: Boolean, val message: String)

    companion object {
        const val TRACK_MUXED = 0
        const val TRACK_VIDEO = 1
        const val TRACK_AUDIO = 2
        const val TRACK_DIRECT_RAW = 3

        const val FLAG_INIT = 1
        const val FLAG_MEDIA = 2

        const val MAX_CONCURRENT_MULTI_SESSIONS = 9

        private const val PACKET_HEADER_SIZE = 8
        private const val MAX_QUEUED_PACKETS = 1024

        @Volatile
        private var instance: StripchatStreamRecordingStore? = null

        fun getInstance(context: Context): StripchatStreamRecordingStore {
            return instance ?: synchronized(this) {
                instance ?: StripchatStreamRecordingStore(context.applicationContext).also { instance = it }
            }
        }

        fun configuredMaxMultiSessions(context: Context): Int {
            return PrivacySettings(context).stripchatMultiMonitorMaxSlots
                .coerceIn(1, MAX_CONCURRENT_MULTI_SESSIONS)
        }
    }

    private enum class Mode {
        NONE,
        DIRECT_STREAM,
        MSE_PASSTHROUGH,
    }

    private val writerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "stripchat-rec-writer").apply {
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    private val finalizeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "stripchat-rec-finalize").apply {
            priority = Thread.NORM_PRIORITY - 2
        }
    }
    private val queuedPackets = AtomicInteger(0)
    private val sessionSequence = AtomicInteger(1)
    private val recoveryStarted = AtomicBoolean(false)

    @Volatile
    private var activeSession: RecordingSession? = null

    private val multiSessions = ConcurrentHashMap<Int, RecordingSession>()
    private val canceledRecordIds = ConcurrentHashMap.newKeySet<String>()

    private class RecordingSession(
        val mode: Mode,
        val sessionId: Int,
        val outputUri: Uri,
        var recordId: String?,
        val fileName: String,
        val startedAtMs: Long,
    ) {
        @Volatile
        var bytesWritten: Long = 0L
        var lastFlushAtMs: Long = 0L

        // DIRECT_STREAM 模式資源
        var output: BufferedOutputStream? = null
        var descriptor: android.os.ParcelFileDescriptor? = null

        // MSE_PASSTHROUGH 模式資源
        var metaFile: File? = null
        var mseMuxedFile: File? = null
        var mseVideoFile: File? = null
        var mseAudioFile: File? = null
        var mseMuxedOut: BufferedOutputStream? = null
        var mseVideoOut: BufferedOutputStream? = null
        var mseAudioOut: BufferedOutputStream? = null
        var mseMuxedHasInit = false
        var mseVideoHasInit = false
        var mseAudioHasInit = false
        var mseMuxedBytes = 0L
        var mseVideoBytes = 0L
        var mseAudioBytes = 0L
        var msePrimaryVideoSlot = -1
        var msePrimaryAudioSlot = -1
        var msePrimaryMuxedSlot = -1
    }

    fun getMultiSessionBytesWritten(sessionId: Int): Long {
        if (sessionId <= 0) return 0L
        return multiSessions[sessionId]?.bytesWritten ?: 0L
    }

    @Synchronized
    fun begin(mimeType: String, sourceUrl: String, width: Int, height: Int): Boolean {
        if (activeSession != null) return false
        var session: RecordingSession? = null
        return try {
            val normalizedMime = if (mimeType.contains("mp4", ignoreCase = true)) "video/mp4" else "video/webm"
            val extension = if (normalizedMime == "video/mp4") "mp4" else "webm"
            val name = buildFileName(sourceUrl, extension)
            val uri = createPendingVideo(name, normalizedMime)
            val sid = sessionSequence.incrementAndGet()
            val created = RecordingSession(
                mode = Mode.DIRECT_STREAM,
                sessionId = sid,
                outputUri = uri,
                recordId = null,
                fileName = name,
                startedAtMs = System.currentTimeMillis(),
            )
            session = created
            created.descriptor = context.contentResolver.openFileDescriptor(uri, "rw")
                ?: error("無法建立錄影檔案")
            created.output = BufferedOutputStream(FileOutputStream(created.descriptor!!.fileDescriptor), 512 * 1024)

            val resolution = if (width > 0 && height > 0) "${width}x${height}" else "原始畫質"
            val recId = DownloadRepository.create(
                context,
                name.substringBeforeLast('.'),
                sourceUrl = "stream-recording:$sourceUrl",
                referer = sourceUrl,
                cookieSourceUrl = sourceUrl
            ).id
            created.recordId = recId
            DownloadRepository.update(context, recId) {
                it.copy(
                    status = DownloadRepository.STATUS_DOWNLOADING,
                    progress = 0,
                    message = "直播影音錄製中 · $resolution",
                    fileName = name,
                    fileUri = uri.toString(),
                    mimeType = normalizedMime
                )
            }
            activeSession = created
            android.util.Log.i("StripchatRecorder", "recording storage ready mime=$normalizedMime width=$width height=$height")
            true
        } catch (e: Exception) {
            android.util.Log.e("StripchatRecorder", "direct recording begin failed", e)
            session?.let(::cleanupSessionFailed)
            false
        }
    }

    /**
     * 啟動 MSE 原始串流無損直錄模式，回傳本次錄影的 sessionId（失敗回傳 0）。
     */
    @Synchronized
    fun beginMsePassthrough(sourceUrl: String, width: Int, height: Int): Int {
        if (activeSession != null) return 0
        val created = createMseSessionLocked(sourceUrl, width, height, prefixLabel = null) ?: return 0
        activeSession = created
        android.util.Log.i("StripchatRecorder", "MSE passthrough begin session=${created.sessionId} file=${created.fileName}")
        return created.sessionId
    }

    /**
     * 啟動多工位分格監看專用的 MSE 無損直錄工作階段（依後台設定上限，最多 9 路），回傳 sessionId（失敗回傳 0）。
     */
    @Synchronized
    fun beginMultiMsePassthrough(
        sourceUrl: String,
        width: Int,
        height: Int,
        label: String? = null
    ): Int {
        if (multiSessions.size >= configuredMaxMultiSessions(context)) return 0
        val created = createMseSessionLocked(sourceUrl, width, height, prefixLabel = label) ?: return 0
        multiSessions[created.sessionId] = created
        android.util.Log.i(
            "StripchatRecorder",
            "Multi MSE passthrough begin session=${created.sessionId} activeMulti=${multiSessions.size} file=${created.fileName}"
        )
        return created.sessionId
    }

    private fun pendingRecoveryDir(): File =
        File(context.filesDir, "stripchat_pending_rec").apply { mkdirs() }

    private fun writeRecoveryMeta(session: RecordingSession, sourceUrl: String) {
        val target = session.metaFile ?: return
        runCatching {
            val payload = JSONObject()
                .put("fileName", session.fileName)
                .put("outputUri", session.outputUri.toString())
                .put("recordId", session.recordId.orEmpty())
                .put("sourceUrl", sourceUrl)
                .put("startedAtMs", session.startedAtMs)
                .put("muxedFile", session.mseMuxedFile?.name.orEmpty())
                .put("videoFile", session.mseVideoFile?.name.orEmpty())
                .put("audioFile", session.mseAudioFile?.name.orEmpty())
                .toString()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure {
            android.util.Log.w("StripchatRecorder", "failed to write recovery meta", it)
        }
    }

    private fun createMseSessionLocked(
        sourceUrl: String,
        width: Int,
        height: Int,
        prefixLabel: String?
    ): RecordingSession? {
        var session: RecordingSession? = null
        return try {
            val stamp = System.currentTimeMillis()
            val name = buildFileName(sourceUrl, "mp4")
            val uri = createPendingVideo(name, "video/mp4")
            val sid = sessionSequence.incrementAndGet()
            val pendingDir = pendingRecoveryDir()
            val created = RecordingSession(
                mode = Mode.MSE_PASSTHROUGH,
                sessionId = sid,
                outputUri = uri,
                recordId = null,
                fileName = name,
                startedAtMs = stamp,
            ).apply {
                lastFlushAtMs = stamp
                metaFile = File(pendingDir, "stripchat-mse-meta-$stamp-$sid.json")
                mseMuxedFile = File(pendingDir, "stripchat-mse-muxed-$stamp-$sid.mp4")
                mseVideoFile = File(pendingDir, "stripchat-mse-video-$stamp-$sid.mp4")
                mseAudioFile = File(pendingDir, "stripchat-mse-audio-$stamp-$sid.mp4")
            }
            session = created
            if (activeSession == null && multiSessions.isEmpty()) {
                queuedPackets.set(0)
            }

            val resolution = if (width > 0 && height > 0) "${width}x${height}" else "原始畫質"
            val statusMessage = if (prefixLabel.isNullOrBlank()) {
                "直播無損直錄中 · $resolution"
            } else {
                "$prefixLabel · 無損直錄中 · $resolution"
            }
            val recId = DownloadRepository.create(
                context,
                name.substringBeforeLast('.'),
                sourceUrl = "stream-recording:$sourceUrl",
                referer = sourceUrl,
                cookieSourceUrl = sourceUrl
            ).id
            created.recordId = recId
            writeRecoveryMeta(created, sourceUrl)
            DownloadRepository.update(context, recId) {
                it.copy(
                    status = DownloadRepository.STATUS_DOWNLOADING,
                    progress = 0,
                    message = statusMessage,
                    fileName = name,
                    fileUri = uri.toString(),
                    mimeType = "video/mp4"
                )
            }
            created
        } catch (e: Exception) {
            android.util.Log.e("StripchatRecorder", "MSE passthrough begin failed", e)
            session?.let(::cleanupSessionFailed)
            null
        }
    }

    fun currentSessionId(): Int = activeSession?.sessionId ?: 0

    fun isSessionActive(sessionId: Int): Boolean {
        if (sessionId <= 0) return false
        return activeSession?.sessionId == sessionId || multiSessions.containsKey(sessionId)
    }

    fun activeMultiSessionCount(): Int = multiSessions.size

    /**
     * 非同步接收來自 WebView WebMessageListener 的二進位封包（不阻塞 UI 執行緒）。
     * 封包前 8 bytes 為標頭：[trackKind(1), flags(1), slotId(2), sessionId(4)]，後續為原始二進位資料。
     */
    fun enqueueBinaryPacket(packet: ByteArray) {
        if (packet.size <= PACKET_HEADER_SIZE) return
        val sessionId = readInt32BE(packet, 4)
        val session = activeSession?.takeIf { it.sessionId == sessionId }
            ?: multiSessions[sessionId]
            ?: return
        if (queuedPackets.incrementAndGet() > MAX_QUEUED_PACKETS) {
            queuedPackets.decrementAndGet()
            android.util.Log.w("StripchatRecorder", "dropping packet due to queue backpressure")
            return
        }
        writerExecutor.execute {
            try {
                processBinaryPacketLocked(session, packet)
            } finally {
                queuedPackets.decrementAndGet()
            }
        }
    }

    private fun processBinaryPacketLocked(session: RecordingSession, packet: ByteArray) {
        synchronized<Unit>(session) {
            if (activeSession !== session && multiSessions[session.sessionId] !== session) return
            val sessionId = readInt32BE(packet, 4)
            if (sessionId != session.sessionId) return
            val trackKind = packet[0].toInt() and 0xFF
            val flags = packet[1].toInt() and 0xFF
            val slotId = ((packet[2].toInt() and 0xFF) shl 8) or (packet[3].toInt() and 0xFF)
            val payloadOffset = PACKET_HEADER_SIZE
            val payloadLength = packet.size - payloadOffset
            if (payloadLength <= 0) return

            if (session.mode == Mode.DIRECT_STREAM && trackKind == TRACK_DIRECT_RAW) {
                val stream = session.output ?: return
                try {
                    stream.write(packet, payloadOffset, payloadLength)
                    if (session.bytesWritten == 0L) {
                        android.util.Log.i("StripchatRecorder", "first direct binary chunk written bytes=$payloadLength")
                    }
                    session.bytesWritten += payloadLength
                    val now = System.currentTimeMillis()
                    if (now - session.lastFlushAtMs >= StripchatRecordingRecoveryHelper.PERIODIC_FLUSH_INTERVAL_MS) {
                        runCatching { stream.flush() }
                        session.lastFlushAtMs = now
                    }
                } catch (e: Exception) {
                    android.util.Log.e("StripchatRecorder", "direct binary chunk failed", e)
                }
                return
            }

            if (session.mode != Mode.MSE_PASSTHROUGH) return

            val isInit = (flags and FLAG_INIT) != 0
            val isMedia = (flags and FLAG_MEDIA) != 0

            try {
                when (trackKind) {
                    TRACK_MUXED -> {
                        if (session.msePrimaryMuxedSlot == -1 && isInit) session.msePrimaryMuxedSlot = slotId
                        if (session.msePrimaryMuxedSlot != -1 && slotId != session.msePrimaryMuxedSlot) return
                        if (!session.mseMuxedHasInit) {
                            if (!isInit) return
                            session.mseMuxedOut = BufferedOutputStream(FileOutputStream(session.mseMuxedFile!!, false), 256 * 1024)
                            session.mseMuxedOut!!.write(packet, payloadOffset, payloadLength)
                            session.mseMuxedHasInit = true
                            session.mseMuxedBytes += payloadLength
                            session.bytesWritten += payloadLength
                        } else if (isMedia) {
                            session.mseMuxedOut?.write(packet, payloadOffset, payloadLength)
                            if (session.mseMuxedBytes < 4096L) {
                                android.util.Log.i("StripchatRecorder", "first MSE muxed chunk written bytes=$payloadLength")
                            }
                            session.mseMuxedBytes += payloadLength
                            session.bytesWritten += payloadLength
                        }
                    }
                    TRACK_VIDEO -> {
                        if (session.msePrimaryVideoSlot == -1 && isInit) session.msePrimaryVideoSlot = slotId
                        if (session.msePrimaryVideoSlot != -1 && slotId != session.msePrimaryVideoSlot) return
                        if (!session.mseVideoHasInit) {
                            if (!isInit) return
                            session.mseVideoOut = BufferedOutputStream(FileOutputStream(session.mseVideoFile!!, false), 256 * 1024)
                            session.mseVideoOut!!.write(packet, payloadOffset, payloadLength)
                            session.mseVideoHasInit = true
                            session.mseVideoBytes += payloadLength
                            session.bytesWritten += payloadLength
                        } else if (isMedia) {
                            session.mseVideoOut?.write(packet, payloadOffset, payloadLength)
                            if (session.mseVideoBytes < 4096L) {
                                android.util.Log.i("StripchatRecorder", "first MSE video chunk written bytes=$payloadLength")
                            }
                            session.mseVideoBytes += payloadLength
                            session.bytesWritten += payloadLength
                        }
                    }
                    TRACK_AUDIO -> {
                        if (session.msePrimaryAudioSlot == -1 && isInit) session.msePrimaryAudioSlot = slotId
                        if (session.msePrimaryAudioSlot != -1 && slotId != session.msePrimaryAudioSlot) return
                        if (!session.mseAudioHasInit) {
                            if (!isInit) return
                            session.mseAudioOut = BufferedOutputStream(FileOutputStream(session.mseAudioFile!!, false), 128 * 1024)
                            session.mseAudioOut!!.write(packet, payloadOffset, payloadLength)
                            session.mseAudioHasInit = true
                            session.mseAudioBytes += payloadLength
                            session.bytesWritten += payloadLength
                        } else if (isMedia) {
                            session.mseAudioOut?.write(packet, payloadOffset, payloadLength)
                            session.mseAudioBytes += payloadLength
                            session.bytesWritten += payloadLength
                        }
                    }
                }
                val now = System.currentTimeMillis()
                if (now - session.lastFlushAtMs >= StripchatRecordingRecoveryHelper.PERIODIC_FLUSH_INTERVAL_MS) {
                    runCatching { session.mseMuxedOut?.flush() }
                    runCatching { session.mseVideoOut?.flush() }
                    runCatching { session.mseAudioOut?.flush() }
                    session.lastFlushAtMs = now
                }
            } catch (e: Exception) {
                android.util.Log.e("StripchatRecorder", "MSE chunk write failed track=$trackKind", e)
            }
        }
    }

    fun appendBase64(base64: String): Boolean {
        val session = activeSession ?: return false
        synchronized(session) {
            if (activeSession !== session) return false
            val stream = session.output ?: return false
            return try {
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                stream.write(bytes)
                if (session.bytesWritten == 0L && bytes.isNotEmpty()) {
                    android.util.Log.i("StripchatRecorder", "first media chunk written bytes=${bytes.size}")
                }
                session.bytesWritten += bytes.size
                val now = System.currentTimeMillis()
                if (now - session.lastFlushAtMs >= StripchatRecordingRecoveryHelper.PERIODIC_FLUSH_INTERVAL_MS) {
                    runCatching { stream.flush() }
                    session.lastFlushAtMs = now
                }
                true
            } catch (e: Exception) {
                android.util.Log.e("StripchatRecorder", "direct recording chunk failed", e)
                false
            }
        }
    }

    /**
     * 供前端確認 MSE 直錄是否已經實際收到影音資料。
     */
    fun hasReceivedMseMedia(): Boolean {
        val session = activeSession ?: return false
        return hasSessionReceivedMseMedia(session)
    }

    /**
     * 供多工位確認指定 sessionId 的 MSE 直錄是否已經實際收到影音資料。
     */
    fun hasReceivedMseMedia(sessionId: Int): Boolean {
        if (sessionId <= 0) return false
        val session = multiSessions[sessionId]
            ?: activeSession?.takeIf { it.sessionId == sessionId }
            ?: return false
        return hasSessionReceivedMseMedia(session)
    }

    private fun hasSessionReceivedMseMedia(session: RecordingSession): Boolean {
        if (session.mode != Mode.MSE_PASSTHROUGH) return false
        return synchronized(session) {
            session.mseMuxedBytes > 4096L || session.mseVideoBytes > 4096L
        }
    }

    /**
     * 立即抽離目前錄影工作階段並將封裝轉至背景執行緒，不阻塞 WebView / UI 操作；
     * 回傳 true 表示已接受並進入背景封裝，false 表示目前沒有進行中的錄影。
     */
    fun finishAsync(success: Boolean, detail: String, onFinished: (FinishResult) -> Unit): Boolean {
        val session = synchronized(this) {
            val current = activeSession ?: return false
            activeSession = null
            current
        }
        dispatchFinishAsync(session, success, detail, onFinished)
        return true
    }

    /**
     * 非同步結束指定的多工位錄影工作階段並於背景封裝完成。
     */
    fun finishMultiAsync(
        sessionId: Int,
        success: Boolean,
        detail: String,
        onFinished: (FinishResult) -> Unit
    ): Boolean {
        if (sessionId <= 0) return false
        val session = multiSessions.remove(sessionId) ?: return false
        dispatchFinishAsync(session, success, detail, onFinished)
        return true
    }

    private fun dispatchFinishAsync(
        session: RecordingSession,
        success: Boolean,
        detail: String,
        onFinished: (FinishResult) -> Unit
    ) {
        val hasAnyBytes = synchronized(session) { session.bytesWritten > 0L }
        val isCanceled = session.recordId?.let { canceledRecordIds.contains(it) } == true
        if (success && hasAnyBytes && !isCanceled) {
            session.recordId?.let { id ->
                DownloadRepository.update(context, id) {
                    it.copy(
                        status = DownloadRepository.STATUS_DOWNLOADING,
                        progress = 95,
                        message = "正在背景封裝影片…",
                    )
                }
            }
        }
        finalizeExecutor.execute {
            val result = runCatching {
                val drainFuture: Future<*> = writerExecutor.submit {}
                runCatching { drainFuture.get() }
                finalizeSession(session, success, detail)
            }.getOrElse { error ->
                android.util.Log.e("StripchatRecorder", "background finalize crashed", error)
                FinishResult(false, error.message ?: "背景封裝失敗")
            }
            onFinished(result)
        }
    }

    fun finish(success: Boolean, detail: String): FinishResult {
        val session = synchronized(this) {
            val current = activeSession ?: return FinishResult(false, "目前沒有直播錄製")
            activeSession = null
            current
        }
        val drainFuture: Future<*> = writerExecutor.submit {}
        runCatching { drainFuture.get() }
        return finalizeSession(session, success, detail)
    }

    private fun finalizeSession(session: RecordingSession, success: Boolean, detail: String): FinishResult {
        synchronized(session) {
            val rid = session.recordId
            if (rid != null && canceledRecordIds.contains(rid)) {
                cleanupSessionFailed(session)
                canceledRecordIds.remove(rid)
                return FinishResult(false, "已取消並刪除")
            }

            val mode = session.mode
            val uri = session.outputUri
            val mimeType = if (session.fileName.endsWith(".mp4", true)) "video/mp4" else "video/webm"
            val recordedDurationMs = (System.currentTimeMillis() - session.startedAtMs).coerceAtLeast(1L)

            var completed: Boolean
            var indexRebuilt = false
            var finalizedBytes = 0L

            if (mode == Mode.MSE_PASSTHROUGH) {
                runCatching { session.mseMuxedOut?.flush() }
                runCatching { session.mseVideoOut?.flush() }
                runCatching { session.mseAudioOut?.flush() }
                runCatching { session.mseMuxedOut?.close() }
                runCatching { session.mseVideoOut?.close() }
                runCatching { session.mseAudioOut?.close() }
                session.mseMuxedOut = null
                session.mseVideoOut = null
                session.mseAudioOut = null

                val hasMedia = success && (session.mseMuxedBytes > 0L || session.mseVideoBytes > 0L)
                completed = false
                if (hasMedia) {
                    val writtenBytes = runCatching {
                        finalizeMseToUri(session, recordedDurationMs)
                    }.onFailure {
                        android.util.Log.w("StripchatRecorder", "MSE finalize failed", it)
                    }.getOrDefault(0L)
                    completed = writtenBytes > 0L
                    indexRebuilt = completed
                    finalizedBytes = writtenBytes
                }
                deleteMseTempFiles(session)
            } else {
                completed = success && session.bytesWritten > 0L
                try {
                    session.output?.flush()
                } catch (e: Exception) {
                    completed = false
                }
                runCatching { session.output?.close() }
                runCatching { session.descriptor?.close() }
                session.output = null
                session.descriptor = null

                indexRebuilt = if (completed && mimeType == "video/mp4") {
                    runCatching { finalizeFragmentedMp4(uri, recordedDurationMs) }
                        .onFailure { android.util.Log.w("StripchatRecorder", "MP4 index finalize failed", it) }
                        .getOrDefault(false)
                } else {
                    false
                }
            }

            if (rid != null && canceledRecordIds.contains(rid)) {
                cleanupSessionFailed(session)
                canceledRecordIds.remove(rid)
                return FinishResult(false, "已取消並刪除")
            }

            val message: String
            if (completed) {
                publishPendingUri(uri)
                val actualSize = finalizedBytes.takeIf { it > 0L }
                    ?: queryFileSize(uri).takeIf { it > 0L }
                    ?: session.bytesWritten
                session.recordId?.let { id ->
                    DownloadRepository.update(context, id) {
                        val completionMessage = when {
                            detail.contains("私人秀") -> "公開直播已結束 · 錄製完成"
                            detail.contains("下播") -> "主播已下播 · 錄製完成"
                            mode == Mode.MSE_PASSTHROUGH -> "直播無損錄製完成"
                            else -> "直播影音錄製完成"
                        }
                        it.copy(
                            status = DownloadRepository.STATUS_COMPLETED,
                            progress = 100,
                            message = if (indexRebuilt) "$completionMessage · 已建立播放索引" else completionMessage,
                            fileName = session.fileName,
                            fileUri = uri.toString(),
                            fileSizeBytes = actualSize,
                            mimeType = mimeType,
                            completedAt = System.currentTimeMillis()
                        )
                    }
                }
                message = if (detail.isBlank()) {
                    "錄製完成：${session.fileName}"
                } else {
                    "錄製完成：${session.fileName}（$detail）"
                }
            } else {
                runCatching { context.contentResolver.delete(uri, null, null) }
                session.recordId?.let { id ->
                    DownloadRepository.update(context, id) {
                        it.copy(
                            status = DownloadRepository.STATUS_FAILED,
                            progress = 0,
                            message = detail.ifBlank { "直播影音錄製失敗" }
                        )
                    }
                }
                message = detail.ifBlank { "錄製失敗或沒有影音資料" }
            }

            android.util.Log.i(
                "StripchatRecorder",
                "recording finalized session=${session.sessionId} mode=$mode completed=$completed bytes=${session.bytesWritten} durationMs=$recordedDurationMs"
            )
            return FinishResult(completed, message)
        }
    }

    fun isActive(): Boolean = activeSession != null

    /**
     * 依 DownloadRepository recordId 中止進行中或背景封裝中的錄影工作階段，並於背景清理暫存檔。
     */
    fun cancelRecordById(recordId: String) {
        if (recordId.isBlank()) return
        canceledRecordIds.add(recordId)
        val toAbort = mutableListOf<RecordingSession>()
        synchronized(this) {
            activeSession?.takeIf { it.recordId == recordId }?.let { current ->
                activeSession = null
                toAbort.add(current)
            }
            val it = multiSessions.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.value.recordId == recordId) {
                    toAbort.add(entry.value)
                    it.remove()
                }
            }
        }
        toAbort.forEach(::dispatchAbortSilently)
    }

    /**
     * 靜默取消目前錄影（用於 MSE 無資料時自動無縫退回備援錄影，不顯示失敗提示）。
     */
    fun abortSilently() {
        val session = synchronized(this) {
            val current = activeSession ?: return
            activeSession = null
            current
        }
        dispatchAbortSilently(session)
    }

    /**
     * 靜默取消指定的多工位錄影工作階段。
     */
    fun abortMultiSilently(sessionId: Int) {
        if (sessionId <= 0) return
        val session = multiSessions.remove(sessionId) ?: return
        dispatchAbortSilently(session)
    }

    private fun dispatchAbortSilently(session: RecordingSession) {
        finalizeExecutor.execute {
            val drainFuture: Future<*> = writerExecutor.submit {}
            runCatching { drainFuture.get() }
            synchronized(session) {
                val id = session.recordId
                cleanupSessionFailed(session)
                if (id != null) {
                    runCatching { DownloadRepository.remove(context, id) }
                }
            }
        }
    }

    private fun cleanupSessionFailed(session: RecordingSession) {
        synchronized(session) {
            runCatching { session.output?.close() }
            runCatching { session.descriptor?.close() }
            runCatching { session.mseMuxedOut?.close() }
            runCatching { session.mseVideoOut?.close() }
            runCatching { session.mseAudioOut?.close() }
            deleteMseTempFiles(session)
            runCatching { context.contentResolver.delete(session.outputUri, null, null) }
            session.output = null
            session.descriptor = null
            session.mseMuxedOut = null
            session.mseVideoOut = null
            session.mseAudioOut = null
        }
    }

    private fun deleteMseTempFiles(session: RecordingSession) {
        runCatching { session.metaFile?.delete() }
        runCatching {
            session.metaFile?.let { File(it.parentFile, "${it.name}.tmp").delete() }
        }
        runCatching { session.mseMuxedFile?.delete() }
        runCatching { session.mseVideoFile?.delete() }
        runCatching { session.mseAudioFile?.delete() }
        session.metaFile = null
        session.mseMuxedFile = null
        session.mseVideoFile = null
        session.mseAudioFile = null
        session.mseMuxedHasInit = false
        session.mseVideoHasInit = false
        session.mseAudioHasInit = false
        session.mseMuxedBytes = 0L
        session.mseVideoBytes = 0L
        session.mseAudioBytes = 0L
        session.msePrimaryVideoSlot = -1
        session.msePrimaryAudioSlot = -1
        session.msePrimaryMuxedSlot = -1
    }

    private fun readInt32BE(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
    }

    /**
     * 將 MSE 錄下的無損 fMP4 軌道（單軌 muxed 或雙軌 video+audio）透過 MediaExtractor + MediaMuxer
     * 無損封裝為標準可 seek MP4；API 26+ 優先直寫 MediaStore FileDescriptor 省去二次複製，
     * 失敗時退回暫存檔轉寫或原始 fMP4 補索引。
     */
    private fun finalizeMseToUri(session: RecordingSession, durationMs: Long): Long {
        val muxed = session.mseMuxedFile?.takeIf { session.mseMuxedHasInit && session.mseMuxedBytes > 0L && it.exists() }
        val video = session.mseVideoFile?.takeIf { session.mseVideoHasInit && session.mseVideoBytes > 0L && it.exists() }
        val audio = session.mseAudioFile?.takeIf { session.mseAudioHasInit && session.mseAudioBytes > 0L && it.exists() }
        if (muxed == null && video == null) return 0L
        return remuxFilesToUri(
            outputUri = session.outputUri,
            muxed = muxed,
            video = video,
            audio = audio,
            durationMs = durationMs,
            fallbackSize = session.bytesWritten,
        )
    }

    private fun remuxFilesToUri(
        outputUri: Uri,
        muxed: File?,
        video: File?,
        audio: File?,
        durationMs: Long,
        fallbackSize: Long = 0L,
    ): Long {
        if (muxed == null && video == null) return 0L

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            var directStatSize = 0L
            val directOk = runCatching {
                context.contentResolver.openFileDescriptor(outputUri, "rw")?.use { pfd ->
                    val muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    val ok = when {
                        muxed != null -> remuxSingleFileToMuxer(muxed, muxer)
                        video != null -> remuxSeparateTracksToMuxer(video, audio, muxer)
                        else -> false
                    }
                    if (ok) directStatSize = pfd.statSize
                    ok
                } ?: false
            }.onFailure {
                android.util.Log.w("StripchatRecorder", "direct MediaMuxer fd write failed, fallback to temp file", it)
            }.getOrDefault(false)
            if (directOk) {
                val finalSize = queryFileSize(outputUri).takeIf { it > 0L }
                    ?: directStatSize.takeIf { it > 0L }
                    ?: fallbackSize
                android.util.Log.i(
                    "StripchatRecorder",
                    "MSE lossless remux direct-fd ok size=$finalSize muxed=${muxed != null} audio=${audio != null}"
                )
                return finalSize
            }
        }

        val remuxOut = File.createTempFile("stripchat-remux-", ".mp4", context.cacheDir)
        try {
            val muxer = MediaMuxer(remuxOut.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val remuxed = when {
                muxed != null -> remuxSingleFileToMuxer(muxed, muxer)
                video != null -> remuxSeparateTracksToMuxer(video, audio, muxer)
                else -> false
            }
            val remuxSize = remuxOut.length()
            if (remuxed && remuxSize > 0L) {
                context.contentResolver.openOutputStream(outputUri, "rwt")?.use { dest ->
                    remuxOut.inputStream().buffered().use { src -> src.copyTo(dest, 1024 * 1024) }
                } ?: return 0L
                android.util.Log.i(
                    "StripchatRecorder",
                    "MSE lossless remux ok size=$remuxSize muxed=${muxed != null} audio=${audio != null}"
                )
                return remuxSize
            }
        } catch (e: Exception) {
            android.util.Log.w("StripchatRecorder", "MSE MediaMuxer remux failed, falling back to raw fMP4", e)
        } finally {
            remuxOut.delete()
        }

        val fallbackSource = muxed ?: video ?: return 0L
        context.contentResolver.openOutputStream(outputUri, "rwt")?.use { dest ->
            fallbackSource.inputStream().buffered().use { src -> src.copyTo(dest, 1024 * 1024) }
        } ?: return 0L
        runCatching { finalizeFragmentedMp4(outputUri, durationMs) }
        return queryFileSize(outputUri).takeIf { it > 0L } ?: fallbackSource.length()
    }

    /**
     * APP 啟動時於背景掃描因閃退、系統殺掉或強制關閉而遺留的未封裝錄影檔並自動補封裝救回，
     * 同時清理無有效影音內容的空暫存與卡死之下載紀錄。
     */
    fun recoverOrphanedRecordingsAsync() {
        if (!recoveryStarted.compareAndSet(false, true)) return
        finalizeExecutor.execute {
            runCatching {
                val activeTempPaths = HashSet<String>()
                val activeRecordIds = HashSet<String>()
                synchronized(this@StripchatStreamRecordingStore) {
                    val liveSessions = buildList {
                        activeSession?.let(::add)
                        addAll(multiSessions.values)
                    }
                    liveSessions.forEach { s ->
                        s.metaFile?.absolutePath?.let(activeTempPaths::add)
                        s.mseMuxedFile?.absolutePath?.let(activeTempPaths::add)
                        s.mseVideoFile?.absolutePath?.let(activeTempPaths::add)
                        s.mseAudioFile?.absolutePath?.let(activeTempPaths::add)
                        s.recordId?.takeIf { it.isNotBlank() }?.let(activeRecordIds::add)
                    }
                }

                var recoveredCount = 0
                val handledRecordIds = HashSet<String>(activeRecordIds)

                // 第一波：掃描 filesDir/stripchat_pending_rec 下的 meta.json 與暫存軌道
                val pendingDir = pendingRecoveryDir()
                val metaFiles = pendingDir.listFiles { file ->
                    file.isFile && file.name.startsWith("stripchat-mse-meta-") && file.name.endsWith(".json")
                }?.sortedBy { it.lastModified() }.orEmpty()

                metaFiles.forEach { metaFile ->
                    if (metaFile.absolutePath in activeTempPaths) return@forEach
                    val json = runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrNull()
                    if (json == null) {
                        metaFile.delete()
                        return@forEach
                    }
                    val fileName = json.optString("fileName").ifBlank { buildFileName("https://stripchat.com/recovered", "mp4") }
                    val outputUriStr = json.optString("outputUri")
                    val recordId = json.optString("recordId").takeIf { it.isNotBlank() }
                    val sourceUrl = json.optString("sourceUrl").ifBlank { "https://stripchat.com/" }
                    val startedAtMs = json.optLong("startedAtMs", metaFile.lastModified())
                    val muxedFile = json.optString("muxedFile").takeIf { it.isNotBlank() }?.let { File(pendingDir, it) }
                    val videoFile = json.optString("videoFile").takeIf { it.isNotBlank() }?.let { File(pendingDir, it) }
                    val audioFile = json.optString("audioFile").takeIf { it.isNotBlank() }?.let { File(pendingDir, it) }

                    val filesInActive = listOfNotNull(muxedFile, videoFile, audioFile).any {
                        it.absolutePath in activeTempPaths
                    }
                    if (filesInActive) return@forEach
                    if (recordId != null) handledRecordIds.add(recordId)

                    val validMuxed = muxedFile?.takeIf(::isRecoverableMp4Track)
                    val validVideo = videoFile?.takeIf(::isRecoverableMp4Track)
                    val validAudio = audioFile?.takeIf(::isRecoverableMp4Track)
                    val oldUri = outputUriStr.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }

                    if (validMuxed != null || validVideo != null) {
                        val existingRecord = recordId?.let { id ->
                            DownloadRepository.list(context).firstOrNull { it.id == id }
                        }
                        if (existingRecord != null) {
                            DownloadRepository.update(context, existingRecord.id) {
                                it.copy(
                                    status = DownloadRepository.STATUS_DOWNLOADING,
                                    progress = 95,
                                    message = "偵測到異常中斷，自動補封裝中…"
                                )
                            }
                        }

                        val targetUri = oldUri?.takeIf(::isUriWritable) ?: createPendingVideo(fileName, "video/mp4")
                        val durationMs = (maxOf(
                            validMuxed?.lastModified() ?: 0L,
                            validVideo?.lastModified() ?: 0L,
                            System.currentTimeMillis()
                        ) - startedAtMs).coerceAtLeast(1_000L)

                        val writtenBytes = runCatching {
                            remuxFilesToUri(targetUri, validMuxed, validVideo, validAudio, durationMs)
                        }.onFailure {
                            android.util.Log.w("StripchatRecorder", "recovery remux failed for $fileName", it)
                        }.getOrDefault(0L)

                        if (writtenBytes > 0L) {
                            publishPendingUri(targetUri)
                            val targetRecordId = existingRecord?.id ?: DownloadRepository.create(
                                context,
                                fileName.substringBeforeLast('.'),
                                sourceUrl = "stream-recording:$sourceUrl",
                                referer = sourceUrl,
                                cookieSourceUrl = sourceUrl
                            ).id
                            DownloadRepository.update(context, targetRecordId) {
                                it.copy(
                                    status = DownloadRepository.STATUS_COMPLETED,
                                    progress = 100,
                                    message = "異常中斷已自動救回 · 封裝完成",
                                    fileName = fileName,
                                    fileUri = targetUri.toString(),
                                    fileSizeBytes = writtenBytes,
                                    mimeType = "video/mp4",
                                    completedAt = System.currentTimeMillis()
                                )
                            }
                            recoveredCount++
                            android.util.Log.i("StripchatRecorder", "Recovered interrupted recording: $fileName size=$writtenBytes")
                        } else {
                            runCatching { context.contentResolver.delete(targetUri, null, null) }
                            if (existingRecord != null) {
                                DownloadRepository.update(context, existingRecord.id) {
                                    it.copy(
                                        status = DownloadRepository.STATUS_FAILED,
                                        progress = 0,
                                        message = "異常中斷錄影無法修復"
                                    )
                                }
                            }
                        }
                    } else {
                        if (oldUri != null) {
                            runCatching { context.contentResolver.delete(oldUri, null, null) }
                        }
                        if (recordId != null) {
                            val existing = DownloadRepository.list(context).firstOrNull { it.id == recordId }
                            if (existing != null && existing.status == DownloadRepository.STATUS_DOWNLOADING) {
                                DownloadRepository.remove(context, recordId)
                            }
                        }
                    }

                    metaFile.delete()
                    File(metaFile.parentFile, "${metaFile.name}.tmp").delete()
                    muxedFile?.delete()
                    videoFile?.delete()
                    audioFile?.delete()
                }

                // 第二波：相容救回舊版遺留在 cacheDir 且不在 meta 中的孤兒檔
                val cacheFiles = context.cacheDir.listFiles { file ->
                    file.isFile && file.name.startsWith("stripchat-mse-") && file.name.endsWith(".mp4")
                }.orEmpty()
                val legacyGroups = StripchatRecordingRecoveryHelper.groupLegacyCacheFileNames(cacheFiles.map { it.name })
                legacyGroups.forEach { group ->
                    val muxedFile = group.muxedName?.let { File(context.cacheDir, it) }
                    val videoFile = group.videoName?.let { File(context.cacheDir, it) }
                    val audioFile = group.audioName?.let { File(context.cacheDir, it) }
                    val filesInActive = listOfNotNull(muxedFile, videoFile, audioFile).any {
                        it.absolutePath in activeTempPaths
                    }
                    if (filesInActive) return@forEach

                    val validMuxed = muxedFile?.takeIf(::isRecoverableMp4Track)
                    val validVideo = videoFile?.takeIf(::isRecoverableMp4Track)
                    val validAudio = audioFile?.takeIf(::isRecoverableMp4Track)
                    if (validMuxed != null || validVideo != null) {
                        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(group.timestampMs))
                        val fileName = "Stripchat_Recovered_$stamp.mp4"
                        val targetUri = createPendingVideo(fileName, "video/mp4")
                        val durationMs = (maxOf(
                            validMuxed?.lastModified() ?: 0L,
                            validVideo?.lastModified() ?: 0L,
                            group.timestampMs + 1_000L
                        ) - group.timestampMs).coerceAtLeast(1_000L)
                        val writtenBytes = runCatching {
                            remuxFilesToUri(targetUri, validMuxed, validVideo, validAudio, durationMs)
                        }.getOrDefault(0L)
                        if (writtenBytes > 0L) {
                            publishPendingUri(targetUri)
                            val recId = DownloadRepository.create(
                                context,
                                fileName.substringBeforeLast('.'),
                                sourceUrl = "stream-recording:https://stripchat.com/",
                                referer = "https://stripchat.com/",
                                cookieSourceUrl = "https://stripchat.com/"
                            ).id
                            DownloadRepository.update(context, recId) {
                                it.copy(
                                    status = DownloadRepository.STATUS_COMPLETED,
                                    progress = 100,
                                    message = "異常中斷遺留錄影已自動救回",
                                    fileName = fileName,
                                    fileUri = targetUri.toString(),
                                    fileSizeBytes = writtenBytes,
                                    mimeType = "video/mp4",
                                    completedAt = System.currentTimeMillis()
                                )
                            }
                            recoveredCount++
                            android.util.Log.i("StripchatRecorder", "Recovered legacy cache recording: $fileName size=$writtenBytes")
                        } else {
                            runCatching { context.contentResolver.delete(targetUri, null, null) }
                        }
                    }
                    muxedFile?.delete()
                    videoFile?.delete()
                    audioFile?.delete()
                }

                // 清理沒有對應 meta.json 的殘留空暫存檔
                pendingDir.listFiles()?.forEach { orphan ->
                    if (orphan.isFile &&
                        orphan.absolutePath !in activeTempPaths &&
                        (System.currentTimeMillis() - orphan.lastModified()) > 15_000L
                    ) {
                        orphan.delete()
                    }
                }

                // 第三波：收斂下載頁殘留且已無對應活躍 session 的「下載中」錄影條目
                DownloadRepository.list(context).forEach { rec ->
                    if (rec.status == DownloadRepository.STATUS_DOWNLOADING &&
                        rec.sourceUrl.startsWith("stream-recording:") &&
                        rec.id !in handledRecordIds
                    ) {
                        val recUri = rec.fileUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
                        val size = recUri?.let { runCatching { queryFileSize(it) }.getOrDefault(0L) } ?: 0L
                        if (recUri != null && size >= StripchatRecordingRecoveryHelper.MIN_RECOVERABLE_BYTES) {
                            publishPendingUri(recUri)
                            DownloadRepository.update(context, rec.id) {
                                it.copy(
                                    status = DownloadRepository.STATUS_COMPLETED,
                                    progress = 100,
                                    message = "異常中斷已自動救回",
                                    fileSizeBytes = size,
                                    completedAt = System.currentTimeMillis()
                                )
                            }
                            recoveredCount++
                        } else {
                            if (recUri != null) {
                                runCatching { context.contentResolver.delete(recUri, null, null) }
                            }
                            DownloadRepository.update(context, rec.id) {
                                it.copy(
                                    status = DownloadRepository.STATUS_FAILED,
                                    progress = 0,
                                    message = "程式異常中斷，未取得可恢復畫面"
                                )
                            }
                        }
                    }
                }

                if (recoveredCount > 0) {
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(
                            context,
                            "已自動救回 $recoveredCount 部異常中斷的 Stripchat 錄影",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }.onFailure {
                android.util.Log.e("StripchatRecorder", "orphan recovery pass failed", it)
            }
        }
    }

    private fun isRecoverableMp4Track(file: File): Boolean {
        if (!file.exists() || !file.isFile) return false
        if (file.length() < StripchatRecordingRecoveryHelper.MIN_RECOVERABLE_BYTES) return false
        return runCatching {
            val buf = ByteArray(12)
            val read = FileInputStream(file).use { it.read(buf) }
            read >= 8 && StripchatRecordingRecoveryHelper.hasValidMp4Header(buf)
        }.getOrDefault(false)
    }

    private fun isUriWritable(uri: Uri): Boolean = runCatching {
        context.contentResolver.openFileDescriptor(uri, "rw")?.use { true } ?: false
    }.getOrDefault(false)

    private fun publishPendingUri(uri: Uri) {
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching {
                context.contentResolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null
                )
            }
        }
    }

    private fun remuxSingleFileToMuxer(sourceFile: File, muxer: MediaMuxer): Boolean {
        val extractor = MediaExtractor()
        var muxerStarted = false
        try {
            extractor.setDataSource(sourceFile.absolutePath)
            val trackCount = extractor.trackCount
            if (trackCount <= 0) return false

            var videoSrcIndex = -1
            var audioSrcIndex = -1
            for (i in 0 until trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && videoSrcIndex < 0) videoSrcIndex = i
                else if (mime.startsWith("audio/") && audioSrcIndex < 0) audioSrcIndex = i
            }
            if (videoSrcIndex < 0) return false

            val trackMap = HashMap<Int, Int>()
            val videoFormat = extractor.getTrackFormat(videoSrcIndex)
            val videoMime = videoFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            val muxVideoTrack = muxer.addTrack(videoFormat)
            trackMap[videoSrcIndex] = muxVideoTrack
            extractor.selectTrack(videoSrcIndex)

            if (audioSrcIndex >= 0) {
                val audioFormat = extractor.getTrackFormat(audioSrcIndex)
                trackMap[audioSrcIndex] = muxer.addTrack(audioFormat)
                extractor.selectTrack(audioSrcIndex)
            }

            muxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(estimateMaxBufferSize(videoFormat))
            val info = MediaCodec.BufferInfo()
            var basePtsUs = -1L
            var videoStarted = false
            val lastPtsByTrack = HashMap<Int, Long>()
            var writtenSamples = 0

            while (true) {
                val srcTrack = extractor.sampleTrackIndex
                if (srcTrack < 0) break
                val dstTrack = trackMap[srcTrack]
                if (dstTrack == null) {
                    extractor.advance()
                    continue
                }
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                val rawPtsUs = extractor.sampleTime
                val containerSync = (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                val isKeyFrame = if (srcTrack == videoSrcIndex) {
                    isTrueVideoKeyFrame(videoMime, buffer, sampleSize, containerSync)
                } else {
                    false
                }

                if (!videoStarted) {
                    if (srcTrack == videoSrcIndex && isKeyFrame && rawPtsUs >= 0L) {
                        videoStarted = true
                        basePtsUs = rawPtsUs
                    } else {
                        extractor.advance()
                        continue
                    }
                }
                if (rawPtsUs < basePtsUs && srcTrack != videoSrcIndex) {
                    extractor.advance()
                    continue
                }

                var ptsUs = (rawPtsUs - basePtsUs).coerceAtLeast(0L)
                val prevPts = lastPtsByTrack[dstTrack]
                if (prevPts != null && ptsUs <= prevPts) {
                    ptsUs = prevPts + 1L
                }
                lastPtsByTrack[dstTrack] = ptsUs

                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = ptsUs
                info.flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                muxer.writeSampleData(dstTrack, buffer, info)
                writtenSamples++
                extractor.advance()
            }
            return writtenSamples > 0
        } finally {
            runCatching { if (muxerStarted) muxer.stop() }
            runCatching { muxer.release() }
            runCatching { extractor.release() }
        }
    }

    private fun remuxSeparateTracksToMuxer(videoFile: File, audioFile: File?, muxer: MediaMuxer): Boolean {
        val videoExtractor = MediaExtractor()
        val audioExtractor = if (audioFile != null) MediaExtractor() else null
        var muxerStarted = false
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            val videoSrcIndex = findTrackIndex(videoExtractor, "video/")
            if (videoSrcIndex < 0) return false
            val videoFormat = videoExtractor.getTrackFormat(videoSrcIndex)
            val videoMime = videoFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            videoExtractor.selectTrack(videoSrcIndex)

            var audioSrcIndex = -1
            var audioFormat: MediaFormat? = null
            if (audioExtractor != null && audioFile != null) {
                runCatching {
                    audioExtractor.setDataSource(audioFile.absolutePath)
                    val idx = findTrackIndex(audioExtractor, "audio/")
                    if (idx >= 0) {
                        audioSrcIndex = idx
                        audioFormat = audioExtractor.getTrackFormat(idx)
                        audioExtractor.selectTrack(idx)
                    }
                }
            }

            val muxVideoTrack = muxer.addTrack(videoFormat)
            val muxAudioTrack = if (audioFormat != null) muxer.addTrack(audioFormat!!) else -1
            muxer.start()
            muxerStarted = true

            val videoBuffer = ByteBuffer.allocate(estimateMaxBufferSize(videoFormat))
            val info = MediaCodec.BufferInfo()
            var videoBasePtsUs = -1L
            var lastVideoPtsUs = -1L
            var writtenVideo = 0

            while (true) {
                val sampleSize = videoExtractor.readSampleData(videoBuffer, 0)
                if (sampleSize < 0) break
                val rawPtsUs = videoExtractor.sampleTime
                val containerSync = (videoExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                val isKeyFrame = isTrueVideoKeyFrame(videoMime, videoBuffer, sampleSize, containerSync)
                if (videoBasePtsUs < 0L) {
                    if (!isKeyFrame || rawPtsUs < 0L) {
                        videoExtractor.advance()
                        continue
                    }
                    videoBasePtsUs = rawPtsUs
                }
                var ptsUs = (rawPtsUs - videoBasePtsUs).coerceAtLeast(0L)
                if (lastVideoPtsUs >= 0L && ptsUs <= lastVideoPtsUs) {
                    ptsUs = lastVideoPtsUs + 1L
                }
                lastVideoPtsUs = ptsUs
                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = ptsUs
                info.flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                muxer.writeSampleData(muxVideoTrack, videoBuffer, info)
                writtenVideo++
                videoExtractor.advance()
            }
            if (writtenVideo == 0) return false

            if (audioExtractor != null && muxAudioTrack >= 0 && audioSrcIndex >= 0) {
                val audioBuffer = ByteBuffer.allocate(256 * 1024)
                var audioBasePtsUs = -1L
                var lastAudioPtsUs = -1L
                while (true) {
                    val sampleSize = audioExtractor.readSampleData(audioBuffer, 0)
                    if (sampleSize < 0) break
                    val rawPtsUs = audioExtractor.sampleTime
                    if (rawPtsUs < 0L) {
                        audioExtractor.advance()
                        continue
                    }
                    if (audioBasePtsUs < 0L) {
                        audioBasePtsUs = if (kotlin.math.abs(rawPtsUs - videoBasePtsUs) <= 10_000_000L) {
                            videoBasePtsUs
                        } else {
                            rawPtsUs
                        }
                    }
                    if (rawPtsUs < audioBasePtsUs) {
                        audioExtractor.advance()
                        continue
                    }
                    var ptsUs = (rawPtsUs - audioBasePtsUs).coerceAtLeast(0L)
                    if (lastAudioPtsUs >= 0L && ptsUs <= lastAudioPtsUs) {
                        ptsUs = lastAudioPtsUs + 1L
                    }
                    lastAudioPtsUs = ptsUs
                    info.offset = 0
                    info.size = sampleSize
                    info.presentationTimeUs = ptsUs
                    info.flags = 0
                    muxer.writeSampleData(muxAudioTrack, audioBuffer, info)
                    audioExtractor.advance()
                }
            }
            return true
        } finally {
            runCatching { if (muxerStarted) muxer.stop() }
            runCatching { muxer.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor?.release() }
        }
    }

    private fun findTrackIndex(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith(mimePrefix)) return i
        }
        return -1
    }

    private fun estimateMaxBufferSize(format: MediaFormat): Int {
        val reported = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            runCatching { format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(0)
        } else {
            0
        }
        return reported.coerceIn(1024 * 1024, 4 * 1024 * 1024)
    }

    /**
     * 檢查視訊 sample 是否真正包含自包含的關鍵幀（H.264 IDR NAL type 5 / HEVC IDR/CRA NAL type 19..21），
     * 避免 LL-HLS fMP4 容器把 P 幀誤標為 SAMPLE_FLAG_SYNC 造成第一張縮圖全綠。
     */
    private fun isTrueVideoKeyFrame(
        videoMime: String,
        buffer: ByteBuffer,
        sampleSize: Int,
        fallbackSync: Boolean
    ): Boolean {
        val isAvc = videoMime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
        val isHevc = videoMime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
        if (!isAvc && !isHevc) return fallbackSync
        if (sampleSize < 5) return false

        fun matchesKeyNal(nalHeader: Int): Boolean {
            return if (isAvc) {
                (nalHeader and 0x1F) == 5
            } else {
                val nalType = (nalHeader ushr 1) and 0x3F
                nalType in 19..21
            }
        }

        val b0 = buffer.get(0).toInt() and 0xFF
        val b1 = buffer.get(1).toInt() and 0xFF
        val b2 = buffer.get(2).toInt() and 0xFF
        val b3 = buffer.get(3).toInt() and 0xFF
        val isAnnexB = (b0 == 0 && b1 == 0 && b2 == 1) || (b0 == 0 && b1 == 0 && b2 == 0 && b3 == 1)

        if (isAnnexB) {
            var i = 0
            while (i + 3 < sampleSize) {
                if ((buffer.get(i).toInt() and 0xFF) == 0 && (buffer.get(i + 1).toInt() and 0xFF) == 0) {
                    val v2 = buffer.get(i + 2).toInt() and 0xFF
                    if (v2 == 1) {
                        val nalIdx = i + 3
                        if (nalIdx < sampleSize && matchesKeyNal(buffer.get(nalIdx).toInt() and 0xFF)) {
                            return true
                        }
                        i = nalIdx + 1
                        continue
                    } else if (v2 == 0 && i + 4 < sampleSize && (buffer.get(i + 3).toInt() and 0xFF) == 1) {
                        val nalIdx = i + 4
                        if (matchesKeyNal(buffer.get(nalIdx).toInt() and 0xFF)) {
                            return true
                        }
                        i = nalIdx + 1
                        continue
                    }
                }
                i++
            }
            return false
        }

        // AVCC / HVCC 4-byte length-prefixed NAL 格式
        var offset = 0
        var parsedAny = false
        while (offset + 5 <= sampleSize) {
            val nalLen = ((buffer.get(offset).toInt() and 0xFF) shl 24) or
                ((buffer.get(offset + 1).toInt() and 0xFF) shl 16) or
                ((buffer.get(offset + 2).toInt() and 0xFF) shl 8) or
                (buffer.get(offset + 3).toInt() and 0xFF)
            if (nalLen <= 0 || offset + 4L + nalLen > sampleSize.toLong()) break
            parsedAny = true
            val nalHeader = buffer.get(offset + 4).toInt() and 0xFF
            if (matchesKeyNal(nalHeader)) return true
            offset += 4 + nalLen
        }
        return if (parsedAny) false else fallbackSync
    }

    private fun createPendingVideo(name: String, mimeType: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/JAV Browser")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= 29) {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        return context.contentResolver.insert(collection, values) ?: error("無法寫入下載資料夾")
    }

    private fun queryFileSize(uri: Uri): Long {
        return context.contentResolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.SIZE),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        } ?: 0L
    }

    /**
     * Chromium 會輸出 fragmented MP4（moof + mdat）。Android MediaMuxer 重新封裝這類
     * 動態直播 sample 可能破壞編碼資料，因此這裡完全不碰 mdat，只補影片時長與 mfra/tfra
     * 隨機存取索引。原始 H.264/AAC 位元資料會逐位元保持不變。
     */
    private fun finalizeFragmentedMp4(sourceUri: Uri, durationMs: Long): Boolean {
        val tempFile = File.createTempFile("stripchat-index-", ".mp4", context.cacheDir)
        val indexedFile = File.createTempFile("stripchat-seekable-", ".mp4", context.cacheDir)
        try {
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                tempFile.outputStream().buffered().use { output -> input.copyTo(output, 1024 * 1024) }
            } ?: return false

            var insertionOffset = 0L
            var sidx = ByteArray(0)
            var mfra = ByteArray(0)
            RandomAccessFile(tempFile, "rw").use { file ->
                val topLevel = readBoxes(file, 0L, file.length())
                val moov = topLevel.firstOrNull { it.type == "moov" } ?: return false
                val moofs = topLevel.filter { it.type == "moof" }
                if (moofs.isEmpty()) return false
                insertionOffset = moofs.first().start

                val moovChildren = readBoxes(file, moov.contentStart, moov.end)
                val mvhd = moovChildren.firstOrNull { it.type == "mvhd" }
                val movieTimescale = mvhd?.let { readTimescale(file, it) } ?: 1000L
                mvhd?.let { patchDuration(file, it, durationForScale(durationMs, movieTimescale), "mvhd") }

                val trackIds = linkedSetOf<Long>()
                val trackTimescales = linkedMapOf<Long, Long>()
                var videoTrackId: Long? = null
                moovChildren.filter { it.type == "trak" }.forEach { trak ->
                    val trakChildren = readBoxes(file, trak.contentStart, trak.end)
                    val tkhd = trakChildren.firstOrNull { it.type == "tkhd" }
                    val trackId = tkhd?.let { readTrackId(file, it) }
                    if (trackId != null) trackIds += trackId
                    tkhd?.let { patchDuration(file, it, durationForScale(durationMs, movieTimescale), "tkhd") }

                    val mdia = trakChildren.firstOrNull { it.type == "mdia" }
                    if (mdia != null && trackId != null) {
                        val mdiaChildren = readBoxes(file, mdia.contentStart, mdia.end)
                        val mdhd = mdiaChildren.firstOrNull { it.type == "mdhd" }
                        if (mdhd != null) {
                            val scale = readTimescale(file, mdhd)
                            trackTimescales[trackId] = scale
                            patchDuration(file, mdhd, durationForScale(durationMs, scale), "mdhd")
                        }
                        val hdlr = mdiaChildren.firstOrNull { it.type == "hdlr" }
                        if (hdlr != null && readHandlerType(file, hdlr) == "vide") {
                            videoTrackId = trackId
                        }
                    }
                }

                val entriesByTrack = linkedMapOf<Long, MutableList<TfraEntry>>()
                moofs.forEach { moof ->
                    val trafs = readBoxes(file, moof.contentStart, moof.end).filter { it.type == "traf" }
                    trafs.forEachIndexed { index, traf ->
                        val children = readBoxes(file, traf.contentStart, traf.end)
                        val tfhd = children.firstOrNull { it.type == "tfhd" } ?: return@forEachIndexed
                        val tfdt = children.firstOrNull { it.type == "tfdt" } ?: return@forEachIndexed
                        val trackId = readTfhdTrackId(file, tfhd)
                        if (trackId !in trackIds) return@forEachIndexed
                        val decodeTime = readTfdtTime(file, tfdt)
                        entriesByTrack.getOrPut(trackId) { mutableListOf() }.add(
                            TfraEntry(decodeTime, moof.start, index + 1)
                        )
                    }
                }
                if (entriesByTrack.isEmpty()) return false
                val indexedTrack = videoTrackId ?: return false
                val videoEntries = entriesByTrack[indexedTrack].orEmpty()
                val videoTimescale = trackTimescales[indexedTrack] ?: return false
                if (videoEntries.isEmpty()) return false

                sidx = buildSidx(
                    indexedTrack,
                    videoTimescale,
                    videoEntries,
                    moofs,
                    file.length(),
                    durationForScale(durationMs, videoTimescale)
                )
                val shiftedEntries = entriesByTrack.mapValues { (_, entries) ->
                    entries.map { it.copy(moofOffset = it.moofOffset + sidx.size) }
                }
                mfra = buildMfra(shiftedEntries)
            }

            RandomAccessFile(tempFile, "r").use { source ->
                FileOutputStream(indexedFile, false).buffered(1024 * 1024).use { destination ->
                    copyRange(source, destination, insertionOffset)
                    destination.write(sidx)
                    copyRange(source, destination, source.length() - insertionOffset)
                    destination.write(mfra)
                }
            }
            context.contentResolver.openOutputStream(sourceUri, "rwt")?.use { destination ->
                indexedFile.inputStream().buffered().use { source -> source.copyTo(destination, 1024 * 1024) }
            } ?: return false
            return true
        } finally {
            tempFile.delete()
            indexedFile.delete()
        }
    }

    private data class Mp4Box(
        val type: String,
        val start: Long,
        val size: Long,
        val headerSize: Long
    ) {
        val contentStart: Long get() = start + headerSize
        val end: Long get() = start + size
    }

    private data class TfraEntry(val time: Long, val moofOffset: Long, val trafNumber: Int)

    private fun readBoxes(file: RandomAccessFile, start: Long, end: Long): List<Mp4Box> {
        val result = mutableListOf<Mp4Box>()
        var position = start
        while (position + 8L <= end) {
            file.seek(position)
            val size32 = file.readInt().toLong() and 0xffffffffL
            val typeBytes = ByteArray(4)
            file.readFully(typeBytes)
            val type = String(typeBytes, Charsets.US_ASCII)
            var headerSize = 8L
            val size = when (size32) {
                0L -> end - position
                1L -> {
                    headerSize = 16L
                    file.readLong()
                }
                else -> size32
            }
            if (size < headerSize || position + size > end) break
            result += Mp4Box(type, position, size, headerSize)
            position += size
        }
        return result
    }

    private fun readTimescale(file: RandomAccessFile, box: Mp4Box): Long {
        file.seek(box.contentStart)
        val version = file.readUnsignedByte()
        val offset = if (version == 1) 20L else 12L
        file.seek(box.contentStart + offset)
        return (file.readInt().toLong() and 0xffffffffL).coerceAtLeast(1L)
    }

    private fun readTrackId(file: RandomAccessFile, box: Mp4Box): Long {
        file.seek(box.contentStart)
        val version = file.readUnsignedByte()
        val offset = if (version == 1) 20L else 12L
        file.seek(box.contentStart + offset)
        return file.readInt().toLong() and 0xffffffffL
    }

    private fun readHandlerType(file: RandomAccessFile, box: Mp4Box): String {
        file.seek(box.contentStart + 8L)
        val bytes = ByteArray(4)
        file.readFully(bytes)
        return String(bytes, Charsets.US_ASCII)
    }

    private fun patchDuration(
        file: RandomAccessFile,
        box: Mp4Box,
        duration: Long,
        kind: String
    ) {
        file.seek(box.contentStart)
        val version = file.readUnsignedByte()
        val offset = when (kind) {
            "tkhd" -> if (version == 1) 28L else 20L
            else -> if (version == 1) 24L else 16L
        }
        file.seek(box.contentStart + offset)
        if (version == 1) file.writeLong(duration) else file.writeInt(duration.coerceAtMost(0xffffffffL).toInt())
    }

    private fun durationForScale(durationMs: Long, timescale: Long): Long =
        ((durationMs * timescale) / 1000L).coerceAtLeast(1L)

    private fun readTfhdTrackId(file: RandomAccessFile, box: Mp4Box): Long {
        file.seek(box.contentStart + 4L)
        return file.readInt().toLong() and 0xffffffffL
    }

    private fun readTfdtTime(file: RandomAccessFile, box: Mp4Box): Long {
        file.seek(box.contentStart)
        val version = file.readUnsignedByte()
        file.seek(box.contentStart + 4L)
        return if (version == 1) file.readLong() else file.readInt().toLong() and 0xffffffffL
    }

    private fun copyRange(source: RandomAccessFile, destination: OutputStream, byteCount: Long) {
        val buffer = ByteArray(1024 * 1024)
        var remaining = byteCount
        while (remaining > 0L) {
            val count = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) error("MP4 檔案提前結束")
            destination.write(buffer, 0, count)
            remaining -= count
        }
    }

    private fun buildSidx(
        trackId: Long,
        timescale: Long,
        entries: List<TfraEntry>,
        moofs: List<Mp4Box>,
        mediaEnd: Long,
        totalDuration: Long
    ): ByteArray {
        val moofStarts = moofs.map { it.start }.toSet()
        val references = entries.filter { it.moofOffset in moofStarts }
        val size = 40 + references.size * 12
        val output = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)
        output.putInt(size)
        output.put("sidx".toByteArray(Charsets.US_ASCII))
        output.putInt(0x01000000) // version 1 + flags
        output.putInt(trackId.toInt())
        output.putInt(timescale.toInt())
        output.putLong(references.firstOrNull()?.time ?: 0L)
        output.putLong(0L) // sidx 緊鄰第一個 moof，因此 first_offset = 0
        output.putShort(0)
        output.putShort(references.size.toShort())
        references.forEachIndexed { index, entry ->
            val nextOffset = references.getOrNull(index + 1)?.moofOffset ?: mediaEnd
            val referencedSize = (nextOffset - entry.moofOffset)
                .coerceIn(1L, 0x7fffffffL)
            val nextTime = references.getOrNull(index + 1)?.time ?: totalDuration
            val subsegmentDuration = (nextTime - entry.time)
                .coerceIn(1L, 0xffffffffL)
            output.putInt(referencedSize.toInt())
            output.putInt(subsegmentDuration.toInt())
            output.putInt(0x90000000.toInt()) // starts_with_SAP=1, SAP_type=1, delta=0
        }
        return output.array()
    }

    private fun buildMfra(entriesByTrack: Map<Long, List<TfraEntry>>): ByteArray {
        val tfraBoxes = entriesByTrack.map { (trackId, entries) -> buildTfra(trackId, entries) }
        val totalSize = 8 + tfraBoxes.sumOf { it.size } + 16
        val output = ByteBuffer.allocate(totalSize).order(ByteOrder.BIG_ENDIAN)
        output.putInt(totalSize)
        output.put("mfra".toByteArray(Charsets.US_ASCII))
        tfraBoxes.forEach(output::put)
        output.putInt(16)
        output.put("mfro".toByteArray(Charsets.US_ASCII))
        output.putInt(0) // version + flags
        output.putInt(totalSize)
        return output.array()
    }

    private fun buildTfra(trackId: Long, entries: List<TfraEntry>): ByteArray {
        // version 1 使用 64-bit time/offset；traf/trun/sample 編號各使用 1 byte。
        val size = 8 + 16 + entries.size * 19
        val output = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)
        output.putInt(size)
        output.put("tfra".toByteArray(Charsets.US_ASCII))
        output.putInt(0x01000000) // version 1 + flags
        output.putInt(trackId.toInt())
        output.putInt(0) // length_size_of_* = 1 byte
        output.putInt(entries.size)
        entries.forEach { entry ->
            output.putLong(entry.time)
            output.putLong(entry.moofOffset)
            output.put(entry.trafNumber.toByte())
            output.put(1.toByte()) // trun number
            output.put(1.toByte()) // sample number
        }
        return output.array()
    }

    private fun buildFileName(sourceUrl: String, extension: String): String {
        val model = runCatching { Uri.parse(sourceUrl).path.orEmpty().trim('/').substringBefore('/') }
            .getOrDefault("")
            .replace(Regex("[^A-Za-z0-9_-]"), "_")
            .ifBlank { "live" }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return "Stripchat-$model-$stamp.$extension"
    }
}
