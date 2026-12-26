package com.example.javbrowser

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * JavDB 原生資料模型與解析器（免架伺服器，借鏡 RPbro/javdbapi 結構，重用手機 WebView Cookie）。
 */
data class JavDbActorRef(
    val id: String,
    val name: String,
    val gender: String = "", // "female" | "male" | ""
)

data class JavDbNamedRef(
    val id: String,
    val name: String,
)

data class JavDbVideoSummary(
    val videoId: String,
    val code: String,
    val title: String,
    val coverUrl: String,
    val fallbackThumbUrl: String = "",
    val date: String,
    val scoreText: String,
    val scoreValue: Double?,
    val scoreCount: Int,
    val hasMagnet: Boolean,
    val hasSubtitle: Boolean,
    val isPlayable: Boolean,
)

data class JavDbListPage(
    val items: List<JavDbVideoSummary>,
    val page: Int,
    val hasNext: Boolean,
    val fromDailyCache: Boolean = false,
    val cacheDate: String = "",
    val isChallenge: Boolean = false,
    val isLoginRequired: Boolean = false,
    val errorMessage: String = "",
)

data class JavDbActorRankItem(
    val id: String,
    val name: String,
    val avatarUrl: String = "",
    val rankIndex: Int = 0,
)

data class JavDbActorListPage(
    val items: List<JavDbActorRankItem>,
    val page: Int,
    val hasNext: Boolean,
    val fromDailyCache: Boolean = false,
    val cacheDate: String = "",
    val isChallenge: Boolean = false,
    val isLoginRequired: Boolean = false,
    val errorMessage: String = "",
)

data class JavDbMagnet(
    val uri: String,
    val name: String,
    val sizeText: String,
    val hasSubtitle: Boolean,
    val isHd: Boolean,
    val date: String,
)

data class JavDbRichDetail(
    val videoId: String,
    val code: String,
    val title: String,
    val coverUrl: String,
    val date: String,
    val duration: String,
    val scoreText: String,
    val scoreValue: Double?,
    val scoreCount: Int,
    val maker: JavDbNamedRef?,
    val series: JavDbNamedRef?,
    val director: JavDbNamedRef?,
    val genres: List<String>,
    val actors: List<JavDbActorRef>,
    val wantCount: Int,
    val watchedCount: Int,
    val magnets: List<JavDbMagnet>,
    val detailUrl: String,
) {
    /** 轉成書籤系統使用的 JavVideoDetail（已統一為繁體中文與高清橫向封面） */
    fun toJavVideoDetail(fallbackCode: String = ""): JavVideoDetail {
        val resolvedCode = code.ifBlank { fallbackCode }
        val ratingDisplay = scoreText.ifBlank {
            scoreValue?.let { v ->
                val scoreFormatted = String.format(Locale.US, "%.2f", v)
                if (scoreCount > 0) "${scoreFormatted}分, 由${scoreCount}人評價" else "${scoreFormatted}分"
            }.orEmpty()
        }
        return JavVideoDetail(
            code = resolvedCode,
            title = title,
            coverUrl = coverUrl,
            date = date,
            duration = duration,
            maker = maker?.name.orEmpty(),
            series = series?.name.orEmpty(),
            rating = ratingDisplay,
            genres = genres,
            actors = actors.map { it.name }.filter { it.isNotBlank() }.distinct(),
            detailUrl = detailUrl,
        )
    }
}

data class JavDbReview(
    val id: String,
    val author: String,
    val score: Int?, // 1..5 星
    val date: String,
    val likes: Int,
    val content: String,
)

data class JavDbReviewsResult(
    val reviews: List<JavDbReview>,
    val hasNext: Boolean = false,
    val page: Int = 1,
    val totalCount: Int? = null,
    val isChallenge: Boolean = false,
    val isLoginRequired: Boolean = false,
    val errorMessage: String = "",
)

data class JavDbDetailBundle(
    val detail: JavDbRichDetail?,
    val reviews: List<JavDbReview>,
    val reviewsHasNext: Boolean = false,
    val reviewsPage: Int = 1,
    val reviewsTotalCount: Int? = null,
    val reviewsError: String = "",
    val isChallenge: Boolean = false,
    val isLoginRequired: Boolean = false,
    val errorMessage: String = "",
    val fallbackUrl: String = "",
) {
    /** 右側黃色短評按鈕右上角徽章顯示文字（超過一頁會顯示真實總數或 10+，不會永遠卡在 10） */
    fun reviewBadgeText(): String {
        val loaded = reviews.size.coerceAtLeast(0)
        return if (reviewsHasNext) {
            val total = reviewsTotalCount
            if (total != null && total > loaded) {
                if (total > 99) "99+" else total.toString()
            } else {
                if (loaded >= 99) "99+" else "${loaded}+"
            }
        } else {
            if (loaded > 99) "99+" else loaded.toString()
        }
    }
}

/**
 * 純 Kotlin JavDB URL 建構器（對齊 javdb.com 官方路由與 RPbro/javdbapi 規則）。
 */
object JavDbUrlBuilder {
    const val BASE_URL = "https://javdb.com"
    const val DEFAULT_LOCALE = "zh"

    enum class RankingPeriod(val param: String, val label: String) {
        DAILY("daily", "日榜"),
        WEEKLY("weekly", "週榜"),
        MONTHLY("monthly", "月榜"),
    }

    enum class RankingType(val param: String, val label: String) {
        CENSORED("censored", "有碼"),
        UNCENSORED("uncensored", "無碼"),
        WESTERN("western", "歐美"),
    }

    enum class ActorFilter(val param: String, val label: String) {
        PLAYABLE("p", "可播放"),
        SINGLE("s", "單體"),
        DOWNLOAD("d", "可下載"),
        CNSUB("c", "中字"),
    }

    enum class ListSort(val sortType: Int, val label: String) {
        PUBLISHED(0, "最新"),
        RATING(1, "評分"),
        POPULARITY(2, "人氣"),
        WANT_COUNT(3, "想看"),
        WATCHED_COUNT(4, "看過"),
    }

    enum class Top250Category(val param: String, val label: String) {
        P250("", "經典 TOP250"),
        Y2025("y2025", "2025 TOP"),
        Y2024("y2024", "2024 TOP"),
        Y2023("y2023", "2023 TOP"),
    }

    enum class ActorRankCategory(val segment: String, val label: String) {
        CENSORED("censored", "有碼女優"),
        UNCENSORED("uncensored", "無碼女優"),
        WESTERN("western", "歐美女優"),
    }

    enum class HomeType(val segment: String, val label: String) {
        ALL("", "全部"),
        CENSORED("censored", "有碼"),
        UNCENSORED("uncensored", "無碼"),
        WESTERN("western", "歐美"),
    }

    enum class HomeFilter(val param: String, val label: String) {
        ALL("", "全部"),
        CNSUB("2", "含中字"),
        REVIEW("3", "含短評"),
        DOWNLOAD("1", "可下載"),
    }

    enum class HomeSort(val param: String, val label: String) {
        PUBLISH("1", "發行日"),
        MAGNET("2", "磁力更新"),
    }

