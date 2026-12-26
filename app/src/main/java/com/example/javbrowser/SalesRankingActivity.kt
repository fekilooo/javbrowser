package com.example.javbrowser

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.HorizontalScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.bumptech.glide.Glide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class SalesCategory { ONLINE, PHYSICAL }

data class SalesItem(
    val rank: Int?,
    val title: String,
    val actress: String = "",
    val code: String = "",
    val maker: String = "",
    val detail: String = "",
    val imageUrl: String = "",
    val linkUrl: String = ""
) {
    companion object {
        fun fromJson(o: JSONObject) = SalesItem(
            if (o.isNull("rank")) null else o.getInt("rank"), o.getString("title"), o.optString("actress"),
            o.optString("code"), o.optString("maker"), o.optString("detail"), o.optString("imageUrl"), o.optString("linkUrl"))
    }
}

data class SalesSection(
    val id: String,
    val title: String,
    val category: SalesCategory,
    val period: String,
    val note: String,
    val sourceUrl: String,
    val items: List<SalesItem>,
    val error: String = "",
    val sourceName: String = "來源未確認",
    val scope: String = "來源未公布",
    val method: String = "來源未公布計算方式",
    val sourceDate: String = "來源未公布",
    val capturedAt: Long = 0L,
    val month: String = ""
)

