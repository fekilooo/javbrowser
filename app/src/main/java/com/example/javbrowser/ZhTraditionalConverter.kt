package com.example.javbrowser

import com.github.houbb.opencc4j.util.ZhConverterUtil

/**
 * 離線簡體中文轉繁體中文（台灣常用詞微調）工具。
 * 供 JavDB 榜單標題、演員、片商、標籤、觀眾短評統一轉換為繁體中文。
 */
object ZhTraditionalConverter {
    private val twPhraseReplacements = listOf(
        "視頻" to "影片",
        "在線" to "線上",
        "軟件" to "軟體",
        "默認" to "預設",
        "質量" to "品質",
        "高清" to "高畫質",
        "分鍾" to "分鐘",
        "分鐘" to "分鐘",
        "個文件" to "個檔案",
        "網絡" to "網路",
        "信息" to "資訊",
        "評論" to "評論",
    )

    fun toTraditional(text: String): String {
        if (text.isBlank()) return text
        val converted = runCatching { ZhConverterUtil.toTraditional(text) }.getOrDefault(text)
        var out = converted
        for ((src, dst) in twPhraseReplacements) {
            if (out.contains(src)) {
                out = out.replace(src, dst)
            }
        }
        return out
    }
}