    enum class MakerFilter(val param: String, val label: String) {
        ALL("", "全部"),
        CNSUB("cnsub", "中字"),
        SINGLE("single", "單體"),
        DOWNLOAD("download", "可下載"),
        PLAYABLE("playable", "可播放"),
        PREVIEW("preview", "預告片"),
    }

    fun rankingUrl(period: RankingPeriod, type: RankingType, page: Int = 1): String {
        val safePage = page.coerceAtLeast(1)
        return "$BASE_URL/rankings/movies?p=${period.param}&t=${type.param}&page=$safePage&locale=$DEFAULT_LOCALE"
    }

    fun top250Url(category: Top250Category = Top250Category.P250, page: Int = 1): String {
        val safePage = page.coerceAtLeast(1)
        val params = buildList {
            if (category.param.isNotEmpty()) add("t=${category.param}")
            add("page=$safePage")
            add("locale=$DEFAULT_LOCALE")
        }.joinToString("&")
        return "$BASE_URL/rankings/top?$params"
    }

    fun actorsRankingUrl(category: ActorRankCategory = ActorRankCategory.CENSORED, page: Int = 1): String {
        val safePage = page.coerceAtLeast(1)
        return "$BASE_URL/actors/${category.segment}?page=$safePage&locale=$DEFAULT_LOCALE"
    }

    fun homeUrl(
        type: HomeType = HomeType.ALL,
        filter: HomeFilter = HomeFilter.ALL,
        sort: HomeSort = HomeSort.PUBLISH,
        page: Int = 1,
    ): String {
        val safePage = page.coerceAtLeast(1)
        val path = if (type.segment.isNotEmpty()) "/${type.segment}" else ""
        val params = buildList {
            if (filter.param.isNotEmpty()) add("vft=${filter.param}")
            if (sort.param.isNotEmpty()) add("vst=${sort.param}")
            add("page=$safePage")
            add("locale=$DEFAULT_LOCALE")
        }.joinToString("&")
        return "$BASE_URL$path?$params"
    }

    fun makerUrl(
        makerId: String,
        filter: MakerFilter = MakerFilter.ALL,
        sort: ListSort = ListSort.PUBLISHED,
        page: Int = 1,
    ): String {
        val cleanId = makerId.trim()
        val safePage = page.coerceAtLeast(1)
        val params = buildList {
            if (filter.param.isNotEmpty()) add("f=${filter.param}")
            add("sort_type=${sort.sortType}")
            add("page=$safePage")
            add("locale=$DEFAULT_LOCALE")
        }.joinToString("&")
        return "$BASE_URL/makers/$cleanId?$params"
    }

    fun actorUrl(
        actorId: String,
        filters: Set<ActorFilter> = emptySet(),
        sort: ListSort = ListSort.PUBLISHED,
        page: Int = 1,
    ): String {
        val cleanId = actorId.trim()
        val safePage = page.coerceAtLeast(1)
        val filterParam = filters
            .map { it.param }
            .distinct()
            .sorted()
            .joinToString(",")
        val tPart = if (filterParam.isNotEmpty()) "&t=$filterParam" else ""
        return "$BASE_URL/actors/$cleanId?sort_type=${sort.sortType}$tPart&page=$safePage&locale=$DEFAULT_LOCALE"
    }

    fun searchUrl(keyword: String, page: Int = 1, filter: String = "all"): String {
        val encoded = URLEncoder.encode(keyword.trim(), "UTF-8")
        val safePage = page.coerceAtLeast(1)
        return "$BASE_URL/search?q=$encoded&f=$filter&page=$safePage&locale=$DEFAULT_LOCALE"
    }

    fun videoUrl(videoId: String): String =
        "$BASE_URL/v/${videoId.trim()}?locale=$DEFAULT_LOCALE"

    /** 官方短評頁面真實路由拼字為 reviews/lastest，支援 page 分頁參數 */
    fun reviewsUrl(videoId: String, page: Int = 1): String {
        val safePage = page.coerceAtLeast(1)
        return if (safePage <= 1) {
            "$BASE_URL/v/${videoId.trim()}/reviews/lastest?locale=$DEFAULT_LOCALE"
        } else {
            "$BASE_URL/v/${videoId.trim()}/reviews/lastest?page=$safePage&locale=$DEFAULT_LOCALE"
        }
    }
}

/**
 * 純 Jsoup HTML 解析器（零 Android 依賴，可直接於 JVM 單元測試驗證）。
 */
object JavDbHtmlParser {
    private val SCORE_REGEX = Regex("""([0-9]+(?:\.[0-9]+)?)\s*分(?:.*?([0-9,]+)\s*人)?""")
    private val WANT_REGEX = Regex("""([0-9,]+)\s*人(?:想看|想要)""")
    private val WATCHED_REGEX = Regex("""([0-9,]+)\s*人(?:看過|看过)""")
    private val REVIEW_COUNT_PAREN_REGEX = Regex("""[（(]\s*([0-9,]+)\s*[）)]""")
    private val SPAM_LINK_REVIEW_REGEX = Regex(
        """(?i)(?:magnet|magent)\s*:|ed2k\s*://|\bed2k\s*:"""
    )

    /** 過濾僅張貼磁力（magnet）或電驢（ed2k）資源連結的短評留言 */
    fun isSpamResourceReview(content: String): Boolean {
        if (content.isBlank()) return true
        return SPAM_LINK_REVIEW_REGEX.containsMatchIn(content)
    }

    /** 嘗試從詳情頁或短評頁的 Tab / 標題文字解析短評總數，例如「短評(38)」 */
    fun extractReviewTotalCount(html: String): Int? {
        if (html.isBlank()) return null
        val doc = Jsoup.parse(html, JavDbUrlBuilder.BASE_URL)
        val candidates = doc.select("a[href*='/reviews'], .tabs a, .review-tab, h2, h3")
        for (el in candidates) {
            val txt = el.text().trim()
            if (txt.contains("短評") || txt.contains("短评") || txt.contains("Review", ignoreCase = true)) {
                val n = REVIEW_COUNT_PAREN_REGEX.find(txt)?.groupValues?.get(1)
                    ?.replace(",", "")?.toIntOrNull()
                if (n != null && n >= 0) return n
            }
        }
        return null
    }

    fun isCloudflareChallenge(html: String): Boolean {
        if (html.isBlank()) return false
        val lower = html.lowercase(Locale.US)
        return lower.contains("just a moment") ||
            lower.contains("cf-browser-verification") ||
            lower.contains("challenge-platform") ||
            lower.contains("verify you are human") ||
            lower.contains("attention required! | cloudflare")
    }

    fun isLoginPage(html: String, finalUrl: String = ""): Boolean {
        if (finalUrl.contains("/users/sign_in", ignoreCase = true) ||
            finalUrl.contains("/login", ignoreCase = true)
        ) return true
        val lower = html.lowercase(Locale.US)
        val hasContent = lower.contains("movie-panel-info") ||
            lower.contains("class=\"item\"") ||
            lower.contains("actor-box")
        if (hasContent) return false
        return lower.contains("action=\"/users/sign_in\"") ||
            lower.contains("auth-panel is-page") ||
            lower.contains("data-auth-view-value=\"signin\"") ||
            html.contains("此內容需要登入") ||
            html.contains("此内容需要登录")
    }

