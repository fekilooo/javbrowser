package com.example.javbrowser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Stripchat 多播「常用組合（Preset）」儲存庫。
 */
object StripchatMultiPresetStore {
    private const val PREFS_NAME = "stripchat_multi_presets_v1"
    private const val KEY_PRESETS = "presets"
    private const val MAX_PRESETS = 30

    data class PresetTarget(
        val url: String,
        val title: String,
        val username: String,
    )

    data class MultiPreset(
        val id: String,
        val name: String,
        val gridMode: Int,
        val stageMode: Boolean,
        val targets: List<PresetTarget>,
        val createdAtMs: Long,
    )

    @Synchronized
    fun listPresets(context: Context): List<MultiPreset> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PRESETS, "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrElse { JSONArray() }
        val result = ArrayList<MultiPreset>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            val name = obj.optString("name").trim()
            if (id.isEmpty() || name.isEmpty()) continue
            val tArr = obj.optJSONArray("targets") ?: continue
            val targets = ArrayList<PresetTarget>(tArr.length())
            for (j in 0 until tArr.length()) {
                val tObj = tArr.optJSONObject(j) ?: continue
                val url = tObj.optString("url").trim()
                val username = tObj.optString("username").trim()
                val title = tObj.optString("title").trim().ifBlank { username }
                if (url.isNotEmpty() && username.isNotEmpty()) {
                    targets.add(PresetTarget(url = url, title = title, username = username))
                }
            }
            if (targets.isEmpty()) continue
            result.add(
                MultiPreset(
                    id = id,
                    name = name,
                    gridMode = obj.optInt("gridMode", 4).coerceIn(2, 9),
                    stageMode = obj.optBoolean("stageMode", false),
                    targets = targets,
                    createdAtMs = obj.optLong("createdAtMs", 0L),
                )
            )
        }
        return result.sortedByDescending { it.createdAtMs }
    }

    @Synchronized
    fun savePreset(
        context: Context,
        name: String,
        gridMode: Int,
        stageMode: Boolean,
        targets: List<PresetTarget>,
    ): MultiPreset {
        val cleanName = name.trim().ifBlank { "多播組合" }
        val now = System.currentTimeMillis()
        val preset = MultiPreset(
            id = UUID.randomUUID().toString(),
            name = cleanName,
            gridMode = gridMode.coerceIn(2, 9),
            stageMode = stageMode,
            targets = targets,
            createdAtMs = now,
        )
        val current = listPresets(context).toMutableList()
        current.add(0, preset)
        writePresets(context, current.take(MAX_PRESETS))
        return preset
    }

    @Synchronized
    fun deletePreset(context: Context, id: String) {
        val cleanId = id.trim()
        if (cleanId.isEmpty()) return
        val filtered = listPresets(context).filterNot { it.id == cleanId }
        writePresets(context, filtered)
    }

    private fun writePresets(context: Context, presets: List<MultiPreset>) {
        val arr = JSONArray()
        presets.forEach { preset ->
            val tArr = JSONArray()
            preset.targets.forEach { t ->
                tArr.put(
                    JSONObject()
                        .put("url", t.url)
                        .put("title", t.title)
                        .put("username", t.username)
                )
            }
            arr.put(
                JSONObject()
                    .put("id", preset.id)
                    .put("name", preset.name)
                    .put("gridMode", preset.gridMode)
                    .put("stageMode", preset.stageMode)
                    .put("createdAtMs", preset.createdAtMs)
                    .put("targets", tArr)
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PRESETS, arr.toString())
            .apply()
    }
}