class SalesRankingActivity : LocalizedActivity() {
    private lateinit var recycler: RecyclerView
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var filters: LinearLayout
    private lateinit var sourceFilters: LinearLayout
    private lateinit var sourceScroll: HorizontalScrollView
    private var sections: List<SalesSection> = emptyList()
    private var selected: SalesCategory? = null
    private var selectedSource: String? = null
    private var selectedMonth: String? = null
    private var refreshing = false
    private val executor = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sales_ranking)
        recycler = findViewById(R.id.rv_sales)
        status = findViewById(R.id.tv_sales_status)
        progress = findViewById(R.id.progress_sales)
        filters = findViewById(R.id.sales_filters)
        sourceFilters = findViewById(R.id.sales_source_filters)
        sourceScroll = findViewById(R.id.sales_source_scroll)
        recycler.layoutManager = LinearLayoutManager(this)
        findViewById<Button>(R.id.btn_back_sales).setOnClickListener { finish() }
        findViewById<Button>(R.id.btn_refresh_sales).setOnClickListener { refresh(true) }
        buildFilters()
        SalesRankingScheduler.schedule(this)

        val cached = SalesRankingRepository.loadCache(this)
        if (cached != null) {
            sections = cached.first
            showSections()
            status.text = if (cached.second > 0) "App 上次更新：${formatTime(cached.second)}（本機快取；非統計期間）" else "正在更新舊版快取的來源資訊…"
            progress.visibility = View.GONE
            if (System.currentTimeMillis() - cached.second > SalesRankingRepository.CACHE_MAX_AGE) refresh(false)
        } else {
            refresh(false)
        }
    }

    private fun createFilterPill(label: String, active: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 12.5f
            setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#D7BFC9"))
            gravity = android.view.Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor(if (active) "#D85A87" else "#2B2029"))
                if (!active) setStroke(dp(1), Color.parseColor("#4A3644"))
                cornerRadius = dp(16).toFloat()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun buildFilters() {
        filters.removeAllViews()
        listOf("全部" to null, "線上" to SalesCategory.ONLINE, "實體 DVD" to SalesCategory.PHYSICAL).forEach { (label, category) ->
            val pill = createFilterPill(label, selected == category) {
                selected = category
                selectedSource = null
                selectedMonth = null
                buildFilters()
                buildSourceFilters()
                showSections()
            }
            filters.addView(pill, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)
            ).apply { marginEnd = dp(8) })
        }
        filters.addView(createFilterPill(selectedMonth ?: "歷史期別", selectedMonth != null) {
            val history = SalesRankingRepository.loadHistory(this)
            if (history.isEmpty()) {
                Toast.makeText(this, "尚未保存月份快照；成功更新後會開始保留", Toast.LENGTH_SHORT).show()
            } else {
                RoseDialogHelper.showActionMenu(
                    context = this,
                    title = "選擇已保存的月份（每來源首次成功抓取快照）",
                    actions = listOf(RoseDialogHelper.RoseAction(label = "最新資料") {
                        selectedMonth = null; buildFilters(); showSections()
                    }) + history.map { it.month }.distinct().sortedDescending().map { month ->
                        RoseDialogHelper.RoseAction(label = month) {
                            selectedMonth = month; buildFilters(); showSections()
                        }
                    }
                )
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)))
    }

    private fun buildSourceFilters() {
        sourceFilters.removeAllViews()
        val category = selected
        if (category == null) {
            sourceScroll.visibility = View.GONE
            return
        }
        sourceScroll.visibility = View.VISIBLE
        val choices = sections.filter { it.category == category }
        listOf("此類全部" to null).plus(choices.map { shortSourceName(it) to it.id }).forEach { (label, id) ->
            val pill = createFilterPill(label, selectedSource == id) {
                selectedSource = id
                buildSourceFilters()
                showSections()
            }
            sourceFilters.addView(pill, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)
            ).apply { marginEnd = dp(6) })
        }
    }

    private fun shortSourceName(section: SalesSection): String = when (section.id) {
        "proclivity" -> "Proclivity-DB"
        "neoero" -> "neoero"
        "mgs" -> "MGS"
        "nobunaga" -> "信長書店"
        "tokyo" -> "東京書店"
        "kaitori" -> "買取りまっくす"
        else -> section.title.substringBefore('｜')
    }

    private fun refresh(manual: Boolean) {
        if (refreshing) return
        refreshing = true
        progress.visibility = View.VISIBLE
        status.text = if (manual) "正在強制更新所有來源…" else "正在取得最新排行…"
        executor.execute {
            val result = SalesRankingRepository(this).fetchAll()
            if (result.any { it.items.isNotEmpty() }) SalesRankingRepository.saveCache(this, result)
            runOnUiThread {
                refreshing = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                sections = result
                progress.visibility = View.GONE
                buildSourceFilters()
                showSections()
                val ok = result.count { it.error.isBlank() && it.capturedAt > 0 }
                val failed = result.size - ok
                status.text = "App 更新：${formatTime(System.currentTimeMillis())}｜$ok 張榜成功" + if (failed > 0) "、$failed 張暫時無法更新（各榜資料日期見下方）" else "（統計期間見各榜）"
            }
        }
    }

    private fun showSections() {
        val data = selectedMonth?.let { month -> SalesRankingRepository.loadHistory(this).filter { it.month == month } } ?: sections
        val shown = data.filter {
            (selected == null || it.category == selected) && (selectedSource == null || it.id == selectedSource)
        }
        findViewById<TextView>(R.id.tv_sales_notice).text =
            (selectedMonth?.let { "目前顯示：$it 已保存月份快照，非今日即時榜。\n" } ?: "") +
            "各榜分開列出、不合併計分；各榜第一名不代表相同銷售規模。實體榜為單一通路店內排行，不代表全日本市場；評價與趨勢榜非官方整月銷量。" +
            if (shown.isEmpty()) "\n此期沒有符合條件的已保存榜單。" else ""
        recycler.adapter = SalesRankingAdapter(shown, ::openInsideApp, ::searchOnMissAv)
        recycler.scrollToPosition(0)
    }

    private fun searchOnMissAv(item: SalesItem) {
        val query = item.code.ifBlank { item.title.ifBlank { item.actress } }.trim()
        if (query.isBlank()) return
        val domainConfig = DomainConfig(AdFilterRules(this))
        openInsideApp(domainConfig.getMissAvSearchUrl(Uri.encode(query)))
    }

    private fun openInsideApp(url: String) {
        if (url.isBlank()) return
        // 不能直接指定 MainActivity：使用者可能已透過 AppIconManager 將它停用，
        // 改用目前啟用中的 launcher alias，建立獨立的瀏覽實例。
        // 保留 HOME → 銷售排行 → 瀏覽頁；X 只關閉瀏覽頁，不銷毀 HOME。
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        if (launchIntent == null) {
            Toast.makeText(this, "找不到 APP 主頁入口", Toast.LENGTH_SHORT).show()
            return
        }
        // getLaunchIntentForPackage 的 NEW_TASK / RESET_TASK_IF_NEEDED 會重用主頁，
        // 必須清除，且不能使用 REORDER_TO_FRONT 把原本的 HOME 移到上層。
        launchIntent.flags = 0
        launchIntent.putExtra(MainActivity.EXTRA_URL, url)
            .putExtra(MainActivity.EXTRA_RETURN_TO_SALES, true)
            .putExtra(MainActivity.EXTRA_CLEAR_HISTORY, true)
        runCatching { startActivity(launchIntent) }
            .onFailure {
                Toast.makeText(this, "無法開啟搜尋頁", Toast.LENGTH_SHORT).show()
            }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun formatTime(time: Long) = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.TAIWAN).format(Date(time))

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }
}