    fun extractSegmentId(href: String, segment: String): String? {
        val clean = href.trim().substringBefore("?").substringBefore("#").trimEnd('/')
        val marker = "/$segment/"
        val idx = clean.indexOf(marker)
        if (idx < 0) return null
        val id = clean.substring(idx + marker.length).substringBefore('/').trim()
        return id.takeIf { it.matches(Regex("^[A-Za-z0-9]+$")) }
    }

    fun parseScore(rawText: String): Pair<Double?, Int> {
        val m = SCORE_REGEX.find(rawText.trim()) ?: return null to 0
        val value = m.groupValues[1].toDoubleOrNull()
        val count = m.groupValues.getOrNull(2).orEmpty().replace(",", "").toIntOrNull() ?: 0
        return value to count
    }

    /**
     * JavDB 列表頁回傳的是裁切過的直式小圖 `/thumbs/...`，
     * 將其升級為同路徑的完整橫向高清大封面 `/covers/...`，原圖留作備援。
     */
    fun upgradeThumbToCoverUrl(rawUrl: String): Pair<String, String> {
        val clean = rawUrl.trim()
        if (clean.isEmpty()) return "" to ""
        return if (clean.contains("/thumbs/", ignoreCase = true)) {
            val hdCover = clean.replace("/thumbs/", "/covers/", ignoreCase = true)
            hdCover to clean
        } else {
            clean to ""
        }
    }

    fun parseListPage(html: String, page: Int = 1, finalUrl: String = ""): JavDbListPage {
        if (isCloudflareChallenge(html)) {
            return JavDbListPage(emptyList(), page, false, isChallenge = true, errorMessage = "需要通過 Cloudflare 驗證")
        }
        if (isLoginPage(html, finalUrl)) {
            return JavDbListPage(emptyList(), page, false, isLoginRequired = true, errorMessage = "JavDB 要求登入後檢視")
        }
        val doc = Jsoup.parse(html, JavDbUrlBuilder.BASE_URL)
        val itemEls = doc.select("div.item")
        val items = ArrayList<JavDbVideoSummary>(itemEls.size)
        for (el in itemEls) {
            val href = el.selectFirst("a.box")?.attr("href").orEmpty()
            val videoId = extractSegmentId(href, "v") ?: continue
            val titleBox = el.selectFirst(".video-title")
            val code = titleBox?.selectFirst("strong")?.text()?.trim().orEmpty()
            val fullTitle = titleBox?.text()?.trim().orEmpty()
            val title = fullTitle.removePrefix(code).trim().ifBlank { fullTitle }
            if (code.isBlank() && title.isBlank()) continue

            val coverEl = el.selectFirst(".cover img")
            val rawCoverUrl = (coverEl?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: coverEl?.attr("src").orEmpty()).trim()
            val (coverUrl, fallbackThumbUrl) = upgradeThumbToCoverUrl(rawCoverUrl)
            val date = el.selectFirst(".meta")?.text()?.trim().orEmpty()
            val scoreText = el.selectFirst(".score")?.text()?.trim().orEmpty()
            val (scoreVal, scoreCount) = parseScore(scoreText)
            val tagsText = el.select(".tags").text()
            val hasSubtitle = tagsText.contains("含中字磁鏈") || tagsText.contains("中字")
            val hasMagnet = hasSubtitle || tagsText.contains("含磁鏈") || tagsText.contains("磁鏈")
            val isPlayable = el.select(".cover .tag-can-play").isNotEmpty()

            items.add(
                JavDbVideoSummary(
                    videoId = videoId,
                    code = code.uppercase(Locale.US),
                    title = ZhTraditionalConverter.toTraditional(title),
                    coverUrl = coverUrl,
                    fallbackThumbUrl = fallbackThumbUrl,
                    date = date,
                    scoreText = ZhTraditionalConverter.toTraditional(scoreText),
                    scoreValue = scoreVal,
                    scoreCount = scoreCount,
                    hasMagnet = hasMagnet,
                    hasSubtitle = hasSubtitle,
                    isPlayable = isPlayable,
                )
            )
        }
        val hasNext = doc.select("a.pagination-next[rel=next]").isNotEmpty()
        return JavDbListPage(items = items, page = page, hasNext = hasNext)
    }

    /** 從 JavDB 女優搜尋結果頁提取最匹配的女優 (actorId, name) */
    fun parseActorSearchFirst(html: String, targetName: String): JavDbActorRef? {
        if (isCloudflareChallenge(html) || html.isBlank()) return null
        val doc = Jsoup.parse(html, JavDbUrlBuilder.BASE_URL)
        val links = doc.select(".actor-box a[href*='/actors/'], a[href*='/actors/']")
        var fallback: JavDbActorRef? = null
        val normalizedTarget = targetName.trim().lowercase(Locale.US)
        for (a in links) {
            val href = a.attr("href")
            val id = extractSegmentId(href, "actors") ?: continue
            val rawName = a.selectFirst("strong")?.text()?.trim().orEmpty().ifBlank { a.text().trim() }
            if (rawName.isBlank()) continue
            val ref = JavDbActorRef(id = id, name = rawName, gender = "female")
            if (fallback == null) fallback = ref
            if (rawName.lowercase(Locale.US) == normalizedTarget ||
                rawName.lowercase(Locale.US).contains(normalizedTarget)
            ) {
                return ref
            }
        }
        return fallback
    }

