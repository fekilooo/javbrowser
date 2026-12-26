package com.example.javbrowser

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.cardview.widget.CardView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 原生 JavDB 瀏覽頁（免架伺服器，沿用手機 WebView Cookie）：
 * - MODE_RANKING（熱榜中心，每日自動磁碟快取一次，點 ↻ 可強制更新）：
 *   1. 🔥 影片熱榜（日榜 / 週榜 / 月榜 × 有碼 / 無碼 / 歐美）
 *   2. 🏆 TOP 250（經典 TOP250 / 2025 / 2024 / 2023）
 *   3. ♀ 女優排行（有碼 / 無碼 / 歐美熱門女優，點頭像直接看作品）
 *   4. 🆕 最新片單（全部 / 有碼 / 無碼 / 歐美 × 含中字 / 含短評 / 可下載 × 發行日 / 磁力更新）
 * - MODE_ACTOR：女優作品列表 ＋ 中字/單體/可下載/可播放篩選 ＋ 最新/評分/人氣排序。
 * - MODE_MAKER：片商作品列表 ＋ 中字/單體/可下載/可播放/預告片篩選 ＋ 排序。
 */
class JavDbBrowseActivity : AppCompatActivity() {

    enum class RankingSection(val label: String) {
        MOVIES("🔥 影片熱榜"),
        TOP250("🏆 TOP 250"),
        ACTORS("♀ 女優排行"),
        HOME("🆕 最新片單"),
    }

    companion object {
        const val EXTRA_MODE = "javdb_browse_mode"
        const val MODE_RANKING = "ranking"
        const val MODE_ACTOR = "actor"
        const val MODE_MAKER = "maker"
        const val EXTRA_ACTOR_ID = "javdb_actor_id"
        const val EXTRA_ACTOR_NAME = "javdb_actor_name"
        const val EXTRA_MAKER_ID = "javdb_maker_id"
        const val EXTRA_MAKER_NAME = "javdb_maker_name"

        fun startRanking(context: Context) {
            context.startActivity(Intent(context, JavDbBrowseActivity::class.java).apply {
                putExtra(EXTRA_MODE, MODE_RANKING)
            })
        }

        fun startActor(context: Context, actorId: String, actorName: String) {
            context.startActivity(Intent(context, JavDbBrowseActivity::class.java).apply {
                putExtra(EXTRA_MODE, MODE_ACTOR)
                putExtra(EXTRA_ACTOR_ID, actorId)
                putExtra(EXTRA_ACTOR_NAME, actorName)
            })
        }

        fun startMaker(context: Context, makerId: String, makerName: String) {
            context.startActivity(Intent(context, JavDbBrowseActivity::class.java).apply {
                putExtra(EXTRA_MODE, MODE_MAKER)
                putExtra(EXTRA_MAKER_ID, makerId)
                putExtra(EXTRA_MAKER_NAME, makerName)
            })
        }
    }

    private val apiClient by lazy { JavDbNativeClient(this) }
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val requestGen = AtomicInteger(0)

    private var mode: String = MODE_RANKING
    private var actorId: String = ""
    private var actorName: String = ""
    private var makerId: String = ""
    private var makerName: String = ""

    // 熱榜 4 大主分類與各自子篩選
    private var currentSection = RankingSection.MOVIES
    private var rankingPeriod = JavDbUrlBuilder.RankingPeriod.DAILY
    private var rankingType = JavDbUrlBuilder.RankingType.CENSORED
    private var top250Category = JavDbUrlBuilder.Top250Category.P250
    private var actorRankCategory = JavDbUrlBuilder.ActorRankCategory.CENSORED
    private var homeType = JavDbUrlBuilder.HomeType.ALL
    private var homeFilter = JavDbUrlBuilder.HomeFilter.ALL
    private var homeSort = JavDbUrlBuilder.HomeSort.PUBLISH

    // 女優 / 片商作品頁篩選
    private val selectedActorFilters = linkedSetOf<JavDbUrlBuilder.ActorFilter>()
    private var selectedMakerFilter = JavDbUrlBuilder.MakerFilter.ALL
    private var listSort = JavDbUrlBuilder.ListSort.PUBLISHED

    private val videoItems = ArrayList<JavDbVideoSummary>()
    private val actorItems = ArrayList<JavDbActorRankItem>()
    private var currentPage = 1
    private var hasNext = false
    private var isLoading = false

