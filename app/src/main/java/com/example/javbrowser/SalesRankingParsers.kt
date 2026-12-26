package com.example.javbrowser

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URI
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** Provenance belongs to a source snapshot, never to the last app refresh attempt. */
data class SalesSnapshot(
    val period: String,
    val items: List<SalesItem>,
    val sourceUrl: String,
    val sourceName: String,
    val scope: String,
    val method: String,
    val sourceDate: String = "來源未公布",
    val month: String = ""
)

object SalesRankingParsers {
    private fun ascii(text: String) = text.map {
        if (it in '０'..'９') ('0'.code + it.code - '０'.code).toChar() else it
    }.joinToString("")

    fun month(text: String): String = Regex("(20\\d{2})[年/.-](\\d{1,2})(?:月|(?=[/\\s.-]|$))")
        .find(ascii(text))?.let {
            val m = it.groupValues[2].toInt()
            if (m in 1..12) "%s-%02d".format(Locale.ROOT, it.groupValues[1], m) else ""
        }.orEmpty()

    fun date(text: String): String = Regex("(20\\d{2})[年/.-](\\d{1,2})[月/.-](\\d{1,2})")
        .find(ascii(text))?.let {
            val y = it.groupValues[1].toInt(); val m = it.groupValues[2].toInt(); val d = it.groupValues[3].toInt()
            try {
                Calendar.getInstance(TimeZone.getTimeZone("Asia/Tokyo")).apply {
                    isLenient = false; clear(); set(y, m - 1, d); timeInMillis
                }
                "%04d-%02d-%02d".format(Locale.ROOT, y, m, d)
            } catch (_: IllegalArgumentException) { "" }
        }.orEmpty()

    fun publishedDate(doc: Element): String {
        val el = doc.selectFirst("meta[property=article:published_time], time[itemprop=datePublished], time.c-postTimes__posted, time[datetime], .entry .date, .entrybody .date, article .date, .date")
            ?: return ""
        return date(el.attr("content").ifBlank { el.attr("datetime") }.ifBlank { el.text() })
    }

    /** Compare explicit months and article dates; pinned/archive display order is irrelevant. */
    fun newestLink(archive: Document, accept: (Element) -> Boolean): String {
        return archive.select("a[href]").filter(accept).mapNotNull { a ->
            val url = a.absUrl("href")
            if (try { URI(url).host != URI(archive.location()).host } catch (_: Exception) { true }) return@mapNotNull null
            val articleDate = publishedDate(a.closest("article") ?: a.parent() ?: a)
            val month = month(a.text()).ifBlank { month(url.substringAfterLast('/').ifBlank { url }) }
                .ifBlank { month(url) }.ifBlank { articleDate.take(7) }
            if (url.isBlank() || month.isBlank()) null else Triple(url, month, articleDate)
        }.distinctBy { it.first }.maxWithOrNull(compareBy<Triple<String, String, String>> { it.second }.thenBy { it.third })
            ?.first ?: error("找不到有可查證日期的排行文章")
    }

    private fun image(el: Element?): String = el?.let {
        listOf("data-src", "data-lazy-src", "src").firstNotNullOfOrNull { attr ->
            it.absUrl(attr).takeIf { value -> value.startsWith("http://") || value.startsWith("https://") }
        }
    }.orEmpty()

