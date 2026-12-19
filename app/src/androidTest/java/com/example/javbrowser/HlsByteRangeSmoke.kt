package com.example.javbrowser

import org.junit.Assert.*
import org.junit.Test

class HlsByteRangeSmoke {
    @Test fun parserResolvesMapAndImplicitMediaRanges() {
        val parse = VideoDownloadService::class.java.getDeclaredMethod("parseMediaPlaylist", String::class.java, String::class.java)
            .apply { isAccessible = true }
        fun parts(text: String) = parse.invoke(VideoDownloadService(), "https://fixture.test/list.m3u8", text) as List<*>
        val result = parts("""
            #EXTM3U
            #EXT-X-MAP:URI="media.mp4",BYTERANGE="100@0"
            #EXT-X-BYTERANGE:10@100
            media.mp4
            #EXT-X-BYTERANGE:15
            media.mp4
            #EXT-X-ENDLIST
        """.trimIndent())
        val ranges = result.map { it!!.javaClass.getDeclaredField("range").apply { isAccessible = true }.get(it) }
        assertEquals(listOf(HlsByteRange(0, 100), HlsByteRange(100, 10), HlsByteRange(110, 15)), ranges)
        try {
            parts("#EXTM3U\n#EXT-X-BYTERANGE:10\nother.mp4\n#EXT-X-ENDLIST")
            fail("Missing range offset must be rejected")
        } catch (expected: java.lang.reflect.InvocationTargetException) {
            assertTrue(expected.cause is java.io.IOException)
        }
    }
}
