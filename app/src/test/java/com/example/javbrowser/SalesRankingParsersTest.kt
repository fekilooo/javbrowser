package com.example.javbrowser

import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class SalesRankingParsersTest {
    private fun doc(html: String, url: String = "https://example.test/ranking/") = Jsoup.parse(html, url)

    @Test fun newestMonthWinsOverPinnedArticleOrderAndUnrelatedWeeklyLinks() {
        val page = doc("""
            <a href="/ranking/mgs-2026-06/">2026年06月 MGS動画 月間ランキング</a>
            <a href="/ranking/weekly/">2026年12月 MGS動画 週間ランキング</a>
            <a href="/ranking/mgs-2026-11/">2026年11月 MGS動画 月間ランキング TOP10</a>
            <a href="https://other.test/mgs-2027-01/">2027年01月 MGS動画 月間ランキング</a>
            <a href="/ranking/mgs-2026-10/">2026年10月 MGS動画 月間ランキング</a>
        """)
        assertEquals("https://example.test/ranking/mgs-2026-11/", SalesRankingParsers.newestLink(page) { it.text().contains("MGS動画 月間ランキング") })
    }

    @Test fun publishedArticleDateResolvesAnnouncementWithoutYearInTitle() {
        val page = doc("""
            <article><h2><a href="/old/">信長書店グループDVDランキング（11月発表）</a></h2><span class="date">2026年11月1日</span></article>
            <article><h2><a href="/new/">信長書店グループDVDランキング（12月発表）</a></h2><span class="date">2026年12月1日</span></article>
        """)
        assertEquals("https://example.test/new/", SalesRankingParsers.newestLink(page) { it.text().contains("DVDランキング") })
    }

    @Test fun modernMgsCardsKeepRankLazyCoverAndOfficialProductLink() {
        val page = doc("""
            <h1>2026年11月 MGS動画 月間ランキング TOP10</h1><time class="c-postTimes__posted" datetime="2026-12-01"></time>
            <h2 class="wp-block-heading"><mark><span>3位</span></mark> 演員甲（300MIUM-1456）</h2>
            <div class="wp-block-columns"><img src="data:image/gif;base64,AAAA" data-src="https://images.test/cover.jpg">
            <p>測試作品</p><p>品番：300MIUM-1456</p><p>メーカー：測試片商</p>
            <a href="https://www.mgstage.com/product/product_detail/300MIUM-1456/">MGSで見る</a></div>
        """)
        val result = SalesRankingParsers.mgs(page)
        assertEquals("2026-11", result.month)
        assertEquals("2026-12-01", result.sourceDate)
        assertEquals(3, result.items.single().rank)
        assertEquals("300MIUM-1456", result.items.single().code)
        assertEquals("https://images.test/cover.jpg", result.items.single().imageUrl)
        assertEquals("測試片商", result.items.single().maker)
        assertTrue(result.method.contains("不宣稱完整 50 名"))
    }

    @Test fun legacyMgsTableRemainsSupportedWithoutInventedRanks() {
        val page = doc("""
            <h1>2026年10月 MGS動画 月間ランキング</h1><table class="product-data-table"><tbody>
            <tr><td><img src="/cover.jpg"></td><td>7位<a href="https://www.mgstage.com/product/product_detail/ABF-123/">作品甲</a></td><td>演員甲</td><td>ABF-123</td></tr>
            <tr><td></td><td>廣告</td><td></td><td></td></tr></tbody></table>
        """)
        assertEquals(listOf(7), SalesRankingParsers.mgs(page).items.map { it.rank })
    }

    @Test fun fanzaSeparatesAllFourScopesAndMergesOnlyEditionPairsWithoutRenumbering() {
        fun item(rank: Int, title: String, amateur: Boolean = false): String = """
            <li class="work"><span class="position">$rank</span><h3><a href="https://video.dmm.co.jp/${if (amateur) "amateur" else "av"}/content/?id=test$rank">$title</a></h3></li>
        """
        // Links use the same source affiliate wrapper as the live page.
        fun wrapped(s: String): String = s.replace("href=\"https://video.dmm.co.jp/", "href=\"https://al.fanza.co.jp/?lurl=https%3A%2F%2Fvideo.dmm.co.jp%2F")
        val page = doc("<h1>2026年11月 FANZA月間AVランキング</h1><p>月末までの180日間に発売された作品 · 総合評価順</p><ol>" + wrapped(
            item(1, "作品甲 AVデビュー") + item(2, "【特典映像収録版】作品甲 AVデビュー") +
                item(3, "【VR】作品乙") + item(6, "作品丙 総集編") + item(1, "素人甲", true) + item(4, "【VR】素人乙", true)) + "</ol>")
        val sections = SalesRankingParsers.fanza(page)
        assertEquals(listOf(1, 6), sections[0].items.map { it.rank })
        assertEquals(listOf(1), sections[1].items.map { it.rank })
        assertEquals(listOf(3), sections[2].items.map { it.rank })
        assertEquals(listOf(4), sections[3].items.map { it.rank })
        assertTrue(sections[0].items.first().detail.contains("普通版＋特典版合併"))
        assertTrue(sections[0].items.last().detail.contains("總集編"))
        assertTrue(sections[0].method.contains("非官方整月銷量"))
        assertTrue(sections[0].period.contains("180"))
    }

    @Test fun tokyoDoesNotUseProductReleaseMonthAsStatisticsPeriod() {
        val page = doc("""
            <section id="sec1"><div class="rows"><div class="list"><div class="ranking rank1"><img src="/ranking1.svg"></div>
            <div class="body"><div class="title">作品甲</div><dl><dt>発 売 日</dt><dd>2026/11/21</dd></dl></div></div></div></section>
        """)
        val result = SalesRankingParsers.tokyo(page)
        assertEquals("來源未標期間", result.period)
        assertEquals("", result.month)
        assertEquals(1, result.items.single().rank)
    }

    @Test fun failurePreservesOriginalCaptureAndPeriodInsteadOfStampingOldDataAsFresh() {
        val old = SalesSection("mgs", "舊資料", SalesCategory.ONLINE, "2026-10", "", "https://source.test/old", listOf(SalesItem(1, "作品甲")), capturedAt = 1000, month = "2026-10")
        val failed = old.copy(items = emptyList(), capturedAt = 9000, period = "2026-11", month = "2026-11", error = "HTTP 503")
        val result = SalesRankingParsers.preservePrevious(failed, old)
        assertEquals(1000L, result.capturedAt)
        assertEquals("2026-10", result.period)
        assertEquals(old.items, result.items)
        assertEquals("HTTP 503", result.error)
        assertEquals(failed, SalesRankingParsers.preservePrevious(failed, null))
        val regression = SalesRankingParsers.preservePrevious(old, failed.copy(items = old.items, error = ""))
        assertEquals("2026-11", regression.period)
        assertTrue(regression.error.contains("較舊期別"))
    }

    @Test fun invalidDatesAreRejectedAndMonthlyUrlsAreComparable() {
        assertEquals("", SalesRankingParsers.date("2026-02-30"))
        assertEquals("2026-02", SalesRankingParsers.month("https://source.test/rank/2026-02/"))
        assertEquals("", SalesRankingParsers.month("2026年13月"))
    }

    @Test fun identicalNamesAloneNeverMergeDifferentOrdinaryProducts() {
        val items = listOf(SalesItem(1, "あおい", code = "one"), SalesItem(2, "あおい", code = "two"))
        assertEquals(items, SalesRankingParsers.editionGroups(items))
    }
}
