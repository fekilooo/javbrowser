package com.example.javbrowser

import java.io.IOException
import java.io.InputStream

internal data class HlsByteRange(val offset: Long, val length: Long) {
    init {
        require(offset >= 0 && length > 0 && length <= Int.MAX_VALUE && offset <= Long.MAX_VALUE - length)
    }
    val end: Long get() = offset + length - 1
    val header: String get() = "bytes=$offset-$end"

    fun validateResponse(status: Int, contentRange: String?) {
        val match = Regex("bytes (\\d+)-(\\d+)/(?:\\d+|\\*)", RegexOption.IGNORE_CASE)
            .matchEntire(contentRange?.trim().orEmpty())
        if (status != 206 || match == null || match.groupValues[1].toLongOrNull() != offset ||
            match.groupValues[2].toLongOrNull() != end) {
            throw IOException("伺服器未正確回傳 HLS 指定範圍（HTTP $status）")
        }
    }

    fun read(input: InputStream): ByteArray {
        val result = ByteArray(length.toInt())
        var count = 0
        while (count < result.size) {
            val n = input.read(result, count, result.size - count)
            if (n < 0) throw IOException("HLS 範圍資料不完整")
            if (n > 0) count += n
        }
        if (input.read() != -1) throw IOException("HLS 範圍資料超出預期長度")
        return result
    }

    companion object {
        fun parse(value: String, implicitOffset: Long?): HlsByteRange {
            val match = Regex("(\\d+)(?:@(\\d+))?").matchEntire(value.trim())
                ?: throw IOException("無法解析 HLS 範圍")
            val length = match.groupValues[1].toLongOrNull() ?: throw IOException("HLS 範圍過大")
            val offset = match.groupValues[2].takeIf { it.isNotEmpty() }?.toLongOrNull()
                ?: if (match.groupValues[2].isEmpty()) implicitOffset else null
            return try { HlsByteRange(offset ?: throw IOException("HLS 範圍缺少起始位置"), length) }
                catch (e: IllegalArgumentException) { throw IOException("HLS 範圍無效", e) }
        }
    }
}