    fun parseDetailPage(html: String, videoId: String, finalUrl: String = ""): JavDbRichDetail? {
        if (isCloudflareChallenge(html) || isLoginPage(html, finalUrl)) return null
        val doc = Jsoup.parse(html, JavDbUrlBuilder.BASE_URL)
        val title = doc.selectFirst(".current-title")?.text()?.trim().orEmpty()
            .ifBlank { doc.selectFirst("h2.title strong.current-title")?.text()?.trim().orEmpty() }
            .ifBlank { doc.selectFirst("h2.title")?.text()?.trim().orEmpty() }
        if (title.isBlank()) return null

        val coverUrl = doc.selectFirst(".video-cover")?.attr("src")?.trim().orEmpty()
        var code = ""
        var date = ""
        var duration = ""
        var scoreText = ""
        var scoreVal: Double? = null
        var scoreCount = 0
        var maker: JavDbNamedRef? = null
        var series: JavDbNamedRef? = null
        var director: JavDbNamedRef? = null
        val genres = mutableListOf<String>()
        val actors = mutableListOf<JavDbActorRef>()

        for (block in doc.select(".movie-panel-info .panel-block")) {
            val label = block.selectFirst("strong")?.text()?.trim().orEmpty()
            val valueEl = block.selectFirst(".value") ?: continue
            when {
                label.contains("番號") || label.contains("番号") || label.equals("ID:", ignoreCase = true) -> {
                    val clip = valueEl.selectFirst("[data-clipboard-text]")?.attr("data-clipboard-text")?.trim().orEmpty()
                    code = (clip.ifBlank { valueEl.text().trim() }).uppercase(Locale.US)
                }
                label.contains("日期") -> date = valueEl.text().trim()
                label.contains("時長") || label.contains("时长") -> duration = valueEl.text().trim()
                label.contains("評分") || label.contains("评分") -> {
                    scoreText = valueEl.text().trim()
                    val parsed = parseScore(scoreText)
                    scoreVal = parsed.first
                    scoreCount = parsed.second
                }
                label.contains("片商") -> {
                    val a = valueEl.selectFirst("a[href]")
                    val id = a?.attr("href")?.let { extractSegmentId(it, "makers") }.orEmpty()
                    val name = a?.text()?.trim().orEmpty().ifBlank { valueEl.text().trim() }
                    if (name.isNotBlank()) maker = JavDbNamedRef(id = id, name = name)
                }
                label.contains("系列") -> {
                    val a = valueEl.selectFirst("a[href]")
                    val id = a?.attr("href")?.let { extractSegmentId(it, "series") }.orEmpty()
                    val name = a?.text()?.trim().orEmpty().ifBlank { valueEl.text().trim() }
                    if (name.isNotBlank()) series = JavDbNamedRef(id = id, name = name)
                }
                label.contains("導演") || label.contains("导演") -> {
                    val a = valueEl.selectFirst("a[href]")
                    val id = a?.attr("href")?.let { extractSegmentId(it, "directors") }.orEmpty()
                    val name = a?.text()?.trim().orEmpty().ifBlank { valueEl.text().trim() }
                    if (name.isNotBlank()) director = JavDbNamedRef(id = id, name = name)
                }
                label.contains("類別") || label.contains("类别") -> {
                    valueEl.select("a[href]").forEach { a ->
                        val g = a.text().trim()
                        if (g.isNotBlank()) genres.add(g)
                    }
                }
                label.contains("演員") || label.contains("演员") -> {
                    valueEl.select("a[href]").forEach { a ->
                        val actorId = extractSegmentId(a.attr("href"), "actors") ?: return@forEach
                        val name = a.text().trim()
                        if (name.isBlank()) return@forEach
                        val nextEl = a.nextElementSibling()
                        val gender = when {
                            nextEl != null && nextEl.hasClass("symbol") && nextEl.hasClass("female") -> "female"
                            nextEl != null && nextEl.hasClass("symbol") && nextEl.hasClass("male") -> "male"
                            else -> ""
                        }
                        actors.add(JavDbActorRef(id = actorId, name = name, gender = gender))
                    }
                }
            }
        }

        val metaText = doc.selectFirst(".video-meta-panel")?.text().orEmpty()
        val wantCount = WANT_REGEX.find(metaText)?.groupValues?.getOrNull(1)
            ?.replace(",", "")?.toIntOrNull() ?: 0
        val watchedCount = WATCHED_REGEX.find(metaText)?.groupValues?.getOrNull(1)
            ?.replace(",", "")?.toIntOrNull() ?: 0

        val magnets = mutableListOf<JavDbMagnet>()
        for (m in doc.select("#magnets-content > .item.columns.is-desktop")) {
            val uri = m.selectFirst("[data-clipboard-text]")?.attr("data-clipboard-text")?.trim().orEmpty()
                .ifBlank { m.selectFirst(".magnet-name a")?.attr("href")?.trim().orEmpty() }
            val name = m.selectFirst(".magnet-name .name")?.text()?.trim().orEmpty()
            if (uri.isBlank() || name.isBlank()) continue
            val sizeText = m.selectFirst(".meta")?.text()?.trim().orEmpty()
            val tagText = m.select(".tags").text()
            val isHd = tagText.contains("高清") || tagText.uppercase(Locale.US).contains("HD")
            val hasSub = tagText.contains("中字") || tagText.contains("字幕")
            val mDate = m.selectFirst(".date .time")?.text()?.trim().orEmpty()
            magnets.add(JavDbMagnet(uri, name, sizeText, hasSub, isHd, mDate))
        }

        return JavDbRichDetail(
            videoId = videoId,
            code = code.ifBlank { JavDbScraper.extractJavCode(title).orEmpty() },
            title = ZhTraditionalConverter.toTraditional(title),
            coverUrl = coverUrl,
            date = date,
            duration = ZhTraditionalConverter.toTraditional(duration),
            scoreText = ZhTraditionalConverter.toTraditional(scoreText),
            scoreValue = scoreVal,
            scoreCount = scoreCount,
            maker = maker?.let { it.copy(name = ZhTraditionalConverter.toTraditional(it.name)) },
            series = series?.let { it.copy(name = ZhTraditionalConverter.toTraditional(it.name)) },
            director = director?.let { it.copy(name = ZhTraditionalConverter.toTraditional(it.name)) },
            genres = genres.map { ZhTraditionalConverter.toTraditional(it) },
            actors = actors.map { it.copy(name = ZhTraditionalConverter.toTraditional(it.name)) },
            wantCount = wantCount,
            watchedCount = watchedCount,
            magnets = magnets.map {
                it.copy(
                    name = ZhTraditionalConverter.toTraditional(it.name),
                    sizeText = ZhTraditionalConverter.toTraditional(it.sizeText),
                )
            },
            detailUrl = JavDbUrlBuilder.videoUrl(videoId),
        )
    }

    /** 解析熱門女優排行頁（/actors/censored、uncensored、western） */
    fun parseActorsPage(html: String, page: Int = 1, finalUrl: String = ""): JavDbActorListPage {
        if (isCloudflareChallenge(html)) {
            return JavDbActorListPage(emptyList(), page, false, isChallenge = true, errorMessage = "需要通過 Cloudflare 驗證")
        }
        if (isLoginPage(html, finalUrl)) {
            return JavDbActorListPage(emptyList(), page, false, isLoginRequired = true, errorMessage = "此頁面需要登入 JavDB 帳號")
        }
        val doc = Jsoup.parse(html, JavDbUrlBuilder.BASE_URL)
        val boxes = doc.select("#actors .actor-box, .actors .actor-box, .actors .box, #actors a[href*='/actors/']")
        val seen = LinkedHashSet<String>()
        val items = ArrayList<JavDbActorRankItem>()
        val baseOffset = (page.coerceAtLeast(1) - 1) * 40
        val bgUrlRegex = Regex("""url\(['"]?(https?://[^'")]+|//[^'")]+)['"]?\)""", RegexOption.IGNORE_CASE)

        for (box in boxes) {
            val link = if (box.tagName().equals("a", true)) box else box.selectFirst("a[href*='/actors/']") ?: continue
            val href = link.attr("href")
            val actorId = extractSegmentId(href, "actors") ?: continue
            if (actorId.equals("censored", true) || actorId.equals("uncensored", true) ||
                actorId.equals("western", true) || actorId.equals("female", true) ||
                actorId.equals("male", true)
            ) continue
            if (!seen.add(actorId)) continue

            val rawName = link.selectFirst("strong")?.text()?.trim()
                ?.ifBlank { link.attr("title").trim() }
                ?.ifBlank { link.text().trim() }
                .orEmpty()
                .ifBlank { actorId }

            val imgEl = box.selectFirst("img")
            var avatar = imgEl?.attr("data-src").orEmpty().trim()
                .ifBlank { imgEl?.attr("data-original").orEmpty().trim() }
                .ifBlank { imgEl?.attr("src").orEmpty().trim() }
            if (avatar.isBlank()) {
                val styleEl = box.selectFirst("[style*='background']")
                val styleStr = styleEl?.attr("style").orEmpty()
                avatar = bgUrlRegex.find(styleStr)?.groupValues?.get(1).orEmpty().trim()
            }
            if (avatar.startsWith("//")) avatar = "https:$avatar"
            if (avatar.startsWith("/")) avatar = "${JavDbUrlBuilder.BASE_URL}$avatar"

            items.add(
                JavDbActorRankItem(
                    id = actorId,
                    name = ZhTraditionalConverter.toTraditional(rawName),
                    avatarUrl = avatar,
                    rankIndex = baseOffset + items.size + 1,
                )
            )
        }

        val hasNext = doc.selectFirst("a.pagination-next[href]:not([disabled]), nav.pagination a[rel='next'][href]") != null
        return JavDbActorListPage(items = items, page = page, hasNext = hasNext)
    }

