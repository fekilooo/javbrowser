package com.example.javbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JavDbNativeApiTest {

    @Test fun urlBuilderMatchesJavDbRoutes() {
        assertEquals(
            "https://javdb.com/rankings/movies?p=weekly&t=censored&page=2&locale=zh",
            JavDbUrlBuilder.rankingUrl(
                JavDbUrlBuilder.RankingPeriod.WEEKLY,
                JavDbUrlBuilder.RankingType.CENSORED,
                page = 2,
            )
        )
        assertEquals(
            "https://javdb.com/actors/neRNX?sort_type=1&t=c,s&page=1&locale=zh",
            JavDbUrlBuilder.actorUrl(
                actorId = "neRNX",
                filters = setOf(JavDbUrlBuilder.ActorFilter.SINGLE, JavDbUrlBuilder.ActorFilter.CNSUB),
                sort = JavDbUrlBuilder.ListSort.RATING,
                page = 1,
            )
        )
        assertEquals(
            "https://javdb.com/v/ZNdEbV/reviews/lastest?locale=zh",
            JavDbUrlBuilder.reviewsUrl("ZNdEbV")
        )
        assertEquals(
            "https://javdb.com/v/ZNdEbV/reviews/lastest?page=2&locale=zh",
            JavDbUrlBuilder.reviewsUrl("ZNdEbV", page = 2)
        )
        assertEquals(
            "https://javdb.com/rankings/top?page=1&locale=zh",
            JavDbUrlBuilder.top250Url(JavDbUrlBuilder.Top250Category.P250, page = 1)
        )
        assertEquals(
            "https://javdb.com/rankings/top?t=y2025&page=1&locale=zh",
            JavDbUrlBuilder.top250Url(JavDbUrlBuilder.Top250Category.Y2025, page = 1)
        )
        assertEquals(
            "https://javdb.com/actors/censored?page=1&locale=zh",
            JavDbUrlBuilder.actorsRankingUrl(JavDbUrlBuilder.ActorRankCategory.CENSORED, page = 1)
        )
        assertEquals(
            "https://javdb.com/censored?vft=2&vst=1&page=1&locale=zh",
            JavDbUrlBuilder.homeUrl(
                JavDbUrlBuilder.HomeType.CENSORED,
                JavDbUrlBuilder.HomeFilter.CNSUB,
                JavDbUrlBuilder.HomeSort.PUBLISH,
                page = 1,
            )
        )
        assertEquals(
            "https://javdb.com/makers/7R?f=cnsub&sort_type=1&page=1&locale=zh",
            JavDbUrlBuilder.makerUrl("7R", JavDbUrlBuilder.MakerFilter.CNSUB, JavDbUrlBuilder.ListSort.RATING, page = 1)
        )
    }

    @Test fun actorRankingParserExtractsNamesAndAvatars() {
        val actorsHtml = """
            <html><body>
              <div id="actors" class="actors">
                <div class="box actor-box">
                  <a href="/actors/neRNX" title="三上悠亚">
                    <img data-src="https://c0.jdbstatic.com/avatars/ne/neRNX.jpg" />
                    <strong>三上悠亚</strong>
                  </a>
                </div>
                <div class="box actor-box">
                  <a href="/actors/ab12" title="桥本有菜">
                    <span class="avatar" style="background-image:url('https://c0.jdbstatic.com/avatars/ab/ab12.jpg')"></span>
                    <strong>桥本有菜</strong>
                  </a>
                </div>
              </div>
              <a class="pagination-next" rel="next" href="/actors/censored?page=2">下一頁</a>
            </body></html>
        """.trimIndent()
        val parsed = JavDbHtmlParser.parseActorsPage(actorsHtml, page = 1)
        assertFalse(parsed.isChallenge)
        assertTrue(parsed.hasNext)
        assertEquals(2, parsed.items.size)
        assertEquals("neRNX", parsed.items[0].id)
        assertEquals("三上悠亞", parsed.items[0].name)
        assertEquals("https://c0.jdbstatic.com/avatars/ne/neRNX.jpg", parsed.items[0].avatarUrl)
        assertEquals(1, parsed.items[0].rankIndex)
        assertEquals("橋本有菜", parsed.items[1].name)
        assertEquals("https://c0.jdbstatic.com/avatars/ab/ab12.jpg", parsed.items[1].avatarUrl)
    }

    @Test fun htmlParserParsesListDetailAndReviews() {
        val listHtml = """
            <html><body>
              <div class="movie-list">
                <div class="item">
                  <a class="box" href="/v/ZNdEbV">
                    <div class="cover"><img src="https://c0.jdbstatic.com/covers/zn/ZNdEbV.jpg" /><span class="tag-can-play"></span></div>
                    <div class="video-title"><strong>SSIS-123</strong> 測試標題作品</div>
                    <div class="score"><span class="value">4.35分, 由128人評價</span></div>
                    <div class="meta">2026-12-01</div>
                    <div class="tags"><span class="tag">含中字磁鏈</span></div>
                  </a>
                </div>
              </div>
              <a class="pagination-next" rel="next" href="/rankings/movies?page=2">下一頁</a>
            </body></html>
        """.trimIndent()
        val page = JavDbHtmlParser.parseListPage(listHtml, page = 1)
        assertFalse(page.isChallenge)
        assertTrue(page.hasNext)
        assertEquals(1, page.items.size)
        val first = page.items[0]
        assertEquals("ZNdEbV", first.videoId)
        assertEquals("SSIS-123", first.code)
        assertEquals("測試標題作品", first.title)
        assertEquals(4.35, first.scoreValue ?: 0.0, 0.001)
        assertEquals(128, first.scoreCount)
        assertTrue(first.hasSubtitle)
        assertTrue(first.isPlayable)

        val detailHtml = """
            <html><body>
              <h2 class="title"><strong class="current-title">測試詳情標題</strong></h2>
              <img class="video-cover" src="https://c0.jdbstatic.com/covers/zn/ZNdEbV.jpg" />
              <div class="video-meta-panel">14879人想看, 3080人看過</div>
              <div class="movie-panel-info">
                <div class="panel-block"><strong>番號:</strong><span class="value"><a data-clipboard-text="SSIS-123">SSIS-123</a></span></div>
                <div class="panel-block"><strong>日期:</strong><span class="value">2026-12-01</span></div>
                <div class="panel-block"><strong>時長:</strong><span class="value">120 分鍾</span></div>
                <div class="panel-block"><strong>評分:</strong><span class="value">4.35分, 由128人評價</span></div>
                <div class="panel-block"><strong>片商:</strong><span class="value"><a href="/makers/7R">S1 NO.1 STYLE</a></span></div>
                <div class="panel-block"><strong>類別:</strong><span class="value"><a href="/tags?c1=1">單體作品</a><a href="/tags?c1=2">高畫質</a></span></div>
                <div class="panel-block"><strong>演員:</strong><span class="value"><a href="/actors/neRNX">三上悠亞</a><strong class="symbol female">♀</strong><a href="/actors/ab12">男優A</a><strong class="symbol male">♂</strong></span></div>
              </div>
              <div id="magnets-content">
                <div class="item columns is-desktop">
                  <div class="magnet-name"><a href="magnet:?xt=urn:btih:12345"><span class="name">SSIS-123-C.mp4</span></a><span class="meta">4.2GB, 1個文件</span><span class="tags">高清 中字</span></div>
                  <div class="date"><span class="time">2026-12-02</span></div>
                </div>
              </div>
            </body></html>
        """.trimIndent()
        val detail = JavDbHtmlParser.parseDetailPage(detailHtml, "ZNdEbV")
        assertNotNull(detail)
        assertEquals("SSIS-123", detail!!.code)
        assertEquals("S1 NO.1 STYLE", detail.maker?.name)
        assertEquals(2, detail.actors.size)
        assertEquals("neRNX", detail.actors[0].id)
        assertEquals("三上悠亞", detail.actors[0].name)
        assertEquals("female", detail.actors[0].gender)
        assertEquals(14879, detail.wantCount)
        assertEquals(1, detail.magnets.size)
        assertTrue(detail.magnets[0].hasSubtitle)

        val reviewsHtml = """
            <html><body>
              <div class="review-item" id="review-item-991">
                <span class="score-stars">
                  <i class="icon-star"></i><i class="icon-star"></i><i class="icon-star"></i><i class="icon-star"></i><i class="icon-star gray"></i>
                </span>
                老司機小明
                <span class="time">2026-12-03</span>
                <span class="likes-count">25</span>
                <div class="content">劇情節奏很好，鏡頭很清晰！</div>
              </div>
              <a class="pagination-next" rel="next" href="/v/ZNdEbV/reviews/lastest?page=2">下一頁</a>
            </body></html>
        """.trimIndent()
        val reviewsRes = JavDbHtmlParser.parseReviewsPage(reviewsHtml)
        assertFalse(reviewsRes.isChallenge)
        assertTrue(reviewsRes.hasNext)
        assertEquals(1, reviewsRes.reviews.size)
        assertEquals(4, reviewsRes.reviews[0].score)
        assertEquals("老司機小明", reviewsRes.reviews[0].author)
        assertEquals(25, reviewsRes.reviews[0].likes)
        assertEquals("劇情節奏很好，鏡頭很清晰！", reviewsRes.reviews[0].content)

        val cfHtml = "<html><title>Just a moment...</title><body>cf-browser-verification</body></html>"
        assertTrue(JavDbHtmlParser.parseListPage(cfHtml, 1).isChallenge)
        assertTrue(JavDbHtmlParser.parseReviewsPage(cfHtml).isChallenge)

        val loginWallHtml = """
            <html><body>
              <div class="message-header">此內容需要登入才能查看或操作</div>
              <div class="auth-panel is-page" data-auth-view-value="signin"></div>
            </body></html>
        """.trimIndent()
        val loginRes = JavDbHtmlParser.parseListPage(loginWallHtml, 1)
        assertTrue(loginRes.isLoginRequired)
        assertFalse(loginRes.isChallenge)
    }

    @Test fun simplifiedChineseConvertsToTaiwanTraditional() {
        val converted = ZhTraditionalConverter.toTraditional("剧情节奏很好，视频画质高清，演员表现非常自然")
        assertEquals("劇情節奏很好，影片畫質高畫質，演員表現非常自然", converted)

        val simReviewsHtml = """
            <html><body>
              <div class="tabs"><a href="/v/ZNdEbV/reviews/lastest">短評(38)</a></div>
              <div class="review-item" id="review-item-1002">
                <span class="score-stars"><i class="icon-star"></i><i class="icon-star"></i><i class="icon-star"></i><i class="icon-star"></i><i class="icon-star"></i></span>
                网友评论员
                <span class="time">2026-12-20</span>
                <span class="likes-count">12</span>
                <div class="content">在线观看非常流畅，视频质量很高！</div>
              </div>
              <div class="review-item" id="review-item-1003">
                广告机A
                <div class="content">高清资源 magnet:?xt=urn:btih:abcdef123456</div>
              </div>
              <div class="review-item" id="review-item-1004">
                广告机B
                <div class="content">分享 ed2k://|file|test.mp4|12345|abc|/</div>
              </div>
              <a class="pagination-next" rel="next" href="/v/ZNdEbV/reviews/lastest?page=2">下一頁</a>
            </body></html>
        """.trimIndent()
        val parsed = JavDbHtmlParser.parseReviewsPage(simReviewsHtml)
        assertEquals(1, parsed.reviews.size)
        assertEquals(38, parsed.totalCount)
        assertTrue(parsed.hasNext)
        assertEquals("網友評論員", parsed.reviews[0].author)
        assertEquals("線上觀看非常流暢，影片品質很高！", parsed.reviews[0].content)
        val badgeBundle = JavDbDetailBundle(
            detail = null,
            reviews = parsed.reviews,
            reviewsHasNext = true,
            reviewsTotalCount = parsed.totalCount,
        )
        assertEquals("38", badgeBundle.reviewBadgeText())
        assertEquals("1+", badgeBundle.copy(reviewsTotalCount = null).reviewBadgeText())

        val (hdCover, fallbackThumb) = JavDbHtmlParser.upgradeThumbToCoverUrl(
            "https://c0.jdbstatic.com/thumbs/zn/ZNdEbV.jpg"
        )
        assertEquals("https://c0.jdbstatic.com/covers/zn/ZNdEbV.jpg", hdCover)
        assertEquals("https://c0.jdbstatic.com/thumbs/zn/ZNdEbV.jpg", fallbackThumb)
    }
}