    private lateinit var tvTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var recyclerView: RecyclerView
    private lateinit var videoAdapter: VideoCardAdapter
    private lateinit var actorAdapter: ActorRankAdapter
    private lateinit var emptyBox: LinearLayout
    private lateinit var tvEmpty: TextView
    private lateinit var btnEmptyOpenWeb: Button

    // 熱榜分類膠囊與各子列容器
    private val sectionChips = LinkedHashMap<RankingSection, Button>()
    private var subRowMovies: HorizontalScrollView? = null
    private var subRowTop250: HorizontalScrollView? = null
    private var subRowActors: HorizontalScrollView? = null
    private var subRowHome: HorizontalScrollView? = null

    private val periodChips = LinkedHashMap<JavDbUrlBuilder.RankingPeriod, Button>()
    private val typeChips = LinkedHashMap<JavDbUrlBuilder.RankingType, Button>()
    private val top250Chips = LinkedHashMap<JavDbUrlBuilder.Top250Category, Button>()
    private val actorRankChips = LinkedHashMap<JavDbUrlBuilder.ActorRankCategory, Button>()
    private val homeTypeChips = LinkedHashMap<JavDbUrlBuilder.HomeType, Button>()
    private val homeFilterChips = LinkedHashMap<JavDbUrlBuilder.HomeFilter, Button>()
    private val homeSortChips = LinkedHashMap<JavDbUrlBuilder.HomeSort, Button>()