    fun mgs(doc: Document): SalesSnapshot {
        val heading = doc.selectFirst("h1")?.text().orEmpty()
        val month = month(heading)
        require(month.isNotBlank() && heading.contains("月間ランキング")) { "MGS 文章不是有明確月份的月榜" }
        val table = doc.select("table.product-data-table tbody tr").mapNotNull { row ->
            val cells = row.select("td")
            if (cells.size < 4) return@mapNotNull null
            val rank = Regex("(\\d+)位").find(ascii(cells[1].text()))?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            val a = cells[1].selectFirst("a[href*=mgstage.com]") ?: return@mapNotNull null
            SalesItem(rank, a.text().trim(), cells[2].text(), cells[3].text(), cells.getOrNull(4)?.text().orEmpty(),
                cells.getOrNull(6)?.text().orEmpty(), image(cells[0].selectFirst("img")), a.absUrl("href"))
        }
        val cards = if (table.isNotEmpty()) table else doc.select("h2.wp-block-heading").mapNotNull { h ->
            val match = Regex("^(\\d+)位\\s*(.*?)（([^）]+)）").find(ascii(h.text())) ?: return@mapNotNull null
            val body = h.nextElementSibling()?.takeIf { it.hasClass("wp-block-columns") } ?: return@mapNotNull null
            val a = body.selectFirst("a[href*=mgstage.com]") ?: return@mapNotNull null
            val paras = body.select("p")
            val title = paras.firstOrNull { !it.hasClass("mgs-data") && !it.hasClass("mgs-meta") }?.text().orEmpty()
            val maker = Regex("メーカー[：:]\\s*([^★¥]+)").find(paras.joinToString("\n") { it.text() })?.groupValues?.get(1)?.lineSequence()?.firstOrNull()?.trim().orEmpty()
            SalesItem(match.groupValues[1].toInt(), title.ifBlank { match.groupValues[2] }, match.groupValues[2], match.groupValues[3],
                maker, imageUrl = image(body.selectFirst("img")), linkUrl = a.absUrl("href"))
        }
        val items = cards.distinctBy { it.rank }.sortedBy { it.rank }.take(50)
        require(items.isNotEmpty()) { "找不到 MGS 月榜作品；來源格式可能已改版" }
        return SalesSnapshot("$month 整月（來源標示）", items, doc.location(), "素人女優 wiki（MGS 第三方整理）",
            "來源標為 MGS 月榜，非僅素人分類；VR／總集編／特典版是否涵蓋未獨立確認。",
            "依原文名次呈現 ${items.size} 部；非 MGS 官方 API，未證實涵蓋全站所有類別。商品連回 MGS。" +
                if (heading.contains("TOP", true)) "來源本期僅公開 Top ${items.size}，不宣稱完整 50 名。" else "完整性以原文公開範圍為準。",
            publishedDate(doc).ifBlank { "來源未公布" }, month)
    }

    fun proclivity(doc: Document): SalesSnapshot {
        val month = doc.select("p").asSequence().map { it.text() }.filter { it.contains("月度") }
            .map(::month).firstOrNull(String::isNotEmpty).orEmpty()
        require(month.isNotEmpty()) { "無法確認女優榜統計月份" }
        val sourceDate = doc.select("p").asSequence().map { it.text() }.filter { it.contains("現在の情報") }
            .map(::date).firstOrNull(String::isNotEmpty).orEmpty()
        val items = doc.select("table.ranking-table tbody tr").mapNotNull { row ->
            val cells = row.select("td")
            val rank = cells.getOrNull(0)?.text()?.toIntOrNull() ?: return@mapNotNull null
            val name = cells.getOrNull(1)?.text().orEmpty()
            SalesItem(rank, name, name, detail = "上月變化：${cells.getOrNull(2)?.text().orEmpty()}　歷史最高：${cells.getOrNull(3)?.text().orEmpty()}",
                linkUrl = cells.getOrNull(1)?.selectFirst("a")?.absUrl("href").orEmpty())
        }.take(100)
        require(items.isNotEmpty()) { "女優榜結構已改版" }
        return SalesSnapshot("$month 整月（依來源記錄口徑）", items, doc.location(), "Proclivity-DB（FANZA 排名保存）",
            "FANZA 動畫女優榜；非作品榜。VR／總集編／特典版／素人納入方式未公布。",
            "官方未公布計算方式或銷量；第三方按月初記錄前月名次，不推估銷量。",
            sourceDate.ifBlank { "來源未公布" }, month)
    }

