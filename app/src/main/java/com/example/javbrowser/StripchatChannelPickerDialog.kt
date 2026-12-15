package com.example.javbrowser

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.cardview.widget.CardView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestBuilder
import com.bumptech.glide.signature.ObjectKey
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URI
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 多播專屬「雙來源封面網格選台面板」：
 * - 支援於「⭐ 我的最愛」與「🔥 即時熱播榜」之間自由切換，供臨時加播或單格換台使用。
 * - 熱播榜搭配地區／類型分類膠囊、關鍵字搜尋與自適應 2～4 欄 16:10 封面網格，資訊清楚不擁擠。
 */
object StripchatChannelPickerDialog {

    enum class PickerMode {
        ADD,
        SWITCH,
    }

    data class PickerTarget(
        val url: String,
        val title: String,
        val username: String,
    )

    data class HotModel(
        val id: Long,
        val username: String,
        val viewersCount: Int,
        val broadcastGender: String,
        val isNew: Boolean,
        val languages: List<String>,
        val broadcastHD: Boolean,
        val thumbnailUrl: String,
        val fallbackThumbUrl: String,
    ) {
        val key: String get() = username.lowercase(Locale.US)
        val roomUrl: String get() = "https://stripchat.com/$username"
    }

    object HotBoardParser {
        const val BASE_API_URL = "https://go.rmhfrtnd.com/api/models"
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        data class RawModelEntry(
            val id: Long,
            val username: String,
            val status: String,
            val viewersCount: Int,
            val broadcastGender: String,
            val isNew: Boolean,
            val languages: List<String>,
            val broadcastHD: Boolean,
            val previewUrlThumbBig: String = "",
            val previewUrlThumbSmall: String = "",
            val snapshotUrl: String = "",
            val avatarUrl: String = "",
        )

        fun buildApiUrl(serverQuery: String, limit: Int = 120): String {
            val base = "$BASE_API_URL?limit=$limit&offset=0"
            return if (serverQuery.isBlank()) "$base&" else "$base&$serverQuery"
        }

        fun fetchModels(client: OkHttpClient, serverQuery: String, limit: Int = 120): List<HotModel> {
            val request = Request.Builder()
                .url(buildApiUrl(serverQuery, limit))
                .header("Accept", "application/json, text/plain, */*")
                .header("User-Agent", MOBILE_UA)
                .build()
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                return parseModels(resp.body?.string().orEmpty())
            }
        }

