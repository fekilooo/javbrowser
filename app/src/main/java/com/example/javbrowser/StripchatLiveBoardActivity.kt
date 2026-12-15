package com.example.javbrowser

import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestBuilder
import com.bumptech.glide.signature.ObjectKey
import android.graphics.drawable.Drawable
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Stripchat 即時熱度榜（對接公開直播即時清單 API）：
 * - 支援依觀看人數多寡、性別/團體/新人/亞裔/已收藏分類與帳號搜尋瀏覽
 * - 單擊直接進入 App 內建直播間（可立即單路無損直錄與隱私遮罩）
 * - 支援多選 1～4 位主播一鍵啟動 StripchatMultiMonitorActivity 多分割監看與批量無損直錄
 */
class StripchatLiveBoardActivity : LocalizedActivity() {

    companion object {
        const val EXTRA_INITIAL_FILTER = "initial_filter"
        private const val BASE_API_URL = "https://go.rmhfrtnd.com/api/models"
        private const val PAGE_SIZE = 400
        private const val MAX_AUTO_PAGES = 10
        private const val AUTO_REFRESH_MS = 30_000L
    }

    private enum class CategoryFilter(val label: String, val serverQuery: String) {
        ALL("全部", ""),
        TAIWAN("台灣", "modelsCountry=tw&strict=1"),
        CHINA("華語/中國", "modelsCountry=cn&strict=1"),
        JAPAN("日本", "modelsCountry=jp&strict=1"),
        ASIAN("亞裔", "tag=girls/asian&strict=1"),
        WOMEN("女性", "broadcastGender=female"),
        NEW("新人", "isNew=1"),
        COUPLES("情侶/多人", ""),
        MEN("男性", ""),
        TRANS("跨性別", ""),
        FAVORITED("已收藏", ""),
    }

    private data class ApiPageResult(
        val total: Int,
        val rawCount: Int,
        val models: List<LiveModel>,
    )

    private enum class SortMode(val label: String) {
        VIEWERS_DESC("🔥 最多人看"),
        VIEWERS_ASC("🌱 最少人看"),
        FAVORITES_DESC("⭐ 收藏數"),
    }

    private data class LiveModel(
        val id: Long,
        val username: String,
        val broadcastGender: String,
        val isNew: Boolean,
        val viewersCount: Int,
        val favoritedCount: Int,
        val languages: List<String>,
        val broadcastHD: Boolean,
        val broadcastMobile: Boolean,
        val thumbnailUrl: String,
        val fallbackThumbUrl: String,
        val roomStatus: String = "public",
    ) {
        val key: String get() = username.lowercase(Locale.US)
        val roomUrl: String get() = "https://stripchat.com/$username"
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }
    private val fetchExecutor = Executors.newSingleThreadExecutor()
    private val favoriteCheckExecutor = Executors.newFixedThreadPool(4)
    private val requestGeneration = AtomicInteger(0)
    private val favoriteRequestGeneration = AtomicInteger(0)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val favoritesManager by lazy { FavoritesManager(this) }

    private var allModels: List<LiveModel> = emptyList()
    private var favoriteLiveModels: List<LiveModel> = emptyList()
    private var favoriteTotalBookmarks: Int = 0
    private var favoriteCheckedCount: Int = 0
    private var isFetchingFavorites: Boolean = false
    private var totalLiveOnline: Int = 0
    private var currentFilter = CategoryFilter.ALL
    private var currentServerQuery: String = ""
    private var nextOffset: Int = 0
    private var hasMorePages: Boolean = false
    private var isFetchingPage: Boolean = false
    private var currentSort = SortMode.VIEWERS_DESC
    private var searchQuery: String = ""
    private var isSelectionMode: Boolean = false
    private val selectedUsernames = linkedSetOf<String>()
    private val bookmarkedUrlsByUser = HashMap<String, MutableList<String>>()

    private lateinit var tvStats: TextView
    private lateinit var btnLoadMore: Button
    private lateinit var tvEmpty: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: LiveBoardAdapter
    private lateinit var btnSelectMode: Button
    private lateinit var btnSort: Button
    private lateinit var etSearch: EditText
    private lateinit var llSelectionBar: LinearLayout
    private lateinit var btnSelectCancel: Button
    private lateinit var btnSelectClear: Button
    private lateinit var btnLaunchMulti: Button
    private lateinit var categoryScroll: HorizontalScrollView
    private val categoryButtons = LinkedHashMap<CategoryFilter, Button>()

