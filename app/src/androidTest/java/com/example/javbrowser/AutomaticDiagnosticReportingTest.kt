package com.example.javbrowser

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AutomaticDiagnosticReportingTest {
    @Test fun errorsUploadAutomaticallyOnlyAfterConsentAndStopImmediatelyWhenDisabled() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("diagnostic_reporting", Context.MODE_PRIVATE)
        val history = context.getSharedPreferences("local_error_diagnostics", Context.MODE_PRIVATE)
        val previous = prefs.getString("decision", null)
        val previousHistory = history.getString("reports", "[]")
        val originalSink = AutomaticDiagnosticReporting.reportSink
        val originalContextSink = AutomaticDiagnosticReporting.contextSink
        val delivered = mutableListOf<JSONObject>()
        try {
            LocalErrorDiagnostics.install(context)
            AutomaticDiagnosticReporting.reportSink = { report, fatal, error ->
                assertTrue(fatal)
                assertTrue(error is IllegalStateException)
                delivered.add(JSONObject(report.toString()))
            }
            AutomaticDiagnosticReporting.contextSink = { true }
            AutomaticDiagnosticReporting.decide(false)
            LocalErrorDiagnostics.page("https://pigav.com/video?q=fixture&token=secret", "Fixture title", "playback")
            LocalErrorDiagnostics.fatal(IllegalStateException("cookie=secret"))
            assertEquals(0, delivered.size)
            val beforeConsent = AutomaticDiagnosticReporting.capturePermit()

            AutomaticDiagnosticReporting.decide(true)
            AutomaticDiagnosticReporting.onError(JSONObject(), true, IllegalStateException("fixture"), beforeConsent)
            assertEquals(0, delivered.size)
            val oldPermit = AutomaticDiagnosticReporting.capturePermit()
            LocalErrorDiagnostics.fatal(IllegalStateException("cookie=secret"))
            assertEquals(1, delivered.size)
            assertEquals("Fixture title", delivered[0].getString("title"))
            assertEquals("fixture", delivered[0].getString("search"))
            assertTrue(delivered[0].getString("page_url").contains("token=REDACTED"))
            assertFalse(delivered[0].toString().contains("cookie=secret"))

            AutomaticDiagnosticReporting.decide(false)
            LocalErrorDiagnostics.fatal(IllegalStateException("fixture"))
            assertEquals(1, delivered.size)
            AutomaticDiagnosticReporting.decide(true)
            AutomaticDiagnosticReporting.onError(JSONObject(), true, IllegalStateException("fixture"), oldPermit)
            assertEquals(1, delivered.size)
        } finally {
            AutomaticDiagnosticReporting.decide(false)
            AutomaticDiagnosticReporting.reportSink = originalSink
            AutomaticDiagnosticReporting.contextSink = originalContextSink
            history.edit().putString("reports", previousHistory).commit()
            prefs.edit().putString("decision", previous).commit()
            if (previous == "allowed") AutomaticDiagnosticReporting.install(context)
        }
    }
}