        fun parseModels(jsonText: String): List<HotModel> {
            if (jsonText.isBlank()) return emptyList()
            val root = JSONObject(jsonText)
            val array = root.optJSONArray("models") ?: return emptyList()
            val entries = ArrayList<RawModelEntry>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val langArray = obj.optJSONArray("languages")
                val langs = if (langArray != null) {
                    buildList(langArray.length()) {
                        for (j in 0 until langArray.length()) {
                            add(langArray.optString(j))
                        }
                    }
                } else {
                    emptyList()
                }
                entries.add(
                    RawModelEntry(
                        id = obj.optLong("id", 0L),
                        username = obj.optString("username"),
                        status = obj.optString("status"),
                        viewersCount = obj.optInt("viewersCount", 0),
                        broadcastGender = obj.optString("broadcastGender"),
                        isNew = obj.optBoolean("isNew", false),
                        languages = langs,
                        broadcastHD = obj.optBoolean("broadcastHD", false),
                        previewUrlThumbBig = obj.optString("previewUrlThumbBig"),
                        previewUrlThumbSmall = obj.optString("previewUrlThumbSmall"),
                        snapshotUrl = obj.optString("snapshotUrl"),
                        avatarUrl = obj.optString("avatarUrl"),
                    )
                )
            }
            return normalizeAndSort(entries)
        }

        fun normalizeAndSort(
            entries: List<RawModelEntry>,
            nowMs: Long = System.currentTimeMillis(),
        ): List<HotModel> {
            return entries.asSequence()
                .filter { it.status.trim().equals("public", ignoreCase = true) }
                .mapNotNull { entry ->
                    val username = entry.username.trim()
                    if (username.isEmpty()) return@mapNotNull null
                    val resolvedThumb = StripchatLiveThumbnailResolver.resolveLive(
                        modelId = entry.id,
                        snapshotUrl = entry.snapshotUrl,
                        previewUrlThumbBig = entry.previewUrlThumbBig,
                        previewUrlThumbSmall = entry.previewUrlThumbSmall,
                        avatarUrl = entry.avatarUrl,
                        nowMs = nowMs,
                        preferDynamicMinute = true,
                    )
                    val langs = entry.languages.mapNotNull {
                        it.trim().lowercase(Locale.US).takeIf { s -> s.isNotEmpty() }
                    }
                    HotModel(
                        id = entry.id,
                        username = username,
                        viewersCount = entry.viewersCount.coerceAtLeast(0),
                        broadcastGender = entry.broadcastGender.trim().lowercase(Locale.US),
                        isNew = entry.isNew,
                        languages = langs,
                        broadcastHD = entry.broadcastHD,
                        thumbnailUrl = resolvedThumb.primaryUrl,
                        fallbackThumbUrl = resolvedThumb.staticFallbackUrl.ifBlank { resolvedThumb.fallbackUrl },
                    )
                }
                .sortedWith(
                    compareByDescending<HotModel> { it.viewersCount }
                        .thenBy { it.username.lowercase(Locale.US) }
                )
                .toList()
        }
    }

    internal object FavoriteLiveParser {
        data class RawStatusFields(
            val roomStatus: String = "",
            val hasIsLive: Boolean = false,
            val isLive: Boolean = false,
            val hasIsOnline: Boolean = false,
            val isOnline: Boolean = false,
            val modelId: Long = 0L,
            val snapshotTimestamp: Long = 0L,
            val viewersCount: Int = 0,
            val previewUrl: String = "",
            val previewUrlThumbBig: String = "",
            val avatarUrlThumb: String = "",
            val languages: List<String> = emptyList(),
            val topic: String = "",
            val offlineStatus: String = "",
            val isHd: Boolean = false,
            val savedThumbUrl: String = "",
        )

        data class LiveStatusResult(
            val status: String,
            val roomStatus: String,
            val viewersCount: Int,
            val languages: List<String>,
            val modelId: Long,
            val snapshotTimestamp: Long,
            val previewUrl: String,
            val previewUrlThumbBig: String,
            val avatarUrlThumb: String,
            val topic: String,
            val offlineStatus: String,
            val isHd: Boolean,
            val thumbnailUrl: String,
            val fallbackUrl: String,
            val checkedAt: Long,
        )

        private val offlineStates = setOf("off", "offline", "idle", "away")

        fun parseSnapshot(
            root: JSONObject,
            resolvedModelId: Long = 0L,
            savedThumbUrl: String = "",
            nowMs: Long = System.currentTimeMillis(),
        ): LiveStatusResult? {
            val user = root.optJSONObject("user")?.optJSONObject("user") ?: return null
            val cam = root.optJSONObject("cam")
            val camViewers = cam?.optInt("viewersCount", 0) ?: 0
            val viewersCount = (if (camViewers > 0) camViewers else user.optInt("viewersCount", 0)).coerceAtLeast(0)
            val languageArray = user.optJSONArray("languages")
            val rawLanguages = if (languageArray != null) {
                buildList(languageArray.length()) {
                    for (idx in 0 until languageArray.length()) {
                        add(languageArray.optString(idx))
                    }
                }
            } else {
                emptyList()
            }
            return parseRawFields(
                fields = RawStatusFields(
                    roomStatus = user.optString("status"),
                    hasIsLive = user.has("isLive"),
                    isLive = user.optBoolean("isLive", false),
                    hasIsOnline = user.has("isOnline"),
                    isOnline = user.optBoolean("isOnline", false),
                    modelId = resolvedModelId.takeIf { it > 0L } ?: user.optLong("id", 0L),
                    snapshotTimestamp = user.optLong("snapshotTimestamp", 0L),
                    viewersCount = viewersCount,
                    previewUrl = user.optString("previewUrl"),
                    previewUrlThumbBig = user.optString("previewUrlThumbBig"),
                    avatarUrlThumb = user.optString("avatarUrlThumb"),
                    languages = rawLanguages,
                    topic = cam?.optString("topic").orEmpty(),
                    offlineStatus = user.optString("offlineStatus").orEmpty(),
                    isHd = user.optBoolean("isHd", false),
                    savedThumbUrl = savedThumbUrl,
                ),
                nowMs = nowMs,
            )
        }

        fun parseRawFields(
            fields: RawStatusFields,
            nowMs: Long = System.currentTimeMillis(),
        ): LiveStatusResult {
            val roomStatus = fields.roomStatus.trim().lowercase(Locale.US)
            val isLiveFlag = when {
                fields.hasIsLive -> fields.isLive
                fields.hasIsOnline -> fields.isOnline
                else -> roomStatus.isNotEmpty() && roomStatus !in offlineStates
            }
            val status = if (!isLiveFlag || roomStatus in offlineStates) "OFFLINE" else "LIVE"
            val modelId = fields.modelId
            val snapshotTimestamp = fields.snapshotTimestamp
            val viewersCount = fields.viewersCount.coerceAtLeast(0)
            val previewUrl = fields.previewUrl.trim()
            val previewUrlThumbBig = fields.previewUrlThumbBig.trim()
            val avatarUrlThumb = fields.avatarUrlThumb.trim()
            val savedThumbUrl = fields.savedThumbUrl.trim()
            val languages = fields.languages.mapNotNull {
                it.trim().lowercase(Locale.US).takeIf { s -> s.isNotEmpty() }
            }

            val (thumb, fallback) = if (status == "LIVE") {
                val nowSec = nowMs / 1000L
                val freshSnap = if (modelId > 0L && snapshotTimestamp > 0L && kotlin.math.abs(nowSec - snapshotTimestamp) <= 600L) {
                    "https://img.doppiocdn.org/thumbs/$snapshotTimestamp/$modelId"
                } else {
                    ""
                }
                val resolved = StripchatLiveThumbnailResolver.resolveLive(
                    modelId = modelId,
                    snapshotUrl = freshSnap,
                    previewUrlThumbBig = previewUrlThumbBig,
                    previewUrl = previewUrl,
                    avatarUrl = avatarUrlThumb,
                    savedThumbUrl = savedThumbUrl,
                    nowMs = nowMs,
                    preferDynamicMinute = freshSnap.isEmpty(),
                )
                val backup = resolved.staticFallbackUrl.ifBlank { resolved.fallbackUrl }
                resolved.primaryUrl to backup
            } else {
                val staticThumb = listOf(avatarUrlThumb, previewUrlThumbBig, previewUrl, savedThumbUrl)
                    .firstOrNull { it.isNotEmpty() }
                    .orEmpty()
                val staticFallback = listOf(previewUrlThumbBig, previewUrl, avatarUrlThumb, savedThumbUrl)
                    .firstOrNull { it.isNotEmpty() && it != staticThumb }
                    .orEmpty()
                staticThumb to staticFallback
            }

            return LiveStatusResult(
                status = status,
                roomStatus = roomStatus,
                viewersCount = viewersCount,
                languages = languages,
                modelId = modelId,
                snapshotTimestamp = snapshotTimestamp,
                previewUrl = previewUrl,
                previewUrlThumbBig = previewUrlThumbBig,
                avatarUrlThumb = avatarUrlThumb,
                topic = fields.topic,
                offlineStatus = fields.offlineStatus,
                isHd = fields.isHd,
                thumbnailUrl = thumb,
                fallbackUrl = fallback,
                checkedAt = nowMs,
            )
        }
    }

    private enum class SourceTab {
        FAVORITES,
        HOT_BOARD,
    }

    private enum class HotCategory(val label: String, val serverQuery: String) {
        ALL("全部", ""),
        TAIWAN("台灣", "modelsCountry=tw&strict=1"),
        CHINA("華語", "modelsCountry=cn&strict=1"),
        JAPAN("日本", "modelsCountry=jp&strict=1"),
        ASIAN("亞裔", "tag=girls/asian&strict=1"),
        WOMEN("女性", "broadcastGender=female"),
        NEW("新人", "isNew=1"),
        COUPLES("情侶", ""),
    }

    private data class PickerDisplayItem(
        val target: PickerTarget,
        val badgeText: String,
        val badgeColorHex: String,
        val cornerTagText: String,
        val subtitle: String,
        val thumbnailUrl: String,
        val fallbackUrl: String,
        val occupiedIndex: Int?,
        val isCurrentSlot: Boolean,
        val modelId: Long = 0L,
        val isLive: Boolean = false,
    )

    private data class FavoriteCandidate(
        val target: PickerTarget,
        val status: String,
        val roomStatus: String,
        val languages: List<String>,
        val thumbnailUrl: String,
        val fallbackUrl: String,
        val occupiedIndex: Int?,
        val sortRank: Int,
        val modelId: Long = 0L,
        val viewersCount: Int = 0,
        val checkedAt: Long = 0L,
        val isStale: Boolean = false,
        val savedThumbUrl: String = "",
    )

    private const val CACHE_TTL_MS = 30_000L
    private const val FAVORITE_STALE_MS = 90_000L
    private val favCacheWriteLock = Any()

    fun show(
        activity: AppCompatActivity,
        client: OkHttpClient,
        mode: PickerMode,
        occupiedSlots: Map<String, Int>,
        maxSlots: Int,
        currentSlotIndex: Int = -1,
        currentSlotUsername: String = "",
        defaultAutoRecord: Boolean = false,
        canRemoveCurrentSlot: Boolean = false,
        onPick: (PickerTarget, Boolean) -> Unit,
        onRemoveCurrentSlot: (() -> Unit)? = null,
        onDismiss: () -> Unit = {},
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val dm = activity.resources.displayMetrics
        val density = dm.density
        fun dp(v: Float): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, dm).toInt()

        val dialogWidthPx = (dm.widthPixels * 0.92f).toInt().coerceAtMost(dp(820f))
        val dialogHeightPx = (dm.heightPixels * 0.86f).toInt()
        val spanCount = (dialogWidthPx / dp(170f)).coerceIn(2, 4)

        val mainHandler = Handler(Looper.getMainLooper())
        val executor = Executors.newSingleThreadExecutor()
        val favExecutor = Executors.newFixedThreadPool(4)
        val cacheByQuery = HashMap<String, Pair<Long, List<HotModel>>>()

        val favoriteCandidates = loadFavoriteCandidates(activity, occupiedSlots, currentSlotIndex)
        var currentTab = if (favoriteCandidates.isNotEmpty()) SourceTab.FAVORITES else SourceTab.HOT_BOARD
        var currentCategory = HotCategory.ALL
        var searchQuery = ""
        var hotModels: List<HotModel> = emptyList()
        var isFetchingHot = false
        var favRefreshGen = 0
        var favRefreshNonce = 0
        var favPendingCount = 0
        var favTotalToCheck = 0

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#251C23"))
                cornerRadius = 20f * density
                setStroke(dp(1f), Color.parseColor("#5A4052"))
            }
        }

        // 1. 標題列
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val tvTitle = TextView(activity).apply {
            text = if (mode == PickerMode.ADD) {
                "＋ 新增播放（目前 ${occupiedSlots.size}/$maxSlots 格）"
            } else {
                "⇄ 換台 · 第 ${currentSlotIndex + 1} 格 ($currentSlotUsername)"
            }
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClose = TextView(activity).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#F8BBD0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#332631"))
                cornerRadius = 15f * density
                setStroke(dp(1f), Color.parseColor("#5A4052"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(30f), dp(30f))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(tvTitle)
        headerRow.addView(btnClose)
        root.addView(headerRow)

        // 2. 來源分頁切換列（我的最愛 / 即時熱播榜 + 刷新）
        val tabRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10f)
            }
        }

        fun makePillButton(label: String): Button = Button(activity).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            isSingleLine = true
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            backgroundTintList = null
            setPadding(dp(12f), 0, dp(12f), 0)
        }

        val btnTabFav = makePillButton("⭐ 我的最愛 (${favoriteCandidates.size})").apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(34f), 1f).apply { marginEnd = dp(6f) }
        }
        val btnTabHot = makePillButton("🔥 即時熱播榜").apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(34f), 1f).apply { marginEnd = dp(6f) }
        }
        val btnRefreshHot = makePillButton("↻").apply {
            layoutParams = LinearLayout.LayoutParams(dp(38f), dp(34f))
            setPadding(0, 0, 0, 0)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#332631"))
                cornerRadius = 17f * density
                setStroke(dp(1f), Color.parseColor("#5A4052"))
            }
            setTextColor(Color.parseColor("#F8BBD0"))
        }
        tabRow.addView(btnTabFav)
        tabRow.addView(btnTabHot)
        tabRow.addView(btnRefreshHot)
        root.addView(tabRow)

        // 3. 搜尋框
        val etSearch = EditText(activity).apply {
            hint = "🔍 搜尋主播名稱…"
            setTextColor(Color.parseColor("#FFF5F8"))
            setHintTextColor(Color.parseColor("#9F8691"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isSingleLine = true
            setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1A1419"))
                cornerRadius = 18f * density
                setStroke(dp(1f), Color.parseColor("#5A4052"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(36f)
            ).apply {
                topMargin = dp(8f)
            }
        }
        root.addView(etSearch)

        // 4. 熱播榜橫向分類膠囊列（僅在「即時熱播榜」分頁顯示）
        val categoryButtons = LinkedHashMap<HotCategory, Button>()
        val categoryRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val categoryScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8f)
            }
            addView(categoryRow)
        }
        HotCategory.values().forEachIndexed { idx, cat ->
            val chip = Button(activity).apply {
                text = cat.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                isSingleLine = true
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                backgroundTintList = null
                setPadding(dp(11f), 0, dp(11f), 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(30f)
                ).apply {
                    if (idx > 0) marginStart = dp(6f)
                }
            }
            categoryButtons[cat] = chip
            categoryRow.addView(chip)
        }
        root.addView(categoryScroll)

        // 5. 內容網格（RecyclerView + 空狀態 + 載入進度條）
        val contentBox = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = dp(8f)
            }
        }
        val displayedItems = ArrayList<PickerDisplayItem>()
        val cbAutoRecord = CheckBox(activity).apply {
            text = "加入後立即開始錄影"
            isChecked = defaultAutoRecord
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            buttonTintList = ColorStateList.valueOf(Color.parseColor("#F48FB1"))
        }

        val recyclerView = RecyclerView(activity).apply {
            layoutManager = GridLayoutManager(activity, spanCount)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setPadding(0, dp(2f), 0, dp(2f))
            clipToPadding = false
        }
        val tvEmpty = TextView(activity).apply {
            text = "沒有符合的主播"
            setTextColor(Color.parseColor("#D7BFC9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val progressBar = ProgressBar(activity).apply {
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#F48FB1"))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                dp(36f),
                dp(36f),
                Gravity.CENTER
            )
        }
        contentBox.addView(recyclerView)
        contentBox.addView(tvEmpty)
        contentBox.addView(progressBar)
        root.addView(contentBox)

        // 6. 底部動作列（新增模式：開錄勾選／換台模式：移除此格）
        if (mode == PickerMode.ADD || (mode == PickerMode.SWITCH && canRemoveCurrentSlot && onRemoveCurrentSlot != null)) {
            val footerBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8f), 0, 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            if (mode == PickerMode.ADD) {
                footerBar.addView(cbAutoRecord)
            } else {
                val btnRemove = Button(activity).apply {
                    text = "🗑 移除第 ${currentSlotIndex + 1} 格（停錄並存檔）"
                    setTextColor(Color.parseColor("#FFB4C2"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.DEFAULT_BOLD
                    isAllCaps = false
                    minHeight = 0
                    minimumHeight = 0
                    backgroundTintList = null
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#4D2330"))
                        cornerRadius = 18f * density
                        setStroke(dp(1f), Color.parseColor("#E05A6D"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(38f)
                    )
                    setOnClickListener {
                        dialog.dismiss()
                        onRemoveCurrentSlot?.invoke()
                    }
                }
                footerBar.addView(btnRemove)
            }
            root.addView(footerBar)
        }

        // Adapter 綁定 16:10 卡片
        class PickerVH(
            val card: CardView,
            val ivCover: ImageView,
            val tvBadge: TextView,
            val tvCorner: TextView,
            val tvName: TextView,
            val tvSub: TextView,
        ) : RecyclerView.ViewHolder(card)

        val adapter = object : RecyclerView.Adapter<PickerVH>() {
            override fun getItemCount(): Int = displayedItems.size

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PickerVH {
                val card = CardView(parent.context).apply {
                    radius = 12f * density
                    cardElevation = 0f
                    setCardBackgroundColor(Color.parseColor("#1A1419"))
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        val m = dp(4f)
                        setMargins(m, m, m, m)
                    }
                }
                val col = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                val coverRatio = (dp(160f) * 10) / 16
                val coverWrap = FrameLayout(parent.context).apply {
                    setBackgroundColor(Color.parseColor("#140F13"))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        coverRatio
                    )
                }
                val ivCover = ImageView(parent.context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                val tvBadge = TextView(parent.context).apply {
                    setTextColor(Color.parseColor("#FFF5F8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.START
                    ).apply {
                        setMargins(dp(5f), dp(5f), 0, 0)
                    }
                }
                val tvCorner = TextView(parent.context).apply {
                    setTextColor(Color.parseColor("#FFF5F8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.END
                    ).apply {
                        setMargins(0, dp(5f), dp(5f), 0)
                    }
                }
                coverWrap.addView(ivCover)
                coverWrap.addView(tvBadge)
                coverWrap.addView(tvCorner)

                val infoWrap = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8f), dp(6f), dp(8f), dp(7f))
                }
                val tvName = TextView(parent.context).apply {
                    setTextColor(Color.parseColor("#FFF5F8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val tvSub = TextView(parent.context).apply {
                    setTextColor(Color.parseColor("#D7BFC9"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                infoWrap.addView(tvName)
                infoWrap.addView(tvSub)
                col.addView(coverWrap)
                col.addView(infoWrap)
                card.addView(col)
                return PickerVH(card, ivCover, tvBadge, tvCorner, tvName, tvSub)
            }

            override fun onBindViewHolder(holder: PickerVH, position: Int) {
                val item = displayedItems[position]
                holder.tvName.text = item.target.username
                holder.tvSub.text = item.subtitle.ifBlank { "stripchat.com" }
                holder.tvBadge.text = item.badgeText
                holder.tvBadge.background = GradientDrawable().apply {
                    setColor(Color.parseColor(item.badgeColorHex))
                    cornerRadius = 10f * density
                }
                if (item.cornerTagText.isNotBlank()) {
                    holder.tvCorner.visibility = View.VISIBLE
                    holder.tvCorner.text = item.cornerTagText
                    holder.tvCorner.background = GradientDrawable().apply {
                        setColor(Color.parseColor("#99251C23"))
                        cornerRadius = 8f * density
                        setStroke(1, Color.parseColor("#66F48FB1"))
                    }
                } else {
                    holder.tvCorner.visibility = View.GONE
                }

                holder.card.alpha = if (item.occupiedIndex != null && !item.isCurrentSlot) 0.55f else 1f
                if (!activity.isDestroyed && !activity.isFinishing) {
                    val minuteSec = StripchatLiveThumbnailResolver.currentMinuteBucketSec()
                    val dynamicLive = if (item.isLive && item.modelId > 0L) {
                        StripchatLiveThumbnailResolver.buildLiveThumbUrl(item.modelId, minuteSec * 1000L)
                    } else {
                        ""
                    }
                    val orderedUrls = if (item.isLive && StripchatLiveThumbnailResolver.isLiveSnapshotUrl(item.thumbnailUrl)) {
                        listOf(item.thumbnailUrl, dynamicLive, item.fallbackUrl)
                    } else {
                        listOf(dynamicLive, item.thumbnailUrl, item.fallbackUrl)
                    }
                    val candidates = orderedUrls
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                    if (candidates.isNotEmpty()) {
                        val glide = Glide.with(holder.itemView)
                        fun buildCoverReq(url: String): RequestBuilder<Drawable> {
                            val req = glide.load(url).centerCrop()
                            return if (StripchatLiveThumbnailResolver.isLiveSnapshotUrl(url)) {
                                req.signature(ObjectKey("picker_live:${item.modelId}:$minuteSec:$favRefreshNonce"))
                            } else {
                                req
                            }
                        }

                        val placeholderDrawable = ColorDrawable(Color.parseColor("#2E222B"))
                        val mainReq = buildCoverReq(candidates[0])
                            .placeholder(placeholderDrawable)
                        if (candidates.size > 1) {
                            var tailReq = buildCoverReq(candidates.last())
                                .error(placeholderDrawable)
                            for (idx in candidates.lastIndex - 1 downTo 1) {
                                tailReq = buildCoverReq(candidates[idx]).error(tailReq)
                            }
                            mainReq.error(tailReq)
                        } else {
                            mainReq.error(placeholderDrawable)
                        }
                        mainReq.into(holder.ivCover)
                    } else {
                        Glide.with(holder.itemView).clear(holder.ivCover)
                        holder.ivCover.setImageDrawable(ColorDrawable(Color.parseColor("#2E222B")))
                    }
                }

                holder.card.setOnClickListener {
                    if (item.isCurrentSlot) {
                        dialog.dismiss()
                        return@setOnClickListener
                    }
                    if (item.occupiedIndex != null) {
                        Toast.makeText(
                            activity,
                            "${item.target.username} 已在第 ${item.occupiedIndex + 1} 格播放中",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@setOnClickListener
                    }
                    val wantAutoRecord = mode == PickerMode.ADD && cbAutoRecord.isChecked
                    dialog.dismiss()
                    onPick(item.target, wantAutoRecord)
                }
            }
        }
        recyclerView.adapter = adapter

        fun refreshDisplayedList() {
            val q = searchQuery.trim().lowercase(Locale.US)
            displayedItems.clear()
            if (currentTab == SourceTab.FAVORITES) {
                favoriteCandidates
                    .filter { q.isEmpty() || it.target.username.lowercase(Locale.US).contains(q) }
                    .forEach { fav ->
                        val isCur = mode == PickerMode.SWITCH && fav.occupiedIndex == currentSlotIndex
                        val isPublicLive = !fav.isStale && fav.status == "LIVE" && (fav.roomStatus.isBlank() || fav.roomStatus == "public")
                        val isPrivateLive = !fav.isStale && fav.status == "LIVE" && !isPublicLive
                        val (badge, colorHex) = when {
                            isCur -> "▶ 目前" to "#D85A87"
                            fav.occupiedIndex != null -> "📺 第${fav.occupiedIndex + 1}格" to "#5A4052"
                            fav.isStale -> "⏳ 查詢中" to "#5A4052"
                            isPublicLive -> "🔴 LIVE" to "#D84A67"
                            isPrivateLive -> "🟡 私密/付費" to "#B86E42"
                            fav.status == "OFFLINE" -> "⚪ 離線" to "#4A3C45"
                            else -> "❔ 未查詢" to "#4A3C45"
                        }
                        val corner = if (isPublicLive && fav.viewersCount > 0) {
                            "👁 ${formatViewers(fav.viewersCount)}"
                        } else {
                            ""
                        }
                        val langText = formatLanguages(fav.languages)
                        val sub = when {
                            fav.isStale && fav.occupiedIndex == null -> "即時狀態更新中…"
                            isPrivateLive -> if (langText.isNotBlank()) "私密/付費 · $langText" else "私密/付費中"
                            fav.status == "OFFLINE" -> if (langText.isNotBlank()) "目前下播 · $langText" else "目前下播"
                            langText.isNotBlank() -> langText
                            isPublicLive -> "公開直播中"
                            else -> "書籤收藏"
                        }
                        displayedItems.add(
                            PickerDisplayItem(
                                target = fav.target,
                                badgeText = badge,
                                badgeColorHex = colorHex,
                                cornerTagText = corner,
                                subtitle = sub,
                                thumbnailUrl = fav.thumbnailUrl,
                                fallbackUrl = fav.fallbackUrl,
                                occupiedIndex = fav.occupiedIndex,
                                isCurrentSlot = isCur,
                                modelId = fav.modelId,
                                isLive = !fav.isStale && fav.status == "LIVE",
                            )
                        )
                    }
                tvEmpty.text = if (favoriteCandidates.isEmpty()) {
                    "書籤中尚未加入 Stripchat 主播\n可切換上方「🔥 即時熱播榜」直接挑選"
                } else {
                    "找不到符合「$searchQuery」的書籤主播"
                }
                tvEmpty.visibility = if (displayedItems.isEmpty()) View.VISIBLE else View.GONE
            } else {
                hotModels
                    .asSequence()
                    .filter { model ->
                        if (currentCategory == HotCategory.COUPLES) {
                            model.broadcastGender == "group" || model.broadcastGender == "couple"
                        } else {
                            true
                        }
                    }
                    .filter { q.isEmpty() || it.username.lowercase(Locale.US).contains(q) }
                    .forEach { m ->
                        val occIdx = occupiedSlots[m.key]
                        val isCur = mode == PickerMode.SWITCH && occIdx == currentSlotIndex
                        val (badge, colorHex) = when {
                            isCur -> "▶ 目前" to "#D85A87"
                            occIdx != null -> "📺 第${occIdx + 1}格" to "#5A4052"
                            else -> "🔥 ${formatViewers(m.viewersCount)}" to "#A61A1419"
                        }
                        val corner = when {
                            m.isNew -> "NEW"
                            m.broadcastHD -> "HD"
                            else -> ""
                        }
                        val lang = formatLanguages(m.languages).ifBlank {
                            if (m.broadcastGender == "group" || m.broadcastGender == "couple") "情侶/多人" else "公開直播"
                        }
                        displayedItems.add(
                            PickerDisplayItem(
                                target = PickerTarget(m.roomUrl, m.username, m.username),
                                badgeText = badge,
                                badgeColorHex = colorHex,
                                cornerTagText = corner,
                                subtitle = lang,
                                thumbnailUrl = m.thumbnailUrl,
                                fallbackUrl = m.fallbackThumbUrl,
                                occupiedIndex = occIdx,
                                isCurrentSlot = isCur,
                                modelId = m.id,
                                isLive = true,
                            )
                        )
                    }
                tvEmpty.text = when {
                    isFetchingHot -> ""
                    hotModels.isEmpty() -> "尚無即時熱播資料，請點上方 ↻ 重試"
                    else -> "找不到符合「$searchQuery」的線上主播"
                }
                tvEmpty.visibility = if (displayedItems.isEmpty() && !isFetchingHot) View.VISIBLE else View.GONE
            }
            adapter.notifyDataSetChanged()
        }

        fun updateFavTabLabel() {
            if (favPendingCount > 0 && favTotalToCheck > 0) {
                val done = (favTotalToCheck - favPendingCount).coerceAtLeast(0)
                btnTabFav.text = "⭐ 最愛 (更新 $done/$favTotalToCheck)"
            } else {
                val liveCount = favoriteCandidates.count { !it.isStale && it.status == "LIVE" }
                btnTabFav.text = if (liveCount > 0) {
                    "⭐ 我的最愛 (${liveCount} LIVE / ${favoriteCandidates.size})"
                } else {
                    "⭐ 我的最愛 (${favoriteCandidates.size})"
                }
            }
        }

        val favFlushRunnable = Runnable {
            if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@Runnable
            favoriteCandidates.sortWith(
                compareBy<FavoriteCandidate> { it.sortRank }
                    .thenByDescending { it.viewersCount }
                    .thenBy { it.target.username.lowercase(Locale.US) }
            )
            updateFavTabLabel()
            if (currentTab == SourceTab.FAVORITES) {
                refreshDisplayedList()
            }
        }

        fun refreshFavoriteStatuses(forceRefresh: Boolean) {
            if (favoriteCandidates.isEmpty()) return
            val gen = ++favRefreshGen
            if (forceRefresh) {
                favRefreshNonce++
                for (idx in favoriteCandidates.indices) {
                    val cur = favoriteCandidates[idx]
                    val nextRank = computeFavoriteSortRank(
                        status = cur.status,
                        roomStatus = cur.roomStatus,
                        occupiedIdx = cur.occupiedIndex,
                        currentSlotIndex = currentSlotIndex,
                        isStale = true,
                    )
                    favoriteCandidates[idx] = cur.copy(isStale = true, sortRank = nextRank)
                }
                if (currentTab == SourceTab.FAVORITES) {
                    refreshDisplayedList()
                }
            }
            val snapshotList = favoriteCandidates.toList()
            favTotalToCheck = snapshotList.size
            favPendingCount = snapshotList.size
            updateFavTabLabel()

            val cookie = android.webkit.CookieManager.getInstance()
                .getCookie("https://stripchat.com/").orEmpty()

            snapshotList.forEach { fav ->
                favExecutor.execute {
                    val fetched = runCatching {
                        val snap = StripchatStatusApi.fetchSnapshot(
                            client = client,
                            username = fav.target.username,
                            referer = fav.target.url,
                            cookie = cookie,
                            knownModelId = fav.modelId,
                        )
                        snap?.let {
                            FavoriteLiveParser.parseSnapshot(
                                root = it.root,
                                resolvedModelId = it.modelId,
                                savedThumbUrl = fav.savedThumbUrl,
                            )
                        }
                    }.getOrNull()

                    if (fetched != null) {
                        writeFavoriteStatusCache(activity, fav.target.url, fetched)
                    }

                    mainHandler.post {
                        if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed || gen != favRefreshGen) {
                            return@post
                        }
                        val pos = favoriteCandidates.indexOfFirst {
                            it.target.username.equals(fav.target.username, ignoreCase = true)
                        }
                        if (pos >= 0) {
                            val existing = favoriteCandidates[pos]
                            favoriteCandidates[pos] = if (fetched != null) {
                                val nextRank = computeFavoriteSortRank(
                                    status = fetched.status,
                                    roomStatus = fetched.roomStatus,
                                    occupiedIdx = existing.occupiedIndex,
                                    currentSlotIndex = currentSlotIndex,
                                    isStale = false,
                                )
                                existing.copy(
                                    status = fetched.status,
                                    roomStatus = fetched.roomStatus,
                                    languages = if (fetched.languages.isNotEmpty()) fetched.languages else existing.languages,
                                    thumbnailUrl = fetched.thumbnailUrl.ifBlank { existing.thumbnailUrl },
                                    fallbackUrl = fetched.fallbackUrl.ifBlank { existing.fallbackUrl },
                                    modelId = fetched.modelId.takeIf { it > 0L } ?: existing.modelId,
                                    viewersCount = fetched.viewersCount,
                                    checkedAt = fetched.checkedAt,
                                    isStale = false,
                                    sortRank = nextRank,
                                )
                            } else {
                                val nextRank = computeFavoriteSortRank(
                                    status = existing.status,
                                    roomStatus = existing.roomStatus,
                                    occupiedIdx = existing.occupiedIndex,
                                    currentSlotIndex = currentSlotIndex,
                                    isStale = false,
                                )
                                existing.copy(isStale = false, sortRank = nextRank)
                            }
                        }
                        favPendingCount = (favPendingCount - 1).coerceAtLeast(0)
                        mainHandler.removeCallbacks(favFlushRunnable)
                        if (favPendingCount == 0) {
                            favFlushRunnable.run()
                        } else {
                            updateFavTabLabel()
                            mainHandler.postDelayed(favFlushRunnable, 220L)
                        }
                    }
                }
            }
        }

        fun updateTabAndCategoryChrome() {
            fun styleTab(btn: Button, active: Boolean) {
                btn.background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (active) "#D85A87" else "#332631"))
                    cornerRadius = 17f * density
                    setStroke(dp(1f), Color.parseColor(if (active) "#F8BBD0" else "#5A4052"))
                }
                btn.setTextColor(Color.parseColor(if (active) "#FFF5F8" else "#D7BFC9"))
            }
            styleTab(btnTabFav, currentTab == SourceTab.FAVORITES)
            styleTab(btnTabHot, currentTab == SourceTab.HOT_BOARD)
            btnRefreshHot.visibility = View.VISIBLE
            categoryScroll.visibility = if (currentTab == SourceTab.HOT_BOARD) View.VISIBLE else View.GONE

            categoryButtons.forEach { (cat, chip) ->
                val active = cat == currentCategory
                chip.background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (active) "#D85A87" else "#332631"))
                    cornerRadius = 15f * density
                    setStroke(dp(1f), Color.parseColor(if (active) "#F8BBD0" else "#5A4052"))
                }
                chip.setTextColor(Color.parseColor(if (active) "#FFF5F8" else "#D7BFC9"))
            }
        }

        fun loadHotModels(forceRefresh: Boolean) {
            val queryKey = currentCategory.serverQuery
            val now = System.currentTimeMillis()
            val cached = cacheByQuery[queryKey]
            if (!forceRefresh && cached != null && (now - cached.first) < CACHE_TTL_MS) {
                hotModels = cached.second
                isFetchingHot = false
                progressBar.visibility = View.GONE
                refreshDisplayedList()
                return
            }
            isFetchingHot = true
            progressBar.visibility = View.VISIBLE
            tvEmpty.visibility = View.GONE
            val requestedCategory = currentCategory
            executor.execute {
                val res = runCatching { HotBoardParser.fetchModels(client, queryKey, 120) }
                mainHandler.post {
                    if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                    isFetchingHot = false
                    progressBar.visibility = View.GONE
                    res.onSuccess { list ->
                        cacheByQuery[queryKey] = System.currentTimeMillis() to list
                        if (currentCategory.serverQuery == requestedCategory.serverQuery) {
                            hotModels = list
                        }
                        refreshDisplayedList()
                    }.onFailure { err ->
                        Toast.makeText(activity, "載入熱播榜失敗：${err.message ?: "網路錯誤"}", Toast.LENGTH_SHORT).show()
                        refreshDisplayedList()
                    }
                }
            }
        }

        btnTabFav.setOnClickListener {
            currentTab = SourceTab.FAVORITES
            updateTabAndCategoryChrome()
            progressBar.visibility = View.GONE
            refreshDisplayedList()
        }
        btnTabHot.setOnClickListener {
            currentTab = SourceTab.HOT_BOARD
            updateTabAndCategoryChrome()
            loadHotModels(forceRefresh = false)
        }
        btnRefreshHot.setOnClickListener {
            if (currentTab == SourceTab.FAVORITES) {
                refreshFavoriteStatuses(forceRefresh = true)
            } else {
                loadHotModels(forceRefresh = true)
            }
        }
        categoryButtons.forEach { (cat, chip) ->
            chip.setOnClickListener {
                if (currentCategory != cat) {
                    val prevQuery = currentCategory.serverQuery
                    currentCategory = cat
                    updateTabAndCategoryChrome()
                    if (cat.serverQuery == prevQuery && hotModels.isNotEmpty()) {
                        refreshDisplayedList()
                    } else {
                        loadHotModels(forceRefresh = false)
                    }
                    recyclerView.scrollToPosition(0)
                }
            }
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                refreshDisplayedList()
            }
        })

        dialog.setContentView(root)
        dialog.window?.apply {
            setLayout(dialogWidthPx, dialogHeightPx)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.setOnDismissListener {
            mainHandler.removeCallbacksAndMessages(null)
            executor.shutdownNow()
            favExecutor.shutdownNow()
            onDismiss()
        }

        updateTabAndCategoryChrome()
        dialog.show()
        if (favoriteCandidates.isNotEmpty()) {
            refreshFavoriteStatuses(forceRefresh = false)
        }
        if (currentTab == SourceTab.HOT_BOARD) {
            loadHotModels(forceRefresh = false)
        } else {
            refreshDisplayedList()
        }
    }

    private fun computeFavoriteSortRank(
        status: String,
        roomStatus: String,
        occupiedIdx: Int?,
        currentSlotIndex: Int,
        isStale: Boolean,
    ): Int = when {
        currentSlotIndex >= 0 && occupiedIdx == currentSlotIndex -> -1
        occupiedIdx != null -> 4
        isStale -> 2
        status == "LIVE" && (roomStatus.isBlank() || roomStatus == "public") -> 0
        status == "LIVE" -> 1
        status.isBlank() -> 2
        else -> 3
    }

    private fun writeFavoriteStatusCache(
        context: Context,
        url: String,
        res: FavoriteLiveParser.LiveStatusResult,
    ) {
        synchronized(favCacheWriteLock) {
            runCatching {
                val prefs = context.getSharedPreferences("stripchat_live_status_cache", Context.MODE_PRIVATE)
                val root = runCatching {
                    JSONObject(prefs.getString("entries_v4", "{}") ?: "{}")
                }.getOrElse { JSONObject() }
                root.put(url, JSONObject().apply {
                    put("status", res.status)
                    put("checkedAt", res.checkedAt)
                    put("roomStatus", res.roomStatus)
                    put("topic", res.topic)
                    put("offlineStatus", res.offlineStatus)
                    put("isHd", res.isHd)
                    put("languages", org.json.JSONArray(res.languages))
                    put("previewUrl", res.previewUrl)
                    put("previewUrlThumbBig", res.previewUrlThumbBig)
                    put("avatarUrlThumb", res.avatarUrlThumb)
                    put("snapshotTimestamp", res.snapshotTimestamp)
                    put("modelId", res.modelId)
                })
                prefs.edit().putString("entries_v4", root.toString()).apply()
            }
        }
    }

    private fun loadFavoriteCandidates(
        context: Context,
        occupiedSlots: Map<String, Int>,
        currentSlotIndex: Int,
    ): MutableList<FavoriteCandidate> {
        val nowMs = System.currentTimeMillis()
        val favorites = FavoritesManager(context).getFavorites()
            .filter { it.url.contains("stripchat.com", ignoreCase = true) }
            .distinctBy { (extractUsername(it.url) ?: it.url).lowercase(Locale.US) }

        val cacheRoot = runCatching {
            val raw = context.getSharedPreferences("stripchat_live_status_cache", Context.MODE_PRIVATE)
                .getString("entries_v4", "{}") ?: "{}"
            JSONObject(raw)
        }.getOrNull() ?: JSONObject()

        return favorites.map { item ->
            val username = extractUsername(item.url) ?: item.url
            val label = item.title.ifBlank { username }
            val info = cacheRoot.optJSONObject(item.url)
            val status = info?.optString("status").orEmpty()
            val roomStatus = info?.optString("roomStatus").orEmpty().lowercase(Locale.US)
            val modelId = info?.optLong("modelId", 0L) ?: 0L
            val checkedAt = info?.optLong("checkedAt", 0L) ?: 0L
            val isStale = checkedAt <= 0L || (nowMs - checkedAt) > FAVORITE_STALE_MS
            val occupiedIdx = occupiedSlots[username.lowercase(Locale.US)]
            val savedThumb = item.thumbnailUrl.orEmpty()
            val (thumb, fallback) = if (!isStale && status == "LIVE") {
                val resolvedThumb = StripchatLiveThumbnailResolver.resolveLive(
                    modelId = modelId,
                    snapshotUrl = info?.optString("snapshotUrl").orEmpty(),
                    previewUrlThumbBig = info?.optString("previewUrlThumbBig").orEmpty(),
                    previewUrl = info?.optString("previewUrl").orEmpty(),
                    avatarUrl = info?.optString("avatarUrlThumb").orEmpty(),
                    savedThumbUrl = savedThumb,
                    nowMs = nowMs,
                    preferDynamicMinute = true,
                )
                resolvedThumb.primaryUrl to resolvedThumb.staticFallbackUrl.ifBlank { resolvedThumb.fallbackUrl }
            } else {
                val staticThumb = info?.optString("avatarUrlThumb").orEmpty().ifBlank {
                    info?.optString("previewUrlThumbBig").orEmpty().ifBlank {
                        info?.optString("previewUrl").orEmpty().ifBlank { savedThumb }
                    }
                }
                val staticFallback = info?.optString("previewUrlThumbBig").orEmpty().ifBlank { savedThumb }
                staticThumb to staticFallback
            }
            val langArray = info?.optJSONArray("languages")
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
            val rank = computeFavoriteSortRank(
                status = status,
                roomStatus = roomStatus,
                occupiedIdx = occupiedIdx,
                currentSlotIndex = currentSlotIndex,
                isStale = isStale,
            )
            FavoriteCandidate(
                target = PickerTarget(url = item.url, title = label, username = username),
                status = status,
                roomStatus = roomStatus,
                languages = langs,
                thumbnailUrl = thumb,
                fallbackUrl = fallback,
                occupiedIndex = occupiedIdx,
                sortRank = rank,
                modelId = modelId,
                checkedAt = checkedAt,
                isStale = isStale,
                savedThumbUrl = savedThumb,
            )
        }.sortedWith(
            compareBy<FavoriteCandidate> { it.sortRank }
                .thenBy { it.target.username.lowercase(Locale.US) }
        ).toMutableList()
    }

    private fun extractUsername(url: String): String? = try {
        URI(url).path.orEmpty().trim('/').substringBefore('/').takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    private fun formatViewers(count: Int): String =
        if (count >= 1000) String.format(Locale.US, "%.1fk", count / 1000.0) else count.toString()

    private fun formatLanguages(languages: List<String>): String {
        if (languages.isEmpty()) return ""
        return languages.take(2).joinToString("/") { lang ->
            when (lang.lowercase(Locale.US)) {
                "zh", "zh-cn", "zh-tw", "cmn" -> "中文"
                "ja", "jp" -> "日文"
                "ko", "kr" -> "韓文"
                "en" -> "英文"
                "es" -> "西語"
                "ru" -> "俄語"
                "fr" -> "法語"
                "de" -> "德語"
                else -> lang.uppercase(Locale.US)
            }
        }
    }
}