    private val autoRefreshRunnable = object : Runnable {
        override fun run() {
            if (currentFilter == CategoryFilter.FAVORITED) {
                fetchAllFavoriteLiveModels(silent = true)
            } else {
                refreshFirstPageSilently()
            }
            mainHandler.postDelayed(this, AUTO_REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (PrivacySettings(this).isScreenSecure) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        }

        buildUi()
        syncBookmarkedMap()
        applyGridLayoutManager()
        val initialFilter = intent?.getStringExtra(EXTRA_INITIAL_FILTER)
        if (initialFilter.equals("favorited", ignoreCase = true)) {
            currentFilter = CategoryFilter.FAVORITED
            updateCategoryChips()
            categoryScroll.post { categoryScroll.fullScroll(View.FOCUS_RIGHT) }
            fetchAllFavoriteLiveModels(silent = false)
        } else {
            fetchModels(reset = true, silent = false)
        }
    }

    override fun onStart() {
        super.onStart()
        syncBookmarkedMap()
        applyFiltersAndSort()
        mainHandler.removeCallbacks(autoRefreshRunnable)
        mainHandler.postDelayed(autoRefreshRunnable, AUTO_REFRESH_MS)
    }

    override fun onStop() {
        mainHandler.removeCallbacks(autoRefreshRunnable)
        super.onStop()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        fetchExecutor.shutdownNow()
        favoriteCheckExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyGridLayoutManager()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (isSelectionMode) {
            exitSelectionMode()
            return
        }
        super.onBackPressed()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1A1419"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 頂部工具列
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#241A21"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            )
        }

        val btnBack = createBarButton("←", "#3A2B36") {
            if (isSelectionMode) exitSelectionMode() else finish()
        }
        topBar.addView(btnBack)

        val tvTitle = TextView(this).apply {
            text = "Stripchat 即時榜"
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(tvTitle)

        val btnOfficial = createBarButton("官網", "#573B4E") {
            openRoomInMain("https://zt.stripchat.com/")
        }
        topBar.addView(btnOfficial)

        btnSelectMode = createBarButton("☑", "#3A2B36") {
            if (isSelectionMode) exitSelectionMode() else enterSelectionMode()
        }
        topBar.addView(btnSelectMode)

        val btnRefresh = createBarButton("↻", "#3A2B36") {
            if (currentFilter == CategoryFilter.FAVORITED) {
                fetchAllFavoriteLiveModels(silent = false)
            } else {
                fetchModels(reset = true, silent = false)
            }
        }
        topBar.addView(btnRefresh)

        root.addView(topBar)

        // 統計摘要列 + 手動載入下一頁按鈕
        val statsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#2A1F27"))
            setPadding(dp(10), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        tvStats = TextView(this).apply {
            text = "正在載入即時直播榜單…"
            setTextColor(Color.parseColor("#D7BFC9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnLoadMore = Button(this).apply {
            text = "+載入更多"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            isAllCaps = false
            isSingleLine = true
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(9), dp(2), dp(9), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D85A87"))
                cornerRadius = dp(10).toFloat()
            }
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24)).apply {
                marginStart = dp(6)
            }
            setOnClickListener {
                if (hasMorePages && !isFetchingPage) {
                    fetchModels(reset = false, silent = false)
                }
            }
        }
        statsRow.addView(tvStats)
        statsRow.addView(btnLoadMore)
        root.addView(statsRow)

        // 分類篩選橫向列
        categoryScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.parseColor("#20171E"))
            setPadding(dp(6), dp(5), dp(6), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val categoryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        CategoryFilter.values().forEachIndexed { idx, category ->
            val chip = Button(this).apply {
                text = category.label
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                isAllCaps = false
                isSingleLine = true
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(10), dp(4), dp(10), dp(4))
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(28)
                ).apply {
                    if (idx > 0) marginStart = dp(6)
                }
                layoutParams = lp
                setOnClickListener {
                    currentFilter = category
                    updateCategoryChips()
                    if (category == CategoryFilter.FAVORITED) {
                        fetchAllFavoriteLiveModels(silent = false)
                    } else if (category.serverQuery != currentServerQuery) {
                        currentServerQuery = category.serverQuery
                        fetchModels(reset = true, silent = false)
                    } else {
                        if (allModels.isEmpty()) {
                            currentServerQuery = category.serverQuery
                            fetchModels(reset = true, silent = false)
                        } else {
                            applyFiltersAndSort()
                        }
                    }
                }
            }
            categoryButtons[category] = chip
            categoryRow.addView(chip)
        }
        categoryScroll.addView(categoryRow)
        root.addView(categoryScroll)
        updateCategoryChips()