    fun parseReviewsPage(html: String, finalUrl: String = "", page: Int = 1): JavDbReviewsResult {
        if (isCloudflareChallenge(html)) {
            return JavDbReviewsResult(emptyList(), page = page, isChallenge = true, errorMessage = "需要通過 Cloudflare 驗證")
        }
        if (isLoginPage(html, finalUrl)) {
            return JavDbReviewsResult(emptyList(), page = page, isLoginRequired = true, errorMessage = "短評需登入 JavDB 後檢視")
        }
        val doc = Jsoup.parse(html, JavDbUrlBuilder.BASE_URL)
        val items = doc.select(".review-item[id^='review-item-']")
        if (items.isEmpty()) {
            return JavDbReviewsResult(emptyList(), hasNext = false, page = page)
        }

        val reviews = ArrayList<JavDbReview>(items.size)
        for (item in items) {
            val id = item.attr("id").removePrefix("review-item-").trim()
            val content = item.selectFirst(".content")?.text()?.trim().orEmpty()
            if (content.isBlank() || isSpamResourceReview(content)) continue
            val date = item.selectFirst(".time")?.text()?.trim().orEmpty()

            val clone = item.clone()
            clone.select(".report.is-pulled-right, .likes.is-pulled-right, .score-stars, .time, .likes-count, .content").remove()
            val author = clone.text().trim()

            val starIcons = item.select(".score-stars i.icon-star")
            val score = if (starIcons.isNotEmpty()) {
                starIcons.count { !it.hasClass("gray") }
            } else {
                null
            }
            val likes = item.selectFirst(".likes-count")?.text()?.trim()
                ?.replace(",", "")?.toIntOrNull() ?: 0

            reviews.add(
                JavDbReview(
                    id = id,
                    author = ZhTraditionalConverter.toTraditional(author),
                    score = score,
                    date = date,
                    likes = likes,
                    content = ZhTraditionalConverter.toTraditional(content),
                )
            )
        }
        val nextLink = doc.selectFirst("a.pagination-next[href]:not([disabled]), nav.pagination a[rel='next'][href]")
        val nextHref = nextLink?.attr("href").orEmpty().trim()
        val hasNext = nextHref.isNotBlank() && nextHref != "#"
        val totalCount = extractReviewTotalCount(html)
        return JavDbReviewsResult(reviews = reviews, hasNext = hasNext, page = page, totalCount = totalCount)
    }
}

/**
 * 原生 JavDB 網路客戶端：
 * 1. 優先使用 OkHttp 攜帶手機 WebView Cookie 快速抓取。
 * 2. 若遭 Cloudflare 擋下（403/503/Challenge），自動降級使用背景隱藏 WebView 抓取一次。
 * 3. 內建記憶體 TTL 快取，同一番號與榜單頁面重開秒顯示。
 */
