package com.example.javbrowser

import fi.iki.elonen.NanoHTTPD
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadRateLimitSmoke {
    @Test fun proxyPreserves429AndRetryAfterWithAndWithoutBody() {
        for (body in listOf("limited", "")) {
            val upstream = object : NanoHTTPD("127.0.0.1", 0) {
                override fun serve(session: IHTTPSession): Response =
                    newFixedLengthResponse(Response.Status.lookup(429), "text/plain", body).apply {
                        addHeader("Retry-After", "180")
                    }
            }
            val proxy = VideoProxyServer()
            try {
                upstream.start()
                proxy.start()
                val url = proxy.buildProxyUrl("http://127.0.0.1:${upstream.listeningPort}/segment.ts", "", "")
                val connection = URL(url).openConnection() as HttpURLConnection
                try {
                    assertEquals(429, connection.responseCode)
                    assertEquals("180", connection.getHeaderField("Retry-After"))
                    assertEquals(body, connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty())
                } finally { connection.disconnect() }
            } finally { proxy.stop(); upstream.stop() }
        }
    }
}
