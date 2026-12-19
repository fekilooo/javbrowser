package com.example.javbrowser

import org.junit.Assert.*
import org.junit.Test

class WebConsoleDiagnosticsTest {
    @Test fun boundsHugeMessagesAndRequiresTheDiagnosticPrefix() {
        val diagnostics = WebConsoleDiagnostics()
        assertNull(diagnostics.sample(0) { "x".repeat(1_000_000) + "STRIPCHAT_HLS" })
        assertEquals(512, diagnostics.sample(250) { "[stripchat_hls]" + "x".repeat(1_000_000) }!!.length)
    }
    @Test fun consoleFloodDoesNotEvenReadSkippedMessages() {
        val diagnostics = WebConsoleDiagnostics()
        var reads = 0
        repeat(10_000) { diagnostics.sample(1) { reads++; "[STRIPCHAT_HLS] fixture" } }
        assertEquals(1, reads)
        assertNotNull(diagnostics.sample(251) { reads++; "[STRIPCHAT_HLS] fixture" })
        assertEquals(2, reads)
    }
    @Test fun clockResetDoesNotPermanentlySuppressDiagnostics() {
        val diagnostics = WebConsoleDiagnostics()
        diagnostics.sample(500) { "ignored" }
        assertNotNull(diagnostics.sample(0) { "[STRIPCHAT_HLS] fixture" })
    }
}
