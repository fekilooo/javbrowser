package com.example.javbrowser

/** Diagnostics only: constant-size prefix checks, bounded logs, no queued work. */
internal class WebConsoleDiagnostics {
    private var lastSampleMs: Long? = null

    fun sample(nowMs: Long, message: () -> String): String? {
        val previous = lastSampleMs
        if (previous != null && nowMs >= previous && nowMs - previous < 250L) return null
        lastSampleMs = nowMs
        val text = message()
        return if (text.startsWith("[STRIPCHAT_HLS]", ignoreCase = true)) text.take(512) else null
    }
}
