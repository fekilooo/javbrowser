package com.example.javbrowser

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Bounded local backoff; a server's longer Retry-After always takes precedence. */
internal object DownloadRetryPolicy {
    fun rateLimitDelayMs(attempt: Int, retryAfter: String?, nowMs: Long = System.currentTimeMillis()): Long {
        val backoff = 30_000L shl attempt.coerceIn(0, 2)
        val value = retryAfter?.trim().orEmpty()
        val seconds = value.toLongOrNull()?.takeIf { it >= 0 }
        val serverDelay = if (seconds != null) {
            seconds.coerceAtMost(Long.MAX_VALUE / 1000) * 1000
        } else {
            runCatching {
                val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                    isLenient = false
                }
                ((format.parse(value)?.time ?: nowMs) - nowMs).coerceAtLeast(0)
            }.getOrDefault(0L)
        }
        return maxOf(backoff, serverDelay)
    }
}