    fun wire(doc: Document): SalesSnapshot {
        val heading = doc.selectFirst("h1")?.text().orEmpty()
        val months = listOf("january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december")
        val m = months.indexOfFirst { heading.lowercase(Locale.ROOT).contains(it) } + 1
        val y = Regex("20\\d{2}").find(heading)?.value.orEmpty()
        require(m > 0 && y.isNotBlank()) { "備援女優榜月份不明" }
        val period = "%s-%02d".format(Locale.ROOT, y, m)
        val items = doc.select("h2").mapNotNull { h ->
            val match = Regex("^#(\\d+):\\s*(.+)").find(h.text()) ?: return@mapNotNull null
            val name = match.groupValues[2]
            SalesItem(match.groupValues[1].toInt(), name, name, linkUrl = doc.location() + "#" + h.id())
        }.distinctBy { it.rank }.sortedBy { it.rank }.take(20)
        require(items.isNotEmpty()) { "備援女優榜無資料" }
        val recorded = doc.select("p").firstOrNull { it.text().contains("as of") }?.text().orEmpty()
        val d = Regex("as of ([A-Za-z]+) (\\d{1,2}), (20\\d{2})").find(recorded)?.let {
            val i = months.indexOf(it.groupValues[1].lowercase(Locale.ROOT)) + 1
            if (i > 0) "%s-%02d-%02d".format(Locale.ROOT, it.groupValues[3], i, it.groupValues[2].toInt()) else ""
        }.orEmpty()
        return SalesSnapshot("$period 整月（備援來源標示）", items, doc.location(), "The JAV Actress Wire（備援，引用 Proclivity-DB）",
            "FANZA 動畫女優 Top 20；非完整 Top 100。其他類別納入方式未公布。",
            "官方未公布計算方式；備援與主來源同源，不當成獨立交叉驗證。", d.ifBlank { "來源未公布" }, period)
    }

    fun editionGroups(items: List<SalesItem>): List<SalesItem> {
        fun key(item: SalesItem) = item.title.replace(Regex("[【\\[（(]特典映像収録版[】\\]）)]"), "")
            .replace(Regex("\\s+"), "").trim() + "|${item.actress}|${item.maker}"
        return items.groupBy(::key).values.flatMap { versions ->
            val special = versions.count { it.title.contains("特典映像収録版") }
            val normal = versions.count { !it.title.contains("特典映像収録版") }
            val merge = special == 1 && normal == 1 && versions.size == 2
            val displayed = if (merge) listOf(versions.minByOrNull { it.rank ?: Int.MAX_VALUE }!!) else versions
            displayed.map { best ->
            val badges = buildList {
                if (merge) add("普通版＋特典版合併；原始名次：${versions.mapNotNull { it.rank }.sorted().joinToString("、")}")
                if (Regex("デビュー|DEBUT", RegexOption.IGNORE_CASE).containsMatchIn(best.title)) add("出道作（依標題）")
                if (Regex("総集編|ベスト集|BEST", RegexOption.IGNORE_CASE).containsMatchIn(best.title)) add("總集編（依標題）")
            }
            best.copy(detail = listOf(best.detail, badges.joinToString("；")).filter(String::isNotBlank).joinToString("\n"))
            }
        }.sortedBy { it.rank }
    }

    fun fanza(doc: Document): List<SalesSnapshot> {
        val month = month(doc.selectFirst("h1")?.text().orEmpty())
        require(month.isNotEmpty()) { "評價參考榜缺少月份" }
        val all = doc.select("li.work").mapNotNull { row ->
            val a = row.selectFirst("h3 a[href]") ?: return@mapNotNull null
            val rank = row.selectFirst(".position")?.text()?.toIntOrNull() ?: return@mapNotNull null
            val link = a.absUrl("href")
            val target = try { URLDecoder.decode(link.substringAfter("lurl=", "").substringBefore('&'), "UTF-8") } catch (_: Exception) { "" }
            val amateur = target.contains("/amateur/")
            val title = a.text()
            val vr = Regex("【[^】]*VR[^】]*】|\\[[^]]*VR[^]]*]|VR専用|VR作品", RegexOption.IGNORE_CASE).containsMatchIn(title)
            val item = SalesItem(rank, title, actress = if (amateur) "" else row.selectFirst(".rank-meta")?.text().orEmpty(),
                code = Regex("[?&]id=([^&]+)").find(target)?.groupValues?.get(1).orEmpty(),
                maker = if (amateur) row.selectFirst(".rank-meta")?.text().orEmpty() else "", imageUrl = image(row.selectFirst("img")), linkUrl = target.ifBlank { link })
            Triple(if (amateur) "amateur" else "video", vr, item)
        }.distinctBy { Triple(it.first, it.second, it.third.rank) }
        require(all.isNotEmpty()) { "評價參考榜頁面結構已改版" }
        val basis = doc.select("p").map { it.text() }.firstOrNull { it.contains("180日") && it.contains("評価") }.orEmpty()
        require(basis.isNotBlank()) { "評價榜統計窗或排序口徑已變動，等待重新確認" }
        return listOf("video" to false, "amateur" to false, "video" to true, "amateur" to true).map { (type, vr) ->
            val input = all.filter { it.first == type && it.second == vr }.map { it.third }
            val items = editionGroups(input)
            SalesSnapshot("$month 月末快照；近 180 日發售作品", items, doc.location(), "FANZAFANS3D（第三方評價參考榜）",
                "${if (type == "video") "影片" else "素人"}／${if (vr) "VR 獨立榜" else "排除 VR"}；含出道作、總集編（依標題標記）。",
                "來源標示：$basis。非官方整月銷量，亦非近 30 天銷售榜；與整月榜統計窗不同。" +
                    "同類別同標題僅移除『特典映像収録版』後合併，取較高原始名次，非銷量相加、不重新編號。" +
                    "來源各類僅 Top 20；拆分／合併後本榜 ${items.size} 部，不補足 20 名。",
                "來源未公布定版／抓取日；不可視為每月 1 日官方快照", month)
        }
    }

