package com.example.javbrowser

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class SalesRankingRepository(private val context: Context) {
    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS).callTimeout(40, TimeUnit.SECONDS).followRedirects(true).build()

    private fun get(url: String, cookie: String = ""): Document {
        val builder = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36")
        if (cookie.isNotBlank()) builder.header("Cookie", cookie)
        client.newCall(builder.build()).execute().use { response ->
            check(response.isSuccessful) { "HTTP ${response.code}" }
            val body = checkNotNull(response.body) { "來源回應沒有內容" }
            return Jsoup.parse(body.byteStream(), body.contentType()?.charset()?.name(), response.request.url.toString())
        }
    }

    fun fetchAll(): List<SalesSection> {
        val previous = loadCache(context)?.first.orEmpty().associateBy { it.id }
        val result = mutableListOf<SalesSection>()
        fun source(id: String, title: String, category: SalesCategory, url: String, fetch: () -> SalesSnapshot) {
            val fresh = try {
                val data = fetch()
                SalesSection(id, title, category, data.period, "", data.sourceUrl, data.items,
                    sourceName = data.sourceName, scope = data.scope, method = data.method, sourceDate = data.sourceDate,
                    capturedAt = System.currentTimeMillis(), month = data.month)
            } catch (e: Exception) {
                SalesSection(id, title, category, "統計期間尚未取得", "", url, emptyList(),
                    error = (e.message ?: e.javaClass.simpleName).take(120),
                    sourceName = title.substringBefore('｜'), scope = "來源未確認", method = "無法查證，未推估名次或銷量。")
            }
            result += SalesRankingParsers.preservePrevious(fresh, previous[id])
        }
        source("proclivity", "FANZA｜女優月榜", SalesCategory.ONLINE, PROCLIVITY) {
            try { SalesRankingParsers.proclivity(get(PROCLIVITY)) }
            catch (primary: Exception) {
                // A fallback is explicitly identified as Top 20 and as sharing the primary source.
                val calendar = Calendar.getInstance(TimeZone.getTimeZone("Asia/Tokyo")).apply { add(Calendar.MONTH, -1) }
                val names = arrayOf("january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december")
                val url = "https://blog.kskjapan-store.com/rankings/monthly-ranking-${names[calendar.get(Calendar.MONTH)]}-${calendar.get(Calendar.YEAR)}/"
                try { SalesRankingParsers.wire(get(url)) } catch (_: Exception) { throw primary }
            }
        }
        source("neoero", "neoero｜作品趨勢（暫定）", SalesCategory.ONLINE, NEOERO) {
            val archive = get(NEOERO)
            val url = SalesRankingParsers.newestLink(archive) {
                it.text().contains("セクシービデオランキング") && it.attr("href").contains("/article/") &&
                    it.text().contains("確定") && !it.text().contains("暫定")
            }
            SalesRankingParsers.neoero(get(url))
        }
        val fanzaIds = listOf("fanza_video", "fanza_amateur", "fanza_vr", "fanza_amateur_vr")
        val fanzaTitles = listOf("影片", "素人", "影片 VR", "素人 VR")
        try {
            val archive = get(FANZA_ARCHIVE)
            val url = SalesRankingParsers.newestLink(archive) { Regex("/3d/rank/monthly/20\\d{2}-\\d{2}/?$").containsMatchIn(it.absUrl("href")) }
            val data = SalesRankingParsers.fanza(get(url))
            data.forEachIndexed { i, snapshot ->
                val old = previous[fanzaIds[i]]
                // Keep the first successful local snapshot of a monthly archive unchanged.
                val fresh = if (old != null && old.month == snapshot.month && old.sourceUrl == snapshot.sourceUrl && old.capturedAt > 0) old.copy(error = "")
                else SalesSection(fanzaIds[i], "FANZAFANS3D｜${fanzaTitles[i]}月末評價參考榜", SalesCategory.ONLINE,
                    snapshot.period, "", snapshot.sourceUrl, snapshot.items, sourceName = snapshot.sourceName,
                    scope = snapshot.scope, method = snapshot.method, sourceDate = snapshot.sourceDate,
                    capturedAt = System.currentTimeMillis(), month = snapshot.month)
                result += SalesRankingParsers.preservePrevious(fresh, old)
            }
        } catch (e: Exception) {
            fanzaIds.forEachIndexed { i, id ->
                val failure = SalesSection(id, "FANZAFANS3D｜${fanzaTitles[i]}月末評價參考榜", SalesCategory.ONLINE,
                    "統計期間尚未取得", "", FANZA_ARCHIVE, emptyList(), (e.message ?: "來源暫時無法更新").take(120),
                    sourceName = "FANZAFANS3D", scope = fanzaTitles[i], method = "非官方整月銷量。")
                result += SalesRankingParsers.preservePrevious(failure, previous[id])
            }
        }
        source("mgs", "MGS｜作品月榜", SalesCategory.ONLINE, MGS_ARCHIVE) {
            val archive = get(MGS_ARCHIVE)
            val url = SalesRankingParsers.newestLink(archive) { it.text().contains("MGS動画 月間ランキング") }
            val periods = archive.select("a[href]").toList().filter { it.text().contains("MGS動画 月間ランキング") }
                .map { SalesRankingParsers.month(it.text()) }.filter(String::isNotBlank).distinct().sortedDescending().take(6)
            val data = SalesRankingParsers.mgs(get(url))
            data.copy(method = data.method + " 來源目錄可查月份：${periods.joinToString("、")}；觀察到連續月份不代表保證日後每月更新。")
        }
        source("nobunaga", "信長書店｜實體 DVD 公開榜", SalesCategory.PHYSICAL, NOBUNAGA) {
            val archive = get(NOBUNAGA)
            val url = SalesRankingParsers.newestLink(archive) { it.text().contains("信長書店グループDVDランキング") }
            SalesRankingParsers.nobunaga(get(url))
        }
        source("tokyo", "東京書店｜實體 DVD 公開榜", SalesCategory.PHYSICAL, TOKYO) {
            SalesRankingParsers.tokyo(get(TOKYO, "AUTH_TYOKYOSYOTEN_LEPTON=1"))
        }
        source("kaitori", "買取りまっくす｜店頭公開榜", SalesCategory.PHYSICAL, KAITORI) {
            SalesRankingParsers.kaitori(get(KAITORI))
        }
        return result
    }

    companion object {
        const val CACHE_MAX_AGE = 24L * 60 * 60 * 1000
        private const val PREFS = "sales_ranking_cache"
        private const val PROCLIVITY = "https://proclivity-db.com/"
        private const val NEOERO = "https://neoero.net/"
        private const val FANZA_ARCHIVE = "https://fanzafans.jp/3d/rank/monthly"
        private const val MGS_ARCHIVE = "https://shiroutowiki.work/ranking/"
        private const val NOBUNAGA = "https://www.e-nobunaga.com/blog/dvd/"
        private const val TOKYO = "https://tyokyosyoten-lepton.com/adult_dvd_ranking/"
        private const val KAITORI = "http://www.kaitorimax.com/ranking/ranking.html"

        @Synchronized
        fun saveCache(context: Context, sections: List<SalesSection>) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val history = loadHistory(context).toMutableList()
            sections.filter { it.month.isNotBlank() && it.capturedAt > 0 && it.error.isBlank() && it.items.isNotEmpty() }.forEach { section ->
                // Save a bounded, immutable first capture of each source/month for comparison.
                if (history.none { it.id == section.id && it.month == section.month }) history += section
            }
            val bounded = history.groupBy { it.id }.values.flatMap { it.sortedByDescending { s -> s.month }.take(24) }
            prefs.edit().putString("data_v2", encode(sections)).putString("history_v2", encode(bounded))
                .putLong("time_v2", System.currentTimeMillis()).apply()
        }

        fun loadCache(context: Context): Pair<List<SalesSection>, Long>? = try {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val modern = prefs.getString("data_v2", null)
            val raw = modern ?: prefs.getString("data", null)
            if (raw == null) null else {
                val time = prefs.getLong(if (modern != null) "time_v2" else "time", 0L)
                decode(raw) to if (modern != null) time else 0L // Refresh unverifiable legacy provenance immediately.
            }
        } catch (_: Exception) { null }

        fun loadHistory(context: Context): List<SalesSection> = try {
            decode(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("history_v2", "[]") ?: "[]")
        } catch (_: Exception) { emptyList() }

        private fun encode(sections: List<SalesSection>): String = JSONArray().apply {
            sections.forEach { section -> put(JSONObject().apply {
                put("id", section.id); put("title", section.title); put("category", section.category.name)
                put("period", section.period); put("note", section.note); put("sourceUrl", section.sourceUrl); put("error", section.error)
                put("sourceName", section.sourceName); put("scope", section.scope); put("method", section.method)
                put("sourceDate", section.sourceDate); put("capturedAt", section.capturedAt); put("month", section.month)
                put("items", JSONArray().apply { section.items.forEach { item -> put(JSONObject().apply {
                    put("rank", item.rank ?: JSONObject.NULL); put("title", item.title); put("actress", item.actress); put("code", item.code)
                    put("maker", item.maker); put("detail", item.detail); put("imageUrl", item.imageUrl); put("linkUrl", item.linkUrl)
                }) } })
            }) }
        }.toString()

        private fun decode(raw: String): List<SalesSection> {
            val arr = JSONArray(raw)
            return (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i); val items = o.getJSONArray("items")
                SalesSection(o.getString("id"), o.getString("title"), SalesCategory.valueOf(o.getString("category")),
                    o.getString("period"), o.optString("note"), o.getString("sourceUrl"),
                    (0 until items.length()).map { SalesItem.fromJson(items.getJSONObject(it)) }, o.optString("error"),
                    o.optString("sourceName", "舊快取：來源名稱未分欄記錄"), o.optString("scope", "舊快取：類別範圍未記錄"),
                    o.optString("method", "舊快取：算法未查證"), o.optString("sourceDate", "舊快取未記錄日期"),
                    o.optLong("capturedAt", 0L), o.optString("month"))
            }
        }
    }
}