        // 搜尋與排序列
        val filterBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1A1419"))
            setPadding(dp(6), dp(4), dp(6), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        etSearch = EditText(this).apply {
            hint = "搜尋主播帳號..."
            setHintTextColor(Color.parseColor("#9F8691"))
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isSingleLine = true
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2F232C"))
                setStroke(dp(1), Color.parseColor("#523B4B"))
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString().orEmpty().trim()
                    applyFiltersAndSort()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        filterBar.addView(etSearch)

        btnSort = createBarButton(currentSort.label, "#7C4363") {
            currentSort = when (currentSort) {
                SortMode.VIEWERS_DESC -> SortMode.VIEWERS_ASC
                SortMode.VIEWERS_ASC -> SortMode.FAVORITES_DESC
                SortMode.FAVORITES_DESC -> SortMode.VIEWERS_DESC
            }
            btnSort.text = currentSort.label
            applyFiltersAndSort()
        }
        filterBar.addView(btnSort)
        root.addView(filterBar)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        }
        root.addView(progressBar)

        val contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        adapter = LiveBoardAdapter()
        recyclerView = RecyclerView(this).apply {
            setPadding(dp(3), dp(3), dp(3), dp(3))
            clipToPadding = false
            adapter = this@StripchatLiveBoardActivity.adapter
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0 || currentFilter == CategoryFilter.FAVORITED || !hasMorePages || isFetchingPage) return
                    val lm = rv.layoutManager as? GridLayoutManager ?: return
                    val lastVisible = lm.findLastVisibleItemPosition()
                    val totalItems = this@StripchatLiveBoardActivity.adapter.itemCount
                    if (totalItems > 0 && lastVisible >= totalItems - 8) {
                        fetchModels(reset = false, silent = false)
                    }
                }
            })
        }
        contentFrame.addView(recyclerView)

        tvEmpty = TextView(this).apply {
            text = "沒有符合條件的直播中主播"
            setTextColor(Color.parseColor("#888888"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        contentFrame.addView(tvEmpty)
        root.addView(contentFrame)

        // 底部多畫面批量選取操作列
        llSelectionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#261B23"))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            )
        }

        btnSelectCancel = createSelectionBarButton("取消", "#6E5664", 0.85f, marginEndDp = 6) {
            exitSelectionMode()
        }
        btnSelectClear = createSelectionBarButton("清除", "#523C4A", 0.85f, marginEndDp = 6) {
            selectedUsernames.clear()
            updateSelectionUi()
            adapter.notifyDataSetChanged()
        }
        btnLaunchMulti = createSelectionBarButton("📺 多畫面監錄(0/4)", "#D85A87", 1.5f, marginEndDp = 0) {
            launchMultiMonitorFromSelection()
        }
        llSelectionBar.addView(btnSelectCancel)
        llSelectionBar.addView(btnSelectClear)
        llSelectionBar.addView(btnLaunchMulti)
        root.addView(llSelectionBar)

        setContentView(root)
    }

    private fun createBarButton(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isAllCaps = false
            isSingleLine = true
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(10), dp(2), dp(10), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(12).toFloat()
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(32)
            ).apply {
                marginStart = dp(5)
            }
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun createSelectionBarButton(
        label: String,
        bgHex: String,
        weight: Float,
        marginEndDp: Int,
        onClick: () -> Unit
    ): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            isAllCaps = false
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            backgroundTintList = ColorStateList.valueOf(Color.parseColor(bgHex))
            val lp = LinearLayout.LayoutParams(0, dp(36), weight).apply {
                if (marginEndDp > 0) marginEnd = dp(marginEndDp)
            }
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun applyGridLayoutManager() {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val spanCount = if (isLandscape) 4 else 2
        recyclerView.layoutManager = GridLayoutManager(this, spanCount)
    }

    private fun updateCategoryChips() {
        categoryButtons.forEach { (category, button) ->
            val selected = category == currentFilter
            button.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (selected) "#D85A87" else "#342631"))
                cornerRadius = dp(16).toFloat()
            }
        }
    }

    private fun syncBookmarkedMap() {
        bookmarkedUrlsByUser.clear()
        favoritesManager.getFavorites().forEach { fav ->
            if (!fav.url.contains("stripchat.com", ignoreCase = true)) return@forEach
            val username = extractStripchatUsername(fav.url)?.lowercase(Locale.US) ?: return@forEach
            bookmarkedUrlsByUser.getOrPut(username) { mutableListOf() }.add(fav.url)
        }
    }

    private fun isBookmarked(model: LiveModel): Boolean =
        bookmarkedUrlsByUser.containsKey(model.key)

    private fun toggleBookmark(model: LiveModel) {
        if (isBookmarked(model)) {
            val urls = bookmarkedUrlsByUser[model.key].orEmpty().toList()
            urls.forEach { favoritesManager.removeFavorite(it) }
            favoritesManager.removeFavorite(model.roomUrl)
            syncBookmarkedMap()
            Toast.makeText(this, "已從書籤移除 ${model.username}", Toast.LENGTH_SHORT).show()
        } else {
            favoritesManager.addFavorite(
                title = model.username,
                url = model.roomUrl,
                thumbnailUrl = model.fallbackThumbUrl.ifBlank { model.thumbnailUrl },
                javCode = null
            )
            syncBookmarkedMap()
            Toast.makeText(this, "已收藏 ${model.username} 至書籤", Toast.LENGTH_SHORT).show()
        }
        applyFiltersAndSort()
    }

    private fun buildApiUrl(serverQuery: String, offset: Int): String {
        val base = "$BASE_API_URL?limit=$PAGE_SIZE&offset=$offset"
        return if (serverQuery.isBlank()) "$base&" else "$base&$serverQuery"
    }

    private fun executeApiPageRequest(url: String): ApiPageResult {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/plain, */*")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
            )
            .build()
        return client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body?.string().orEmpty()
            parseApiResponse(body)
        }
    }

    private fun fetchModels(reset: Boolean, silent: Boolean) {
        if (!reset && (!hasMorePages || isFetchingPage)) return
        val generation = if (reset) requestGeneration.incrementAndGet() else requestGeneration.get()
        val querySnapshot = currentServerQuery
        val offsetToFetch = if (reset) 0 else nextOffset

        if (reset) {
            nextOffset = 0
            hasMorePages = false
            allModels = emptyList()
            applyFiltersAndSort()
        }

        isFetchingPage = true
        updateLoadMoreButton()
        if (!silent) {
            progressBar.visibility = View.VISIBLE
        }

        fetchExecutor.execute {
            val result = runCatching {
                executeApiPageRequest(buildApiUrl(querySnapshot, offsetToFetch))
            }
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (generation != requestGeneration.get()) return@post
                isFetchingPage = false
                progressBar.visibility = View.GONE

                result.onSuccess { page ->
                    totalLiveOnline = page.total
                    if (reset) {
                        allModels = page.models
                        nextOffset = PAGE_SIZE
                    } else {
                        val existingKeys = allModels.mapTo(HashSet(allModels.size)) { it.key }
                        val merged = ArrayList<LiveModel>(allModels.size + page.models.size)
                        merged.addAll(allModels)
                        page.models.forEach { m ->
                            if (existingKeys.add(m.key)) merged.add(m)
                        }
                        allModels = merged
                        nextOffset = offsetToFetch + PAGE_SIZE
                    }
                    hasMorePages = page.rawCount >= PAGE_SIZE &&
                        nextOffset < PAGE_SIZE * MAX_AUTO_PAGES &&
                        (page.total <= 0 || nextOffset < page.total)
                    applyFiltersAndSort()
                    if (reset && allModels.isNotEmpty()) {
                        recyclerView.scrollToPosition(0)
                    }
                }.onFailure { err ->
                    updateLoadMoreButton()
                    if (allModels.isEmpty()) {
                        tvStats.text = "載入即時榜失敗：${err.message ?: "網路錯誤"}（點 ↻ 重試）"
                    }
                    if (!silent) {
                        Toast.makeText(this, "取得即時直播清單失敗", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    /**
     * 每 30 秒靜默刷新第 1 頁，將最新人數與新開播主播就地合併，不清空已展開的後續分頁。
     */
    private fun refreshFirstPageSilently() {
        if (isFetchingPage) return
        val generation = requestGeneration.get()
        val querySnapshot = currentServerQuery
        fetchExecutor.execute {
            val result = runCatching {
                executeApiPageRequest(buildApiUrl(querySnapshot, 0))
            }
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (generation != requestGeneration.get()) return@post
                result.onSuccess { page ->
                    totalLiveOnline = page.total
                    if (allModels.isEmpty() || nextOffset <= PAGE_SIZE) {
                        allModels = page.models
                        if (nextOffset == 0) nextOffset = PAGE_SIZE
                    } else {
                        val latestByKey = page.models.associateBy { it.key }
                        val pageOneKeys = latestByKey.keys
                        val merged = ArrayList<LiveModel>(page.models.size + allModels.size)
                        merged.addAll(page.models)
                        allModels.forEach { existing ->
                            if (!pageOneKeys.contains(existing.key)) {
                                merged.add(existing)
                            }
                        }
                        allModels = merged
                    }
                    applyFiltersAndSort()
                }
            }
        }
    }

    private fun updateLoadMoreButton() {
        if (currentFilter == CategoryFilter.FAVORITED) {
            btnLoadMore.visibility = View.GONE
            return
        }
        if (isFetchingPage) {
            btnLoadMore.visibility = View.VISIBLE
            btnLoadMore.text = "載入中…"
            btnLoadMore.isEnabled = false
        } else if (hasMorePages) {
            btnLoadMore.visibility = View.VISIBLE
            btnLoadMore.text = "+載入更多"
            btnLoadMore.isEnabled = true
        } else {
            btnLoadMore.visibility = View.GONE
        }
    }

    /**
     * 突破全站 400 人榜單限制：直接透過 StripchatStatusApi 並發查詢全部 Stripchat 書籤主播，
     * 讓「已收藏」分頁不需按載入更多即可顯示所有目前開播中的收藏主播。
     */
    private fun fetchAllFavoriteLiveModels(silent: Boolean) {
        if (silent && isFetchingFavorites) return
        val favorites = favoritesManager.getFavorites()
            .filter { it.url.contains("stripchat.com", ignoreCase = true) }
        val uniqueTargets = LinkedHashMap<String, Pair<String, FavoriteItem>>()
        favorites.forEach { fav ->
            val username = extractStripchatUsername(fav.url) ?: return@forEach
            val key = username.lowercase(Locale.US)
            if (!uniqueTargets.containsKey(key)) {
                uniqueTargets[key] = username to fav
            }
        }

        val generation = favoriteRequestGeneration.incrementAndGet()
        favoriteTotalBookmarks = uniqueTargets.size
        favoriteCheckedCount = 0

        if (uniqueTargets.isEmpty()) {
            isFetchingFavorites = false
            favoriteLiveModels = emptyList()
            progressBar.visibility = View.GONE
            applyFiltersAndSort()
            return
        }

        isFetchingFavorites = true
        if (!silent) {
            progressBar.visibility = View.VISIBLE
        }

        // 先從已載入的全站榜單中秒填既有書籤主播，縮短空白等待時間
        val liveMap = LinkedHashMap<String, LiveModel>()
        val existingFavByKey = favoriteLiveModels.associateBy { it.key }
        val boardByKey = allModels.associateBy { it.key }
        uniqueTargets.keys.forEach { key ->
            val prefill = existingFavByKey[key] ?: boardByKey[key]
            if (prefill != null) liveMap[key] = prefill
        }
        favoriteLiveModels = liveMap.values.toList()
        applyFiltersAndSort()

        val cacheRoot = runCatching {
            val raw = getSharedPreferences("stripchat_live_status_cache", MODE_PRIVATE)
                .getString("entries_v4", "{}") ?: "{}"
            JSONObject(raw)
        }.getOrNull() ?: JSONObject()
        val cookie = runCatching { CookieManager.getInstance().getCookie("https://stripchat.com/") }.getOrNull().orEmpty()

        uniqueTargets.entries.forEach { (key, pair) ->
            val username = pair.first
            val fav = pair.second
            val cachedModelId = cacheRoot.optJSONObject(fav.url)?.optLong("modelId", 0L) ?: 0L

            favoriteCheckExecutor.execute {
                if (generation != favoriteRequestGeneration.get() || isFinishing || isDestroyed) return@execute
                val parsedModel: LiveModel? = try {
                    val snapshot = StripchatStatusApi.fetchSnapshot(
                        client = client,
                        username = username,
                        referer = fav.url,
                        cookie = cookie,
                        knownModelId = cachedModelId
                    )
                    val root = snapshot?.root
                    val user = root?.optJSONObject("user")?.optJSONObject("user")
                    if (user != null) {
                        val rawStatus = user.optString("status").trim()
                        val isLive = (user.optBoolean("isLive", false) ||
                            (!user.has("isLive") && user.optBoolean("isOnline", false))) &&
                            !rawStatus.equals("off", ignoreCase = true) &&
                            !rawStatus.equals("offline", ignoreCase = true)
                        if (isLive) {
                            val resolvedId = snapshot.modelId.takeIf { it > 0L } ?: user.optLong("id", 0L)
                            val snapTs = user.optLong("snapshotTimestamp", 0L)
                            val snapUrl = if (snapTs > 0L && resolvedId > 0L) {
                                "https://img.doppiocdn.com/thumbs/$snapTs/$resolvedId"
                            } else {
                                ""
                            }
                            val resolvedThumb = StripchatLiveThumbnailResolver.resolveLive(
                                modelId = resolvedId,
                                snapshotUrl = snapUrl,
                                previewUrlThumbBig = user.optString("previewUrlThumbBig"),
                                previewUrl = user.optString("previewUrl"),
                                avatarUrl = user.optString("avatarUrlThumb"),
                                savedThumbUrl = fav.thumbnailUrl.orEmpty(),
                                preferDynamicMinute = false,
                            )
                            val thumb = resolvedThumb.primaryUrl
                            val fallbackThumb = resolvedThumb.staticFallbackUrl.ifBlank { resolvedThumb.fallbackUrl }
                            val langArray = user.optJSONArray("languages")
                            val langs = if (langArray != null) {
                                buildList(langArray.length()) {
                                    for (j in 0 until langArray.length()) {
                                        val lang = langArray.optString(j).trim().lowercase(Locale.US)
                                        if (lang.isNotEmpty()) add(lang)
                                    }
                                }
                            } else {
                                emptyList()
                            }
                            val viewers = StripchatRoomBroadcastEvaluator.extractViewerCount(root) ?: -1
                            val genderRaw = user.optString("broadcastGender")
                                .ifBlank { user.optString("gender") }
                                .lowercase(Locale.US)
                            val normalizedGender = when (genderRaw) {
                                "malefemale", "femalemale" -> "couple"
                                else -> genderRaw
                            }
                            LiveModel(
                                id = resolvedId,
                                username = username,
                                broadcastGender = normalizedGender,
                                isNew = user.optBoolean("isNew", false),
                                viewersCount = viewers,
                                favoritedCount = user.optInt("favoritedCount", 0).coerceAtLeast(0),
                                languages = langs,
                                broadcastHD = user.optBoolean("isHd", false) || user.optBoolean("broadcastHD", false),
                                broadcastMobile = user.optBoolean("broadcastMobile", false),
                                thumbnailUrl = thumb,
                                fallbackThumbUrl = fallbackThumb,
                                roomStatus = rawStatus.lowercase(Locale.US).ifBlank { "public" }
                            )
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                } catch (_: Exception) {
                    null
                }

                mainHandler.post {
                    if (isFinishing || isDestroyed || generation != favoriteRequestGeneration.get()) return@post
                    favoriteCheckedCount++
                    if (parsedModel != null) {
                        liveMap[key] = parsedModel
                    } else {
                        liveMap.remove(key)
                    }
                    favoriteLiveModels = liveMap.values.toList()
                    if (favoriteCheckedCount >= favoriteTotalBookmarks) {
                        refreshFavoriteCounts(generation, favoriteLiveModels)
                    }
                    if (currentFilter == CategoryFilter.FAVORITED) {
                        applyFiltersAndSort()
                    }
                }
            }
        }
    }

    private fun refreshFavoriteCounts(generation: Int, models: List<LiveModel>) {
        favoriteCheckExecutor.execute {
            val counts = mutableMapOf<String, Int>()
            val publicRooms = models.filter { it.roomStatus == "public" }
            for (batch in publicRooms.chunked(40)) {
                if (generation != favoriteRequestGeneration.get() || isDestroyed) return@execute
                val names = batch.joinToString(",") { android.net.Uri.encode(it.username) }
                val url = "$BASE_API_URL?limit=${batch.size}&strict=1&modelsList=$names"
                val page = runCatching { executeApiPageRequest(url) }.getOrNull() ?: continue
                for (room in page.models) {
                    if (room.viewersCount >= 0 && batch.any { it.key == room.key }) counts[room.key] = room.viewersCount
                }
            }
            mainHandler.post {
                if (generation != favoriteRequestGeneration.get() || isDestroyed || isFinishing) return@post
                favoriteLiveModels = models.map { room ->
                    counts[room.key]?.let { room.copy(viewersCount = it) } ?: room
                }
                isFetchingFavorites = false
                if (currentFilter == CategoryFilter.FAVORITED) {
                    progressBar.visibility = View.GONE
                    applyFiltersAndSort()
                }
            }
        }
    }

    private fun parseApiResponse(jsonText: String): ApiPageResult {
        val root = JSONObject(jsonText)
        val total = root.optInt("total", 0)
        val array = root.optJSONArray("models") ?: return ApiPageResult(total, 0, emptyList())
        val parsed = ArrayList<LiveModel>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            if (!obj.optString("status").equals("public", ignoreCase = true)) continue
            val username = obj.optString("username").trim()
            if (username.isEmpty()) continue
            val langArray = obj.optJSONArray("languages")
            val langs = if (langArray != null) {
                buildList(langArray.length()) {
                    for (j in 0 until langArray.length()) {
                        val lang = langArray.optString(j).trim().lowercase(Locale.US)
                        if (lang.isNotEmpty()) add(lang)
                    }
                }
            } else {
                emptyList()
            }
            val modelId = obj.optLong("id", 0L)
            val resolvedThumb = StripchatLiveThumbnailResolver.resolveLive(
                modelId = modelId,
                snapshotUrl = obj.optString("snapshotUrl"),
                previewUrlThumbBig = obj.optString("previewUrlThumbBig"),
                previewUrlThumbSmall = obj.optString("previewUrlThumbSmall"),
                avatarUrl = obj.optString("avatarUrl"),
                preferDynamicMinute = false,
            )
            val thumb = resolvedThumb.primaryUrl
            val fallback = resolvedThumb.staticFallbackUrl.ifBlank { resolvedThumb.fallbackUrl }
            parsed.add(
                LiveModel(
                    id = modelId,
                    username = username,
                    broadcastGender = obj.optString("broadcastGender").lowercase(Locale.US),
                    isNew = obj.optBoolean("isNew", false),
                    viewersCount = obj.optInt("viewersCount", -1).coerceAtLeast(-1),
                    favoritedCount = obj.optInt("favoritedCount", 0).coerceAtLeast(0),
                    languages = langs,
                    broadcastHD = obj.optBoolean("broadcastHD", false),
                    broadcastMobile = obj.optBoolean("broadcastMobile", false),
                    thumbnailUrl = thumb,
                    fallbackThumbUrl = fallback,
                )
            )
        }
        return ApiPageResult(total, array.length(), parsed)
    }

    private fun applyFiltersAndSort() {
        val query = searchQuery.lowercase(Locale.US)
        val isFavTab = currentFilter == CategoryFilter.FAVORITED
        val sourceList = if (isFavTab) {
            favoriteLiveModels.filter(::isBookmarked)
        } else {
            allModels
        }

        val filtered = sourceList.asSequence()
            .filter { model ->
                when (currentFilter) {
                    CategoryFilter.ALL,
                    CategoryFilter.TAIWAN,
                    CategoryFilter.CHINA,
                    CategoryFilter.JAPAN,
                    CategoryFilter.ASIAN,
                    CategoryFilter.FAVORITED -> true
                    CategoryFilter.WOMEN -> model.broadcastGender == "female"
                    CategoryFilter.COUPLES -> model.broadcastGender == "group" || model.broadcastGender == "couple"
                    CategoryFilter.MEN -> model.broadcastGender == "male"
                    CategoryFilter.TRANS -> model.broadcastGender == "trans" || model.broadcastGender == "tranny"
                    CategoryFilter.NEW -> model.isNew
                }
            }
            .filter { model ->
                query.isEmpty() || model.username.lowercase(Locale.US).contains(query)
            }
            .toList()

        val sorted = if (isFavTab) {
            val baseComparator = compareBy<LiveModel> { if (it.roomStatus == "public") 0 else 1 }
            val secondaryComparator = when (currentSort) {
                SortMode.VIEWERS_DESC -> compareByDescending<LiveModel> { it.viewersCount }
                SortMode.VIEWERS_ASC -> compareBy<LiveModel> { if (it.viewersCount < 0) Int.MAX_VALUE else it.viewersCount }
                SortMode.FAVORITES_DESC -> compareByDescending<LiveModel> { it.favoritedCount }
            }
            filtered.sortedWith(baseComparator.then(secondaryComparator))
        } else {
            when (currentSort) {
                SortMode.VIEWERS_DESC -> filtered.sortedByDescending { it.viewersCount }
                SortMode.VIEWERS_ASC -> filtered.sortedBy { if (it.viewersCount < 0) Int.MAX_VALUE else it.viewersCount }
                SortMode.FAVORITES_DESC -> filtered.sortedByDescending { it.favoritedCount }
            }
        }

        adapter.submit(sorted)
        val loadingNow = if (isFavTab) isFetchingFavorites else isFetchingPage
        tvEmpty.visibility = if (sorted.isEmpty() && !loadingNow) View.VISIBLE else View.GONE
        updateLoadMoreButton()

        if (isFavTab) {
            val viewersSum = if (sorted.any { it.viewersCount < 0 }) -1L else sorted.sumOf { it.viewersCount.toLong() }
            tvStats.text = if (isFetchingFavorites) {
                "已收藏直查中 $favoriteCheckedCount/$favoriteTotalBookmarks · 開播 ${sorted.size} 位"
            } else {
                "已收藏開播 ${sorted.size} / 共 $favoriteTotalBookmarks 位 · 觀看 ${formatCount(viewersSum)}"
            }
        } else {
            val totalViewersInBoard = if (allModels.any { it.viewersCount < 0 }) -1L else allModels.sumOf { it.viewersCount.toLong() }
            val onlineDisplay = if (totalLiveOnline > 0) formatCount(totalLiveOnline.toLong()) else "-"
            tvStats.text = "在線 $onlineDisplay · 已載 ${allModels.size} (顯示 ${sorted.size}) · 觀看 ${formatCount(totalViewersInBoard)}"
        }
        if (isSelectionMode) updateSelectionUi()
    }

    private fun enterSelectionMode(initialUserKey: String? = null) {
        isSelectionMode = true
        selectedUsernames.clear()
        if (!initialUserKey.isNullOrBlank()) {
            selectedUsernames.add(initialUserKey)
        }
        llSelectionBar.visibility = View.VISIBLE
        updateSelectionUi()
        adapter.notifyDataSetChanged()
    }

    private fun exitSelectionMode() {
        isSelectionMode = false
        selectedUsernames.clear()
        llSelectionBar.visibility = View.GONE
        updateSelectionUi()
        adapter.notifyDataSetChanged()
    }

    private fun toggleSelectModel(model: LiveModel) {
        if (!selectedUsernames.add(model.key)) {
            selectedUsernames.remove(model.key)
        }
        updateSelectionUi()
        adapter.notifyDataSetChanged()
    }

    private fun updateSelectionUi() {
        (btnSelectMode.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (isSelectionMode) "#E05A6D" else "#3A2B36")
        )
        val maxSlots = StripchatStreamRecordingStore.configuredMaxMultiSessions(this)
        val count = selectedUsernames.size
        btnLaunchMulti.text = "📺 多畫面監錄($count/$maxSlots)"
        val tintHex = if (count > maxSlots) "#E07A5F" else "#D85A87"
        btnLaunchMulti.backgroundTintList = ColorStateList.valueOf(Color.parseColor(tintHex))
    }

    private fun launchMultiMonitorFromSelection() {
        val byKey = LinkedHashMap<String, LiveModel>(allModels.size + favoriteLiveModels.size)
        allModels.forEach { byKey[it.key] = it }
        favoriteLiveModels.forEach { byKey[it.key] = it }
        val selectedModels = selectedUsernames.mapNotNull { byKey[it] }
        if (selectedModels.isEmpty()) {
            Toast.makeText(this, "請先勾選 1～4 位直播主播", Toast.LENGTH_SHORT).show()
            return
        }
        val maxSlots = StripchatStreamRecordingStore.configuredMaxMultiSessions(this)
        if (selectedModels.size > maxSlots) {
            RoseDialogHelper.showConfirm(
                context = this,
                title = "同時監看上限提醒",
                message = "目前後台設定同時最多開啟 $maxSlots 個監看格（目前已勾選 ${selectedModels.size} 位，可於設定頁調整為 4／6／9 格）。",
                positiveText = "僅開啟前 $maxSlots 位",
                negativeText = "調整勾選",
                isDestructive = false
            ) {
                startMultiMonitor(selectedModels.take(maxSlots))
            }
            return
        }
        startMultiMonitor(selectedModels)
    }

    private fun startMultiMonitor(models: List<LiveModel>) {
        val urls = ArrayList<String>(models.size)
        val titles = ArrayList<String>(models.size)
        models.forEach { m ->
            urls.add(m.roomUrl)
            titles.add(m.username)
        }
        exitSelectionMode()
        val intent = Intent(this, StripchatMultiMonitorActivity::class.java).apply {
            putStringArrayListExtra(StripchatMultiMonitorActivity.EXTRA_URLS, urls)
            putStringArrayListExtra(StripchatMultiMonitorActivity.EXTRA_TITLES, titles)
        }
        startActivity(intent)
    }

    private fun openRoomInMain(url: String) {
        if (url.isBlank()) return
        // 不能直接指定 MainActivity：使用者可能已透過 AppIconManager 將它停用，
        // 改用目前啟用中的 launcher alias 建立獨立瀏覽實例，返回時保留原熱度榜與位置。
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, MainActivity::class.java)
        // 清除 getLaunchIntentForPackage 預設的 NEW_TASK / RESET_TASK_IF_NEEDED，避免重用原主頁
        launchIntent.flags = 0
        launchIntent.putExtra(MainActivity.EXTRA_URL, url)
            .putExtra(MainActivity.EXTRA_RETURN_TO_LIVE_BOARD, true)
            .putExtra(MainActivity.EXTRA_CLEAR_HISTORY, true)
        runCatching { startActivity(launchIntent) }
            .onFailure {
                Toast.makeText(this, "無法開啟直播間", Toast.LENGTH_SHORT).show()
            }
    }

    private fun showModelOptionsDialog(model: LiveModel) {
        val bookmarked = isBookmarked(model)
        val actions = listOf(
            RoseDialogHelper.RoseAction(
                label = "▶ 進入直播間（可單路無損錄影）",
                isPrimary = true
            ) { openRoomInMain(model.roomUrl) },
            RoseDialogHelper.RoseAction(
                label = "📺 多畫面監看／批量錄影（預勾此主播）"
            ) { enterSelectionMode(model.key) },
            RoseDialogHelper.RoseAction(
                label = if (bookmarked) "☆ 從書籤移除" else "★ 加入書籤",
                isDestructive = bookmarked
            ) { toggleBookmark(model) }
        )
        RoseDialogHelper.showActionMenu(
            context = this,
            title = model.username,
            subtitle = "👁 ${formatCount(model.viewersCount.toLong())} 位觀看中",
            actions = actions,
            cancelText = "取消"
        )
    }

    private fun extractStripchatUsername(url: String): String? = try {
        java.net.URI(url).path.orEmpty().trim('/').substringBefore('/').takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    private fun formatCount(value: Long): String = when {
        value < 0 -> "—"
        value >= 1_000_000L -> String.format(Locale.US, "%.1fM", value / 1_000_000.0)
        value >= 10_000L -> String.format(Locale.US, "%.1fK", value / 1_000.0)
        else -> String.format(Locale.US, "%,d", value)
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private inner class AspectRatioFrameLayout : FrameLayout(this) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val h = (w * 10) / 16
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
            )
        }
    }

    private inner class LiveBoardAdapter : RecyclerView.Adapter<LiveBoardAdapter.ViewHolder>() {
        private var items: List<LiveModel> = emptyList()

        fun submit(list: List<LiveModel>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val container = AspectRatioFrameLayout().apply {
                setBackgroundColor(Color.parseColor("#271E25"))
                layoutParams = ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                }
            }

            val ivCover = ImageView(this@StripchatLiveBoardActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            container.addView(ivCover)

            val bottomOverlay = LinearLayout(this@StripchatLiveBoardActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(6), dp(14), dp(6), dp(5))
                background = GradientDrawable(
                    GradientDrawable.Orientation.BOTTOM_TOP,
                    intArrayOf(0xE6000000.toInt(), 0x77000000, 0x00000000)
                )
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                )
            }

            val tvName = TextView(this@StripchatLiveBoardActivity).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvMeta = TextView(this@StripchatLiveBoardActivity).apply {
                setTextColor(Color.parseColor("#CFD8DC"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            bottomOverlay.addView(tvName)
            bottomOverlay.addView(tvMeta)
            container.addView(bottomOverlay)

            val selectedMask = View(this@StripchatLiveBoardActivity).apply {
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            container.addView(selectedMask)

            val tvTopBadge = TextView(this@StripchatLiveBoardActivity).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(5), dp(1), dp(5), dp(1))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#99000000"))
                    cornerRadius = dp(4).toFloat()
                }
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                ).apply {
                    setMargins(dp(4), dp(4), 0, 0)
                }
            }
            container.addView(tvTopBadge)

            val tvActionCorner = TextView(this@StripchatLiveBoardActivity).apply {
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.END).apply {
                    setMargins(0, dp(4), dp(4), 0)
                }
            }
            container.addView(tvActionCorner)

            return ViewHolder(container, ivCover, tvTopBadge, tvActionCorner, tvName, tvMeta, selectedMask)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(items[position])
        }

        inner class ViewHolder(
            root: View,
            private val ivCover: ImageView,
            private val tvTopBadge: TextView,
            private val tvActionCorner: TextView,
            private val tvName: TextView,
            private val tvMeta: TextView,
            private val selectedMask: View,
        ) : RecyclerView.ViewHolder(root) {

            fun bind(model: LiveModel) {
                val minuteSec = StripchatLiveThumbnailResolver.currentMinuteBucketSec()
                val dynamicLive = StripchatLiveThumbnailResolver.buildLiveThumbUrl(
                    modelId = model.id,
                    nowMs = minuteSec * 1000L,
                )
                val candidates = listOf(dynamicLive, model.thumbnailUrl, model.fallbackThumbUrl)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()

                if (candidates.isNotEmpty()) {
                    val glide = Glide.with(ivCover)
                    fun buildCoverReq(url: String): RequestBuilder<Drawable> {
                        val req = glide.load(url).centerCrop()
                        return if (StripchatLiveThumbnailResolver.isLiveSnapshotUrl(url)) {
                            req.signature(ObjectKey("board_live:${model.id}:$minuteSec"))
                        } else {
                            req
                        }
                    }

                    val mainReq = buildCoverReq(candidates[0])
                        .placeholder(android.R.drawable.ic_menu_gallery)
                    if (candidates.size > 1) {
                        var tailReq = buildCoverReq(candidates.last())
                            .error(R.drawable.ic_launcher_file)
                        for (idx in candidates.lastIndex - 1 downTo 1) {
                            tailReq = buildCoverReq(candidates[idx]).error(tailReq)
                        }
                        mainReq.error(tailReq)
                    } else {
                        mainReq.error(R.drawable.ic_launcher_file)
                    }
                    mainReq.into(ivCover)
                } else {
                    Glide.with(ivCover).clear(ivCover)
                    ivCover.setImageResource(R.drawable.ic_launcher_file)
                }

                val statusLead = when (model.roomStatus) {
                    "public", "" -> "🔴 LIVE"
                    "private", "virtualprivate" -> "🟡 私密"
                    "p2p", "p2pvoice" -> "🟡 一對一"
                    "group", "groupshow", "ticketshow" -> "🟡 付費"
                    else -> "🔴 LIVE"
                }
                val badgeParts = mutableListOf(statusLead)
                if (model.isNew) badgeParts.add("NEW")
                if (model.broadcastHD) badgeParts.add("HD")
                tvTopBadge.text = badgeParts.joinToString(" · ")

                tvName.text = model.username
                val genderLabel = when (model.broadcastGender) {
                    "female" -> "女"
                    "male" -> "男"
                    "group" -> "群/情侶"
                    "couple" -> "情侶"
                    "trans", "tranny" -> "跨"
                    else -> ""
                }
                val langTag = when {
                    model.languages.any { it.startsWith("zh") } -> "中文"
                    model.languages.contains("ja") -> "日"
                    model.languages.contains("ko") -> "韓"
                    else -> ""
                }
                val metaParts = mutableListOf("👁 ${formatCount(model.viewersCount.toLong())}")
                if (genderLabel.isNotEmpty()) metaParts.add(genderLabel)
                if (langTag.isNotEmpty()) metaParts.add(langTag)
                if (model.broadcastMobile) metaParts.add("📱")
                tvMeta.text = metaParts.joinToString(" · ")

                if (isSelectionMode) {
                    val isSelected = selectedUsernames.contains(model.key)
                    tvActionCorner.text = if (isSelected) "✓" else ""
                    tvActionCorner.setTextColor(Color.WHITE)
                    tvActionCorner.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(if (isSelected) 0xFFE0638E.toInt() else 0x77000000)
                        setStroke(dp(1), Color.parseColor("#FCE4EC"))
                    }
                    tvActionCorner.setOnClickListener { toggleSelectModel(model) }

                    selectedMask.visibility = if (isSelected) View.VISIBLE else View.GONE
                    if (isSelected) {
                        selectedMask.background = GradientDrawable().apply {
                            setColor(0x44000000)
                            setStroke(dp(2), 0xFFF48FB1.toInt())
                        }
                    }
                } else {
                    selectedMask.visibility = View.GONE
                    val starred = isBookmarked(model)
                    tvActionCorner.text = if (starred) "★" else "☆"
                    tvActionCorner.setTextColor(
                        Color.parseColor(if (starred) "#FFD54F" else "#FFFFFF")
                    )
                    tvActionCorner.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(0x77000000)
                    }
                    tvActionCorner.setOnClickListener { toggleBookmark(model) }
                }

                itemView.setOnClickListener {
                    if (isSelectionMode) {
                        toggleSelectModel(model)
                    } else {
                        openRoomInMain(model.roomUrl)
                    }
                }
                itemView.setOnLongClickListener {
                    if (isSelectionMode) {
                        toggleSelectModel(model)
                    } else {
                        showModelOptionsDialog(model)
                    }
                    true
                }
            }
        }
    }
}