class JavDbNativeClient(private val context: Context) {
    private data class HtmlFetchResult(
        val html: String,
        val finalUrl: String,
        val statusCode: Int,
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    companion object {
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val CACHE_TTL_MS = 20 * 60 * 1000L

        private val bundleCacheByCode = ConcurrentHashMap<String, Pair<Long, JavDbDetailBundle>>()
        private val bundleCacheById = ConcurrentHashMap<String, Pair<Long, JavDbDetailBundle>>()
        private val actorIdCacheByName = ConcurrentHashMap<String, JavDbActorRef>()

        fun clearCaches() {
            bundleCacheByCode.clear()
            bundleCacheById.clear()
        }

        /** 若該番號已在 20 分鐘記憶體快取內，立即回傳短評徽章文字（如 8、10+、38、99+），否則回傳 null */
        fun getCachedReviewBadgeByCode(rawCode: String): String? {
            val key = JavDbScraper.normalizeJavCode(rawCode).uppercase(Locale.US)
            val entry = bundleCacheByCode[key] ?: return null
            if (System.currentTimeMillis() - entry.first >= CACHE_TTL_MS) return null
            return if (entry.second.detail != null) entry.second.reviewBadgeText() else null
        }
    }

    fun fetchRanking(
        period: JavDbUrlBuilder.RankingPeriod,
        type: JavDbUrlBuilder.RankingType,
        page: Int = 1,
        forceRefresh: Boolean = false,
    ): JavDbListPage {
        val url = JavDbUrlBuilder.rankingUrl(period, type, page)
        return fetchDailyCachedVideoList(url, page, forceRefresh, "無法連線至 JavDB")
    }

    fun fetchTop250(
        category: JavDbUrlBuilder.Top250Category = JavDbUrlBuilder.Top250Category.P250,
        page: Int = 1,
        forceRefresh: Boolean = false,
    ): JavDbListPage {
        val url = JavDbUrlBuilder.top250Url(category, page)
        return fetchDailyCachedVideoList(url, page, forceRefresh, "無法載入 TOP 250 榜單")
    }

    fun fetchHomeList(
        type: JavDbUrlBuilder.HomeType = JavDbUrlBuilder.HomeType.ALL,
        filter: JavDbUrlBuilder.HomeFilter = JavDbUrlBuilder.HomeFilter.ALL,
        sort: JavDbUrlBuilder.HomeSort = JavDbUrlBuilder.HomeSort.PUBLISH,
        page: Int = 1,
        forceRefresh: Boolean = false,
    ): JavDbListPage {
        val url = JavDbUrlBuilder.homeUrl(type, filter, sort, page)
        return fetchDailyCachedVideoList(url, page, forceRefresh, "無法載入最新片單")
    }

    fun fetchActorsRanking(
        category: JavDbUrlBuilder.ActorRankCategory = JavDbUrlBuilder.ActorRankCategory.CENSORED,
        page: Int = 1,
        forceRefresh: Boolean = false,
    ): JavDbActorListPage {
        val url = JavDbUrlBuilder.actorsRankingUrl(category, page)
        val cache = JavDbDailyDiskCache(context)
        if (!forceRefresh) {
            cache.readActorPage(url, page)?.let { return it }
        }
        val res = fetchHtmlWithFallback(url)
        if (res.html.isBlank()) {
            return JavDbActorListPage(emptyList(), page, false, errorMessage = "無法載入女優排行（HTTP ${res.statusCode}）")
        }
        val parsed = JavDbHtmlParser.parseActorsPage(res.html, page, res.finalUrl)
        if (parsed.items.isNotEmpty() && !parsed.isChallenge && !parsed.isLoginRequired) {
            val today = cache.todayKey()
            cache.writeActorPage(url, parsed)
            return parsed.copy(fromDailyCache = false, cacheDate = today)
        }
        return parsed
    }

    private fun fetchDailyCachedVideoList(
        url: String,
        page: Int,
        forceRefresh: Boolean,
        errPrefix: String,
    ): JavDbListPage {
        val cache = JavDbDailyDiskCache(context)
        if (!forceRefresh) {
            cache.readVideoPage(url, page)?.let { return it }
        }
        val res = fetchHtmlWithFallback(url)
        if (res.html.isBlank()) {
            return JavDbListPage(emptyList(), page, false, errorMessage = "$errPrefix（HTTP ${res.statusCode}）")
        }
        val parsed = JavDbHtmlParser.parseListPage(res.html, page, res.finalUrl)
        if (parsed.items.isNotEmpty() && !parsed.isChallenge && !parsed.isLoginRequired) {
            val today = cache.todayKey()
            cache.writeVideoPage(url, parsed)
            return parsed.copy(fromDailyCache = false, cacheDate = today)
        }
        return parsed
    }

    fun fetchMakerVideos(
        makerId: String,
        filter: JavDbUrlBuilder.MakerFilter = JavDbUrlBuilder.MakerFilter.ALL,
        sort: JavDbUrlBuilder.ListSort = JavDbUrlBuilder.ListSort.PUBLISHED,
        page: Int = 1,
    ): JavDbListPage {
        val url = JavDbUrlBuilder.makerUrl(makerId, filter, sort, page)
        val res = fetchHtmlWithFallback(url)
        if (res.html.isBlank()) {
            return JavDbListPage(emptyList(), page, false, errorMessage = "無法載入片商作品（HTTP ${res.statusCode}）")
        }
        return JavDbHtmlParser.parseListPage(res.html, page, res.finalUrl)
    }

    fun fetchActorVideos(
        actorId: String,
        filters: Set<JavDbUrlBuilder.ActorFilter> = emptySet(),
        sort: JavDbUrlBuilder.ListSort = JavDbUrlBuilder.ListSort.PUBLISHED,
        page: Int = 1,
    ): JavDbListPage {
        val url = JavDbUrlBuilder.actorUrl(actorId, filters, sort, page)
        val res = fetchHtmlWithFallback(url)
        if (res.html.isBlank()) {
            return JavDbListPage(emptyList(), page, false, errorMessage = "無法載入女優作品（HTTP ${res.statusCode}）")
        }
        return JavDbHtmlParser.parseListPage(res.html, page, res.finalUrl)
    }

    fun resolveActorByName(actorName: String): JavDbActorRef? {
        val key = actorName.trim().lowercase(Locale.US)
        if (key.isBlank()) return null
        actorIdCacheByName[key]?.let { return it }
        val url = JavDbUrlBuilder.searchUrl(actorName, page = 1, filter = "actor")
        val res = fetchHtmlWithFallback(url)
        val parsed = JavDbHtmlParser.parseActorSearchFirst(res.html, actorName)
        if (parsed != null) {
            actorIdCacheByName[key] = parsed
        }
        return parsed
    }

    /** 依番號（如 SSIS-123）查詢 JavDB 詳情與觀眾短評（含 20 分鐘記憶體快取） */
    fun fetchDetailAndReviewsByCode(rawCode: String, forceRefresh: Boolean = false): JavDbDetailBundle {
        val code = JavDbScraper.normalizeJavCode(rawCode)
        val cacheKey = code.uppercase(Locale.US)
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            bundleCacheByCode[cacheKey]?.let { (ts, cached) ->
                if (now - ts < CACHE_TTL_MS && cached.detail != null) {
                    return cached
                }
            }
        }

        val searchUrl = JavDbUrlBuilder.searchUrl(code, page = 1, filter = "all")
        val searchRes = fetchHtmlWithFallback(searchUrl)
        val listPage = JavDbHtmlParser.parseListPage(searchRes.html, page = 1, finalUrl = searchRes.finalUrl)
        if (listPage.isChallenge) {
            return JavDbDetailBundle(null, emptyList(), isChallenge = true, errorMessage = listPage.errorMessage, fallbackUrl = searchUrl)
        }
        if (listPage.isLoginRequired) {
            return JavDbDetailBundle(null, emptyList(), isLoginRequired = true, errorMessage = listPage.errorMessage, fallbackUrl = searchUrl)
        }

        val matched = listPage.items.firstOrNull {
            JavDbScraper.normalizeJavCode(it.code).equals(code, ignoreCase = true)
        } ?: listPage.items.firstOrNull()

        if (matched == null) {
            return JavDbDetailBundle(
                detail = null,
                reviews = emptyList(),
                errorMessage = "在 JavDB 找不到番號 $code 的資料",
                fallbackUrl = searchUrl,
            )
        }

        val bundle = fetchDetailAndReviewsById(matched.videoId, forceRefresh = forceRefresh)
        if (bundle.detail != null) {
            bundleCacheByCode[cacheKey] = System.currentTimeMillis() to bundle
        }
        return bundle
    }

    /** 依 JavDB VideoID 直接抓詳情與觀眾短評（詳情與短評分離，互不拖累） */
    fun fetchDetailAndReviewsById(videoId: String, forceRefresh: Boolean = false): JavDbDetailBundle {
        val cleanId = videoId.trim()
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            bundleCacheById[cleanId]?.let { (ts, cached) ->
                if (now - ts < CACHE_TTL_MS && cached.detail != null) {
                    return cached
                }
            }
        }

        val detailUrl = JavDbUrlBuilder.videoUrl(cleanId)
        val detailRes = fetchHtmlWithFallback(detailUrl)
        if (JavDbHtmlParser.isCloudflareChallenge(detailRes.html)) {
            return JavDbDetailBundle(null, emptyList(), isChallenge = true, errorMessage = "需要通過 Cloudflare 驗證", fallbackUrl = detailUrl)
        }
        if (JavDbHtmlParser.isLoginPage(detailRes.html, detailRes.finalUrl)) {
            return JavDbDetailBundle(null, emptyList(), isLoginRequired = true, errorMessage = "JavDB 要求登入後檢視", fallbackUrl = detailUrl)
        }

        val detail = JavDbHtmlParser.parseDetailPage(detailRes.html, cleanId, detailRes.finalUrl)
            ?: return JavDbDetailBundle(null, emptyList(), errorMessage = "解析作品詳情失敗（HTTP ${detailRes.statusCode}）", fallbackUrl = detailUrl)

        val reviewsUrl = JavDbUrlBuilder.reviewsUrl(cleanId, page = 1)
        val reviewsRes = fetchHtmlWithFallback(reviewsUrl)
        val reviewsParsed = JavDbHtmlParser.parseReviewsPage(reviewsRes.html, reviewsRes.finalUrl, page = 1)
        val totalReviewsCount = reviewsParsed.totalCount
            ?: JavDbHtmlParser.extractReviewTotalCount(detailRes.html)
        val reviewsErr = when {
            reviewsParsed.isChallenge -> "短評區被驗證攔截"
            reviewsParsed.isLoginRequired -> "短評區需登入 JavDB 後檢視"
            else -> reviewsParsed.errorMessage
        }

