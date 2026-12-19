package com.example.javbrowser

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class HlsByteRangeTest {
    @Test fun parsesExplicitAndImplicitOffsets() {
        val first = HlsByteRange.parse("10@4", null)
        assertEquals("bytes=4-13", first.header)
        assertEquals(HlsByteRange(14, 5), HlsByteRange.parse("5", first.offset + first.length))
    }
    @Test fun rejectsMissingOffsetsZeroLengthsAndOverflow() {
        for (text in listOf("12", "0@0", "-1@0", "4@9223372036854775806", "999999999999999999999@0")) {
            assertThrows(IOException::class.java) { HlsByteRange.parse(text, null) }
        }
    }
    @Test fun verifiesPartialResponseAndExactBody() {
        val range = HlsByteRange(4, 3)
        range.validateResponse(206, "bytes 4-6/100")
        assertArrayEquals(byteArrayOf(1, 2, 3), range.read(byteArrayOf(1, 2, 3).inputStream()))
        assertThrows(IOException::class.java) { range.validateResponse(200, null) }
        assertThrows(IOException::class.java) { range.validateResponse(206, "bytes 5-7/100") }
        assertThrows(IOException::class.java) { range.read(byteArrayOf(1, 2).inputStream()) }
        assertThrows(IOException::class.java) { range.read(byteArrayOf(1, 2, 3, 4).inputStream()) }
    }
}
