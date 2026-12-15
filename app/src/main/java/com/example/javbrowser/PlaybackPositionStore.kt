package com.example.javbrowser

import android.content.Context
import org.json.JSONObject
import java.net.URI

/**
 * 播放器斷點續播的純 Kotlin 判斷邏輯（供 JVM 單元測試與 Android 端共用）。
 */
internal object PlaybackResumePolicy {
    const val MIN_DURATION_SEC = 25.0
    const val MIN_SAVE_SEC = 5.0
    const val COMPLETE_RATIO = 0.96
    const val COMPLETE_REMAINING_SEC = 12.0

    fun shouldSave(positionSec: Double, durationSec: Double): Boolean {
        if (!positionSec.isFinite() || !durationSec.isFinite()) return false
        if (durationSec < MIN_DURATION_SEC) return false
        if (positionSec < MIN_SAVE_SEC) return false
        return !isCompleted(positionSec, durationSec)
    }

    fun isCompleted(positionSec: Double, durationSec: Double): Boolean {
        if (!positionSec.isFinite() || !durationSec.isFinite() || durationSec <= 0.0) return false
        val remaining = durationSec - positionSec
        return (positionSec / durationSec) >= COMPLETE_RATIO || remaining <= COMPLETE_REMAINING_SEC
    }

    fun normalizeKey(pageUrl: String, videoUrl: String): String {
        val cleanPage = pageUrl.trim()
        if (cleanPage.isNotEmpty() && !cleanPage.startsWith("http://127.0.0.1", ignoreCase = true)) {
            return cleanPage.substringBefore('#').trim()
        }
        val cleanVideo = videoUrl.trim()
        if (cleanVideo.isEmpty()) return ""
        if (cleanVideo.startsWith("content://", ignoreCase = true) ||
            cleanVideo.startsWith("file://", ignoreCase = true)
        ) {
            return cleanVideo
        }
        return try {
            val uri = URI(cleanVideo)
            if (uri.scheme.isNullOrBlank() || uri.host.isNullOrBlank()) {
                cleanVideo.substringBefore('?').substringBefore('#')
            } else {
                val portPart = if (uri.port > 0) ":${uri.port}" else ""
                val pathPart = uri.rawPath.orEmpty()
                "${uri.scheme.lowercase()}://${uri.host.lowercase()}$portPart$pathPart"
            }
        } catch (_: Exception) {
            cleanVideo.substringBefore('?').substringBefore('#')
        }
    }
}

/**
 * 一般內建播放器影片觀看進度記憶儲存庫（最多保留最近 200 筆）。
 */
object PlaybackPositionStore {
    private const val PREFS_NAME = "internal_player_resume_v1"
    private const val KEY_ENTRIES = "entries"
    private const val MAX_ENTRIES = 200

    @Synchronized
    fun getPosition(context: Context, key: String): Double {
        val cleanKey = key.trim()
        if (cleanKey.isEmpty()) return 0.0
        val root = readRoot(context)
        val entry = root.optJSONObject(cleanKey) ?: return 0.0
        val pos = entry.optDouble("position", 0.0)
        val dur = entry.optDouble("duration", 0.0)
        return if (PlaybackResumePolicy.shouldSave(pos, dur)) pos else 0.0
    }

    @Synchronized
    fun savePosition(context: Context, key: String, positionSec: Double, durationSec: Double) {
        val cleanKey = key.trim()
        if (cleanKey.isEmpty()) return
        val root = readRoot(context)
        if (PlaybackResumePolicy.isCompleted(positionSec, durationSec)) {
            if (root.has(cleanKey)) {
                root.remove(cleanKey)
                writeRoot(context, root)
            }
            return
        }
        if (!PlaybackResumePolicy.shouldSave(positionSec, durationSec)) return

        root.put(
            cleanKey,
            JSONObject()
                .put("position", positionSec)
                .put("duration", durationSec)
                .put("updatedAt", System.currentTimeMillis())
        )
        trimIfNeeded(root)
        writeRoot(context, root)
    }

    @Synchronized
    fun clearPosition(context: Context, key: String) {
        val cleanKey = key.trim()
        if (cleanKey.isEmpty()) return
        val root = readRoot(context)
        if (root.has(cleanKey)) {
            root.remove(cleanKey)
            writeRoot(context, root)
        }
    }

    private fun readRoot(context: Context): JSONObject {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ENTRIES, "{}") ?: "{}"
        return runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
    }

    private fun writeRoot(context: Context, root: JSONObject) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ENTRIES, root.toString())
            .apply()
    }

    private fun trimIfNeeded(root: JSONObject) {
        if (root.length() <= MAX_ENTRIES) return
        val items = mutableListOf<Pair<String, Long>>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val updatedAt = root.optJSONObject(k)?.optLong("updatedAt", 0L) ?: 0L
            items.add(k to updatedAt)
        }
        items.sortBy { it.second }
        val toRemove = items.size - MAX_ENTRIES
        for (i in 0 until toRemove) {
            root.remove(items[i].first)
        }
    }
}