private class SalesRankingAdapter(
    sections: List<SalesSection>,
    private val openUrl: (String) -> Unit,
    private val searchItem: (SalesItem) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private data class Header(val section: SalesSection)
    private data class Row(val section: SalesSection, val item: SalesItem)
    private val rows = buildList<Any> {
        sections.forEach { section ->
            add(Header(section))
            section.items.forEach { add(Row(section, it)) }
            if (section.items.isEmpty()) add(Row(section, SalesItem(null,
                if (section.error.isBlank() && section.capturedAt > 0) "本期來源未列此類作品（0 部）" else "此來源目前無可顯示資料", detail = section.error)))
        }
    }

    override fun getItemViewType(position: Int) = if (rows[position] is Header) 0 else 1
    override fun getItemCount() = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == 0) HeaderHolder(inflater.inflate(R.layout.item_sales_source_header, parent, false))
        else ItemHolder(inflater.inflate(R.layout.item_sales_ranking, parent, false))
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Header -> (holder as HeaderHolder).bind(row.section, openUrl)
            is Row -> (holder as ItemHolder).bind(row.item, searchItem)
        }
    }

    private class HeaderHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.tv_source_title)
        private val period: TextView = view.findViewById(R.id.tv_source_period)
        private val note: TextView = view.findViewById(R.id.tv_source_note)
        fun bind(section: SalesSection, openUrl: (String) -> Unit) {
            title.text = section.title
            val captured = if (section.capturedAt > 0) SimpleDateFormat("yyyy-MM-dd HH:mm z", Locale.TAIWAN).apply {
                timeZone = java.util.TimeZone.getTimeZone("Asia/Tokyo")
            }.format(Date(section.capturedAt)) else "舊資料未記錄，不能推定日期"
            period.text = "統計期間：${section.period}\n來源記錄／發表日：${section.sourceDate}\n資料日期（App 實際抓取）：$captured" +
                if (section.error.isNotBlank()) "\n⚠ 來源暫時無法更新${if (section.items.isNotEmpty()) "，顯示上次成功資料" else "，尚無可用快取"}" else ""
            note.text = "來源：${section.sourceName}\n${section.sourceUrl}\n類別範圍：${section.scope}\n算法／完整性：${section.method}" +
                (if (section.note.isNotBlank()) "\n${section.note}" else "") +
                (if (section.error.isNotBlank()) "\n更新錯誤：${section.error}" else "")
            itemView.setOnClickListener { openUrl(section.sourceUrl) }
        }
    }

    private class ItemHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val rank: TextView = view.findViewById(R.id.tv_sales_rank)
        private val cover: ImageView = view.findViewById(R.id.iv_sales_cover)
        private val title: TextView = view.findViewById(R.id.tv_sales_title)
        private val meta: TextView = view.findViewById(R.id.tv_sales_meta)
        private val detail: TextView = view.findViewById(R.id.tv_sales_detail)
        fun bind(item: SalesItem, searchItem: (SalesItem) -> Unit) {
            rank.text = item.rank?.let { "#$it" } ?: "•"
            title.text = item.title
            val parts = mutableListOf<String>()
            if (item.actress.isNotBlank()) parts += "出演：${item.actress}"
            if (item.code.isNotBlank()) parts += "番號：${item.code}"
            if (item.maker.isNotBlank()) parts += "片商：${item.maker}"
            meta.text = parts.joinToString("\n")
            meta.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
            detail.text = item.detail
            detail.visibility = if (item.detail.isBlank()) View.GONE else View.VISIBLE
            cover.visibility = if (item.imageUrl.isBlank()) View.GONE else View.VISIBLE
            if (item.imageUrl.isNotBlank()) Glide.with(cover).load(item.imageUrl).centerCrop().into(cover) else Glide.with(cover).clear(cover)
            itemView.setOnClickListener(if (item.rank != null) View.OnClickListener { searchItem(item) } else null)
        }
    }
}

class SalesRankingWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val sections = SalesRankingRepository(applicationContext).fetchAll()
            if (sections.any { it.items.isNotEmpty() }) {
                SalesRankingRepository.saveCache(applicationContext, sections)
                Result.success()
            } else Result.retry()
        } catch (_: Exception) { Result.retry() }
    }
}

object SalesRankingScheduler {
    fun schedule(context: Context) {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = PeriodicWorkRequestBuilder<SalesRankingWorker>(24, TimeUnit.HOURS)
            .setConstraints(constraints).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "sales-ranking-daily", ExistingPeriodicWorkPolicy.UPDATE, request
        )
    }
}