        val bundle = JavDbDetailBundle(
            detail = detail,
            reviews = reviewsParsed.reviews,
            reviewsHasNext = reviewsParsed.hasNext,
            reviewsPage = 1,
            reviewsTotalCount = totalReviewsCount,
            reviewsError = reviewsErr,
            fallbackUrl = detailUrl,
        )
        bundleCacheById[cleanId] = System.currentTimeMillis() to bundle
        if (detail.code.isNotBlank()) {
            bundleCacheByCode[JavDbScraper.normalizeJavCode(detail.code).uppercase(Locale.US)] =
                System.currentTimeMillis() to bundle
        }
        return bundle
    }

    /** 載入指定頁碼的短評（第 2 頁、第 3 頁…），若整頁皆被 magnet/ed2k 過濾則自動續翻最多 2 頁，並合併快取 */
    fun fetchMoreReviews(videoId: String, startPage: Int): JavDbReviewsResult {
        val cleanId = videoId.trim()
        var currentPage = startPage.coerceAtLeast(1)
        val collected = ArrayList<JavDbReview>()
        var lastParsed: JavDbReviewsResult? = null
        var attempts = 0

        while (attempts < 3) {
            attempts++
            val url = JavDbUrlBuilder.reviewsUrl(cleanId, page = currentPage)
            val res = fetchHtmlWithFallback(url)
            val parsed = JavDbHtmlParser.parseReviewsPage(res.html, res.finalUrl, page = currentPage)
            lastParsed = parsed
            if (parsed.isChallenge || parsed.isLoginRequired || parsed.errorMessage.isNotBlank()) {
                return parsed
            }
            collected.addAll(parsed.reviews)
            if (collected.isNotEmpty() || !parsed.hasNext) {
                break
            }
            currentPage++
        }

        val finalHasNext = lastParsed?.hasNext == true
        val finalTotal = lastParsed?.totalCount
        val result = JavDbReviewsResult(
            reviews = collected,
            hasNext = finalHasNext,
            page = currentPage,
            totalCount = finalTotal,
        )

        // 把新頁短評合併寫回快取，避免重開面板後又退回只有前 10 則
        bundleCacheById[cleanId]?.let { (_, cached) ->
            val merged = (cached.reviews + collected).distinctBy {
                it.id.ifBlank { "${it.author}|${it.date}|${it.content}" }
            }
            val updated = cached.copy(
                reviews = merged,
                reviewsHasNext = finalHasNext,
                reviewsPage = currentPage,
                reviewsTotalCount = finalTotal ?: cached.reviewsTotalCount,
            )
            val now = System.currentTimeMillis()
            bundleCacheById[cleanId] = now to updated
            updated.detail?.code?.takeIf { it.isNotBlank() }?.let { code ->
                bundleCacheByCode[JavDbScraper.normalizeJavCode(code).uppercase(Locale.US)] = now to updated
            }
        }
        return result
    }

    /**
     * 書籤自動補全專用：僅抓詳情頁（不額外抓短評頁，更快更省流量），
     * 會優先命中記憶體快取，並自動轉為繁體中文 [JavVideoDetail]。
     */
    fun fetchVideoDetailOnlyByCode(rawCode: String): JavVideoDetail? {
        val code = JavDbScraper.normalizeJavCode(rawCode)
        if (code.isBlank() || JavDbScraper.isFc2Code(code)) return null
        val cacheKey = code.uppercase(Locale.US)
        val now = System.currentTimeMillis()
        bundleCacheByCode[cacheKey]?.let { (ts, cached) ->
            if (now - ts < CACHE_TTL_MS && cached.detail != null) {
                return cached.detail.toJavVideoDetail(code)
            }
        }
        val searchUrl = JavDbUrlBuilder.searchUrl(code, page = 1, filter = "all")
        val searchRes = fetchHtmlWithFallback(searchUrl)
        if (JavDbHtmlParser.isCloudflareChallenge(searchRes.html) ||
            JavDbHtmlParser.isLoginPage(searchRes.html, searchRes.finalUrl)
        ) return null

        val listPage = JavDbHtmlParser.parseListPage(searchRes.html, page = 1, finalUrl = searchRes.finalUrl)
        if (listPage.isChallenge || listPage.isLoginRequired) return null
        val matched = listPage.items.firstOrNull {
            JavDbScraper.normalizeJavCode(it.code).equals(code, ignoreCase = true)
        } ?: listPage.items.firstOrNull {
            it.code.replace("-", "").equals(code.replace("-", ""), ignoreCase = true)
        } ?: return null

        return fetchVideoDetailOnlyById(matched.videoId, fallbackCode = code)
    }

    /** 書籤補全／URL 校正專用：直接依 JavDB videoId 或 detailUrl 抓取繁體詳情 */
    fun fetchVideoDetailOnlyById(videoId: String, fallbackCode: String = ""): JavVideoDetail? {
        val cleanId = videoId.trim()
        if (cleanId.isBlank()) return null
        val now = System.currentTimeMillis()
        bundleCacheById[cleanId]?.let { (ts, cached) ->
            if (now - ts < CACHE_TTL_MS && cached.detail != null) {
                return cached.detail.toJavVideoDetail(fallbackCode)
            }
        }
        val detailUrl = JavDbUrlBuilder.videoUrl(cleanId)
        val detailRes = fetchHtmlWithFallback(detailUrl)
        if (JavDbHtmlParser.isCloudflareChallenge(detailRes.html) ||
            JavDbHtmlParser.isLoginPage(detailRes.html, detailRes.finalUrl)
        ) return null
        val detail = JavDbHtmlParser.parseDetailPage(detailRes.html, cleanId, detailRes.finalUrl) ?: return null
        return detail.toJavVideoDetail(fallbackCode)
    }

    private fun fetchHtmlWithFallback(url: String): HtmlFetchResult {
        val direct = fetchViaOkHttp(url)
        val needWebViewFallback = direct.html.isBlank() ||
            direct.statusCode == 403 ||
            direct.statusCode == 503 ||
            JavDbHtmlParser.isCloudflareChallenge(direct.html)
        if (!needWebViewFallback) {
            return direct
        }
        val webViewRes = fetchViaHiddenWebView(url)
        return if (webViewRes.html.isNotBlank() && !JavDbHtmlParser.isCloudflareChallenge(webViewRes.html)) {
            webViewRes
        } else if (webViewRes.html.isNotBlank()) {
            webViewRes
        } else {
            direct
        }
    }

    private fun fetchViaOkHttp(url: String): HtmlFetchResult {
        val cookie = runCatching { CookieManager.getInstance().getCookie(JavDbUrlBuilder.BASE_URL) }
            .getOrNull().orEmpty()
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", MOBILE_UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7")
            .header("Referer", "${JavDbUrlBuilder.BASE_URL}/")
        if (cookie.isNotBlank()) {
            reqBuilder.header("Cookie", cookie)
        }
        return try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                HtmlFetchResult(
                    html = resp.body?.string().orEmpty(),
                    finalUrl = resp.request.url.toString(),
                    statusCode = resp.code,
                )
            }
        } catch (_: Exception) {
            HtmlFetchResult("", url, 0)
        }
    }

    /** 背景隱藏 WebView 降級抓取（共用手機已通過 Cloudflare 的 Cookie） */
    private fun fetchViaHiddenWebView(url: String): HtmlFetchResult {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return HtmlFetchResult("", url, 0)
        }
        val latch = CountDownLatch(1)
        var capturedHtml = ""
        var capturedUrl = url
        val mainHandler = Handler(Looper.getMainLooper())

        mainHandler.post {
            try {
                val webView = WebView(context.applicationContext)
                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    loadsImagesAutomatically = false
                    blockNetworkImage = true
                    userAgentString = MOBILE_UA
                }
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

                var done = false
                fun finishCapture(html: String, currentUrl: String) {
                    if (done) return
                    done = true
                    capturedHtml = html
                    capturedUrl = currentUrl
                    runCatching {
                        webView.stopLoading()
                        webView.destroy()
                    }
                    latch.countDown()
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, finishedUrl: String) {
                        if (done) return
                        mainHandler.postDelayed({
                            if (done) return@postDelayed
                            view.evaluateJavascript("document.documentElement.outerHTML") { raw ->
                                val decoded = decodeJsString(raw)
                                if (JavDbHtmlParser.isCloudflareChallenge(decoded)) {
                                    // 給 Cloudflare JS 驗證額外 2.5 秒自動過關機會
                                    mainHandler.postDelayed({
                                        if (done) return@postDelayed
                                        view.evaluateJavascript("document.documentElement.outerHTML") { raw2 ->
                                            finishCapture(decodeJsString(raw2), view.url ?: finishedUrl)
                                        }
                                    }, 2500L)
                                } else {
                                    finishCapture(decoded, view.url ?: finishedUrl)
                                }
                            }
                        }, 600L)
                    }
                }
                mainHandler.postDelayed({
                    finishCapture("", url)
                }, 11_000L)
                webView.loadUrl(url)
            } catch (_: Exception) {
                latch.countDown()
            }
        }

        latch.await(12, TimeUnit.SECONDS)
        return HtmlFetchResult(capturedHtml, capturedUrl, if (capturedHtml.isNotBlank()) 200 else 0)
    }

    private fun decodeJsString(raw: String?): String {
        if (raw == null || raw == "null") return ""
        return runCatching {
            org.json.JSONArray("[$raw]").optString(0, "")
        }.getOrDefault("")
    }
}

