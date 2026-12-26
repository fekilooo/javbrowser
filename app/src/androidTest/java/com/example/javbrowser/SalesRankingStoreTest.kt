package com.example.javbrowser

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class SalesRankingStoreTest {
    private val base = InstrumentationRegistry.getInstrumentation().targetContext
    private val testPrefs = "sales_ranking_store_instrumentation_fixture"
    private val context = object : ContextWrapper(base) {
        override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences(testPrefs, mode)
    }

    @After fun cleanup() { base.getSharedPreferences(testPrefs, Context.MODE_PRIVATE).edit().clear().commit() }

    private fun section(month: String, captured: Long) = SalesSection("mgs", "MGS", SalesCategory.ONLINE, "$month 整月", "", "https://source.test/$month",
        listOf(SalesItem(3, "fixture")), sourceName = "fixture source", scope = "scope", method = "method", sourceDate = "2026-12-01", capturedAt = captured, month = month)

    @Test fun roundTripKeepsProvenanceAndFirstMonthlyCapture() {
        cleanup()
        val original = section("2026-11", 1000)
        SalesRankingRepository.saveCache(context, listOf(original))
        assertEquals(original, SalesRankingRepository.loadCache(context)!!.first.single())
        SalesRankingRepository.saveCache(context, listOf(original.copy(capturedAt = 2000)))
        assertEquals(2000L, SalesRankingRepository.loadCache(context)!!.first.single().capturedAt)
        assertEquals(1000L, SalesRankingRepository.loadHistory(context).single().capturedAt)
        val failed = original.copy(error = "HTTP 503")
        SalesRankingRepository.saveCache(context, listOf(failed))
        assertEquals("HTTP 503", SalesRankingRepository.loadCache(context)!!.first.single().error)
        assertEquals(original, SalesRankingRepository.loadHistory(context).single())
    }

    @Test fun separateMonthsAreRetainedWithoutInventingUnknownPeriods() {
        cleanup()
        SalesRankingRepository.saveCache(context, listOf(section("2026-10", 1000)))
        SalesRankingRepository.saveCache(context, listOf(section("2026-11", 2000)))
        SalesRankingRepository.saveCache(context, listOf(section("", 3000)))
        assertEquals(listOf("2026-11", "2026-10"), SalesRankingRepository.loadHistory(context).map { it.month })
    }
}
