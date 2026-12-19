package com.example.javbrowser

import org.junit.Assert.*
import org.junit.Test

class TelemetrySiteTest {
    @Test fun onlyClosedSiteIdentifiersAreReported() {
        assertEquals(TelemetrySite.PIGAV, TelemetrySite.fromUrl("https://pigav.com/private-title?q=secret"))
        assertEquals(TelemetrySite.STRIPCHAT, TelemetrySite.fromUrl("https://zt.stripchat.com/private-room"))
        assertEquals(TelemetrySite.JAVRATE, TelemetrySite.fromUrl("https://www.javrate.com/watch?token=secret"))
        assertEquals(TelemetrySite.ROU, TelemetrySite.fromUrl("https://rouvb1.xyz/v/private"))
    }
    @Test fun unknownHostsAndLookalikesNeverBecomeTelemetryValues() {
        for (url in listOf("https://pigav.com.example.org/private", "https://pigav.com@evil.test/",
            "https://arbitrary-sensitive-site.example/", "not a url", "about:blank")) {
            assertEquals(TelemetrySite.OTHER, TelemetrySite.fromUrl(url))
        }
        assertEquals(TelemetrySite.LOCAL, TelemetrySite.fromUrl("content://media/private/123"))
    }
}