    fun tokyo(doc: Document): SalesSnapshot {
        val items = doc.select("#sec1 .rows .list").mapNotNull { row ->
            val title = row.selectFirst(".body .title")?.text().orEmpty()
            if (title.isBlank()) return@mapNotNull null
            val rankEl = row.selectFirst(".ranking")
            val rank = Regex("\\d+").find(rankEl?.text().orEmpty())?.value?.toIntOrNull()
                ?: Regex("(?:rank|ranking)(\\d+)").find(rankEl?.className().orEmpty() + " " + rankEl?.selectFirst("img")?.attr("src").orEmpty())?.groupValues?.get(1)?.toIntOrNull()
                ?: return@mapNotNull null
            val fields = row.select("dl").associate { it.selectFirst("dt")?.text().orEmpty().replace(" ", "").replace("　", "") to it.selectFirst("dd")?.text().orEmpty() }
            SalesItem(rank, title, fields["出演者"].orEmpty(), maker = fields["メーカー"].orEmpty(), detail = fields["発売日"].orEmpty(), imageUrl = image(row.selectFirst(".img > img")), linkUrl = doc.location())
        }.distinctBy { it.rank }.sortedBy { it.rank }.take(20)
        require(items.isNotEmpty()) { "東京書店榜單無法讀取" }
        // Never mistake an individual product's release date for the ranking period.
        val heading = doc.select("#sec1 > h1, #sec1 > h2, #sec1 .inner > h2, .ranking-period, .period").joinToString(" ") { it.text() }
        val month = month(heading)
        return SalesSnapshot(month.ifBlank { "來源未標期間" }, items, doc.location(), "東京書店（官方）",
            "單一通路店內 DVD 排行；VR／總集編／特典版是否納入未公布。",
            "官方名次原樣呈現，不推估銷量；不等同全日本實體市場。", "來源未公布", month)
    }

    fun neoero(doc: Document): SalesSnapshot {
        val heading = doc.selectFirst("h1")?.text().orEmpty()
        val month = month(heading)
        require(month.isNotEmpty() && heading.contains("確定") && !heading.contains("暫定")) { "作品趨勢尚無可確認的確定版月份" }
        val items = doc.select("li.video-item").mapNotNull { row ->
            val title = row.selectFirst(".title-text")?.text().orEmpty()
            val rank = Regex("\\d+").find(row.selectFirst(".ranking-badge")?.text().orEmpty())?.value?.toIntOrNull()
            if (title.isBlank() || rank == null) return@mapNotNull null
            SalesItem(rank, title, row.selectFirst(".info .name")?.text()?.removePrefix("出演：")?.trim().orEmpty(),
                imageUrl = image(row.selectFirst(".thumbnail img")),
                linkUrl = row.select("a[href]").firstOrNull { it.absUrl("href").contains("mgstage.com") || it.absUrl("href").contains("dmm.co.jp") }
                    ?.absUrl("href") ?: doc.location())
        }.take(20)
        require(items.isNotEmpty()) { "找不到作品趨勢名次，來源可能改版" }
        return SalesSnapshot("$month（原文確定版；App 標示算法未確認）", items, doc.location(), "neoero（第三方趨勢整理）",
            "影片／素人／VR／總集編／特典版是否混排，來源口徑未確認。",
            "每日名次集計的公式、權重未確認；非官方整月銷量，不與其他榜合併計分。即使原文標『確定』，App 仍維持算法未確認標示。",
            publishedDate(doc).ifBlank { "來源未公布" }, month)
    }

