package com.example.javbrowser

import org.junit.Assert.*
import org.junit.Test

class DiagnosticPageTest {
    @Test fun retainsPageAndSearchButRemovesCredentialParameters() {
        val safe = DiagnosticPage.url("https://user:pass@pigav.com/video?q=test&token=secret&api_key=private#secret")
        assertEquals("https://pigav.com/video?q=test&token=REDACTED&api_key=REDACTED", safe)
        assertEquals("test", DiagnosticPage.search(safe))
        assertEquals("test", DiagnosticPage.search(DiagnosticPage.url("https://example.org/search?keyword=test&auth=secret")))
    }
    @Test fun excludesAccountFlowsLocalFilesAndMalformedUrls() {
        assertEquals("https://example.org/", DiagnosticPage.url("https://example.org/reset-password/private-code?token=123"))
        assertEquals("", DiagnosticPage.url("file:///private/name"))
        assertEquals("", DiagnosticPage.url("not a URL"))
        assertEquals("繁體搜尋", DiagnosticPage.search("https://example.org/search?wd=%E7%B9%81%E9%AB%94%E6%90%9C%E5%B0%8B"))
    }
}
