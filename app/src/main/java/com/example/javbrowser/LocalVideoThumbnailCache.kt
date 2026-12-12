package com.example.javbrowser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Size
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 本地影片多階段容錯縮圖擷取與磁碟快取：
 * - 支援 `setDataSource(context, uri)` 與 `ParcelFileDescriptor` 雙路徑開啟，相容 MediaStore / SAF / file://
 * - 依片長掃描多個時間點並自動避開純黑、異常綠屏或單色失效影格
 * - 若 `MediaMetadataRetriever` 全失敗，於 Android 10+ 退回 `ContentResolver.loadThumbnail` 補救
 */
object LocalVideoThumbnailCache {

    private const val CACHE_DIR_NAME = "download_video_thumbs"
    private const val MAX_EDGE_PX = 480
    private const val MIN_VALID_THUMB_BYTES = 512L

    private val extractExecutor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "jav-video-thumb").apply {
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    private val pendingCallbacks = ConcurrentHashMap<String, MutableList<(File?) -> Unit>>()
    private val failedKeys = ConcurrentHashMap.newKeySet<String>()

    fun cachedFile(context: Context, uri: Uri, fileSizeBytes: Long): File? {
        val file = targetFile(context.applicationContext, cacheKey(uri, fileSizeBytes))
        return file.takeIf { it.isFile && it.length() > MIN_VALID_THUMB_BYTES }
    }

    fun clearForUri(context: Context, uri: Uri, fileSizeBytes: Long) {
        val key = cacheKey(uri, fileSizeBytes)
        failedKeys.remove(key)
        runCatching { targetFile(context.applicationContext, key).delete() }
    }

    fun clearAll(context: Context) {
        failedKeys.clear()
        val dir = cacheDir(context.applicationContext)
        runCatching {
            dir.listFiles()?.forEach { file ->
                runCatching { file.delete() }
            }
        }
    }

    fun extractAsync(
        context: Context,
        uri: Uri,
        fileSizeBytes: Long,
        force: Boolean = false,
        onReady: (File?) -> Unit
    ) {
        val appContext = context.applicationContext
        val key = cacheKey(uri, fileSizeBytes)

        if (force) {
            failedKeys.remove(key)
            runCatching { targetFile(appContext, key).delete() }
        } else {
            val existing = cachedFile(appContext, uri, fileSizeBytes)
            if (existing != null) {
                onReady(existing)
                return
            }
            if (failedKeys.contains(key)) {
                onReady(null)
                return
            }
        }

        var shouldSubmit = false
        synchronized(pendingCallbacks) {
            val list = pendingCallbacks[key]
            if (list == null) {
                pendingCallbacks[key] = mutableListOf(onReady)
                shouldSubmit = true
            } else {
                list.add(onReady)
            }
        }
        if (!shouldSubmit) return

        extractExecutor.execute {
            var resultFile: File? = null
            try {
                if (!force) {
                    resultFile = cachedFile(appContext, uri, fileSizeBytes)
                }
                if (resultFile == null) {
                    val bitmap = extractBitmap(appContext, uri)
                    if (bitmap != null) {
                        try {
                            resultFile = saveBitmapAtomically(appContext, key, bitmap)
                        } finally {
                            if (!bitmap.isRecycled) bitmap.recycle()
                        }
                    }
                }
                if (resultFile != null) {
                    failedKeys.remove(key)
                } else {
                    failedKeys.add(key)
                }
            } catch (_: Throwable) {
                failedKeys.add(key)
                resultFile = null
            }

            val callbacks = synchronized(pendingCallbacks) {
                pendingCallbacks.remove(key).orEmpty()
            }
            callbacks.forEach { cb ->
                runCatching { cb(resultFile) }
            }
        }
    }

    private fun extractBitmap(context: Context, uri: Uri): Bitmap? {
        // 階段 A：MediaMetadataRetriever（先 URI 再 FileDescriptor 雙路徑）
        extractViaRetriever(context, uri, useFileDescriptor = false)?.let { return it }
        extractViaRetriever(context, uri, useFileDescriptor = true)?.let { return it }

        // 階段 B：Android 10+ 系統縮圖備援
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val sysThumb = runCatching {
                context.contentResolver.loadThumbnail(uri, Size(MAX_EDGE_PX, MAX_EDGE_PX), null)
            }.getOrNull()
            if (sysThumb != null && sysThumb.width > 0 && sysThumb.height > 0) {
                return sysThumb
            }
        }
        return null
    }

    private fun extractViaRetriever(
        context: Context,
        uri: Uri,
        useFileDescriptor: Boolean
    ): Bitmap? {
        val retriever = MediaMetadataRetriever()
        var pfd: android.os.ParcelFileDescriptor? = null
        var fallbackBitmap: Bitmap? = null
        try {
            if (useFileDescriptor) {
                pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
                retriever.setDataSource(pfd.fileDescriptor)
            } else {
                retriever.setDataSource(context, uri)
            }

            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L

            val candidateTimesUs = when {
                durationMs > 4000L -> longArrayOf(
                    3_000_000L,
                    durationMs * 250L,
                    durationMs * 500L,
                    1_000_000L,
                    0L,
                    -1L
                )
                durationMs in 1L..4000L -> longArrayOf(
                    durationMs * 500L,
                    durationMs * 250L,
                    0L,
                    -1L
                )
                else -> longArrayOf(
                    2_000_000L,
                    0L,
                    -1L
                )
            }

            for (timeUs in candidateTimesUs) {
                val frame = grabFrame(retriever, timeUs) ?: continue
                if (frame.width <= 0 || frame.height <= 0) {
                    frame.recycle()
                    continue
                }
                if (!isBadFrame(frame)) {
                    fallbackBitmap?.let { if (!it.isRecycled) it.recycle() }
                    fallbackBitmap = null
                    return frame
                }
                if (fallbackBitmap == null) {
                    fallbackBitmap = frame
                } else {
                    frame.recycle()
                }
            }
            val result = fallbackBitmap
            fallbackBitmap = null
            return result
        } catch (_: Throwable) {
            fallbackBitmap?.let { if (!it.isRecycled) it.recycle() }
            return null
        } finally {
            runCatching { retriever.release() }
            runCatching { pfd?.close() }
        }
    }

    private fun grabFrame(retriever: MediaMetadataRetriever, timeUs: Long): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val sync = runCatching {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    MAX_EDGE_PX,
                    MAX_EDGE_PX
                )
            }.getOrNull()
            if (sync != null) return sync
            if (timeUs >= 0L) {
                val exact = runCatching {
                    retriever.getScaledFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                        MAX_EDGE_PX,
                        MAX_EDGE_PX
                    )
                }.getOrNull()
                if (exact != null) return exact
            }
        }
        return runCatching {
            if (timeUs < 0L) retriever.frameAtTime
            else retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
        }.getOrNull()
    }

    /**
     * 8×8 取樣檢測異常影格（純黑、綠屏或單色無效幀），以優先挑選正常畫面。
     */
    private fun isBadFrame(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 8 || h < 8) return true
        val stepX = (w / 8).coerceAtLeast(1)
        val stepY = (h / 8).coerceAtLeast(1)

        var total = 0
        var sumLuma = 0.0
        var minLuma = 255
        var maxLuma = 0
        var greenDominant = 0

        for (yIdx in 0 until 8) {
            val y = (yIdx * stepY + stepY / 2).coerceIn(0, h - 1)
            for (xIdx in 0 until 8) {
                val x = (xIdx * stepX + stepX / 2).coerceIn(0, w - 1)
                val pixel = bitmap.getPixel(x, y)
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)
                val luma = (299 * r + 587 * g + 114 * b) / 1000
                sumLuma += luma
                if (luma < minLuma) minLuma = luma
                if (luma > maxLuma) maxLuma = luma
                if (g > 85 && g > r * 1.45 && g > b * 1.45) {
                    greenDominant++
                }
                total++
            }
        }
        if (total == 0) return true
        val avgLuma = sumLuma / total
        if (avgLuma < 14.0) return true
        if (greenDominant * 100 / total >= 65) return true
        if ((maxLuma - minLuma) < 10) return true
        return false
    }

    private fun saveBitmapAtomically(context: Context, key: String, source: Bitmap): File? {
        var scaled = source
        val largest = maxOf(source.width, source.height)
        if (largest > MAX_EDGE_PX) {
            val ratio = MAX_EDGE_PX.toFloat() / largest
            scaled = Bitmap.createScaledBitmap(
                source,
                (source.width * ratio).toInt().coerceAtLeast(1),
                (source.height * ratio).toInt().coerceAtLeast(1),
                true
            )
        }
        return try {
            val target = targetFile(context, key)
            val tmp = File(cacheDir(context), "$key.tmp")
            FileOutputStream(tmp).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
                out.flush()
            }
            if (tmp.length() > MIN_VALID_THUMB_BYTES) {
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) tmp.copyTo(target, overwrite = true)
                target.setLastModified(System.currentTimeMillis())
                tmp.delete()
                target
            } else {
                tmp.delete()
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            if (scaled !== source && !scaled.isRecycled) scaled.recycle()
        }
    }

    private fun cacheDir(context: Context): File =
        File(context.cacheDir, CACHE_DIR_NAME).apply { if (!exists()) mkdirs() }

    private fun targetFile(context: Context, key: String): File =
        File(cacheDir(context), "$key.jpg")

    private fun cacheKey(uri: Uri, fileSizeBytes: Long): String {
        val raw = "${uri}|$fileSizeBytes"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