/**
 * JavDB 熱榜每日磁碟快取（影片熱榜、TOP 250、女優排行、最新片單共用）。
 * 以當地日期 yyyy-MM-dd 為基準，同一天內免重複發網路請求，跨日自動更新，
 * 也可透過 UI 右上角 ↻ 強制刷新覆寫今日快取。
 */
internal class JavDbDailyDiskCache(context: Context) {
    private val cacheDir = File(context.applicationContext.cacheDir, "javdb_daily_cache")

    fun todayKey(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun fileFor(kind: String, url: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$kind|$url".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
        return File(cacheDir, "${kind}_$digest.json")
    }

    private fun pruneStaleFiles(today: String) {
        runCatching {
            if (!cacheDir.exists()) return
            cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".json")) {
                    val ageMs = System.currentTimeMillis() - f.lastModified()
                    if (ageMs > 36L * 60L * 60L * 1000L) {
                        f.delete()
                    } else if (f.length() < 64) {
                        val content = runCatching { f.readText() }.getOrDefault("")
                        if (!content.contains(today)) f.delete()
                    }
                }
            }
        }
    }

    fun readVideoPage(url: String, page: Int): JavDbListPage? {
        return runCatching {
            val file = fileFor("vlist", url)
            if (!file.exists()) return null
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val savedDate = obj.optString("date", "")
            val today = todayKey()
            if (savedDate != today) {
                file.delete()
                return null
            }
            val arr = obj.optJSONArray("items") ?: return null
            if (arr.length() == 0) return null
            val items = ArrayList<JavDbVideoSummary>(arr.length())
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                items.add(
                    JavDbVideoSummary(
                        videoId = it.optString("videoId"),
                        code = it.optString("code"),
                        title = it.optString("title"),
                        coverUrl = it.optString("coverUrl"),
                        fallbackThumbUrl = it.optString("fallbackThumbUrl"),
                        date = it.optString("date"),
                        scoreText = it.optString("scoreText"),
                        scoreValue = if (it.has("scoreValue") && !it.isNull("scoreValue")) it.optDouble("scoreValue") else null,
                        scoreCount = it.optInt("scoreCount", 0),
                        hasMagnet = it.optBoolean("hasMagnet", false),
                        hasSubtitle = it.optBoolean("hasSubtitle", false),
                        isPlayable = it.optBoolean("isPlayable", false),
                    )
                )
            }
            JavDbListPage(
                items = items,
                page = page,
                hasNext = obj.optBoolean("hasNext", false),
                fromDailyCache = true,
                cacheDate = savedDate,
            )
        }.getOrNull()
    }

    fun writeVideoPage(url: String, listPage: JavDbListPage) {
        runCatching {
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val today = todayKey()
            val arr = JSONArray()
            listPage.items.forEach { v ->
                arr.put(JSONObject().apply {
                    put("videoId", v.videoId)
                    put("code", v.code)
                    put("title", v.title)
                    put("coverUrl", v.coverUrl)
                    put("fallbackThumbUrl", v.fallbackThumbUrl)
                    put("date", v.date)
                    put("scoreText", v.scoreText)
                    if (v.scoreValue != null) put("scoreValue", v.scoreValue)
                    put("scoreCount", v.scoreCount)
                    put("hasMagnet", v.hasMagnet)
                    put("hasSubtitle", v.hasSubtitle)
                    put("isPlayable", v.isPlayable)
                })
            }
            val obj = JSONObject().apply {
                put("date", today)
                put("hasNext", listPage.hasNext)
                put("items", arr)
            }
            fileFor("vlist", url).writeText(obj.toString(), Charsets.UTF_8)
            pruneStaleFiles(today)
        }
    }

    fun readActorPage(url: String, page: Int): JavDbActorListPage? {
        return runCatching {
            val file = fileFor("actors", url)
            if (!file.exists()) return null
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val savedDate = obj.optString("date", "")
            val today = todayKey()
            if (savedDate != today) {
                file.delete()
                return null
            }
            val arr = obj.optJSONArray("items") ?: return null
            if (arr.length() == 0) return null
            val items = ArrayList<JavDbActorRankItem>(arr.length())
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                items.add(
                    JavDbActorRankItem(
                        id = it.optString("id"),
                        name = it.optString("name"),
                        avatarUrl = it.optString("avatarUrl"),
                        rankIndex = it.optInt("rankIndex", i + 1),
                    )
                )
            }
            JavDbActorListPage(
                items = items,
                page = page,
                hasNext = obj.optBoolean("hasNext", false),
                fromDailyCache = true,
                cacheDate = savedDate,
            )
        }.getOrNull()
    }

    fun writeActorPage(url: String, actorPage: JavDbActorListPage) {
        runCatching {
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val today = todayKey()
            val arr = JSONArray()
            actorPage.items.forEach { a ->
                arr.put(JSONObject().apply {
                    put("id", a.id)
                    put("name", a.name)
                    put("avatarUrl", a.avatarUrl)
                    put("rankIndex", a.rankIndex)
                })
            }
            val obj = JSONObject().apply {
                put("date", today)
                put("hasNext", actorPage.hasNext)
                put("items", arr)
            }
            fileFor("actors", url).writeText(obj.toString(), Charsets.UTF_8)
            pruneStaleFiles(today)
        }
    }
}
