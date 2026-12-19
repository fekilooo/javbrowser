package com.example.javbrowser

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class LocalDiagnosticsTest {
    @Test fun crashSnapshotRetainsPageTitleAndSearchButNotErrorSecrets() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("local_error_diagnostics", android.content.Context.MODE_PRIVATE)
        val before = prefs.getString("reports", "[]")
        try {
            LocalErrorDiagnostics.install(context)
            LocalErrorDiagnostics.page("https://pigav.com/video?q=繁體搜尋&token=private-token", "測試片名", "playback")
            LocalErrorDiagnostics.fatal(IllegalStateException("cookie=private-cookie"))
            val report = LocalErrorDiagnostics.list().getJSONObject(0)
            assertEquals("測試片名", report.getString("title"))
            assertEquals("繁體搜尋", report.getString("search"))
            assertEquals("playback", report.getString("operation"))
            assertEquals("fatal", report.getString("failure"))
            assertTrue(report.getString("page_url").contains("token=REDACTED"))
            assertFalse(report.toString().contains("private-token"))
            assertFalse(report.toString().contains("private-cookie"))
            assertTrue(report.has("network"))
        } finally { prefs.edit().putString("reports", before).commit() }
    }
}