    private val actorFilterChips = LinkedHashMap<JavDbUrlBuilder.ActorFilter, Button>()
    private var btnActorFilterAll: Button? = null
    private val makerFilterChips = LinkedHashMap<JavDbUrlBuilder.MakerFilter, Button>()
    private val sortChips = LinkedHashMap<JavDbUrlBuilder.ListSort, Button>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (PrivacySettings(this).isScreenSecure) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }

        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_RANKING
        actorId = intent.getStringExtra(EXTRA_ACTOR_ID).orEmpty().trim()
        actorName = intent.getStringExtra(EXTRA_ACTOR_NAME).orEmpty().trim()
        makerId = intent.getStringExtra(EXTRA_MAKER_ID).orEmpty().trim()
        makerName = intent.getStringExtra(EXTRA_MAKER_NAME).orEmpty().trim()

        buildUi()
        applyGridLayoutManager()
        loadPage(reset = true, forceRefresh = false)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyGridLayoutManager()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun isActorRankingMode(): Boolean =
        mode == MODE_RANKING && currentSection == RankingSection.ACTORS

    private fun buildUi() {
        val density = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1A1419"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 1. 頂部標題列
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#251C23"))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val btnBack = createBarButton("←", "#3A2B36") { finish() }
        tvTitle = TextView(this).apply {
            text = when (mode) {
                MODE_ACTOR -> "♀ ${actorName.ifBlank { "女優作品" }}"
                MODE_MAKER -> "🏢 ${makerName.ifBlank { "片商作品" }}"
                else -> "🏆 JavDB 熱榜"
            }
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnOpenWeb = createBarButton("🌐官網", "#4A3443") {
            openUrlInMain(currentTargetUrl())
        }
        val btnRefresh = createBarButton("↻", "#3A2B36") {
            loadPage(reset = true, forceRefresh = true)
        }
        topBar.addView(btnBack)
        topBar.addView(tvTitle)
        topBar.addView(btnOpenWeb)
        topBar.addView(btnRefresh)
        root.addView(topBar)

        // 2. 分類／篩選膠囊列
        when (mode) {
            MODE_RANKING -> buildRankingFilterBars(root)
            MODE_ACTOR -> buildActorFilterBars(root)
            MODE_MAKER -> buildMakerFilterBars(root)
        }
        updateChipStyles()

        // 3. 狀態列
        tvStatus = TextView(this).apply {
            text = "載入中…"
            setTextColor(Color.parseColor("#D7BFC9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setBackgroundColor(Color.parseColor("#2A1F27"))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        root.addView(tvStatus)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#F48FB1"))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        }
        root.addView(progressBar)

        // 4. 網格清單與空/驗證狀態
        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        videoAdapter = VideoCardAdapter()
        actorAdapter = ActorRankAdapter()
        recyclerView = RecyclerView(this).apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
            clipToPadding = false
            adapter = videoAdapter
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0 || !hasNext || isLoading) return
                    val lm = rv.layoutManager as? GridLayoutManager ?: return
                    val totalCount = if (isActorRankingMode()) actorItems.size else videoItems.size
                    if (totalCount > 0 && lm.findLastVisibleItemPosition() >= totalCount - 6) {
                        loadPage(reset = false, forceRefresh = false)
                    }
                }
            })
        }
        emptyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(24), dp(24), dp(24), dp(24))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        tvEmpty = TextView(this).apply {
            text = "沒有找到內容"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#D7BFC9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        btnEmptyOpenWeb = Button(this).apply {
            text = "🌐 在內建瀏覽器開啟 JavDB（通過驗證/登入）"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            backgroundTintList = null
            setPadding(dp(16), dp(6), dp(16), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D85A87"))
                cornerRadius = 18f * density
            }
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(38)
            ).apply { topMargin = dp(14) }
            setOnClickListener { openUrlInMain(currentTargetUrl()) }
        }
        emptyBox.addView(tvEmpty)
        emptyBox.addView(btnEmptyOpenWeb)

        frame.addView(recyclerView)
        frame.addView(emptyBox)
        root.addView(frame)
        setContentView(root)
    }

    private fun buildRankingFilterBars(root: LinearLayout) {
        // 主分類排：影片熱榜 / TOP 250 / 女優排行 / 最新片單
        val (_, mainRow) = createChipScrollRow(root, "#221820")
        RankingSection.values().forEachIndexed { idx, sec ->
            val chip = createChipButton(sec.label, idx > 0) {
                if (currentSection != sec) {
                    currentSection = sec
                    updateChipStyles()
                    applyGridLayoutManager()
                    loadPage(reset = true, forceRefresh = false)
                }
            }
            sectionChips[sec] = chip
            mainRow.addView(chip)
        }

        // 子排 1：影片熱榜（日週月 × 有碼無碼歐美）
        val (scrollMovies, rowMovies) = createChipScrollRow(root, "#1D151B")
        subRowMovies = scrollMovies
        JavDbUrlBuilder.RankingPeriod.values().forEachIndexed { idx, p ->
            val chip = createChipButton(p.label, idx > 0) {
                if (rankingPeriod != p) {
                    rankingPeriod = p
                    updateChipStyles()
                    loadPage(reset = true, forceRefresh = false)
                }
            }
            periodChips[p] = chip
            rowMovies.addView(chip)
        }
        rowMovies.addView(createDividerView())
        JavDbUrlBuilder.RankingType.values().forEachIndexed { idx, t ->
            val chip = createChipButton(t.label, idx > 0) {
                if (rankingType != t) {
                    rankingType = t
                    updateChipStyles()
                    loadPage(reset = true, forceRefresh = false)
                }
            }
            typeChips[t] = chip
            rowMovies.addView(chip)
        }

        // 子排 2：TOP 250
        val (scrollTop250, rowTop250) = createChipScrollRow(root, "#1D151B")
        subRowTop250 = scrollTop250
        JavDbUrlBuilder.Top250Category.values().forEachIndexed { idx, cat ->
            val chip = createChipButton(cat.label, idx > 0) {
                if (top250Category != cat) {
                    top250Category = cat
                    updateChipStyles()
                    loadPage(reset = true, forceRefresh = false)
                }
            }
            top250Chips[cat] = chip
            rowTop250.addView(chip)
        }

        // 子排 3：女優排行
        val (scrollActors, rowActors) = createChipScrollRow(root, "#1D151B")
        subRowActors = scrollActors
        JavDbUrlBuilder.ActorRankCategory.values().forEachIndexed { idx, cat ->
            val chip = createChipButton(cat.label, idx > 0) {
                if (actorRankCategory != cat) {
                    actorRankCategory = cat
                    updateChipStyles()
                    loadPage(reset = true, forceRefresh = false)
                }
            }
            actorRankChips[cat] = chip
            rowActors.addView(chip)
        }

        // 子排 4：最新片單（類型 ｜ 篩選 ｜ 排序）
        val (scrollHome, rowHome) = createChipScrollRow(root, "#1D151B")
        subRowHome = scrollHome
        JavDbUrlBuilder.HomeType.values().forEachIndexed { idx, t ->
            val chip = createChipButton(t.label, idx > 0) {
                if (homeType != t) {
                    homeType = t
                    updateChipStyles()
                    loadPage(reset = true, forceRefresh = false)
                }
            }
            homeTypeChips[t] = chip
            rowHome.addView(chip)
        }
        rowHome.addView(createDividerView())
        JavDbUrlBuilder.HomeFilter.values().forEachIndexed { idx, f ->
            val chip = createChipButton(f.label, idx > 0) {
                if (homeFilter != f) {
                    homeFilter = f
                    updateChipStyles()
                    loadPage(reset = true, forceRefresh = false)
                }
            }
            homeFilterChips[f] = chip
            rowHome.addView(chip)
        }
        rowHome.addView(createDividerView())
        JavDbUrlBuilder.HomeSort.values().forEachIndexed { idx, s ->
            val chip = createChipButton("按${s.label}", idx > 0) {
                if (homeSort != s) {
                    homeSort = s
                    updateChipStyles()
                    loadPage(reset = true, forceRefresh = false)
                }
            }
            homeSortChips[s] = chip
            rowHome.addView(chip)
        }
    }

    private fun buildActorFilterBars(root: LinearLayout) {
        val (_, rowFilter) = createChipScrollRow(root, "#20171E")
        btnActorFilterAll = createChipButton("全部", false) {
            selectedActorFilters.clear()
            updateChipStyles()
            loadPage(reset = true, forceRefresh = false)
        }
        rowFilter.addView(btnActorFilterAll)
        JavDbUrlBuilder.ActorFilter.values().forEach { f ->
            val chip = createChipButton(f.label, true) {
                if (!selectedActorFilters.remove(f)) {
                    selectedActorFilters.add(f)
                }
                updateChipStyles()
                loadPage(reset = true, forceRefresh = false)
            }
            actorFilterChips[f] = chip
            rowFilter.addView(chip)
        }
        buildSortBar(root)
    }

    private fun buildMakerFilterBars(root: LinearLayout) {
        val (_, rowFilter) = createChipScrollRow(root, "#20171E")
        JavDbUrlBuilder.MakerFilter.values().forEachIndexed { idx, f ->
            val chip = createChipButton(f.label, idx > 0) {
                if (selectedMakerFilter != f) {
                    selectedMakerFilter = f
                    updateChipStyles()
                    loadPage(reset = true, forceRefresh = false)
                }
            }
            makerFilterChips[f] = chip
            rowFilter.addView(chip)
        }
        buildSortBar(root)
    }

    private fun buildSortBar(root: LinearLayout) {
        val (_, rowSort) = createChipScrollRow(root, "#1D151B")
        listOf(
            JavDbUrlBuilder.ListSort.PUBLISHED,
            JavDbUrlBuilder.ListSort.RATING,
            JavDbUrlBuilder.ListSort.POPULARITY,
            JavDbUrlBuilder.ListSort.WANT_COUNT,
            JavDbUrlBuilder.ListSort.WATCHED_COUNT,
        ).forEachIndexed { idx, s ->
            val chip = createChipButton("排序：${s.label}", idx > 0) {
                if (listSort != s) {
                    listSort = s
                    updateChipStyles()
                    loadPage(reset = true, forceRefresh = false)
                }
            }
            sortChips[s] = chip
            rowSort.addView(chip)
        }
    }

    private fun createDividerView(): View = View(this).apply {
        setBackgroundColor(Color.parseColor("#523B4B"))
        layoutParams = LinearLayout.LayoutParams(dp(1), dp(18)).apply {
            marginStart = dp(10)
            marginEnd = dp(10)
        }
    }

    private fun createChipScrollRow(parent: LinearLayout, bgHex: String): Pair<HorizontalScrollView, LinearLayout> {
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.parseColor(bgHex))
            setPadding(dp(8), dp(5), dp(8), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        scroll.addView(row)
        parent.addView(scroll)
        return scroll to row
    }

    private fun createChipButton(label: String, withMargin: Boolean, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            isSingleLine = true
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            backgroundTintList = null
            setPadding(dp(11), dp(2), dp(11), dp(2))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply {
                if (withMargin) marginStart = dp(6)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createBarButton(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            isSingleLine = true
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            backgroundTintList = null
            setPadding(dp(10), dp(2), dp(10), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
                marginStart = dp(5)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun styleChip(btn: Button, active: Boolean) {
        btn.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (active) "#D85A87" else "#342631"))
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), Color.parseColor(if (active) "#F8BBD0" else "#523B4B"))
        }
        btn.setTextColor(Color.parseColor(if (active) "#FFF5F8" else "#D7BFC9"))
    }

    private fun updateChipStyles() {
        sectionChips.forEach { (sec, btn) -> styleChip(btn, sec == currentSection) }
        subRowMovies?.visibility = if (currentSection == RankingSection.MOVIES) View.VISIBLE else View.GONE
        subRowTop250?.visibility = if (currentSection == RankingSection.TOP250) View.VISIBLE else View.GONE
        subRowActors?.visibility = if (currentSection == RankingSection.ACTORS) View.VISIBLE else View.GONE
        subRowHome?.visibility = if (currentSection == RankingSection.HOME) View.VISIBLE else View.GONE

        periodChips.forEach { (p, btn) -> styleChip(btn, p == rankingPeriod) }
        typeChips.forEach { (t, btn) -> styleChip(btn, t == rankingType) }
        top250Chips.forEach { (c, btn) -> styleChip(btn, c == top250Category) }
        actorRankChips.forEach { (c, btn) -> styleChip(btn, c == actorRankCategory) }
        homeTypeChips.forEach { (t, btn) -> styleChip(btn, t == homeType) }
        homeFilterChips.forEach { (f, btn) -> styleChip(btn, f == homeFilter) }
        homeSortChips.forEach { (s, btn) -> styleChip(btn, s == homeSort) }

        btnActorFilterAll?.let { styleChip(it, selectedActorFilters.isEmpty()) }
        actorFilterChips.forEach { (f, btn) -> styleChip(btn, selectedActorFilters.contains(f)) }
        makerFilterChips.forEach { (f, btn) -> styleChip(btn, f == selectedMakerFilter) }
        sortChips.forEach { (s, btn) -> styleChip(btn, s == listSort) }
    }

    private fun applyGridLayoutManager() {
        val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val actorMode = isActorRankingMode()
        val cols = if (actorMode) {
            if (isLand) 6 else 3
        } else {
            if (isLand) 4 else 2
        }
        recyclerView.layoutManager = GridLayoutManager(this, cols)
        val desiredAdapter: RecyclerView.Adapter<*> = if (actorMode) actorAdapter else videoAdapter
        if (recyclerView.adapter !== desiredAdapter) {
            recyclerView.adapter = desiredAdapter
        }
    }

    private fun currentTargetUrl(): String = when (mode) {
        MODE_ACTOR -> if (actorId.isNotBlank()) {
            JavDbUrlBuilder.actorUrl(actorId, selectedActorFilters, listSort, currentPage)
        } else {
            JavDbUrlBuilder.searchUrl(actorName, 1, "actor")
        }
        MODE_MAKER -> JavDbUrlBuilder.makerUrl(makerId, selectedMakerFilter, listSort, currentPage)
        else -> when (currentSection) {
            RankingSection.MOVIES -> JavDbUrlBuilder.rankingUrl(rankingPeriod, rankingType, currentPage)
            RankingSection.TOP250 -> JavDbUrlBuilder.top250Url(top250Category, currentPage)
            RankingSection.ACTORS -> JavDbUrlBuilder.actorsRankingUrl(actorRankCategory, currentPage)
            RankingSection.HOME -> JavDbUrlBuilder.homeUrl(homeType, homeFilter, homeSort, currentPage)
        }
    }

    private fun openUrlInMain(url: String) {
        BrowserNavigator.openFromJavDb(this, url)
    }

    private fun loadPage(reset: Boolean, forceRefresh: Boolean) {
        if (!reset && (isLoading || !hasNext)) return
        val gen = if (reset) requestGen.incrementAndGet() else requestGen.get()
        val targetPage = if (reset) 1 else currentPage + 1
        if (reset) {
            videoItems.clear()
            actorItems.clear()
            videoAdapter.notifyDataSetChanged()
            actorAdapter.notifyDataSetChanged()
            hasNext = false
            emptyBox.visibility = View.GONE
        }
        isLoading = true
        progressBar.visibility = View.VISIBLE
        tvStatus.text = if (forceRefresh) "正在強制更新第 $targetPage 頁…" else "正在載入第 $targetPage 頁…"

        if (isActorRankingMode()) {
            val catSnapshot = actorRankCategory
            executor.execute {
                val res = apiClient.fetchActorsRanking(catSnapshot, targetPage, forceRefresh)
                mainHandler.post {
                    if (isFinishing || isDestroyed || gen != requestGen.get()) return@post
                    isLoading = false
                    progressBar.visibility = View.GONE
                    if (res.items.isNotEmpty()) {
                        val existingIds = actorItems.map { it.id }.toHashSet()
                        val fresh = res.items.filter { existingIds.add(it.id) }
                        val startPos = actorItems.size
                        actorItems.addAll(fresh)
                        actorAdapter.notifyItemRangeInserted(startPos, fresh.size)
                        currentPage = targetPage
                        hasNext = res.hasNext
                        emptyBox.visibility = View.GONE
                        val cacheTag = if (res.fromDailyCache) "📦今日快取(${res.cacheDate})" else "已更新(${res.cacheDate})"
                        tvStatus.text = "${catSnapshot.label} · 已載 ${actorItems.size} 位 · $cacheTag · 點女優看作品"
                    } else if (actorItems.isEmpty()) {
                        showEmptyOrError(res.isChallenge, res.isLoginRequired, res.errorMessage)
                    } else {
                        hasNext = false
                    }
                }
            }
            return
        }

        val sectionSnapshot = currentSection
        val periodSnapshot = rankingPeriod
        val typeSnapshot = rankingType
        val top250Snapshot = top250Category
        val homeTypeSnapshot = homeType
        val homeFilterSnapshot = homeFilter
        val homeSortSnapshot = homeSort
        val actorFilterSnapshot = selectedActorFilters.toSet()
        val makerFilterSnapshot = selectedMakerFilter
        val sortSnapshot = listSort

        executor.execute {
            val result = when (mode) {
                MODE_ACTOR -> {
                    var resolvedId = actorId
                    if (resolvedId.isBlank() && actorName.isNotBlank()) {
                        val found = apiClient.resolveActorByName(actorName)
                        if (found != null) {
                            resolvedId = found.id
                            actorId = found.id
                        }
                    }
                    if (resolvedId.isBlank()) {
                        JavDbListPage(emptyList(), targetPage, false, errorMessage = "找不到女優「$actorName」的 JavDB 頁面")
                    } else {
                        apiClient.fetchActorVideos(resolvedId, actorFilterSnapshot, sortSnapshot, targetPage)
                    }
                }
                MODE_MAKER -> {
                    if (makerId.isBlank()) {
                        JavDbListPage(emptyList(), targetPage, false, errorMessage = "無效的片商 ID")
                    } else {
                        apiClient.fetchMakerVideos(makerId, makerFilterSnapshot, sortSnapshot, targetPage)
                    }
                }
                else -> when (sectionSnapshot) {
                    RankingSection.MOVIES -> apiClient.fetchRanking(periodSnapshot, typeSnapshot, targetPage, forceRefresh)
                    RankingSection.TOP250 -> apiClient.fetchTop250(top250Snapshot, targetPage, forceRefresh)
                    RankingSection.HOME -> apiClient.fetchHomeList(homeTypeSnapshot, homeFilterSnapshot, homeSortSnapshot, targetPage, forceRefresh)
                    RankingSection.ACTORS -> JavDbListPage(emptyList(), targetPage, false)
                }
            }

            mainHandler.post {
                if (isFinishing || isDestroyed || gen != requestGen.get()) return@post
                isLoading = false
                progressBar.visibility = View.GONE

                if (result.items.isNotEmpty()) {
                    val existingIds = videoItems.map { it.videoId }.toHashSet()
                    val fresh = result.items.filter { existingIds.add(it.videoId) }
                    val startPos = videoItems.size
                    videoItems.addAll(fresh)
                    videoAdapter.notifyItemRangeInserted(startPos, fresh.size)
                    currentPage = targetPage
                    hasNext = result.hasNext
                    emptyBox.visibility = View.GONE
                    val cacheTag = if (mode == MODE_RANKING && result.cacheDate.isNotBlank()) {
                        if (result.fromDailyCache) " · 📦今日快取(${result.cacheDate})" else " · 已更新(${result.cacheDate})"
                    } else ""
                    val prefix = when (mode) {
                        MODE_ACTOR -> "已載 ${videoItems.size} 部作品"
                        MODE_MAKER -> "已載 ${videoItems.size} 部作品"
                        else -> when (sectionSnapshot) {
                            RankingSection.MOVIES -> "${periodSnapshot.label}·${typeSnapshot.label} ${videoItems.size} 部"
                            RankingSection.TOP250 -> "${top250Snapshot.label} ${videoItems.size} 部"
                            RankingSection.HOME -> "最新·${homeTypeSnapshot.label} ${videoItems.size} 部"
                            RankingSection.ACTORS -> ""
                        }
                    }
                    tvStatus.text = "$prefix$cacheTag · 點看短評 / 長按跨站播"
                } else if (videoItems.isEmpty()) {
                    showEmptyOrError(result.isChallenge, result.isLoginRequired, result.errorMessage)
                } else {
                    hasNext = false
                }
            }
        }
    }

    private fun showEmptyOrError(isChallenge: Boolean, isLoginRequired: Boolean, errorMessage: String) {
        emptyBox.visibility = View.VISIBLE
        tvEmpty.text = when {
            isChallenge -> "JavDB 需要通過 Cloudflare 驗證\n請點下方按鈕於內建瀏覽器完成驗證後，返回按 ↻ 重新載入。"
            isLoginRequired -> "此清單需先登入 JavDB 帳號\n請點下方按鈕於內建瀏覽器登入後，返回按 ↻ 重新載入。"
            else -> errorMessage.ifBlank { "此篩選條件目前沒有內容" }
        }
        btnEmptyOpenWeb.visibility = if (isChallenge || isLoginRequired) View.VISIBLE else View.GONE
        tvStatus.text = errorMessage.ifBlank { "無符合內容" }
    }

    private inner class VideoCardAdapter : RecyclerView.Adapter<VideoCardAdapter.VH>() {
        inner class VH(
            val card: CardView,
            val ivCover: ImageView,
            val tvScore: TextView,
            val tvSubTag: TextView,
            val tvCode: TextView,
            val tvTitle: TextView,
        ) : RecyclerView.ViewHolder(card)

        override fun getItemCount(): Int = videoItems.size

        private fun computeCoverHeightPx(): Int {
            val dm = resources.displayMetrics
            val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val cols = if (isLand) 4 else 2
            val horizontalPadding = dp(8) + cols * dp(8)
            val cardW = ((dm.widthPixels - horizontalPadding) / cols).coerceAtLeast(dp(120))
            return (cardW * 0.675f).toInt().coerceIn(dp(96), dp(220))
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val density = resources.displayMetrics.density
            val card = CardView(parent.context).apply {
                radius = 12f * density
                cardElevation = 0f
                setCardBackgroundColor(Color.parseColor("#251C23"))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    val m = dp(4)
                    setMargins(m, m, m, m)
                }
            }
            val col = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
            }
            val coverWrap = FrameLayout(parent.context).apply {
                setBackgroundColor(Color.parseColor("#181116"))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, computeCoverHeightPx())
            }
            val ivCover = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val tvScore = TextView(parent.context).apply {
                setTextColor(Color.parseColor("#FFD180"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#B81A1419"))
                    cornerRadius = 8f * density
                }
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                ).apply { setMargins(dp(5), dp(5), 0, 0) }
            }
            val tvSubTag = TextView(parent.context).apply {
                text = "中字"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#CC4E8A7D"))
                    cornerRadius = 8f * density
                }
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END
                ).apply { setMargins(0, dp(5), dp(5), 0) }
            }
            coverWrap.addView(ivCover)
            coverWrap.addView(tvScore)
            coverWrap.addView(tvSubTag)

            val infoBox = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(8))
            }
            val tvCode = TextView(parent.context).apply {
                setTextColor(Color.parseColor("#F8BBD0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvTitle = TextView(parent.context).apply {
                setTextColor(Color.parseColor("#FFF5F8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            }
            infoBox.addView(tvCode)
            infoBox.addView(tvTitle)
            col.addView(coverWrap)
            col.addView(infoBox)
            card.addView(col)
            return VH(card, ivCover, tvScore, tvSubTag, tvCode, tvTitle)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = videoItems[position]
            holder.tvCode.text = if (item.date.isNotBlank()) "${item.code} · ${item.date}" else item.code
            holder.tvTitle.text = item.title
            if (item.scoreValue != null) {
                holder.tvScore.visibility = View.VISIBLE
                holder.tvScore.text = "★ ${String.format(Locale.US, "%.2f", item.scoreValue)}"
            } else {
                holder.tvScore.visibility = View.GONE
            }
            holder.tvSubTag.visibility = if (item.hasSubtitle) View.VISIBLE else View.GONE

            if (item.coverUrl.isNotBlank() && !isFinishing && !isDestroyed) {
                val glide = Glide.with(holder.itemView)
                val placeholder = ColorDrawable(Color.parseColor("#2E222B"))
                val req = glide.load(item.coverUrl)
                    .placeholder(placeholder)
                    .fitCenter()
                if (item.fallbackThumbUrl.isNotBlank() && item.fallbackThumbUrl != item.coverUrl) {
                    req.error(glide.load(item.fallbackThumbUrl).fitCenter())
                } else {
                    req.error(placeholder)
                }
                req.into(holder.ivCover)
            } else {
                holder.ivCover.setImageDrawable(ColorDrawable(Color.parseColor("#2E222B")))
            }

            holder.card.setOnClickListener {
                JavDbReviewSheet.showForVideoId(
                    activity = this@JavDbBrowseActivity,
                    videoId = item.videoId,
                    displayCode = item.code,
                    onOpenUrlInBrowser = { url -> openUrlInMain(url) },
                )
            }
            holder.card.setOnLongClickListener {
                startActivity(Intent(this@JavDbBrowseActivity, UnifiedSearchActivity::class.java).apply {
                    putExtra(UnifiedSearchActivity.EXTRA_QUERY, item.code)
                    putExtra(UnifiedSearchActivity.EXTRA_FORCE_CODE, true)
                })
                true
            }
        }
    }

    /** 熱門女優排行網格卡片（頭像＋排名角標＋繁體姓名，點下去直接進入女優作品頁） */
    private inner class ActorRankAdapter : RecyclerView.Adapter<ActorRankAdapter.VH>() {
        inner class VH(
            val card: CardView,
            val ivAvatar: ImageView,
            val tvInitial: TextView,
            val tvRank: TextView,
            val tvName: TextView,
        ) : RecyclerView.ViewHolder(card)

        override fun getItemCount(): Int = actorItems.size

        private fun computeAvatarHeightPx(): Int {
            val dm = resources.displayMetrics
            val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val cols = if (isLand) 6 else 3
            val horizontalPadding = dp(8) + cols * dp(8)
            val cardW = ((dm.widthPixels - horizontalPadding) / cols).coerceAtLeast(dp(84))
            return cardW.coerceIn(dp(88), dp(160))
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val density = resources.displayMetrics.density
            val card = CardView(parent.context).apply {
                radius = 12f * density
                cardElevation = 0f
                setCardBackgroundColor(Color.parseColor("#251C23"))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    val m = dp(4)
                    setMargins(m, m, m, m)
                }
            }
            val col = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
            }
            val avatarWrap = FrameLayout(parent.context).apply {
                setBackgroundColor(Color.parseColor("#31232E"))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, computeAvatarHeightPx())
            }
            val tvInitial = TextView(parent.context).apply {
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#F8BBD0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val ivAvatar = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val tvRank = TextView(parent.context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(6), dp(2), dp(6), dp(2))
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                ).apply { setMargins(dp(5), dp(5), 0, 0) }
            }
            avatarWrap.addView(tvInitial)
            avatarWrap.addView(ivAvatar)
            avatarWrap.addView(tvRank)

            val tvName = TextView(parent.context).apply {
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#FFF5F8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(6), dp(7), dp(6), dp(8))
            }
            col.addView(avatarWrap)
            col.addView(tvName)
            card.addView(col)
            return VH(card, ivAvatar, tvInitial, tvRank, tvName)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = actorItems[position]
            val density = resources.displayMetrics.density
            val rankNum = if (item.rankIndex > 0) item.rankIndex else position + 1
            holder.tvRank.text = "#$rankNum"
            val rankBgHex = when (rankNum) {
                1 -> "#D99A2B"
                2 -> "#8E9AAF"
                3 -> "#B86B43"
                else -> "#B81A1419"
            }
            holder.tvRank.background = GradientDrawable().apply {
                setColor(Color.parseColor(rankBgHex))
                cornerRadius = 8f * density
            }
            holder.tvName.text = item.name
            holder.tvInitial.text = item.name.take(1).ifBlank { "♀" }

            if (item.avatarUrl.isNotBlank() && !isFinishing && !isDestroyed) {
                holder.ivAvatar.visibility = View.VISIBLE
                Glide.with(holder.itemView)
                    .load(item.avatarUrl)
                    .centerCrop()
                    .into(holder.ivAvatar)
            } else {
                holder.ivAvatar.setImageDrawable(null)
                holder.ivAvatar.visibility = View.GONE
            }

            holder.card.setOnClickListener {
                startActor(this@JavDbBrowseActivity, item.id, item.name)
            }
        }
    }
}
