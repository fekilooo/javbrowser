package com.example.javbrowser

import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadRetryPolicyTest {
    @Test fun rateLimitsUseLongBackoffAndKeepWaitingOnLaterAttempts() {
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 120_000L, 120_000L),
            (0..4).map { DownloadRetryPolicy.rateLimitDelayMs(it, null) })
    }

    @Test fun honorsLongerServerDelayInSecondsOrHttpDate() {
        assertEquals(180_000L, DownloadRetryPolicy.rateLimitDelayMs(0, "180"))
        assertEquals(180_000L, DownloadRetryPolicy.rateLimitDelayMs(0,
            "Thu, 01 Jan 1970 00:03:00 GMT", 0))
    }

    @Test fun shortExpiredMalformedOrNegativeHeadersRetainBackoff() {
        for (header in listOf("2", "-1", "nonsense", "Thu, 01 Jan 1970 00:00:00 GMT")) {
            assertEquals(60_000L, DownloadRetryPolicy.rateLimitDelayMs(1, header, 60_000))
        }
    }
}