    fun nobunaga(doc: Document): SalesSnapshot {
        val title = doc.select("h2").firstOrNull { it.text().contains("信長書店グループDVDランキング") }?.text().orEmpty()
        val published = publishedDate(doc)
        val items = doc.select(".entrybody h1, .entrybody h2, article h1").mapNotNull { h ->
            val rank = Regex("第[ 　]*([0-9]+)位").find(ascii(h.text()))?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            val block = mutableListOf<Element>()
            var cursor = h.nextElementSibling()
            while (cursor != null && block.size < 12) {
                if (Regex("第[ 　]*[0-9]+位").containsMatchIn(ascii(cursor.text())) && cursor.tagName() in listOf("h1", "h2")) break
                block += cursor
                cursor = cursor.nextElementSibling()
            }
            val name = block.firstOrNull { it.tagName() in listOf("h1", "h2", "h3") }?.text().orEmpty()
            if (name.isBlank()) return@mapNotNull null
            val info = block.joinToString(" ") { it.text() }
            SalesItem(rank, name, code = Regex("品番[：:]\\s*([A-Za-z0-9-]+)").find(info)?.groupValues?.get(1).orEmpty(),
                maker = Regex("メーカー[：:]\\s*([^　 ]+)").find(info)?.groupValues?.get(1).orEmpty(),
                imageUrl = image(block.asSequence().mapNotNull { it.selectFirst("img") }.firstOrNull()), linkUrl = doc.location())
        }.distinctBy { it.rank }.sortedBy { it.rank }
        require(items.isNotEmpty()) { "找不到信長書店原始名次" }
        val announcement = Regex("\\d{1,2}月発表").find(title)?.value.orEmpty()
        return SalesSnapshot("${published.take(7).ifBlank { announcement }} 發布期；來源未標統計期間", items, doc.location(), "信長書店（官方部落格）",
            "單一通路店內 DVD 排行；VR／總集編／特典版是否納入未公布。",
            "官方挑選介紹，名次可能不完整；保留原始跳號，不補齊、不重新編號。不等同全日本實體市場。",
            published.ifBlank { "來源未公布" }, published.take(7))
    }

    fun kaitori(doc: Document): SalesSnapshot {
        val items = doc.select("#list tbody tr").mapNotNull { row ->
            val rank = row.select("td.rank img[alt]").mapNotNull { Regex("(\\d+)位").find(ascii(it.attr("alt")))?.groupValues?.get(1)?.toIntOrNull() }.firstOrNull()
                ?: return@mapNotNull null
            val cover = row.selectFirst("td.photo img[src*=week_ranking]") ?: return@mapNotNull null
            val title = cover.attr("alt").replace(Regex("width=.*$"), "").trim().ifBlank { "第 $rank 名作品" }
            SalesItem(rank, title, detail = row.selectFirst("td.txt")?.ownText().orEmpty(), imageUrl = image(cover),
                linkUrl = row.selectFirst("td.txt h3 a[href]")?.absUrl("href").orEmpty())
        }.distinctBy { it.rank }.sortedBy { it.rank }.take(10)
        require(items.isNotEmpty()) { "找不到店頭排行榜" }
        return SalesSnapshot("來源未標期間", items, doc.location(), "買取りまっくす（官方）",
            "單一通路店內 DVD 排行；VR／總集編／特典版是否納入未公布。",
            "保留官方公開名次；統計期間未知，不等同全日本實體市場。")
    }

    fun preservePrevious(fresh: SalesSection, old: SalesSection?): SalesSection {
        if (old != null && old.items.isNotEmpty() && fresh.month.isNotEmpty() && old.month > fresh.month) {
            return old.copy(error = "來源回傳較舊期別 ${fresh.month}，保留 ${old.month} 已保存資料")
        }
        if (fresh.error.isBlank() || old == null || old.items.isEmpty()) return fresh
        return old.copy(error = fresh.error)
    }
}
