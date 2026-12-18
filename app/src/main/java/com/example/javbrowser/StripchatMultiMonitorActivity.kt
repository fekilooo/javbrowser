package com.example.javbrowser

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ContentValues
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.MediaStore
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Stripchat 多工位極簡全螢幕分割監看與批量無損直錄頁面：
 * - 真全螢幕沉浸顯示，隱藏系統狀態列與導覽列，並取消常駐頂欄/大標題條，最大化 2～4 格可視面積
 * - 原生 WebViewClient.shouldInterceptRequest + JS 雙重過濾 Master .m3u8，強制鎖定 720p+ 畫質
 * - 還原每格即時觀眾人數（極簡角標）與透明無底色聊天訊息浮層（可全域一鍵開關）
 * - 整合與單畫面一致的黑幕 + 4 位 PIN 隱私模式（點擊工具列 ◼隱私 或長按右上膠囊秒進）
 */
class StripchatMultiMonitorActivity : LocalizedActivity() {

    companion object {
        const val EXTRA_URLS = "extra_urls"
        const val EXTRA_TITLES = "extra_titles"
        private const val TAG = "StripchatMultiMonitor"
        private const val DESKTOP_OR_MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        private const val TELEMETRY_INTERVAL_MS = 1200L
        private const val STAGGER_LOAD_MS = 450L
        private const val AUTO_HIDE_CONTROLS_MS = 3800L
    }

    private data class SlotTarget(
        val url: String,
        val title: String,
        val username: String,
    )

    private class MonitorSlot(
        var index: Int,
        var target: SlotTarget,
        val container: FrameLayout,
        val webView: WebView,
        val tvBadge: TextView,
        val btnBookmark: TextView,
        val slotActionBar: LinearLayout,
        val btnMute: TextView,
        val btnRecord: TextView,
        val btnZoom: TextView,
        val btnReload: TextView,
        val btnSwitch: TextView,
        val btnShot: TextView,
        val waitingOverlay: LinearLayout,
        val tvWaitTitle: TextView,
        val tvWaitElapsed: TextView,
        val btnWaitRemove: Button,
    ) {
        var isMuted: Boolean = true
        var isRecording: Boolean = false
        var pendingAutoRecord: Boolean = false
        var sessionId: Int = 0
        var recordStartedAtMs: Long = 0L
        var mseReady: Boolean = false
        var videoWidth: Int = 0
        var videoHeight: Int = 0
        var viewerCount: String = ""
        var roomState: String = "載入中"
        var lastAppendHasData: Boolean = false
        val stopTracker = StripchatStopConfirmationTracker()
        var modelId: Long = 0L
        var historyRecorded = false
        var historySampleTime: Double? = null
        var apiPublicLive: Boolean? = null
        var apiStopLabel: String = ""
        var apiLastCheckedAtMs: Long = 0L
        var apiCheckInFlight: Boolean = false
        var lowResStreak: Int = 0
        var lastAutoStopAtMs: Long = 0L
        var lastAutoReloadAtMs: Long = 0L
        var publicWithoutStreamSinceMs: Long = 0L
        var lastObservedSentMediaCount: Int = 0
        var lastMediaProgressAtMs: Long = 0L
        var waitingPublicReason: String = ""
        var waitingSinceMs: Long = 0L
        var waitingCardDismissed: Boolean = false
        var lastAppliedChatVisible: Boolean? = null
        var lastAppliedVideoFit: String = ""
        var videoPosX: Float = 50f
        var manualZoom = 0f // Zero follows the selected automatic fit mode.
        var videoPosY: Float = 50f
    }

    private val recordingStore by lazy { StripchatStreamRecordingStore.getInstance(applicationContext) }
    private val blockList by lazy { AdFilterRules(this).getCommonBlockList().toSet() }
    private val privacySettings by lazy { PrivacySettings(this) }
    private val favoritesManager by lazy { FavoritesManager(this) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val slots = mutableListOf<MonitorSlot>()
    private val statusApiExecutor = java.util.concurrent.Executors.newFixedThreadPool(2)

    private val hlsClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private lateinit var gridContainer: FrameLayout
    private lateinit var floatingTopBarContainer: LinearLayout
    private lateinit var topBarRow1Scroll: android.widget.HorizontalScrollView
    private lateinit var topBarRow1: LinearLayout
    private lateinit var topBarRow2Scroll: android.widget.HorizontalScrollView
    private lateinit var topBarRow2: LinearLayout
    private lateinit var btnBack: Button
    private lateinit var btnCornerMenu: TextView
    private lateinit var privacyBackdropView: View
    private lateinit var stageDividerTouchView: FrameLayout
    private lateinit var stageDividerLine: View
    private lateinit var stageDividerHandle: View
    private lateinit var tvStageRatioBadge: TextView
    private lateinit var tvHeaderStatus: TextView
    private lateinit var btnAddSlot: Button
    private lateinit var btnStageToggle: Button
    private lateinit var btnFitToggle: Button
    private lateinit var btnLayoutToggle: Button
    private lateinit var btnPageToggle: Button
    private lateinit var btnPresets: Button
    private lateinit var btnBatchRecord: Button
    private lateinit var btnLock: Button
    private lateinit var btnPrivacy: Button
    private lateinit var btnChatToggle: Button
    private lateinit var btnMuteAll: Button

    // 2 / 4 / 6 / 9 格均分與「1 大 + N 小」主從焦點佈局
    private var maxAllowedSlots: Int = 4
    private var qualityLockMode: String = PrivacySettings.MULTI_QUALITY_HIGHEST
    private var gridMode: Int = 4
    private var stageMode: Boolean = false
    private var videoFitMode = MultiMonitorLayoutCalculator.VideoFitMode.SMART_FILL
    private var lastAppliedStageAspectKey: String = ""
    private var customStageRatioLandscape: Float? = null
    private var customStageRatioPortrait: Float? = null
    private var isDraggingStageDivider: Boolean = false
    private var lastDividerTapAtMs: Long = 0L
    private var lastTopBarLandscape: Boolean? = null
    private var controlsLocked: Boolean = false
    private var currentPage: Int = 0
    private var focusedSlotIndex: Int = -1
    private var activeSlotMenuIndex: Int = -1
    private var controlsVisible: Boolean = false
    private var chatOverlayVisible: Boolean = true
    private var isFinishingExit: Boolean = false
    private var preFocusMutedSnapshot: Map<MonitorSlot, Boolean>? = null
    private var lastFreeBytes: Long = -1L
    private var lastFreeCheckAtMs: Long = 0L
    private var lowStorageWarned: Boolean = false
    private var dragSourceSlot: MonitorSlot? = null
    private var dragTargetSlot: MonitorSlot? = null
    private var panningSlot: MonitorSlot? = null
    private val slotPanPositionCache = HashMap<String, Pair<Float, Float>>()
    private var ratioBadgeResetSlot: MonitorSlot? = null
    private var lastTapSlot: MonitorSlot? = null
    private var lastTapAtMs: Long = 0L
    private var pendingSingleTapRunnable: Runnable? = null

    private val telemetryIntervalMs: Long
        get() = if (slots.size > 4) 1800L else TELEMETRY_INTERVAL_MS

    private var privacyDialog: Dialog? = null
    private var privacyHidePinRunnable: Runnable? = null

    private val autoHideControlsRunnable = Runnable {
        hideTransientControls()
    }

    private val hideRatioBadgeRunnable = Runnable {
        ratioBadgeResetSlot = null
        if (::tvStageRatioBadge.isInitialized) {
            tvStageRatioBadge.isClickable = false
            tvStageRatioBadge.visibility = View.GONE
        }
    }

    private val telemetryRunnable = object : Runnable {
        override fun run() {
            if (isDestroyed || isFinishing || isFinishingExit) return
            pollAllSlotTelemetry()
            mainHandler.postDelayed(this, telemetryIntervalMs)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (privacySettings.isScreenSecure) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        }
        applyImmersiveFullscreen()

        maxAllowedSlots = StripchatStreamRecordingStore.configuredMaxMultiSessions(this)
        qualityLockMode = privacySettings.stripchatMultiMonitorQualityMode
        val savedLandRatio = privacySettings.multiStageRatioLandscape
        customStageRatioLandscape = if (savedLandRatio > 0f) {
            MultiMonitorLayoutCalculator.clampStageRatio(savedLandRatio)
        } else {
            null
        }
        val savedPortRatio = privacySettings.multiStageRatioPortrait
        customStageRatioPortrait = if (savedPortRatio > 0f) {
            MultiMonitorLayoutCalculator.clampStageRatio(savedPortRatio)
        } else {
            null
        }

        val urls = intent.getStringArrayListExtra(EXTRA_URLS).orEmpty()
        val titles = intent.getStringArrayListExtra(EXTRA_TITLES).orEmpty()
        val targets = urls.mapIndexedNotNull { idx, rawUrl ->
            val url = rawUrl.trim()
            if (url.isBlank()) return@mapIndexedNotNull null
            val username = extractStripchatUsername(url) ?: "主播${idx + 1}"
            val label = titles.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: username
            SlotTarget(url = url, title = label, username = username)
        }.distinctBy { it.username.lowercase(Locale.US) }
            .take(maxAllowedSlots)

        if (targets.isEmpty()) {
            Toast.makeText(this, "沒有可監看的 Stripchat 主播", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        gridMode = when {
            targets.size <= 2 -> 2
            targets.size <= 4 -> 4
            targets.size <= 6 -> 6
            else -> 9
        }
        buildRootUi(targets)
        applyGridLayout()

        // 依格數適度錯開載入，避免多路 WebView 同時解析 JS 搶主執行緒
        val staggerMs = if (targets.size > 4) 550L else STAGGER_LOAD_MS
        slots.forEachIndexed { idx, slot ->
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed && !isFinishingExit) {
                    slot.webView.loadUrl(slot.target.url)
                }
            }, idx * staggerMs)
        }

        mainHandler.postDelayed(telemetryRunnable, telemetryIntervalMs)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveFullscreen()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersiveFullscreen()
        applyGridLayout()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (controlsVisible) {
            hideTransientControls()
            return
        }
        handleExitRequest()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { statusApiExecutor.shutdownNow() }
        privacyHidePinRunnable?.let(mainHandler::removeCallbacks)
        privacyHidePinRunnable = null
        privacyDialog?.takeIf { it.isShowing }?.dismiss()
        privacyDialog = null

        if (!isFinishingExit) {
            stopAllRecordings(asyncFinalize = true)
        }
        stopKeepAliveService()
        slots.forEach { slot ->
            runCatching {
                slot.webView.stopLoading()
                slot.webView.loadUrl("about:blank")
                (slot.webView.parent as? ViewGroup)?.removeView(slot.webView)
                slot.webView.destroy()
            }
        }
        slots.clear()
        super.onDestroy()
    }

    private fun applyImmersiveFullscreen() {
        applyWindowCutoutFullscreen(window)
    }

    private fun applyWindowCutoutFullscreen(targetWindow: android.view.Window) {
        WindowCompat.setDecorFitsSystemWindows(targetWindow, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = targetWindow.attributes
            if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                targetWindow.attributes = lp
            }
        }
        WindowInsetsControllerCompat(targetWindow, targetWindow.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun buildRootUi(targets: List<SlotTarget>) {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 100% 滿版單層 FrameLayout 分割容器（所有工位不 detach，支援 2 / 4 / 6 / 9 格零中斷切換）
        gridContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                    post { applyGridLayout() }
                }
            }
        }
        root.addView(gridContainer)

        // 主從模式左右拖曳分隔把手（寬 26dp 透明熱區，平時極細低干擾，拖曳時高亮度顯示比例）
        stageDividerLine = View(this).apply {
            setBackgroundColor(Color.parseColor("#55F48FB1"))
            layoutParams = FrameLayout.LayoutParams(
                dp(2),
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER_HORIZONTAL
            )
        }
        stageDividerHandle = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B8F48FB1"))
                cornerRadius = dp(3).toFloat()
                setStroke(dp(1), Color.parseColor("#80FFF5F8"))
            }
            layoutParams = FrameLayout.LayoutParams(
                dp(6),
                dp(44),
                Gravity.CENTER
            )
        }
        stageDividerTouchView = FrameLayout(this).apply {
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                dp(26),
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.TOP or Gravity.START
            )
            addView(stageDividerLine)
            addView(stageDividerHandle)
            setupStageDividerTouchListener(this)
        }
        root.addView(stageDividerTouchView)

        tvStageRatioBadge = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6241B22"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#80F48FB1"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(46)
            }
            setOnClickListener {
                val target = ratioBadgeResetSlot ?: return@setOnClickListener
                resetSlotVideoPosition(target)
            }
        }
        root.addView(tvStageRatioBadge)

        // 建立各工位格子並直接掛入 gridContainer
        targets.forEachIndexed { idx, target ->
            val slot = createMonitorSlot(idx, target)
            slots.add(slot)
            gridContainer.addView(slot.container)
        }

        // 頂部極簡浮動工具列（直立自動緊湊雙排免滑動、橫放維持單排；預設隱藏懸浮覆蓋不擠壓畫面）
        floatingTopBarContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E61A1419"))
            }
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        topBarRow1Scroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            setPadding(dp(4), 0, dp(42), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(36)
            )
        }
        topBarRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(3), dp(4), dp(3))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        topBarRow1Scroll.addView(topBarRow1)

        topBarRow2Scroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            setPadding(dp(4), 0, dp(4), 0)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(34)
            )
        }
        topBarRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(1), dp(2), dp(4))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        topBarRow2Scroll.addView(topBarRow2)

        floatingTopBarContainer.addView(topBarRow1Scroll)
        floatingTopBarContainer.addView(topBarRow2Scroll)

        btnBack = createHeaderButton("←", "#332631", strokeHex = "#5A4052") {
            handleExitRequest()
        }

        tvHeaderStatus = TextView(this).apply {
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(6), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        btnAddSlot = createHeaderButton("＋", "#D85A87", strokeHex = "#66F8BBD0") {
            mainHandler.removeCallbacks(autoHideControlsRunnable)
            showAddSlotDialog()
        }
        btnAddSlot.visibility = if (targets.size < maxAllowedSlots) View.VISIBLE else View.GONE

        btnStageToggle = createHeaderButton("👑主從", "#332631", strokeHex = "#5A4052") {
            if (slots.size < 2) {
                Toast.makeText(this, "至少 2 路畫面才可切換主從佈局", Toast.LENGTH_SHORT).show()
                return@createHeaderButton
            }
            if (focusedSlotIndex in slots.indices) {
                focusedSlotIndex = -1
                restorePreFocusAudio()
            }
            stageMode = !stageMode
            currentPage = 0
            applyGridLayout()
            scheduleAutoHideControls()
        }

        btnFitToggle = createHeaderButton("▣智慧", "#4E8A7D", strokeHex = "#669AD6C8") {
            videoFitMode = when (videoFitMode) {
                MultiMonitorLayoutCalculator.VideoFitMode.SMART_FILL ->
                    MultiMonitorLayoutCalculator.VideoFitMode.COVER_ALL
                MultiMonitorLayoutCalculator.VideoFitMode.COVER_ALL ->
                    MultiMonitorLayoutCalculator.VideoFitMode.CONTAIN_ALL
                MultiMonitorLayoutCalculator.VideoFitMode.CONTAIN_ALL ->
                    MultiMonitorLayoutCalculator.VideoFitMode.SMART_FILL
            }
            slots.forEach {
                it.manualZoom = 0f
                applySlotVideoFit(it, force = true)
            }
            updateHeaderControls()
            val label = when (videoFitMode) {
                MultiMonitorLayoutCalculator.VideoFitMode.SMART_FILL -> "智慧滿版（主完整、從零黑邊）"
                MultiMonitorLayoutCalculator.VideoFitMode.COVER_ALL -> "全部滿版（零黑邊填滿）"
                MultiMonitorLayoutCalculator.VideoFitMode.CONTAIN_ALL -> "全部完整（保留黑邊不裁切）"
            }
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
            scheduleAutoHideControls()
        }

        btnLayoutToggle = createHeaderButton("${gridMode}格", "#D85A87", strokeHex = "#66F8BBD0") {
            val modes = availableGridModes()
            if (modes.size <= 1 && !stageMode) {
                Toast.makeText(this, "目前僅 ${slots.size} 路畫面", Toast.LENGTH_SHORT).show()
                return@createHeaderButton
            }
            if (focusedSlotIndex in slots.indices) {
                focusedSlotIndex = -1
                restorePreFocusAudio()
            }
            if (stageMode) {
                stageMode = false
            } else {
                val curIdx = modes.indexOf(gridMode).let { if (it < 0) 0 else it }
                gridMode = modes[(curIdx + 1) % modes.size]
            }
            currentPage = 0
            applyGridLayout()
            scheduleAutoHideControls()
        }
        if (targets.size <= 2) {
            btnLayoutToggle.visibility = View.GONE
        }

        btnPageToggle = createHeaderButton("1/2", "#3A2B36", strokeHex = "#5A4052") {
            val totalPages = totalPageCount()
            if (totalPages <= 1) return@createHeaderButton
            if (focusedSlotIndex in slots.indices) {
                focusedSlotIndex = -1
                restorePreFocusAudio()
            }
            currentPage = (currentPage + 1) % totalPages
            applyGridLayout()
            scheduleAutoHideControls()
        }
        btnPageToggle.visibility = View.GONE

        btnPresets = createHeaderButton("📁組合", "#332631", strokeHex = "#5A4052") {
            mainHandler.removeCallbacks(autoHideControlsRunnable)
            showPresetManagerDialog()
        }

        btnBatchRecord = createHeaderButton("●全錄", "#D84A67", strokeHex = "#66FFC6D4") {
            toggleBatchRecording()
            scheduleAutoHideControls()
        }

        btnLock = createHeaderButton("🔒", "#332631", strokeHex = "#5A4052") {
            setControlsLocked(true)
        }

        btnPrivacy = createHeaderButton("◼隱私", "#2B1F28", strokeHex = "#5A4052", textHex = "#F8BBD0") {
            hideTransientControls()
            requestPrivacyMode()
        }

        btnChatToggle = createHeaderButton("💬", "#4E8A7D", strokeHex = "#669AD6C8") {
            chatOverlayVisible = !chatOverlayVisible
            slots.forEach { applySlotChatVisibility(it, force = true) }
            updateHeaderControls()
            scheduleAutoHideControls()
        }

        btnMuteAll = createHeaderButton("🔇", "#332631", strokeHex = "#5A4052") {
            muteAllSlots()
            Toast.makeText(this, "已切換為全靜音", Toast.LENGTH_SHORT).show()
            scheduleAutoHideControls()
        }

        applyTopBarOrientationLayout(isGridLandscape(), force = true)
        root.addView(floatingTopBarContainer)

        // 右上角極小半透明控制膠囊（平時僅占 24dp 高度，長按秒進黑幕隱私）
        btnCornerMenu = TextView(this).apply {
            text = "☰"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), 0, dp(8), 0)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#C4251C23"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#66F48FB1"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                dp(24),
                Gravity.TOP or Gravity.END
            ).apply {
                setMargins(0, dp(4), dp(4), 0)
            }
            setOnClickListener {
                if (controlsLocked) {
                    setControlsLocked(false)
                    showTransientControls(focusedSlotIndex)
                    Toast.makeText(this@StripchatMultiMonitorActivity, "已解鎖畫面操作", Toast.LENGTH_SHORT).show()
                } else if (controlsVisible) {
                    hideTransientControls()
                } else {
                    showTransientControls(focusedSlotIndex)
                }
            }
            setOnLongClickListener {
                hideTransientControls()
                requestPrivacyMode()
                true
            }
        }
        root.addView(btnCornerMenu)

        // 主視窗第一層純黑隱私遮罩（確保已延伸至螢幕挖孔/瀏海區，且不更動 WebView 避免背景錄影中斷）
        privacyBackdropView = View(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(privacyBackdropView)

        setContentView(root)
        updateHeaderControls()
    }

    private fun createHeaderButton(
        label: String,
        bgHex: String,
        strokeHex: String? = null,
        textHex: String = "#FFF5F8",
        onClick: () -> Unit,
    ): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.parseColor(textHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            isSingleLine = true
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            backgroundTintList = null
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(14).toFloat()
                if (!strokeHex.isNullOrBlank()) {
                    setStroke(dp(1), Color.parseColor(strokeHex))
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(28)
            ).apply {
                marginStart = dp(4)
            }
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createMonitorSlot(index: Int, target: SlotTarget): MonitorSlot {
        val container = FrameLayout(this).apply {
            setPadding(dp(1), dp(1), dp(1), dp(1))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        configureSlotWebView(webView)
        container.addView(webView)

        // 左上極簡單行角標（不遮擋畫面，顯示 主播名 · 畫質 · 👁 人數）
        val tvBadge = TextView(this).apply {
            text = "${target.username} · 載入中"
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#A61A1419"))
                cornerRadius = dp(10).toFloat()
                setStroke(1, Color.parseColor("#40F48FB1"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                setMargins(dp(3), dp(3), dp(32), 0)
            }
        }
        container.addView(tvBadge)

        val btnBookmark = createSlotIconButton("♡", first = true).apply {
            visibility = View.GONE
            contentDescription = "加入主播書籤"
            layoutParams = FrameLayout.LayoutParams(dp(30), dp(30), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(3)
                marginEnd = dp(3)
            }
        }

        // 底部中央浮動迷你按鈕膠囊（預設隱藏，輕點該格才浮出，3.8秒後自動消失）
        val slotActionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(3), dp(4), dp(3))
            visibility = View.GONE
            isClickable = true
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DC251C23"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#59F48FB1"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = dp(6)
            }
        }

        val btnMute = createSlotIconButton("🔇", first = true)
        val btnRecord = createSlotIconButton("●", first = false)
        val btnZoom = createSlotIconButton("⛶", first = false)
        val btnShot = createSlotIconButton("📷", first = false)
        val btnReload = createSlotIconButton("↻", first = false)
        val btnSwitch = createSlotIconButton("⇄", first = false)

        slotActionBar.addView(btnMute)
        slotActionBar.addView(btnRecord)
        slotActionBar.addView(btnZoom)
        slotActionBar.addView(btnShot)
        slotActionBar.addView(btnReload)
        slotActionBar.addView(btnSwitch)
        container.addView(slotActionBar)

        // 待機／離線格內極簡快捷卡片（進入私密或離線超過 12 秒時浮出，方便直接換台或移除此格）
        val waitingOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            isClickable = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DC251C23"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#66F48FB1"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        val waitHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val tvWaitTitle = TextView(this).apply {
            text = "等待公開中"
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnWaitDismiss = TextView(this).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#D7BFC9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(6), dp(2), dp(4), dp(2))
        }
        waitHeaderRow.addView(tvWaitTitle)
        waitHeaderRow.addView(btnWaitDismiss)

        val tvWaitElapsed = TextView(this).apply {
            text = "已等待 00:00"
            setTextColor(Color.parseColor("#F8BBD0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(2), 0, dp(8))
        }

        val waitActionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val btnWaitSwitch = Button(this).apply {
            text = "⇄ 換台"
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            backgroundTintList = null
            setPadding(dp(10), 0, dp(10), 0)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D85A87"))
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28))
        }
        val btnWaitRemove = Button(this).apply {
            text = "✕ 移除"
            setTextColor(Color.parseColor("#FFB4C2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            backgroundTintList = null
            setPadding(dp(10), 0, dp(10), 0)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#4D2330"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#E05A6D"))
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply {
                marginStart = dp(6)
            }
        }
        waitActionsRow.addView(btnWaitSwitch)
        waitActionsRow.addView(btnWaitRemove)
        waitingOverlay.addView(waitHeaderRow)
        waitingOverlay.addView(tvWaitElapsed)
        waitingOverlay.addView(waitActionsRow)
        container.addView(waitingOverlay)
        container.addView(btnBookmark)

        val cachedPan = slotPanPositionCache[target.username.lowercase(Locale.US)]
        val slot = MonitorSlot(
            index = index,
            target = target,
            container = container,
            webView = webView,
            tvBadge = tvBadge,
            btnBookmark = btnBookmark,
            slotActionBar = slotActionBar,
            btnMute = btnMute,
            btnRecord = btnRecord,
            btnZoom = btnZoom,
            btnReload = btnReload,
            btnSwitch = btnSwitch,
            btnShot = btnShot,
            waitingOverlay = waitingOverlay,
            tvWaitTitle = tvWaitTitle,
            tvWaitElapsed = tvWaitElapsed,
            btnWaitRemove = btnWaitRemove,
        ).apply {
            videoPosX = cachedPan?.first ?: 50f
            videoPosY = cachedPan?.second ?: 50f
        }

        btnBookmark.setOnClickListener {
            bookmarkSlot(slot)
            scheduleAutoHideControls()
        }
        btnMute.setOnClickListener {
            toggleSlotMute(slot)
            scheduleAutoHideControls()
        }
        btnRecord.setOnClickListener {
            toggleSlotRecord(slot)
            scheduleAutoHideControls()
        }
        btnZoom.setOnClickListener {
            toggleSlotZoom(slot)
            scheduleAutoHideControls()
        }
        btnShot.setOnClickListener {
            hideTransientControls()
            captureSlotScreenshot(slot)
        }
        btnReload.setOnClickListener {
            reloadSlot(slot)
            scheduleAutoHideControls()
        }
        btnSwitch.setOnClickListener {
            mainHandler.removeCallbacks(autoHideControlsRunnable)
            showSwitchChannelDialog(slot)
        }
        btnWaitDismiss.setOnClickListener {
            slot.waitingCardDismissed = true
            waitingOverlay.visibility = View.GONE
        }
        btnWaitSwitch.setOnClickListener {
            mainHandler.removeCallbacks(autoHideControlsRunnable)
            showSwitchChannelDialog(slot)
        }
        btnWaitRemove.setOnClickListener {
            removeSlot(slot)
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        // 長按左上角標拖曳至其他格放手即交換順序（不中斷直播與錄影）
        var badgeDownRawX = 0f
        var badgeDownRawY = 0f
        var badgeDragging = false
        var badgeLongPressRunnable: Runnable? = null
        tvBadge.setOnTouchListener { badgeView, event ->
            if (controlsLocked || slots.size < 2 || focusedSlotIndex in slots.indices) {
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    badgeDownRawX = event.rawX
                    badgeDownRawY = event.rawY
                    badgeDragging = false
                    badgeLongPressRunnable?.let(mainHandler::removeCallbacks)
                    badgeLongPressRunnable = Runnable {
                        badgeDragging = true
                        dragSourceSlot = slot
                        dragTargetSlot = null
                        badgeView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        badgeView.scaleX = 1.12f
                        badgeView.scaleY = 1.12f
                        Toast.makeText(
                            this@StripchatMultiMonitorActivity,
                            "拖曳「${slot.target.username}」到目標格子放手即換位",
                            Toast.LENGTH_SHORT
                        ).show()
                    }.also { mainHandler.postDelayed(it, 420L) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!badgeDragging) {
                        if (abs(event.rawX - badgeDownRawX) > touchSlop ||
                            abs(event.rawY - badgeDownRawY) > touchSlop
                        ) {
                            badgeLongPressRunnable?.let(mainHandler::removeCallbacks)
                            badgeLongPressRunnable = null
                        }
                        return@setOnTouchListener false
                    }
                    val targetSlot = findSlotAtScreenPoint(event.rawX, event.rawY)
                    val nextTarget = if (targetSlot != null && targetSlot !== slot) targetSlot else null
                    if (dragTargetSlot !== nextTarget) {
                        val prevTarget = dragTargetSlot
                        dragTargetSlot = nextTarget
                        prevTarget?.let(::refreshSlotChrome)
                        nextTarget?.let(::refreshSlotChrome)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    badgeLongPressRunnable?.let(mainHandler::removeCallbacks)
                    badgeLongPressRunnable = null
                    badgeView.scaleX = 1f
                    badgeView.scaleY = 1f
                    val wasDragging = badgeDragging
                    val dropTarget = dragTargetSlot
                    badgeDragging = false
                    dragSourceSlot = null
                    dragTargetSlot = null
                    if (wasDragging && event.actionMasked == MotionEvent.ACTION_UP && dropTarget != null && dropTarget !== slot) {
                        swapMonitorSlots(slot, dropTarget)
                    } else {
                        slots.forEach(::refreshSlotChrome)
                    }
                    true
                }
                else -> false
            }
        }

        // 輕點喚出/收合浮動條、雙擊放大/推主舞台、長按 360ms 拖曳調整 cover 框內顯示位置
        var downX = 0f
        var downY = 0f
        var downRawX = 0f
        var downRawY = 0f
        var downTime = 0L
        var isPanning = false
        var panStartX = 50f
        var panStartY = 50f
        var lastPanJsAtMs = 0L
        var snappedX = false
        var snappedY = false
        var longPressPanRunnable: Runnable? = null
        var pinching = false
        var initialSpan = 0f
        var initialZoom = 1f
        fun span(e: MotionEvent) = kotlin.math.hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0))
        fun currentZoom(): Float {
            if (slot.manualZoom > 0f) return slot.manualZoom
            if (slot.lastAppliedVideoFit != "cover" || slot.videoWidth <= 0 || slot.videoHeight <= 0 ||
                webView.width <= 0 || webView.height <= 0) return 1f
            val sx = webView.width.toFloat() / slot.videoWidth
            val sy = webView.height.toFloat() / slot.videoHeight
            return maxOf(sx, sy) / minOf(sx, sy)
        }

        webView.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && event.pointerCount == 2) {
                longPressPanRunnable?.let(mainHandler::removeCallbacks)
                pendingSingleTapRunnable?.let(mainHandler::removeCallbacks)
                lastTapSlot = null
                isPanning = false
                panningSlot = null
                pinching = true
                initialSpan = span(event).coerceAtLeast(1f)
                initialZoom = currentZoom()
                webView.parent?.requestDisallowInterceptTouchEvent(true)
                val cancel = MotionEvent.obtain(event)
                cancel.action = MotionEvent.ACTION_CANCEL
                webView.onTouchEvent(cancel)
                cancel.recycle()
                refreshSlotChrome(slot)
            }
            if (pinching) {
                if (event.actionMasked == MotionEvent.ACTION_MOVE && event.pointerCount == 2 &&
                    !controlsLocked && dragSourceSlot == null && !isDraggingStageDivider) {
                    slot.manualZoom = (initialZoom * span(event) / initialSpan).coerceIn(1f, maxOf(6f, initialZoom))
                    applySlotVideoPosition(slot)
                    mainHandler.removeCallbacks(hideRatioBadgeRunnable)
                    ratioBadgeResetSlot = slot
                    tvStageRatioBadge.isClickable = true
                    tvStageRatioBadge.text = "縮放 ${(slot.manualZoom * 100).toInt()}% · 點此還原 ↺"
                    tvStageRatioBadge.visibility = View.VISIBLE
                }
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    pinching = false
                    webView.parent?.requestDisallowInterceptTouchEvent(false)
                    mainHandler.postDelayed(hideRatioBadgeRunnable, 2600L)
                }
                return@setOnTouchListener true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downTime = System.currentTimeMillis()
                    isPanning = false
                    longPressPanRunnable?.let(mainHandler::removeCallbacks)
                    longPressPanRunnable = Runnable {
                        if (controlsLocked || dragSourceSlot != null || isDraggingStageDivider) {
                            return@Runnable
                        }
                        val isLand = isGridLandscape()
                        val effectiveFit = MultiMonitorLayoutCalculator.resolveObjectFitForSlot(
                            fitMode = videoFitMode,
                            stageMode = stageMode,
                            focusedSlotIndex = focusedSlotIndex,
                            slotIndex = slotLogicalIndexForStage(slot),
                            totalSlots = slots.size,
                            isLandscape = isLand,
                        )
                        if (slot.manualZoom == 1f || (slot.manualZoom == 0f && effectiveFit != "cover")) {
                            ratioBadgeResetSlot = null
                            tvStageRatioBadge.isClickable = false
                            mainHandler.removeCallbacks(hideRatioBadgeRunnable)
                            tvStageRatioBadge.text = "此格為完整比例（無裁切），無需移動"
                            tvStageRatioBadge.visibility = View.VISIBLE
                            mainHandler.postDelayed(hideRatioBadgeRunnable, 1400L)
                            return@Runnable
                        }
                        isPanning = true
                        panningSlot = slot
                        panStartX = slot.videoPosX
                        panStartY = slot.videoPosY
                        snappedX = panStartX == 50f
                        snappedY = panStartY == 50f
                        lastPanJsAtMs = 0L
                        pendingSingleTapRunnable?.let(mainHandler::removeCallbacks)
                        pendingSingleTapRunnable = null
                        webView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        webView.parent?.requestDisallowInterceptTouchEvent(true)
                        hideTransientControls()
                        refreshSlotChrome(slot)
                        ratioBadgeResetSlot = null
                        tvStageRatioBadge.isClickable = false
                        mainHandler.removeCallbacks(hideRatioBadgeRunnable)
                        tvStageRatioBadge.text = "✋ 拖曳移動「${slot.target.username}」畫面（${slot.videoPosX.toInt()}% · ${slot.videoPosY.toInt()}%）"
                        tvStageRatioBadge.visibility = View.VISIBLE
                    }.also { mainHandler.postDelayed(it, 360L) }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isPanning) {
                        if (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop) {
                            longPressPanRunnable?.let(mainHandler::removeCallbacks)
                            longPressPanRunnable = null
                        }
                        return@setOnTouchListener false
                    }
                    val rawPos = MultiMonitorLayoutCalculator.computeCoverPanPosition(
                        startXPct = panStartX,
                        startYPct = panStartY,
                        dxPx = event.rawX - downRawX,
                        dyPx = event.rawY - downRawY,
                        slotW = slot.container.width,
                        slotH = slot.container.height,
                        videoW = slot.videoWidth,
                        videoH = slot.videoHeight,
                        manualZoom = slot.manualZoom,
                    )
                    val nextX = MultiMonitorLayoutCalculator.snapPanToCenterIfNear(rawPos.xPct, 2.5f)
                    val nextY = MultiMonitorLayoutCalculator.snapPanToCenterIfNear(rawPos.yPct, 2.5f)
                    if ((nextX == 50f && !snappedX) || (nextY == 50f && !snappedY)) {
                        webView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    snappedX = (nextX == 50f)
                    snappedY = (nextY == 50f)
                    slot.videoPosX = nextX
                    slot.videoPosY = nextY
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastPanJsAtMs >= 16L) {
                        lastPanJsAtMs = nowMs
                        applySlotVideoPosition(slot)
                    }
                    tvStageRatioBadge.text = "✋ ${slot.target.username} · 左右 ${nextX.toInt()}% / 上下 ${nextY.toInt()}%"
                    return@setOnTouchListener true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    longPressPanRunnable?.let(mainHandler::removeCallbacks)
                    longPressPanRunnable = null
                    if (isPanning) {
                        isPanning = false
                        panningSlot = null
                        applySlotVideoPosition(slot)
                        slotPanPositionCache[slot.target.username.lowercase(Locale.US)] = slot.videoPosX to slot.videoPosY
                        refreshSlotChrome(slot)
                        mainHandler.removeCallbacks(hideRatioBadgeRunnable)
                        if (abs(slot.videoPosX - 50f) > 1f || abs(slot.videoPosY - 50f) > 1f) {
                            ratioBadgeResetSlot = slot
                            tvStageRatioBadge.isClickable = true
                            tvStageRatioBadge.text = "已定位「${slot.target.username}」(${slot.videoPosX.toInt()}%/${slot.videoPosY.toInt()}%) · 點此置中 ↺"
                            tvStageRatioBadge.visibility = View.VISIBLE
                            mainHandler.postDelayed(hideRatioBadgeRunnable, 2600L)
                        } else {
                            ratioBadgeResetSlot = null
                            tvStageRatioBadge.isClickable = false
                            tvStageRatioBadge.text = "「${slot.target.username}」已置中 (50% / 50%)"
                            tvStageRatioBadge.visibility = View.VISIBLE
                            mainHandler.postDelayed(hideRatioBadgeRunnable, 1000L)
                        }
                        return@setOnTouchListener true
                    }
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        val elapsed = System.currentTimeMillis() - downTime
                        val dx = abs(event.x - downX)
                        val dy = abs(event.y - downY)
                        if (elapsed < 260L && dx <= touchSlop && dy <= touchSlop) {
                            if (controlsLocked) {
                                Toast.makeText(
                                    this@StripchatMultiMonitorActivity,
                                    "已鎖定操作 · 點右上 🔒 解鎖",
                                    Toast.LENGTH_SHORT
                                ).show()
                                return@setOnTouchListener false
                            }
                            val tapNow = System.currentTimeMillis()
                            if (lastTapSlot === slot && (tapNow - lastTapAtMs) <= 280L) {
                                pendingSingleTapRunnable?.let(mainHandler::removeCallbacks)
                                pendingSingleTapRunnable = null
                                lastTapSlot = null
                                lastTapAtMs = 0L
                                handleSlotDoubleTap(slot)
                            } else {
                                lastTapSlot = slot
                                lastTapAtMs = tapNow
                                pendingSingleTapRunnable?.let(mainHandler::removeCallbacks)
                                pendingSingleTapRunnable = Runnable {
                                    pendingSingleTapRunnable = null
                                    if (controlsVisible && activeSlotMenuIndex == slot.index) {
                                        hideTransientControls()
                                    } else {
                                        showTransientControls(slot.index)
                                    }
                                }.also { mainHandler.postDelayed(it, 285L) }
                            }
                        }
                    }
                }
            }
            false
        }

        refreshSlotChrome(slot)
        return slot
    }

    private fun createSlotIconButton(symbol: String, first: Boolean): TextView {
        return TextView(this).apply {
            text = symbol
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#4A4A3544"))
                cornerRadius = dp(13).toFloat()
            }
            val lp = LinearLayout.LayoutParams(dp(28), dp(26)).apply {
                if (!first) marginStart = dp(4)
            }
            layoutParams = lp
        }
    }

    private fun showTransientControls(slotIndex: Int) {
        if (controlsLocked) return
        controlsVisible = true
        activeSlotMenuIndex = slotIndex
        floatingTopBarContainer.visibility = View.VISIBLE
        slots.forEach { slot ->
            val selected = slot.index == slotIndex
            slot.slotActionBar.visibility = if (selected) View.VISIBLE else View.GONE
            slot.btnBookmark.visibility = if (selected && stripchatBookmarkKey(slot.target.url) != null) {
                updateSlotBookmarkButton(slot, isSlotBookmarked(slot))
                View.VISIBLE
            } else {
                View.GONE
            }
        }
        scheduleAutoHideControls()
    }

    private fun hideTransientControls() {
        mainHandler.removeCallbacks(autoHideControlsRunnable)
        controlsVisible = false
        activeSlotMenuIndex = -1
        floatingTopBarContainer.visibility = View.GONE
        slots.forEach { slot ->
            slot.slotActionBar.visibility = View.GONE
            slot.btnBookmark.visibility = View.GONE
        }
    }

    private fun stripchatBookmarkKey(url: String): String? {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.US) ?: return null
        if (host != "stripchat.com" && !host.endsWith(".stripchat.com")) return null
        return uri.path.orEmpty().trim('/').takeIf { it.isNotEmpty() && '/' !in it }?.lowercase(Locale.US)
    }

    private fun isSlotBookmarked(slot: MonitorSlot): Boolean {
        val key = stripchatBookmarkKey(slot.target.url) ?: return false
        return favoritesManager.getFavorites().any { stripchatBookmarkKey(it.url) == key }
    }

    private fun updateSlotBookmarkButton(slot: MonitorSlot, bookmarked: Boolean) {
        slot.btnBookmark.text = if (bookmarked) "♥" else "♡"
        slot.btnBookmark.contentDescription = if (bookmarked) "主播已加入書籤" else "加入主播書籤"
    }

    private fun bookmarkSlot(slot: MonitorSlot) {
        if (stripchatBookmarkKey(slot.target.url) == null) return
        val alreadySaved = isSlotBookmarked(slot)
        val added = !alreadySaved && favoritesManager.addFavorite(
            title = slot.target.title.ifBlank { slot.target.username },
            url = slot.target.url,
        )
        updateSlotBookmarkButton(slot, added || alreadySaved)
        val message = when {
            added -> "已將 ${slot.target.username} 加入書籤"
            alreadySaved -> "${slot.target.username} 已在書籤中"
            else -> "無法加入主播書籤"
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun recordSlotPlaybackIfStarted(slot: MonitorSlot, status: JSONObject, nonPublic: Boolean) {
        if (slot.historyRecorded) return
        val target = slot.target
        val roomKey = stripchatBookmarkKey(target.url) ?: return
        val time = status.optDouble("playbackTime", Double.NaN)
        val playing = !nonPublic && !status.optBoolean("paused", true) &&
            status.optInt("readyState", 0) >= 2 && slot.videoWidth > 0 && slot.videoHeight > 0 &&
            time.isFinite() && stripchatBookmarkKey(status.optString("pageUrl")) == roomKey
        val previousTime = slot.historySampleTime
        slot.historySampleTime = time.takeIf { playing }
        if (!playing || previousTime == null || time <= previousTime + 0.1) return

        PlaybackHistoryRepository.record(this, target.url.substringBefore('?').substringBefore('#'),
            target.title.ifBlank { target.username })
        slot.historyRecorded = true
    }

    /**
     * 頂部浮動選單依螢幕方向自適應：
     * - 橫放：維持單排極薄（38dp）橫向列。
     * - 直放：自動分為緊湊雙排（上排狀態與錄影/隱私/靜音，下排佈局與工具），無需橫滑即可一眼全覽。
     */
    private fun applyTopBarOrientationLayout(isLandscape: Boolean, force: Boolean = false) {
        if (!::floatingTopBarContainer.isInitialized) return
        if (!force && lastTopBarLandscape == isLandscape) return
        lastTopBarLandscape = isLandscape

        topBarRow1.removeAllViews()
        topBarRow2.removeAllViews()

        val allButtons = listOf(
            btnBack, btnAddSlot, btnStageToggle, btnFitToggle, btnLayoutToggle,
            btnPageToggle, btnPresets, btnBatchRecord, btnLock, btnPrivacy,
            btnChatToggle, btnMuteAll
        )
        val btnHeight = dp(if (isLandscape) 28 else 26)
        val hPad = dp(if (isLandscape) 8 else 7)
        val fontSp = if (isLandscape) 11f else 10.5f
        val gap = dp(4)

        allButtons.forEach { btn ->
            btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSp)
            btn.setPadding(hPad, dp(1), hPad, dp(1))
        }

        if (isLandscape) {
            (topBarRow1Scroll.layoutParams as? LinearLayout.LayoutParams)?.height = dp(38)
            topBarRow2Scroll.visibility = View.GONE
            tvHeaderStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            tvHeaderStatus.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            val singleRowItems = listOf<View>(
                btnBack, tvHeaderStatus, btnAddSlot, btnStageToggle, btnFitToggle,
                btnLayoutToggle, btnPageToggle, btnPresets, btnBatchRecord,
                btnLock, btnPrivacy, btnChatToggle, btnMuteAll
            )
            singleRowItems.forEachIndexed { idx, v ->
                if (v is Button) {
                    v.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        btnHeight
                    ).apply {
                        marginStart = if (idx == 0) 0 else gap
                    }
                }
                topBarRow1.addView(v)
            }
        } else {
            (topBarRow1Scroll.layoutParams as? LinearLayout.LayoutParams)?.height = dp(34)
            topBarRow2Scroll.visibility = View.VISIBLE
            tvHeaderStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            tvHeaderStatus.layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            )

            // 第一排：返回 + 彈性狀態列 + 高頻操作（全錄 / 隱私 / 全靜音）
            val row1Items = listOf<View>(btnBack, tvHeaderStatus, btnBatchRecord, btnPrivacy, btnMuteAll)
            row1Items.forEachIndexed { idx, v ->
                if (v is Button) {
                    v.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        btnHeight
                    ).apply {
                        marginStart = if (idx == 0) 0 else gap
                    }
                }
                topBarRow1.addView(v)
            }

            // 第二排：佈局與常用工具（＋ / 👑主從 / ▣智慧 / 格數 / 換頁 / 📁組合 / 💬 / 🔒）
            val row2Items = listOf<View>(
                btnAddSlot, btnStageToggle, btnFitToggle, btnLayoutToggle,
                btnPageToggle, btnPresets, btnChatToggle, btnLock
            )
            row2Items.forEachIndexed { idx, v ->
                v.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    btnHeight
                ).apply {
                    marginStart = if (idx == 0) 0 else gap
                }
                topBarRow2.addView(v)
            }
        }
    }

    private fun scheduleAutoHideControls() {
        mainHandler.removeCallbacks(autoHideControlsRunnable)
        mainHandler.postDelayed(autoHideControlsRunnable, AUTO_HIDE_CONTROLS_MS)
    }

    private fun configureSlotWebView(webView: WebView) {
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.setSupportMultipleWindows(false)
        settings.userAgentString = DESKTOP_OR_MOBILE_UA
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(
                webView,
                buildDocumentStartScript(qualityLockMode),
                setOf("https://*.stripchat.com", "https://stripchat.com")
            )
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)
        ) {
            WebViewCompat.addWebMessageListener(
                webView,
                "JavStripchatMseBridge",
                setOf("https://*.stripchat.com", "https://stripchat.com"),
            ) { _, message, _, _, _ ->
                if (message.type == androidx.webkit.WebMessageCompat.TYPE_ARRAY_BUFFER) {
                    val data = message.arrayBuffer
                    if (data.isNotEmpty()) {
                        recordingStore.enqueueBinaryPacket(data)
                    }
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {}
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                val host = request.url?.host?.lowercase(Locale.US) ?: return null
                if (blockList.any { host == it || host.endsWith(".$it") }) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                if (qualityLockMode != PrivacySettings.MULTI_QUALITY_AUTO &&
                    request.method.equals("GET", ignoreCase = true) &&
                    looksLikeM3u8PlaylistUrl(url)
                ) {
                    interceptAndFilterM3u8(url, request.requestHeaders)?.let { return it }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val slot = slots.firstOrNull { it.webView === view } ?: return
                applySlotControlScript(slot)
                applySlotChatVisibility(slot, force = true)
                applySlotVideoFit(slot, force = true)
            }
        }
    }

    private fun looksLikeM3u8PlaylistUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        if (!lower.contains(".m3u8")) return false
        return !lower.contains(".mp4") &&
            !lower.contains(".m4s") &&
            !lower.contains(".ts") &&
            !lower.contains(".key")
    }

    /**
     * 在原生層攔截所有（包含 Web Worker / Fetch / 跨網域 CDN）Master .m3u8 請求，
     * 過濾低於 720p 的變體，確保四格分割或小視窗下仍維持 720p 以上畫質。
     */
    private fun interceptAndFilterM3u8(
        url: String,
        requestHeaders: Map<String, String>?,
    ): WebResourceResponse? {
        return try {
            val reqBuilder = Request.Builder().url(url)
            var hasCookie = false
            var originHeader: String? = null

            requestHeaders?.forEach { (key, value) ->
                if (key.equals("Accept-Encoding", ignoreCase = true) ||
                    key.equals("Content-Length", ignoreCase = true) ||
                    key.equals("Host", ignoreCase = true)
                ) {
                    return@forEach
                }
                if (key.equals("Cookie", ignoreCase = true)) hasCookie = true
                if (key.equals("Origin", ignoreCase = true)) originHeader = value
                reqBuilder.header(key, value)
            }
            if (!hasCookie) {
                val cookie = CookieManager.getInstance().getCookie(url)
                if (!cookie.isNullOrBlank()) {
                    reqBuilder.header("Cookie", cookie)
                }
            }
            if (requestHeaders?.keys?.any { it.equals("User-Agent", ignoreCase = true) } != true) {
                reqBuilder.header("User-Agent", DESKTOP_OR_MOBILE_UA)
            }

            hlsClient.newCall(reqBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) return null
                val bodyText = response.body?.string() ?: return null
                val outputText = if (bodyText.contains("#EXT-X-STREAM-INF")) {
                    StripchatM3u8QualityFilter.filterMasterPlaylist(bodyText, qualityLockMode).also { filtered ->
                        if (filtered != bodyText) {
                            Log.i(
                                "MultiMonitorQuality",
                                "Locked master m3u8 mode=$qualityLockMode url=$url"
                            )
                        }
                    }
                } else {
                    bodyText
                }
                val outBytes = outputText.toByteArray(Charsets.UTF_8)

                val outHeaders = LinkedHashMap<String, String>()
                response.headers.forEach { (name, value) ->
                    if (name.equals("Cache-Control", ignoreCase = true) ||
                        name.equals("Vary", ignoreCase = true) ||
                        name.equals("Access-Control-Expose-Headers", ignoreCase = true) ||
                        name.equals("Access-Control-Allow-Origin", ignoreCase = true) ||
                        name.equals("Access-Control-Allow-Credentials", ignoreCase = true)
                    ) {
                        outHeaders[name] = value
                    }
                }
                if (outHeaders.keys.none { it.equals("Access-Control-Allow-Origin", ignoreCase = true) }) {
                    val allowOrigin = originHeader?.takeIf { it.isNotBlank() } ?: "*"
                    outHeaders["Access-Control-Allow-Origin"] = allowOrigin
                    if (allowOrigin != "*") {
                        outHeaders["Access-Control-Allow-Credentials"] = "true"
                    }
                }
                WebResourceResponse(
                    "application/vnd.apple.mpegurl",
                    "utf-8",
                    response.code,
                    response.message.ifBlank { "OK" },
                    outHeaders,
                    ByteArrayInputStream(outBytes)
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Native m3u8 filter fallback to WebView url=$url", e)
            null
        }
    }

    private fun availableGridModes(): List<Int> = buildList {
        add(2)
        if (slots.size > 2) add(4)
        if (slots.size > 4) add(6)
        if (slots.size > 6) add(9)
    }

    private fun effectivePageSize(): Int =
        if (stageMode && slots.isNotEmpty()) slots.size else gridMode

    private fun totalPageCount(): Int {
        val pageSize = effectivePageSize().coerceAtLeast(1)
        return ((slots.size + pageSize - 1) / pageSize).coerceAtLeast(1)
    }

    private fun isGridLandscape(): Boolean {
        if (::gridContainer.isInitialized && gridContainer.width > 0 && gridContainer.height > 0) {
            return gridContainer.width > gridContainer.height
        }
        return resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    private fun applyGridLayout() {
        val isLandscape = isGridLandscape()
        applyTopBarOrientationLayout(isLandscape)
        val totalW = gridContainer.width
        val totalH = gridContainer.height
        val totalPages = totalPageCount()
        if (currentPage >= totalPages) currentPage = totalPages - 1
        if (currentPage < 0) currentPage = 0

        if (focusedSlotIndex in slots.indices) {
            val focused = slots[focusedSlotIndex]
            slots.forEach { slot ->
                if (slot === focused) {
                    slot.container.visibility = View.VISIBLE
                    if (totalW > 0 && totalH > 0) {
                        slot.container.layoutParams = FrameLayout.LayoutParams(totalW, totalH).apply {
                            leftMargin = 0
                            topMargin = 0
                        }
                    }
                } else {
                    slot.container.visibility = View.GONE
                }
                applySlotChromeDensity(slot, dense = false)
            }
            updateHeaderControls()
            updateStageDividerLayout(visible = false, isLandscape = isLandscape, splitPx = 0)
            slots.forEach {
                applySlotChatVisibility(it, force = true)
                applySlotVideoFit(it, force = true)
                refreshSlotChrome(it)
            }
            return
        }

        val useStage = stageMode && slots.size >= 2
        val pageSize = effectivePageSize()
        val startIdx = currentPage * pageSize
        val endIdx = minOf(slots.size, startIdx + pageSize)
        val visibleCount = (endIdx - startIdx).coerceAtLeast(0)

        val rects = if (useStage) {
            val mainSlot = slots.getOrNull(startIdx)
            val mw = mainSlot?.videoWidth ?: 0
            val mh = mainSlot?.videoHeight ?: 0
            lastAppliedStageAspectKey = "${mw}x${mh}"
            MultiMonitorLayoutCalculator.computeStageLayout(
                totalW = totalW,
                totalH = totalH,
                isLandscape = isLandscape,
                visibleCount = visibleCount,
                mainVideoWidth = mw,
                mainVideoHeight = mh,
                customStageRatio = currentCustomStageRatio(isLandscape),
            )
        } else {
            val (cols, rows) = when {
                slots.size <= 1 -> 1 to 1
                gridMode == 2 -> if (isLandscape) 2 to 1 else 1 to 2
                gridMode == 4 -> 2 to 2
                gridMode == 6 -> if (isLandscape) 3 to 2 else 2 to 3
                else -> 3 to 3
            }
            MultiMonitorLayoutCalculator.computeGridLayout(totalW, totalH, cols, rows, visibleCount)
        }

        slots.forEach { slot ->
            if (slot.index in startIdx until endIdx) {
                val localIdx = slot.index - startIdx
                slot.container.visibility = View.VISIBLE
                if (totalW > 0 && totalH > 0 && localIdx in rects.indices) {
                    val r = rects[localIdx]
                    slot.container.layoutParams = FrameLayout.LayoutParams(
                        r.width.coerceAtLeast(1),
                        r.height.coerceAtLeast(1)
                    ).apply {
                        leftMargin = r.left
                        topMargin = r.top
                    }
                }
                val isDense = if (useStage) localIdx > 0 else gridMode >= 6
                applySlotChromeDensity(slot, dense = isDense)
            } else {
                slot.container.visibility = View.GONE
                applySlotChromeDensity(slot, dense = gridMode >= 6)
            }
        }

        val stageSplitPx = if (useStage && rects.isNotEmpty()) {
            if (isLandscape) rects[0].width else rects[0].height
        } else {
            0
        }
        updateStageDividerLayout(
            visible = useStage && !controlsLocked && totalW > 0 && totalH > 0 && stageSplitPx > 0,
            isLandscape = isLandscape,
            splitPx = stageSplitPx
        )
        updateHeaderControls()
        slots.forEach {
            applySlotChatVisibility(it, force = true)
            applySlotVideoFit(it, force = true)
            refreshSlotChrome(it)
        }
    }

    private fun applySlotChromeDensity(slot: MonitorSlot, dense: Boolean) {
        slot.tvBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (dense) 8.5f else 10f)
        val btnW = dp(if (dense) 22 else 28)
        val btnH = dp(if (dense) 22 else 26)
        val gap = dp(if (dense) 2 else 4)
        val fontSp = if (dense) 10.5f else 13f
        val buttons = listOf(slot.btnMute, slot.btnRecord, slot.btnZoom, slot.btnShot, slot.btnReload, slot.btnSwitch)
        buttons.forEachIndexed { idx, btn ->
            btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSp)
            val lp = (btn.layoutParams as? LinearLayout.LayoutParams)
                ?: LinearLayout.LayoutParams(btnW, btnH)
            lp.width = btnW
            lp.height = btnH
            lp.marginStart = if (idx == 0) 0 else gap
            btn.layoutParams = lp
        }
    }

    private fun soloSlotAudio(targetSlot: MonitorSlot, preserveSnapshot: Boolean) {
        // 若目前全體皆為靜音，不主動取消任何一格靜音；僅在原本就有聲音時跟隨切換焦點
        if (slots.all { it.isMuted }) return
        if (preserveSnapshot && preFocusMutedSnapshot == null) {
            preFocusMutedSnapshot = slots.associateWith { it.isMuted }
        }
        slots.forEach { slot ->
            val wantMute = slot !== targetSlot
            if (slot.isMuted != wantMute) {
                slot.isMuted = wantMute
                applySlotControlScript(slot)
                refreshSlotChrome(slot)
            }
        }
    }

    private fun restorePreFocusAudio() {
        val snap = preFocusMutedSnapshot ?: return
        preFocusMutedSnapshot = null
        slots.forEach { slot ->
            val savedMuted = snap[slot] ?: true
            if (slot.isMuted != savedMuted) {
                slot.isMuted = savedMuted
                applySlotControlScript(slot)
                refreshSlotChrome(slot)
            }
        }
    }

    private fun promoteSlotToStage(slot: MonitorSlot) {
        if (slot.index <= 0 || slot.index >= slots.size) return
        val first = slots[0]
        slots[0] = slot
        slots[slot.index] = first
        slots.forEachIndexed { idx, s -> s.index = idx }
        currentPage = 0
        soloSlotAudio(slot, preserveSnapshot = false)
        applyGridLayout()
    }

    private fun handleSlotDoubleTap(slot: MonitorSlot) {
        if (focusedSlotIndex == slot.index) {
            focusedSlotIndex = -1
            restorePreFocusAudio()
            applyGridLayout()
            return
        }
        if (stageMode && slots.size >= 2 && slot.index != 0) {
            promoteSlotToStage(slot)
            val msg = if (!slot.isMuted) {
                "已將 ${slot.target.username} 切至主畫面並發聲"
            } else {
                "已將 ${slot.target.username} 切至主畫面"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            return
        }
        focusedSlotIndex = slot.index
        soloSlotAudio(slot, preserveSnapshot = true)
        applyGridLayout()
    }

    private fun findSlotAtScreenPoint(rawX: Float, rawY: Float): MonitorSlot? {
        val loc = IntArray(2)
        return slots.firstOrNull { candidate ->
            if (candidate.container.visibility != View.VISIBLE) return@firstOrNull false
            candidate.container.getLocationOnScreen(loc)
            val l = loc[0]
            val t = loc[1]
            rawX >= l && rawX <= (l + candidate.container.width) &&
                rawY >= t && rawY <= (t + candidate.container.height)
        }
    }

    private fun swapMonitorSlots(a: MonitorSlot, b: MonitorSlot) {
        val idxA = slots.indexOf(a)
        val idxB = slots.indexOf(b)
        if (idxA < 0 || idxB < 0 || idxA == idxB) return
        slots[idxA] = b
        slots[idxB] = a
        slots.forEachIndexed { idx, s -> s.index = idx }
        if (stageMode && (idxA == 0 || idxB == 0)) {
            soloSlotAudio(slots[0], preserveSnapshot = false)
        }
        applyGridLayout()
        Toast.makeText(this, "已交換 ${a.target.username} ⇄ ${b.target.username}", Toast.LENGTH_SHORT).show()
    }

    private fun toggleSlotZoom(slot: MonitorSlot) {
        if (focusedSlotIndex == slot.index) {
            focusedSlotIndex = -1
            restorePreFocusAudio()
        } else {
            focusedSlotIndex = slot.index
            soloSlotAudio(slot, preserveSnapshot = true)
        }
        applyGridLayout()
    }

    private fun toggleSlotMute(slot: MonitorSlot) {
        if (slot.isMuted) {
            slots.forEach { other ->
                if (other !== slot && !other.isMuted) {
                    other.isMuted = true
                    applySlotControlScript(other)
                    refreshSlotChrome(other)
                }
            }
            slot.isMuted = false
        } else {
            slot.isMuted = true
        }
        applySlotControlScript(slot)
        refreshSlotChrome(slot)
    }

    private fun muteAllSlots() {
        slots.forEach { slot ->
            slot.isMuted = true
            applySlotControlScript(slot)
            refreshSlotChrome(slot)
        }
    }

    private fun reloadSlot(slot: MonitorSlot) {
        if (slot.isRecording) {
            stopSlotRecording(slot, asyncFinalize = true)
        }
        slot.pendingAutoRecord = false
        slot.waitingPublicReason = ""
        slot.modelId = 0L
        slot.lastAutoStopAtMs = 0L
        slot.lastAutoReloadAtMs = 0L
        resetSlotTelemetryState(slot)
        slot.viewerCount = ""
        slot.roomState = "重載"
        refreshSlotChrome(slot)
        slot.webView.loadUrl(slot.target.url)
    }

    private fun resetSlotTelemetryState(slot: MonitorSlot) {
        slot.historySampleTime = null
        slot.mseReady = false
        slot.videoWidth = 0
        slot.videoHeight = 0
        slot.lastAppendHasData = false
        slot.lastObservedSentMediaCount = 0
        slot.lastMediaProgressAtMs = 0L
        slot.stopTracker.reset()
        slot.lowResStreak = 0
        slot.publicWithoutStreamSinceMs = 0L
        slot.apiPublicLive = null
        slot.apiStopLabel = ""
        slot.apiLastCheckedAtMs = 0L
        slot.apiCheckInFlight = false
        slot.waitingSinceMs = 0L
        slot.waitingCardDismissed = false
    }

    private fun reloadSlotForPublicRecovery(slot: MonitorSlot, now: Long) {
        slot.pendingAutoRecord = true
        slot.waitingPublicReason = "重連公開中"
        slot.lastAutoReloadAtMs = now
        slot.mseReady = false
        slot.videoWidth = 0
        slot.videoHeight = 0
        slot.lastAppendHasData = false
        slot.publicWithoutStreamSinceMs = 0L
        slot.roomState = "重連中"
        refreshSlotChrome(slot)
        slot.webView.stopLoading()
        slot.webView.loadUrl(slot.target.url)
    }

    private fun toggleBatchRecording() {
        val anyActiveOrPending = slots.any { it.isRecording || it.pendingAutoRecord }
        if (anyActiveOrPending) {
            stopAllRecordings(asyncFinalize = true)
            Toast.makeText(this, "已停止全部錄影，正在背景封裝儲存", Toast.LENGTH_SHORT).show()
        } else {
            startAllRecordings()
        }
    }

    private fun toggleSlotRecord(slot: MonitorSlot) {
        if (slot.isRecording || slot.pendingAutoRecord) {
            stopSlotRecording(slot, asyncFinalize = true)
            Toast.makeText(this, "${slot.target.username} 已停止並背景封裝", Toast.LENGTH_SHORT).show()
        } else {
            beginSlotRecording(slot, manualTrigger = true)
        }
    }

    private fun startAllRecordings() {
        var startedNow = 0
        var waitingInit = 0
        slots.forEach { slot ->
            if (!slot.isRecording) {
                if (beginSlotRecording(slot, manualTrigger = false)) {
                    startedNow++
                } else if (slot.pendingAutoRecord) {
                    waitingInit++
                }
            }
        }
        updateHeaderControls()
        val msg = when {
            startedNow > 0 && waitingInit > 0 ->
                "已啟動 $startedNow 路無損直錄，$waitingInit 路等待串流就緒"
            startedNow > 0 ->
                "已啟動 $startedNow 路無損直錄"
            waitingInit > 0 ->
                "串流初始化中，就緒後將自動開始 $waitingInit 路錄影"
            else ->
                "目前無可啟動之錄影工位"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun beginSlotRecording(slot: MonitorSlot, manualTrigger: Boolean): Boolean {
        if (slot.isRecording) return true
        if (manualTrigger) {
            slot.lastAutoStopAtMs = 0L
        }
        if (slot.apiPublicLive == false ||
            StripchatRoomBroadcastEvaluator.isLowResolutionPrivatePreview(slot.videoWidth, slot.videoHeight)
        ) {
            slot.pendingAutoRecord = true
            val reasonLabel = slot.apiStopLabel.ifBlank { "非公開" }
            slot.waitingPublicReason = if (reasonLabel == "等待公開" || reasonLabel.endsWith("待機")) {
                reasonLabel
            } else {
                "${reasonLabel}待機"
            }
            refreshSlotChrome(slot)
            if (manualTrigger) {
                Toast.makeText(
                    this,
                    "${slot.target.username} 目前為$reasonLabel，已轉待機待公開後自動開錄",
                    Toast.LENGTH_SHORT
                ).show()
                maybePollSlotApi(slot, System.currentTimeMillis())
            }
            return false
        }
        if (!slot.mseReady) {
            slot.pendingAutoRecord = true
            refreshSlotChrome(slot)
            if (manualTrigger) {
                Toast.makeText(this, "${slot.target.username} 等待串流就緒後自動開錄", Toast.LENGTH_SHORT).show()
                maybePollSlotApi(slot, System.currentTimeMillis())
            }
            return false
        }

        val sessionId = recordingStore.beginMultiMsePassthrough(
            sourceUrl = slot.target.url,
            width = slot.videoWidth,
            height = slot.videoHeight,
            label = "多畫面#${slot.index + 1} ${slot.target.username}"
        )
        if (sessionId <= 0) {
            slot.pendingAutoRecord = false
            refreshSlotChrome(slot)
            Toast.makeText(this, "${slot.target.username} 無法啟動錄影（已達上限或儲存失敗）", Toast.LENGTH_SHORT).show()
            return false
        }

        slot.pendingAutoRecord = false
        slot.waitingPublicReason = ""
        slot.isRecording = true
        slot.sessionId = sessionId
        slot.recordStartedAtMs = System.currentTimeMillis()
        slot.stopTracker.reset()
        slot.lowResStreak = 0
        slot.publicWithoutStreamSinceMs = 0L
        slot.lastAutoStopAtMs = 0L
        slot.lastObservedSentMediaCount = 0
        slot.lastMediaProgressAtMs = slot.recordStartedAtMs
        slot.waitingSinceMs = 0L
        slot.waitingCardDismissed = false
        slot.webView.evaluateJavascript(
            "window.__javStripchatMse && window.__javStripchatMse.start($sessionId);",
            null
        )
        ensureKeepAliveService()
        refreshSlotChrome(slot)
        updateHeaderControls()
        return true
    }

    private fun autoStopSlotToWaiting(
        slot: MonitorSlot,
        stateLabel: String,
        waitingReasonOverride: String = "",
    ) {
        slot.lastAutoStopAtMs = System.currentTimeMillis()
        val safeLabel = stateLabel.ifBlank { "非公開" }
        val waitReason = waitingReasonOverride.ifBlank { "${safeLabel}待機" }
        stopSlotRecording(
            slot,
            asyncFinalize = true,
            keepWaitingForPublic = true,
            waitingReason = waitReason
        )
        val toastText = if (waitingReasonOverride == "等待公開") {
            "${slot.target.username} 串流中斷，已自動存檔並轉待機續錄"
        } else {
            "${slot.target.username} 進入${safeLabel}，已自動存檔並轉待機續錄"
        }
        Toast.makeText(this, toastText, Toast.LENGTH_SHORT).show()
    }

    private fun stopSlotRecording(
        slot: MonitorSlot,
        asyncFinalize: Boolean,
        keepWaitingForPublic: Boolean = false,
        waitingReason: String = ""
    ) {
        if (keepWaitingForPublic) {
            slot.pendingAutoRecord = true
            slot.waitingPublicReason = waitingReason.ifBlank { "等待公開" }
        } else {
            slot.pendingAutoRecord = false
            slot.waitingPublicReason = ""
        }
        slot.stopTracker.reset()
        slot.lowResStreak = 0
        slot.publicWithoutStreamSinceMs = 0L

        if (!slot.isRecording) {
            if (!keepWaitingForPublic && slots.none { it.isRecording || it.pendingAutoRecord } && privacyDialog?.isShowing != true) {
                stopKeepAliveService()
            }
            refreshSlotChrome(slot)
            updateHeaderControls()
            return
        }
        val sid = slot.sessionId
        slot.isRecording = false
        slot.sessionId = 0
        slot.recordStartedAtMs = 0L
        slot.lastObservedSentMediaCount = 0
        slot.lastMediaProgressAtMs = 0L

        slot.webView.evaluateJavascript("window.__javStripchatMse && window.__javStripchatMse.stop();", null)

        if (sid > 0) {
            if (!recordingStore.hasReceivedMseMedia(sid)) {
                recordingStore.abortMultiSilently(sid)
            } else if (asyncFinalize) {
                val label = slot.target.username
                recordingStore.finishMultiAsync(sid, true, "") { result ->
                    if (!result.completed && result.message.isNotBlank()) {
                        mainHandler.post {
                            Toast.makeText(applicationContext, "$label：${result.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }

        if (keepWaitingForPublic) {
            ensureKeepAliveService()
        } else if (slots.none { it.isRecording || it.pendingAutoRecord } && privacyDialog?.isShowing != true) {
            stopKeepAliveService()
        }
        refreshSlotChrome(slot)
        updateHeaderControls()
    }

    private fun stopAllRecordings(asyncFinalize: Boolean) {
        slots.forEach { slot ->
            if (slot.isRecording || slot.pendingAutoRecord) {
                stopSlotRecording(slot, asyncFinalize, keepWaitingForPublic = false)
            }
        }
        if (privacyDialog?.isShowing != true) {
            stopKeepAliveService()
        }
        updateHeaderControls()
    }

    private fun maybePollSlotApi(slot: MonitorSlot, now: Long) {
        if (!slot.isRecording && !slot.pendingAutoRecord) return
        if (slot.apiCheckInFlight) return

        val intervalMs = when {
            slot.isRecording && slot.stopTracker.count > 0 ->
                StripchatBroadcastPolicy.API_POLL_CONFIRMING_MS
            slot.isRecording ->
                if (slots.size > 4) StripchatBroadcastPolicy.API_POLL_RECORDING_MANY_SLOTS_MS
                else StripchatBroadcastPolicy.API_POLL_RECORDING_MS
            else ->
                if (slots.size > 4) StripchatBroadcastPolicy.API_POLL_WAITING_MANY_SLOTS_MS
                else StripchatBroadcastPolicy.API_POLL_WAITING_MS
        }
        if (now - slot.apiLastCheckedAtMs < intervalMs) return

        val targetUsername = slot.target.username
        val targetUrl = slot.target.url
        val knownId = slot.modelId
        val cookie = CookieManager.getInstance().getCookie("https://stripchat.com/").orEmpty()
        slot.apiCheckInFlight = true
        slot.apiLastCheckedAtMs = now

        statusApiExecutor.execute {
            val snapshot = runCatching {
                StripchatStatusApi.fetchSnapshot(
                    client = hlsClient,
                    username = targetUsername,
                    referer = targetUrl,
                    cookie = cookie,
                    knownModelId = knownId
                )
            }.getOrNull()

            mainHandler.post {
                if (isDestroyed || isFinishing || isFinishingExit || slot.target.url != targetUrl) {
                    return@post
                }
                slot.apiCheckInFlight = false
                if (snapshot == null) return@post

                slot.modelId = snapshot.modelId
                val eval = StripchatRoomBroadcastEvaluator.evaluateJson(snapshot.root)
                slot.apiPublicLive = eval.isPublicLive
                slot.apiStopLabel = eval.shortLabel
                eval.viewersCount?.let { slot.viewerCount = it.toString() }

                val callbackNow = System.currentTimeMillis()
                if (slot.isRecording) {
                    when (eval.isPublicLive) {
                        true -> slot.stopTracker.reset()
                        false -> {
                            val shouldStop = slot.stopTracker.recordNonPublic(
                                source = "native-api",
                                reason = eval.stopReason,
                                shortLabel = eval.shortLabel,
                                nowMs = callbackNow
                            )
                            if (shouldStop) {
                                autoStopSlotToWaiting(slot, eval.shortLabel.ifBlank { "非公開" })
                                return@post
                            } else {
                                mainHandler.postDelayed({
                                    if (!isDestroyed && !isFinishing && !isFinishingExit &&
                                        slot.isRecording && slot.target.url == targetUrl
                                    ) {
                                        maybePollSlotApi(slot, System.currentTimeMillis())
                                    }
                                }, StripchatBroadcastPolicy.API_POLL_CONFIRMING_MS)
                            }
                        }
                        null -> Unit
                    }
                } else if (slot.pendingAutoRecord && eval.isPublicLive != true && eval.shortLabel.isNotBlank()) {
                    slot.waitingPublicReason = "${eval.shortLabel}待機"
                }

                refreshSlotChrome(slot)
                updateHeaderControls()
            }
        }
    }

    private fun pollAllSlotTelemetry() {
        val now = System.currentTimeMillis()
        slots.forEach { slot ->
            val target = slot.target
            maybePollSlotApi(slot, now)
            slot.webView.evaluateJavascript(
                "(function(){return window.__javMonitorCtrl ? window.__javMonitorCtrl.tickAndReport() : null;})();"
            ) { raw ->
                if (isFinishing || isDestroyed || slot !in slots || slot.target !== target) {
                    return@evaluateJavascript
                }
                if (raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
                val parsed = runCatching {
                    val unquoted = if (raw.startsWith("\"") && raw.endsWith("\"")) {
                        JSONObject("{\"v\":$raw}").getString("v")
                    } else {
                        raw
                    }
                    JSONObject(unquoted)
                }.getOrNull() ?: return@evaluateJavascript

                slot.mseReady = parsed.optBoolean("mseReady", false)
                slot.videoWidth = parsed.optInt("videoWidth", 0)
                slot.videoHeight = parsed.optInt("videoHeight", 0)
                slot.lastAppendHasData = parsed.optBoolean("hasSentMedia", false)
                slot.roomState = parsed.optString("roomState", "")
                parsed.optString("viewers", "").takeIf { it.isNotBlank() }?.let {
                    slot.viewerCount = it
                }

                val isNonPublic = parsed.optBoolean("isNonPublic", false)
                val lastAppendAgeMs = parsed.optLong("lastAppendAgeMs", -1L)
                val sentMediaCount = parsed.optInt("sentMediaCount", 0)
                val isLowRes = StripchatRoomBroadcastEvaluator.isLowResolutionPrivatePreview(
                    slot.videoWidth,
                    slot.videoHeight
                )
                recordSlotPlaybackIfStarted(slot, parsed, isNonPublic || isLowRes)
                val callbackNow = System.currentTimeMillis()

                if (slot.isRecording) {
                    if (sentMediaCount > slot.lastObservedSentMediaCount) {
                        slot.lastObservedSentMediaCount = sentMediaCount
                        slot.lastMediaProgressAtMs = callbackNow
                    }

                    if (isLowRes) {
                        slot.lowResStreak++
                        if (slot.lowResStreak >= 1 && slot.stopTracker.recordNonPublic(
                                source = "video-lowres",
                                reason = "畫面降為模糊預覽",
                                shortLabel = "私密",
                                nowMs = callbackNow
                            )
                        ) {
                            autoStopSlotToWaiting(slot, "私密")
                            return@evaluateJavascript
                        }
                    } else {
                        slot.lowResStreak = 0
                    }

                    val stalledOrConfirmedNonPublic = isNonPublic &&
                        (lastAppendAgeMs < 0L || lastAppendAgeMs >= 3000L || slot.apiPublicLive == false)
                    if (stalledOrConfirmedNonPublic) {
                        if (slot.stopTracker.recordNonPublic(
                                source = "js-state",
                                reason = "",
                                shortLabel = slot.roomState.ifBlank { "非公開" },
                                nowMs = callbackNow
                            )
                        ) {
                            val label = slot.stopTracker.lastShortLabel.ifBlank {
                                slot.roomState.ifBlank { "非公開" }
                            }
                            autoStopSlotToWaiting(slot, label)
                            return@evaluateJavascript
                        }
                    }

                    val recordingAgeMs = callbackNow - slot.recordStartedAtMs
                    val mediaIdleMs = if (slot.lastMediaProgressAtMs > 0L) callbackNow - slot.lastMediaProgressAtMs else 0L
                    if (recordingAgeMs >= StripchatBroadcastPolicy.STREAM_IDLE_MIN_RECORD_AGE_MS &&
                        mediaIdleMs >= StripchatBroadcastPolicy.STREAM_IDLE_STOP_MS
                    ) {
                        autoStopSlotToWaiting(slot, "串流中斷", waitingReasonOverride = "等待公開")
                        return@evaluateJavascript
                    }
                } else if (slot.pendingAutoRecord) {
                    val cooldownPassed = StripchatBroadcastPolicy.canResumeAfterAutoStop(
                        slot.lastAutoStopAtMs,
                        callbackNow
                    )
                    val hasPublicVideo = slot.mseReady &&
                        !isNonPublic &&
                        slot.apiPublicLive != false &&
                        slot.videoWidth > 0 &&
                        slot.videoHeight > 0 &&
                        !isLowRes &&
                        lastAppendAgeMs in 0L..8000L

                    if (cooldownPassed && hasPublicVideo) {
                        slot.publicWithoutStreamSinceMs = 0L
                        val wasWaitingReason = slot.waitingPublicReason
                        if (beginSlotRecording(slot, manualTrigger = false)) {
                            if (wasWaitingReason.isNotBlank() && wasWaitingReason != "等待開錄") {
                                Toast.makeText(
                                    this,
                                    "${slot.target.username} 已回到公開，自動續錄中",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            return@evaluateJavascript
                        }
                    } else if (cooldownPassed && slot.apiPublicLive == true && !hasPublicVideo) {
                        if (slot.publicWithoutStreamSinceMs == 0L) {
                            slot.publicWithoutStreamSinceMs = callbackNow
                        } else if (callbackNow - slot.publicWithoutStreamSinceMs >= 3_500L &&
                            callbackNow - slot.lastAutoReloadAtMs >= StripchatBroadcastPolicy.AUTO_RELOAD_COOLDOWN_MS
                        ) {
                            reloadSlotForPublicRecovery(slot, callbackNow)
                            return@evaluateJavascript
                        }
                    } else {
                        slot.publicWithoutStreamSinceMs = 0L
                        if (slot.apiPublicLive != true && slot.apiStopLabel.isNotBlank()) {
                            slot.waitingPublicReason = "${slot.apiStopLabel}待機"
                        }
                    }
                }

                val aspectKey = "${slot.videoWidth}x${slot.videoHeight}"
                val pageStartIdx = currentPage * effectivePageSize()
                val isLand = isGridLandscape()
                if (stageMode && focusedSlotIndex !in slots.indices &&
                    !isDraggingStageDivider &&
                    currentCustomStageRatio(isLand) == null &&
                    slot.index == pageStartIdx &&
                    slot.videoWidth > 0 && slot.videoHeight > 0 &&
                    aspectKey != lastAppliedStageAspectKey
                ) {
                    applyGridLayout()
                }
                applySlotChatVisibility(slot)
                applySlotVideoFit(slot)
                refreshSlotChrome(slot)
            }
        }
        updateHeaderControls()
    }

    /**
     * 開啟「雙來源封面網格選台面板」（支援我的最愛與即時熱播榜），於多播中途臨時加開一格而不中斷既有畫面。
     */
    private fun showAddSlotDialog() {
        if (slots.size >= maxAllowedSlots) {
            Toast.makeText(this, "已達目前設定上限 $maxAllowedSlots 格", Toast.LENGTH_SHORT).show()
            applyImmersiveFullscreen()
            return
        }
        val occupied = slots.associate { it.target.username.lowercase(Locale.US) to it.index }
        val defaultAutoRec = slots.any { it.isRecording || it.pendingAutoRecord }
        StripchatChannelPickerDialog.show(
            activity = this,
            client = hlsClient,
            mode = StripchatChannelPickerDialog.PickerMode.ADD,
            occupiedSlots = occupied,
            maxSlots = maxAllowedSlots,
            defaultAutoRecord = defaultAutoRec,
            onPick = { picked, autoRecord ->
                addSlotTarget(SlotTarget(picked.url, picked.title, picked.username), autoRecord)
            },
            onDismiss = {
                applyImmersiveFullscreen()
                if (controlsVisible) scheduleAutoHideControls()
            }
        )
    }

    private fun addSlotTarget(target: SlotTarget, autoRecord: Boolean) {
        if (slots.size >= maxAllowedSlots) {
            Toast.makeText(this, "已達目前設定上限 $maxAllowedSlots 格", Toast.LENGTH_SHORT).show()
            return
        }
        val dup = slots.firstOrNull { it.target.username.equals(target.username, ignoreCase = true) }
        if (dup != null) {
            Toast.makeText(this, "${target.username} 已在第 ${dup.index + 1} 格播放中", Toast.LENGTH_SHORT).show()
            return
        }

        val slot = createMonitorSlot(slots.size, target)
        slots.add(slot)
        gridContainer.addView(slot.container)

        if (autoRecord) {
            slot.pendingAutoRecord = true
            slot.waitingPublicReason = "等待開錄"
            ensureKeepAliveService()
        }

        focusedSlotIndex = -1
        if (slots.size > gridMode) {
            gridMode = when {
                slots.size <= 2 -> 2
                slots.size <= 4 -> 4
                slots.size <= 6 -> 6
                else -> 9
            }
        }
        currentPage = totalPageCount() - 1
        slot.webView.loadUrl(target.url)
        applyGridLayout()
        hideTransientControls()
        Toast.makeText(
            this,
            if (autoRecord) "已新增第 ${slot.index + 1} 格：${target.username}（就緒後自動開錄）"
            else "已新增第 ${slot.index + 1} 格：${target.username}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun removeSlot(slot: MonitorSlot) {
        if (slots.size <= 1) {
            Toast.makeText(this, "至少需保留 1 個監看畫面", Toast.LENGTH_SHORT).show()
            return
        }
        if (slot.isRecording || slot.pendingAutoRecord) {
            stopSlotRecording(slot, asyncFinalize = true, keepWaitingForPublic = false)
        }
        val removedName = slot.target.username
        runCatching {
            slot.webView.stopLoading()
            slot.webView.loadUrl("about:blank")
            gridContainer.removeView(slot.container)
            slot.webView.destroy()
        }
        slots.remove(slot)
        slots.forEachIndexed { idx, s -> s.index = idx }
        preFocusMutedSnapshot = preFocusMutedSnapshot?.filterKeys { it !== slot }
        focusedSlotIndex = -1
        activeSlotMenuIndex = -1

        val maxGrid = availableGridModes().last()
        if (gridMode > maxGrid) {
            gridMode = maxGrid
        }
        applyGridLayout()
        hideTransientControls()
        Toast.makeText(this, "已移除 $removedName", Toast.LENGTH_SHORT).show()
    }

    /**
     * 開啟「雙來源封面網格選台面板」進行單格快速換台或移除此格，不中斷其餘畫面播放與錄影。
     */
    private fun showSwitchChannelDialog(slot: MonitorSlot) {
        val occupied = slots.associate { it.target.username.lowercase(Locale.US) to it.index }
        StripchatChannelPickerDialog.show(
            activity = this,
            client = hlsClient,
            mode = StripchatChannelPickerDialog.PickerMode.SWITCH,
            occupiedSlots = occupied,
            maxSlots = maxAllowedSlots,
            currentSlotIndex = slot.index,
            currentSlotUsername = slot.target.username,
            canRemoveCurrentSlot = slots.size > 1,
            onPick = { picked, _ ->
                val occIdx = slots.firstOrNull {
                    it.target.username.equals(picked.username, ignoreCase = true)
                }?.index
                switchSlotToTarget(slot, SlotTarget(picked.url, picked.title, picked.username), occIdx)
            },
            onRemoveCurrentSlot = { removeSlot(slot) },
            onDismiss = {
                applyImmersiveFullscreen()
                if (controlsVisible) scheduleAutoHideControls()
            }
        )
    }

    private fun switchSlotToTarget(slot: MonitorSlot, newTarget: SlotTarget, occupiedIndex: Int?) {
        if (occupiedIndex != null && occupiedIndex != slot.index) {
            Toast.makeText(
                this,
                "${newTarget.username} 已在第 ${occupiedIndex + 1} 格播放中",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val shouldResumeRecording = slot.isRecording || slot.pendingAutoRecord
        if (slot.isRecording) {
            stopSlotRecording(slot, asyncFinalize = true, keepWaitingForPublic = false)
        }

        slot.target = newTarget
        slot.historyRecorded = false
        slot.manualZoom = 0f
        slot.modelId = 0L
        val nextPan = slotPanPositionCache[newTarget.username.lowercase(Locale.US)]
        slot.videoPosX = nextPan?.first ?: 50f
        slot.videoPosY = nextPan?.second ?: 50f
        slot.lastAutoStopAtMs = 0L
        slot.lastAutoReloadAtMs = 0L
        slot.viewerCount = ""
        slot.roomState = "切換中"
        resetSlotTelemetryState(slot)

        if (shouldResumeRecording) {
            slot.pendingAutoRecord = true
            slot.waitingPublicReason = "等待開錄"
            ensureKeepAliveService()
        } else {
            slot.pendingAutoRecord = false
            slot.waitingPublicReason = ""
        }

        slot.webView.stopLoading()
        slot.webView.loadUrl(newTarget.url)
        refreshSlotChrome(slot)
        updateHeaderControls()
        hideTransientControls()
        Toast.makeText(
            this,
            if (shouldResumeRecording) "第 ${slot.index + 1} 格已切換為 ${newTarget.username}（就緒後自動開錄）"
            else "第 ${slot.index + 1} 格已切換為 ${newTarget.username}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun applySlotControlScript(slot: MonitorSlot) {
        val wantMuted = slot.isMuted
        slot.webView.evaluateJavascript(
            "window.__javMonitorCtrl && window.__javMonitorCtrl.setMuted($wantMuted);",
            null
        )
    }

    private fun slotLogicalIndexForStage(slot: MonitorSlot): Int {
        if (!stageMode || focusedSlotIndex in slots.indices || slots.size < 2) return slot.index
        val startIdx = currentPage * effectivePageSize()
        return if (slot.index == startIdx) 0 else if (slot.index > startIdx) slot.index - startIdx else -1
    }

    private fun applySlotChatVisibility(slot: MonitorSlot, force: Boolean = false) {
        val effectiveVisible = MultiMonitorLayoutCalculator.shouldShowChatForSlot(
            chatOverlayEnabled = chatOverlayVisible,
            stageMode = stageMode,
            focusedSlotIndex = focusedSlotIndex,
            slotIndex = slotLogicalIndexForStage(slot),
            totalSlots = slots.size,
        )
        if (!force && slot.lastAppliedChatVisible == effectiveVisible) return
        slot.lastAppliedChatVisible = effectiveVisible
        slot.webView.evaluateJavascript(
            "window.__javMonitorCtrl && window.__javMonitorCtrl.setChatVisible($effectiveVisible);",
            null
        )
    }

    private fun applySlotVideoFit(slot: MonitorSlot, force: Boolean = false) {
        val targetFit = MultiMonitorLayoutCalculator.resolveObjectFitForSlot(
            fitMode = videoFitMode,
            stageMode = stageMode,
            focusedSlotIndex = focusedSlotIndex,
            slotIndex = slotLogicalIndexForStage(slot),
            totalSlots = slots.size,
            isLandscape = isGridLandscape(),
        )
        if (!force && slot.lastAppliedVideoFit == targetFit) {
            if (slot.videoPosX != 50f || slot.videoPosY != 50f) {
                applySlotVideoPosition(slot)
            }
            return
        }
        slot.lastAppliedVideoFit = targetFit
        slot.webView.evaluateJavascript(
            "window.__javMonitorCtrl && window.__javMonitorCtrl.setVideoFit('$targetFit');",
            null
        )
        applySlotVideoPosition(slot)
    }

    private fun applySlotVideoPosition(slot: MonitorSlot) {
        val x = String.format(Locale.US, "%.1f", slot.videoPosX.coerceIn(0f, 100f))
        val y = String.format(Locale.US, "%.1f", slot.videoPosY.coerceIn(0f, 100f))
        slot.webView.evaluateJavascript(
            "window.__javMonitorCtrl && window.__javMonitorCtrl.setVideoPosition($x, $y, ${slot.manualZoom});",
            null
        )
    }

    private fun resetSlotVideoPosition(slot: MonitorSlot) {
        slot.manualZoom = 0f
        slot.videoPosX = 50f
        slot.videoPosY = 50f
        slotPanPositionCache.remove(slot.target.username.lowercase(Locale.US))
        applySlotVideoPosition(slot)
        ratioBadgeResetSlot = null
        tvStageRatioBadge.isClickable = false
        mainHandler.removeCallbacks(hideRatioBadgeRunnable)
        tvStageRatioBadge.text = "已將「${slot.target.username}」畫面置中還原"
        tvStageRatioBadge.visibility = View.VISIBLE
        mainHandler.postDelayed(hideRatioBadgeRunnable, 1100L)
    }

    private fun refreshSlotChrome(slot: MonitorSlot) {
        val isStageMain = stageMode && slots.size >= 2 && focusedSlotIndex !in slots.indices && slot.index == 0
        val isDropTarget = dragTargetSlot === slot
        val isPanTarget = panningSlot === slot
        val borderColor = when {
            isDropTarget || isPanTarget -> "#FFE08A"
            slot.isRecording -> "#E05A6D"
            slot.pendingAutoRecord -> "#E08A5A"
            isStageMain || !slot.isMuted -> "#F48FB1"
            else -> "#2E222B"
        }
        val borderWidth = dp(1)
        slot.container.setPadding(borderWidth, borderWidth, borderWidth, borderWidth)
        slot.container.background = GradientDrawable().apply {
            setColor(Color.BLACK)
            setStroke(
                if (isDropTarget || isPanTarget || slot.isRecording || !slot.isMuted || slot.pendingAutoRecord || isStageMain) dp(2) else dp(1),
                Color.parseColor(borderColor)
            )
        }

        val now = System.currentTimeMillis()
        val recPrefix = when {
            slot.isRecording && slot.recordStartedAtMs > 0L -> {
                val sec = ((now - slot.recordStartedAtMs) / 1000L).coerceAtLeast(0L)
                val writtenBytes = recordingStore.getMultiSessionBytesWritten(slot.sessionId)
                val sizeTag = if (writtenBytes > 0L) "·${StorageFormatHelper.formatCompactBytes(writtenBytes)}" else ""
                String.format(Locale.US, "●%02d:%02d%s ", sec / 60L, sec % 60L, sizeTag)
            }
            slot.isRecording -> "● "
            slot.pendingAutoRecord -> "⏳ "
            else -> ""
        }
        val stageCrown = if (isStageMain) "👑" else ""
        val resText = when {
            slot.pendingAutoRecord && !slot.isRecording && slot.waitingPublicReason.isNotBlank() ->
                slot.waitingPublicReason
            slot.videoWidth > 0 && slot.videoHeight > 0 ->
                "${minOf(slot.videoWidth, slot.videoHeight)}p"
            else ->
                slot.roomState.ifBlank { "連線中" }
        }
        val viewerSuffix = if (slot.viewerCount.isNotBlank()) " · 👁 ${slot.viewerCount}" else ""
        slot.tvBadge.text = "$recPrefix$stageCrown${slot.target.username} · $resText$viewerSuffix"
        slot.tvBadge.setTextColor(
            Color.parseColor(
                when {
                    slot.isRecording -> "#FF9EB5"
                    slot.pendingAutoRecord -> "#FFD0A8"
                    else -> "#FFF5F8"
                }
            )
        )

        slot.btnMute.text = if (slot.isMuted) "🔇" else "🔊"
        (slot.btnMute.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (slot.isMuted) "#4A4A3544" else "#CC4E8A7D")
        )

        slot.btnRecord.text = when {
            slot.isRecording -> "■"
            slot.pendingAutoRecord -> "⏳"
            else -> "●"
        }
        (slot.btnRecord.background as? GradientDrawable)?.setColor(
            Color.parseColor(
                when {
                    slot.isRecording -> "#D84A67"
                    slot.pendingAutoRecord -> "#E08A5A"
                    else -> "#4A4A3544"
                }
            )
        )

        val isFocused = focusedSlotIndex == slot.index
        slot.btnZoom.text = if (isFocused) "縮" else "⛶"
        (slot.btnZoom.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (isFocused) "#D85A87" else "#4A4A3544")
        )

        // 待機 / 私密 / 離線快捷卡片判斷（連續等待滿 12 秒才顯示，免干擾短暫切換）
        val isWaitingNonPublic = !slot.isRecording && (
            (slot.pendingAutoRecord && slot.waitingPublicReason.isNotBlank() && slot.waitingPublicReason != "等待開錄") ||
                slot.apiPublicLive == false ||
                slot.roomState in setOf("私密", "一對一", "離線", "付費")
            )
        if (isWaitingNonPublic) {
            if (slot.waitingSinceMs == 0L) slot.waitingSinceMs = now
            val waitSec = ((now - slot.waitingSinceMs) / 1000L).coerceAtLeast(0L)
            val isTooSmallDenseCell = !isFocused && !isStageMain && !stageMode && gridMode >= 6
            if (waitSec >= 12L && !slot.waitingCardDismissed && !isTooSmallDenseCell) {
                val label = slot.waitingPublicReason.ifBlank {
                    slot.apiStopLabel.ifBlank { slot.roomState.ifBlank { "待機中" } }
                }
                slot.tvWaitTitle.text = "${slot.target.username} · $label"
                slot.tvWaitElapsed.text = String.format(Locale.US, "已等待 %02d:%02d", waitSec / 60L, waitSec % 60L)
                slot.btnWaitRemove.visibility = if (slots.size > 1) View.VISIBLE else View.GONE
                slot.waitingOverlay.visibility = View.VISIBLE
            } else {
                slot.waitingOverlay.visibility = View.GONE
            }
        } else {
            slot.waitingSinceMs = 0L
            slot.waitingCardDismissed = false
            slot.waitingOverlay.visibility = View.GONE
        }
    }

    private fun updateHeaderControls() {
        val now = System.currentTimeMillis()
        if (lastFreeBytes < 0L || now - lastFreeCheckAtMs >= 5_000L) {
            lastFreeCheckAtMs = now
            lastFreeBytes = runCatching { StatFs(filesDir.path).availableBytes }.getOrDefault(-1L)
            if (StorageFormatHelper.isCriticalStorage(lastFreeBytes) &&
                slots.any { it.isRecording } && !lowStorageWarned
            ) {
                lowStorageWarned = true
                Toast.makeText(
                    this,
                    "警告：剩餘儲存空間不足 1GB（${StorageFormatHelper.formatStorageGb(lastFreeBytes)}），請留意錄影！",
                    Toast.LENGTH_LONG
                ).show()
            } else if (!StorageFormatHelper.isLowStorageWarning(lastFreeBytes)) {
                lowStorageWarned = false
            }
        }

        val activeRecCount = slots.count { it.isRecording || it.pendingAutoRecord }
        val totalRecBytes = slots.sumOf {
            if (it.isRecording) recordingStore.getMultiSessionBytesWritten(it.sessionId) else 0L
        }
        val gridLabel = when {
            focusedSlotIndex in slots.indices -> "#${focusedSlotIndex + 1}"
            stageMode && slots.size >= 2 -> "主從"
            else -> "${gridMode}格"
        }
        val bytesTag = if (totalRecBytes > 0L) "(${StorageFormatHelper.formatCompactBytes(totalRecBytes)})" else ""
        val freeTag = if (lastFreeBytes >= 0L) " · 餘${StorageFormatHelper.formatStorageGb(lastFreeBytes)}" else ""
        tvHeaderStatus.text = "${slots.size}路($gridLabel) · 錄$activeRecCount$bytesTag$freeTag"
        tvHeaderStatus.setTextColor(
            Color.parseColor(
                when {
                    StorageFormatHelper.isCriticalStorage(lastFreeBytes) -> "#FF6E7F"
                    StorageFormatHelper.isLowStorageWarning(lastFreeBytes) -> "#FFD180"
                    else -> "#FFF5F8"
                }
            )
        )

        btnAddSlot.visibility = if (slots.size < maxAllowedSlots) View.VISIBLE else View.GONE

        btnStageToggle.visibility = if (slots.size >= 2) View.VISIBLE else View.GONE
        (btnStageToggle.background as? GradientDrawable)?.apply {
            setColor(Color.parseColor(if (stageMode) "#D85A87" else "#332631"))
            setStroke(dp(1), Color.parseColor(if (stageMode) "#F8BBD0" else "#5A4052"))
        }

        btnFitToggle.text = when (videoFitMode) {
            MultiMonitorLayoutCalculator.VideoFitMode.SMART_FILL -> "▣智慧"
            MultiMonitorLayoutCalculator.VideoFitMode.COVER_ALL -> "▣滿版"
            MultiMonitorLayoutCalculator.VideoFitMode.CONTAIN_ALL -> "⊡完整"
        }
        val fitActive = videoFitMode != MultiMonitorLayoutCalculator.VideoFitMode.CONTAIN_ALL
        (btnFitToggle.background as? GradientDrawable)?.apply {
            setColor(Color.parseColor(if (fitActive) "#4E8A7D" else "#332631"))
            setStroke(dp(1), Color.parseColor(if (fitActive) "#669AD6C8" else "#5A4052"))
        }

        val modes = availableGridModes()
        val curIdx = modes.indexOf(gridMode).let { if (it < 0) 0 else it }
        val nextMode = modes[(curIdx + 1) % modes.size]
        btnLayoutToggle.visibility = if (modes.size > 1 || stageMode) View.VISIBLE else View.GONE
        btnLayoutToggle.text = if (stageMode) "${gridMode}格" else "${nextMode}格"
        (btnLayoutToggle.background as? GradientDrawable)?.apply {
            setColor(Color.parseColor(if (stageMode) "#332631" else "#D85A87"))
            setStroke(dp(1), Color.parseColor(if (stageMode) "#5A4052" else "#66F8BBD0"))
        }

        val totalPages = totalPageCount()
        val showPageBtn = (focusedSlotIndex !in slots.indices) && totalPages > 1
        btnPageToggle.visibility = if (showPageBtn) View.VISIBLE else View.GONE
        btnPageToggle.text = "${currentPage + 1}/$totalPages"

        if (controlsLocked) {
            btnCornerMenu.text = if (activeRecCount > 0) "🔒$activeRecCount" else "🔒"
            btnCornerMenu.setTextColor(Color.parseColor("#FFD180"))
            (btnCornerMenu.background as? GradientDrawable)?.setStroke(dp(1), Color.parseColor("#CCFFD180"))
        } else if (activeRecCount > 0) {
            btnBatchRecord.text = "■停($activeRecCount)"
            (btnBatchRecord.background as? GradientDrawable)?.setColor(Color.parseColor("#A8324C"))
            btnCornerMenu.text = "●$activeRecCount"
            btnCornerMenu.setTextColor(Color.parseColor("#FF9EB5"))
            (btnCornerMenu.background as? GradientDrawable)?.setStroke(dp(1), Color.parseColor("#CCFF7A9A"))
        } else {
            btnBatchRecord.text = "●全錄"
            (btnBatchRecord.background as? GradientDrawable)?.setColor(Color.parseColor("#D84A67"))
            btnCornerMenu.text = "☰"
            btnCornerMenu.setTextColor(Color.parseColor("#FFF5F8"))
            (btnCornerMenu.background as? GradientDrawable)?.setStroke(dp(1), Color.parseColor("#66F48FB1"))
        }

        (btnChatToggle.background as? GradientDrawable)?.apply {
            setColor(Color.parseColor(if (chatOverlayVisible) "#4E8A7D" else "#3A2B36"))
            setStroke(dp(1), Color.parseColor(if (chatOverlayVisible) "#669AD6C8" else "#5A4052"))
        }
    }

    private fun setControlsLocked(locked: Boolean) {
        controlsLocked = locked
        if (locked) {
            hideTransientControls()
            Toast.makeText(this, "已鎖定操作 · 點右上 🔒 可解鎖，長按進黑幕隱私", Toast.LENGTH_SHORT).show()
        }
        syncStageDividerVisibility()
        updateHeaderControls()
    }

    private fun currentCustomStageRatio(isLandscape: Boolean): Float? =
        if (isLandscape) customStageRatioLandscape else customStageRatioPortrait

    private fun setCurrentCustomStageRatio(isLandscape: Boolean, ratio: Float?) {
        val clamped = ratio?.let { MultiMonitorLayoutCalculator.clampStageRatio(it) }
        if (isLandscape) {
            customStageRatioLandscape = clamped
            privacySettings.multiStageRatioLandscape = clamped ?: -1f
        } else {
            customStageRatioPortrait = clamped
            privacySettings.multiStageRatioPortrait = clamped ?: -1f
        }
    }

    private fun updateStageDividerLayout(visible: Boolean, isLandscape: Boolean, splitPx: Int) {
        if (!::stageDividerTouchView.isInitialized) return
        if (!visible || splitPx <= 0) {
            stageDividerTouchView.visibility = View.GONE
            return
        }
        val touchThick = dp(26)
        val lp = (stageDividerTouchView.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(touchThick, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.TOP or Gravity.START)

        if (isLandscape) {
            // 橫放：垂直分隔線，支援左右拖曳
            val maxLeft = (gridContainer.width - touchThick).coerceAtLeast(0)
            val leftPos = (splitPx - touchThick / 2).coerceIn(0, maxLeft)
            lp.width = touchThick
            lp.height = FrameLayout.LayoutParams.MATCH_PARENT
            lp.leftMargin = leftPos
            lp.topMargin = 0
        } else {
            // 直放：水平分隔線，支援上下拖曳
            val maxTop = (gridContainer.height - touchThick).coerceAtLeast(0)
            val topPos = (splitPx - touchThick / 2).coerceIn(0, maxTop)
            lp.width = FrameLayout.LayoutParams.MATCH_PARENT
            lp.height = touchThick
            lp.leftMargin = 0
            lp.topMargin = topPos
        }
        stageDividerTouchView.layoutParams = lp
        setDividerVisualDragging(isDraggingStageDivider, isLandscape)
        stageDividerTouchView.visibility = View.VISIBLE
    }

    private fun syncStageDividerVisibility() {
        val isLandscape = isGridLandscape()
        val useStage = stageMode && slots.size >= 2 && focusedSlotIndex !in slots.indices
        val totalSpan = if (::gridContainer.isInitialized) {
            if (isLandscape) gridContainer.width else gridContainer.height
        } else {
            0
        }
        val mainSlot = slots.getOrNull(currentPage * effectivePageSize())
        val mainSpan = if (isLandscape) (mainSlot?.container?.width ?: 0) else (mainSlot?.container?.height ?: 0)
        updateStageDividerLayout(
            visible = useStage && !controlsLocked && totalSpan > 0 && mainSpan > 0,
            isLandscape = isLandscape,
            splitPx = mainSpan
        )
    }

    private fun setDividerVisualDragging(
        dragging: Boolean,
        isLandscape: Boolean = isGridLandscape(),
    ) {
        if (!::stageDividerLine.isInitialized || !::stageDividerHandle.isInitialized) return
        val lineThick = dp(if (dragging) 3 else 2)
        val lineLp = if (isLandscape) {
            FrameLayout.LayoutParams(lineThick, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER_HORIZONTAL)
        } else {
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, lineThick, Gravity.CENTER_VERTICAL)
        }
        stageDividerLine.layoutParams = lineLp
        stageDividerLine.setBackgroundColor(Color.parseColor(if (dragging) "#F48FB1" else "#55F48FB1"))

        val handleW = dp(if (isLandscape) (if (dragging) 8 else 6) else (if (dragging) 60 else 44))
        val handleH = dp(if (isLandscape) (if (dragging) 60 else 44) else (if (dragging) 8 else 6))
        val handleLp = FrameLayout.LayoutParams(handleW, handleH, Gravity.CENTER)
        stageDividerHandle.layoutParams = handleLp
        stageDividerHandle.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (dragging) "#FFF0F5" else "#B8F48FB1"))
            cornerRadius = dp(if (dragging) 4 else 3).toFloat()
            setStroke(dp(1), Color.parseColor(if (dragging) "#F48FB1" else "#80FFF5F8"))
        }
    }

    private fun applyStageSplitFast(ratio: Float) {
        val totalW = gridContainer.width
        val totalH = gridContainer.height
        if (totalW <= 0 || totalH <= 0) return
        val isLandscape = isGridLandscape()
        val pageSize = effectivePageSize()
        val startIdx = currentPage * pageSize
        val endIdx = minOf(slots.size, startIdx + pageSize)
        val visibleCount = (endIdx - startIdx).coerceAtLeast(0)
        if (visibleCount < 2) return

        val rects = MultiMonitorLayoutCalculator.computeStageLayout(
            totalW = totalW,
            totalH = totalH,
            isLandscape = isLandscape,
            visibleCount = visibleCount,
            customStageRatio = ratio,
        )
        for (localIdx in 0 until visibleCount) {
            val slot = slots.getOrNull(startIdx + localIdx) ?: continue
            val r = rects.getOrNull(localIdx) ?: continue
            val lp = (slot.container.layoutParams as? FrameLayout.LayoutParams)
                ?: FrameLayout.LayoutParams(r.width, r.height)
            lp.width = r.width.coerceAtLeast(1)
            lp.height = r.height.coerceAtLeast(1)
            lp.leftMargin = r.left
            lp.topMargin = r.top
            slot.container.layoutParams = lp
        }
        val splitPx = rects.firstOrNull()?.let { if (isLandscape) it.width else it.height } ?: 0
        updateStageDividerLayout(visible = true, isLandscape = isLandscape, splitPx = splitPx)

        val mainPct = kotlin.math.round(ratio * 100f).toInt()
        mainHandler.removeCallbacks(hideRatioBadgeRunnable)
        tvStageRatioBadge.text = "主 ${mainPct}%  |  從 ${100 - mainPct}%"
        tvStageRatioBadge.visibility = View.VISIBLE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupStageDividerTouchListener(view: View) {
        var downRawPos = 0f
        var startSplitPx = 0
        var moved = false
        var pendingRatio: Float? = null
        val touchSlopPx = dp(4).toFloat()

        view.setOnTouchListener { _, event ->
            val isLandscape = isGridLandscape()
            val totalSpan = if (isLandscape) gridContainer.width else gridContainer.height
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (controlsLocked || !stageMode || slots.size < 2 || focusedSlotIndex in slots.indices) {
                        return@setOnTouchListener false
                    }
                    if (totalSpan <= 0) return@setOnTouchListener false
                    val mainSlot = slots.getOrNull(currentPage * effectivePageSize())
                    val currentMainSpan = if (isLandscape) {
                        mainSlot?.container?.width ?: 0
                    } else {
                        mainSlot?.container?.height ?: 0
                    }
                    startSplitPx = currentMainSpan.takeIf { it > 0 } ?: (totalSpan * 50 / 100)
                    downRawPos = if (isLandscape) event.rawX else event.rawY
                    moved = false
                    pendingRatio = null
                    isDraggingStageDivider = true
                    setDividerVisualDragging(true, isLandscape)
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (totalSpan <= 0) return@setOnTouchListener true
                    val curRaw = if (isLandscape) event.rawX else event.rawY
                    val delta = curRaw - downRawPos
                    if (kotlin.math.abs(delta) > touchSlopPx) {
                        moved = true
                    }
                    if (moved) {
                        // 拖曳過程僅移動純原生導引線與比例提示，不逐幀 resize WebView，避免多路影片排隊卡頓
                        val rawRatio = (startSplitPx + delta) / totalSpan.toFloat()
                        val clamped = MultiMonitorLayoutCalculator.clampStageRatio(rawRatio)
                        pendingRatio = clamped
                        val previewSplitPx = (totalSpan * clamped).toInt().coerceIn(1, (totalSpan - 1).coerceAtLeast(1))
                        updateStageDividerLayout(visible = true, isLandscape = isLandscape, splitPx = previewSplitPx)
                        val mainPct = kotlin.math.round(clamped * 100f).toInt()
                        ratioBadgeResetSlot = null
                        tvStageRatioBadge.isClickable = false
                        mainHandler.removeCallbacks(hideRatioBadgeRunnable)
                        tvStageRatioBadge.text = "主 ${mainPct}%  |  從 ${100 - mainPct}% · 放手套用"
                        tvStageRatioBadge.visibility = View.VISIBLE
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDraggingStageDivider = false
                    setDividerVisualDragging(false, isLandscape)
                    val finalRatio = pendingRatio
                    pendingRatio = null
                    if (moved) {
                        if (event.actionMasked == MotionEvent.ACTION_UP && finalRatio != null) {
                            // 放手瞬間一次性套用目標尺寸，所有 WebView 僅收到 1 次 resize 一步到位
                            setCurrentCustomStageRatio(isLandscape, finalRatio)
                            applyStageSplitFast(finalRatio)
                            mainHandler.removeCallbacks(hideRatioBadgeRunnable)
                            mainHandler.postDelayed(hideRatioBadgeRunnable, 900L)
                        } else {
                            updateStageDividerLayout(visible = true, isLandscape = isLandscape, splitPx = startSplitPx)
                            mainHandler.removeCallbacks(hideRatioBadgeRunnable)
                            tvStageRatioBadge.visibility = View.GONE
                        }
                    } else {
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastDividerTapAtMs <= 320L) {
                            lastDividerTapAtMs = 0L
                            setCurrentCustomStageRatio(isLandscape, null)
                            mainHandler.removeCallbacks(hideRatioBadgeRunnable)
                            tvStageRatioBadge.visibility = View.GONE
                            applyGridLayout()
                            Toast.makeText(this, "已重設為自動分屏比例", Toast.LENGTH_SHORT).show()
                        } else {
                            lastDividerTapAtMs = now
                            val mainSlot = slots.getOrNull(currentPage * effectivePageSize())
                            val mainSpan = if (isLandscape) {
                                mainSlot?.container?.width ?: 0
                            } else {
                                mainSlot?.container?.height ?: 0
                            }
                            val curRatio = if (totalSpan > 0 && mainSpan > 0) {
                                mainSpan.toFloat() / totalSpan.toFloat()
                            } else {
                                currentCustomStageRatio(isLandscape) ?: 0.50f
                            }
                            val mainPct = kotlin.math.round(curRatio * 100f).toInt()
                            ratioBadgeResetSlot = null
                            tvStageRatioBadge.isClickable = false
                            mainHandler.removeCallbacks(hideRatioBadgeRunnable)
                            tvStageRatioBadge.text = "主 ${mainPct}%  |  從 ${100 - mainPct}% · 拖曳調整 / 雙擊還原"
                            tvStageRatioBadge.visibility = View.VISIBLE
                            mainHandler.postDelayed(hideRatioBadgeRunnable, 1400L)
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun captureSlotScreenshot(slot: MonitorSlot) {
        val w = slot.webView.width
        val h = slot.webView.height
        if (w <= 0 || h <= 0) {
            Toast.makeText(this, "畫面尚未就緒，無法截圖", Toast.LENGTH_SHORT).show()
            return
        }
        mainHandler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val loc = IntArray(2)
                slot.webView.getLocationInWindow(loc)
                val rect = Rect(loc[0], loc[1], loc[0] + w, loc[1] + h)
                PixelCopy.request(window, rect, bmp, { result ->
                    val ok = if (result == PixelCopy.SUCCESS) {
                        writeMultiScreenshotToGallery(bmp, slot.target.username)
                    } else {
                        false
                    }
                    bmp.recycle()
                    Toast.makeText(
                        this,
                        if (ok) "已儲存 ${slot.target.username} 截圖至相簿" else "截圖失敗",
                        Toast.LENGTH_SHORT
                    ).show()
                }, mainHandler)
            } else {
                val canvas = Canvas(bmp)
                slot.webView.draw(canvas)
                val ok = writeMultiScreenshotToGallery(bmp, slot.target.username)
                bmp.recycle()
                Toast.makeText(
                    this,
                    if (ok) "已儲存 ${slot.target.username} 截圖至相簿" else "截圖失敗",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }, 80L)
    }

    private fun writeMultiScreenshotToGallery(bitmap: Bitmap, username: String): Boolean {
        return try {
            val safeUser = username.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").ifBlank { "Stripchat" }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val fileName = "Stripchat_${safeUser}_$stamp.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/JAVBrowser")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
            } ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "writeMultiScreenshotToGallery failed", e)
            false
        }
    }

    private fun showPresetManagerDialog() {
        val presets = StripchatMultiPresetStore.listPresets(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }

        val btnSaveCurrent = Button(this).apply {
            text = "＋ 將目前 ${slots.size} 路組合存為常用預設"
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            backgroundTintList = null
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D85A87"))
                cornerRadius = dp(14).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(38)
            ).apply {
                bottomMargin = dp(10)
            }
        }
        container.addView(btnSaveCurrent)

        val listWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(260)
            )
            addView(listWrap)
        }
        container.addView(scroll)

        val dialog = AlertDialog.Builder(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert)
            .setTitle("多播常用組合 (Scene / Preset)")
            .setView(container)
            .setNegativeButton("關閉", null)
            .create()

        if (presets.isEmpty()) {
            listWrap.addView(
                TextView(this).apply {
                    text = "尚未儲存任何組合\n點上方按鈕可保留目前主播順序與佈局模式"
                    setTextColor(Color.parseColor("#D7BFC9"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(24), dp(8), dp(24))
                }
            )
        } else {
            presets.forEach { preset ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(8), dp(8), dp(8))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#332631"))
                        cornerRadius = dp(12).toFloat()
                        setStroke(dp(1), Color.parseColor("#5A4052"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = dp(6)
                    }
                }
                val infoCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val modeTag = if (preset.stageMode) "主從" else "${preset.gridMode}格"
                infoCol.addView(
                    TextView(this).apply {
                        text = "${preset.name} (${preset.targets.size}路 · $modeTag)"
                        setTextColor(Color.parseColor("#FFF5F8"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        typeface = Typeface.DEFAULT_BOLD
                    }
                )
                infoCol.addView(
                    TextView(this).apply {
                        text = preset.targets.joinToString(", ") { it.username }
                        setTextColor(Color.parseColor("#D7BFC9"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                    }
                )
                val btnPlayOnly = TextView(this).apply {
                    text = "切換"
                    setTextColor(Color.parseColor("#FFF5F8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(8), dp(5), dp(8), dp(5))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#4E8A7D"))
                        cornerRadius = dp(10).toFloat()
                    }
                    setOnClickListener {
                        dialog.dismiss()
                        applyPreset(preset, autoRecordAll = false)
                    }
                }
                val btnPlayRec = TextView(this).apply {
                    text = "●錄"
                    setTextColor(Color.parseColor("#FFF5F8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(8), dp(5), dp(8), dp(5))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#D84A67"))
                        cornerRadius = dp(10).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(4) }
                    setOnClickListener {
                        dialog.dismiss()
                        applyPreset(preset, autoRecordAll = true)
                    }
                }
                val btnDel = TextView(this).apply {
                    text = "🗑"
                    setTextColor(Color.parseColor("#FFB4C2"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(dp(7), dp(4), dp(4), dp(4))
                    setOnClickListener {
                        StripchatMultiPresetStore.deletePreset(this@StripchatMultiMonitorActivity, preset.id)
                        dialog.dismiss()
                        showPresetManagerDialog()
                    }
                }
                row.addView(infoCol)
                row.addView(btnPlayOnly)
                row.addView(btnPlayRec)
                row.addView(btnDel)
                listWrap.addView(row)
            }
        }

        btnSaveCurrent.setOnClickListener {
            dialog.dismiss()
            showSavePresetNameDialog()
        }
        dialog.setOnDismissListener {
            applyImmersiveFullscreen()
            if (controlsVisible) scheduleAutoHideControls()
        }
        dialog.show()
        styleRoseAlertDialog(dialog)
    }

    private fun showSavePresetNameDialog() {
        val defaultName = slots.take(2).joinToString("+") { it.target.username } +
            if (slots.size > 2) " 等${slots.size}路" else ""
        val input = EditText(this).apply {
            setText(defaultName)
            setSelection(text.length)
            setTextColor(Color.parseColor("#FFF5F8"))
            setHintTextColor(Color.parseColor("#9F8691"))
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#F48FB1"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val dialog = AlertDialog.Builder(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert)
            .setTitle("儲存多播組合名稱")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("儲存") { _, _ ->
                val targets = slots.map {
                    StripchatMultiPresetStore.PresetTarget(
                        url = it.target.url,
                        title = it.target.title,
                        username = it.target.username,
                    )
                }
                val saved = StripchatMultiPresetStore.savePreset(
                    context = this,
                    name = input.text?.toString().orEmpty(),
                    gridMode = gridMode,
                    stageMode = stageMode,
                    targets = targets,
                )
                Toast.makeText(this, "已儲存組合「${saved.name}」", Toast.LENGTH_SHORT).show()
            }
            .create()
        dialog.setOnDismissListener {
            applyImmersiveFullscreen()
            if (controlsVisible) scheduleAutoHideControls()
        }
        dialog.show()
        styleRoseAlertDialog(dialog)
    }

    private fun applyPreset(preset: StripchatMultiPresetStore.MultiPreset, autoRecordAll: Boolean) {
        val nextTargets = preset.targets
            .distinctBy { it.username.lowercase(Locale.US) }
            .take(maxAllowedSlots)
            .map { SlotTarget(it.url, it.title, it.username) }
        if (nextTargets.isEmpty()) return

        stopAllRecordings(asyncFinalize = true)
        slots.forEach { slot ->
            runCatching {
                slot.webView.stopLoading()
                slot.webView.loadUrl("about:blank")
                gridContainer.removeView(slot.container)
                slot.webView.destroy()
            }
        }
        slots.clear()
        preFocusMutedSnapshot = null
        focusedSlotIndex = -1
        activeSlotMenuIndex = -1
        currentPage = 0
        stageMode = preset.stageMode && nextTargets.size >= 2
        gridMode = preset.gridMode.coerceIn(2, 9)

        nextTargets.forEachIndexed { idx, target ->
            val slot = createMonitorSlot(idx, target)
            if (autoRecordAll) {
                slot.pendingAutoRecord = true
                slot.waitingPublicReason = "等待開錄"
            }
            slots.add(slot)
            gridContainer.addView(slot.container)
        }
        if (autoRecordAll) ensureKeepAliveService()
        applyGridLayout()
        val staggerMs = if (slots.size > 4) 550L else STAGGER_LOAD_MS
        slots.forEachIndexed { idx, slot ->
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed && !isFinishingExit) {
                    slot.webView.loadUrl(slot.target.url)
                }
            }, idx * staggerMs)
        }
        hideTransientControls()
        Toast.makeText(
            this,
            if (autoRecordAll) "已切換至「${preset.name}」（就緒後自動開錄）" else "已切換至「${preset.name}」",
            Toast.LENGTH_SHORT
        ).show()
    }

    // ---------------------------------------------------------
    // 全螢幕黑幕隱私模式 + 4 位數 PIN 解鎖（與單畫面一致）
    // ---------------------------------------------------------
    private fun requestPrivacyMode() {
        if (privacyDialog?.isShowing == true) return
        val pin = privacySettings.pinCode.orEmpty()
        if (!pin.matches(Regex("\\d{4}"))) {
            showSetPrivacyPinDialog()
            return
        }
        showPrivacyShield()
    }

    private fun showSetPrivacyPinDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(4))
            hint = "4 位數字"
            setTextColor(Color.parseColor("#FFF5F8"))
            setHintTextColor(Color.parseColor("#9F8691"))
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#F48FB1"))
            setPadding(48, 20, 48, 20)
        }
        val dialog = AlertDialog.Builder(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert)
            .setTitle("設定錄影隱私 PIN")
            .setMessage("設定四位數字。之後觸碰黑色隱私畫面時，必須輸入此 PIN 才能繼續操作。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("儲存並啟用", null)
            .create()
        dialog.setOnShowListener {
            styleRoseAlertDialog(dialog)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pin = input.text?.toString().orEmpty()
                if (!pin.matches(Regex("\\d{4}"))) {
                    input.error = "請輸入四位數字"
                    return@setOnClickListener
                }
                privacySettings.pinCode = pin
                dialog.dismiss()
                showPrivacyShield()
            }
        }
        dialog.show()
    }

    @Suppress("DEPRECATION")
    private fun showPrivacyShield() {
        if (isFinishing || isDestroyed || privacyDialog?.isShowing == true) return
        val dialog = Dialog(this, android.R.style.Theme_Material_NoActionBar_Fullscreen)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            isFocusable = true
        }
        val pinPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(28, 24, 28, 24)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#251C23"))
                cornerRadius = 24f * resources.displayMetrics.density
                setStroke(
                    (1f * resources.displayMetrics.density).toInt().coerceAtLeast(1),
                    Color.parseColor("#5A4052")
                )
            }
        }
        val title = TextView(this).apply {
            text = "輸入四位 PIN 解鎖"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FFF5F8"))
            gravity = Gravity.CENTER
            setPadding(12, 6, 12, 14)
        }
        val pinDisplay = TextView(this).apply {
            text = "○ ○ ○ ○"
            textSize = 25f
            setTextColor(Color.parseColor("#F48FB1"))
            gravity = Gravity.CENTER
            setPadding(12, 4, 12, 16)
        }
        val pinGrid = GridLayout(this).apply {
            columnCount = 3
            rowCount = 4
            alignmentMode = GridLayout.ALIGN_BOUNDS
        }
        val enteredPin = StringBuilder()

        fun updatePinDisplay(error: Boolean = false) {
            pinDisplay.text = (0 until 4).joinToString(" ") { index ->
                if (index < enteredPin.length) "●" else "○"
            }
            pinDisplay.setTextColor(
                Color.parseColor(if (error) "#E05A6D" else "#F48FB1")
            )
        }

        fun unlockIfValid() {
            if (enteredPin.length != 4) return
            if (privacySettings.validatePin(enteredPin.toString())) {
                dismissPrivacyShield()
            } else {
                updatePinDisplay(error = true)
                enteredPin.clear()
                mainHandler.postDelayed({ updatePinDisplay() }, 650L)
            }
        }

        fun numberButton(
            label: String,
            textColorHex: String = "#FFF5F8",
            textSizeSp: Float = 20f,
            action: () -> Unit,
        ): Button =
            Button(this).apply {
                text = label
                textSize = textSizeSp
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(textColorHex))
                isAllCaps = false
                minWidth = 0
                minHeight = 0
                backgroundTintList = null
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#332631"))
                    cornerRadius = 28f * resources.displayMetrics.density
                    setStroke(
                        (1f * resources.displayMetrics.density).toInt().coerceAtLeast(1),
                        Color.parseColor("#5A4052")
                    )
                }
                layoutParams = GridLayout.LayoutParams().apply {
                    width = (72f * resources.displayMetrics.density).toInt()
                    height = (56f * resources.displayMetrics.density).toInt()
                    setMargins(5, 5, 5, 5)
                }
                setOnClickListener {
                    schedulePinPadHide(pinPanel, dialog)
                    action()
                }
            }

        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9").forEach { digit ->
            pinGrid.addView(numberButton(digit) {
                if (enteredPin.length < 4) enteredPin.append(digit)
                updatePinDisplay()
                unlockIfValid()
            })
        }
        pinGrid.addView(numberButton("隱藏", textColorHex = "#F8BBD0", textSizeSp = 15f) {
            enteredPin.clear()
            updatePinDisplay()
            hidePinPad(pinPanel, dialog)
        })
        pinGrid.addView(numberButton("0") {
            if (enteredPin.length < 4) enteredPin.append('0')
            updatePinDisplay()
            unlockIfValid()
        })
        pinGrid.addView(numberButton("⌫", textColorHex = "#F8BBD0", textSizeSp = 18f) {
            if (enteredPin.isNotEmpty()) enteredPin.deleteCharAt(enteredPin.lastIndex)
            updatePinDisplay()
        })

        pinPanel.addView(title)
        pinPanel.addView(pinDisplay)
        pinPanel.addView(pinGrid)
        root.addView(
            pinPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
        root.setOnClickListener {
            if (pinPanel.visibility != View.VISIBLE) {
                pinPanel.visibility = View.VISIBLE
                setPrivacyBrightness(dialog, 0.18f)
                schedulePinPadHide(pinPanel, dialog)
            }
        }
        pinPanel.setOnClickListener { schedulePinPadHide(pinPanel, dialog) }

        privacyBackdropView.visibility = View.VISIBLE
        dialog.setContentView(root)
        dialog.window?.let { applyWindowCutoutFullscreen(it) }
        dialog.setOnDismissListener {
            privacyBackdropView.visibility = View.GONE
            privacyHidePinRunnable?.let(mainHandler::removeCallbacks)
            privacyHidePinRunnable = null
            if (slots.none { it.isRecording || it.pendingAutoRecord }) {
                stopKeepAliveService()
            }
            privacyDialog = null
            applyImmersiveFullscreen()
        }
        dialog.show()
        dialog.window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.BLACK))
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            applyWindowCutoutFullscreen(this)
        }
        setPrivacyBrightness(dialog, 0.01f)
        privacyDialog = dialog
        ensureKeepAliveService()
    }

    private fun schedulePinPadHide(pinPanel: View, dialog: Dialog) {
        privacyHidePinRunnable?.let(mainHandler::removeCallbacks)
        privacyHidePinRunnable = Runnable {
            hidePinPad(pinPanel, dialog)
        }.also { mainHandler.postDelayed(it, 12_000L) }
    }

    private fun hidePinPad(pinPanel: View, dialog: Dialog) {
        pinPanel.visibility = View.GONE
        setPrivacyBrightness(dialog, 0.01f)
    }

    private fun setPrivacyBrightness(dialog: Dialog, brightness: Float) {
        dialog.window?.let { privacyWindow ->
            val attributes = privacyWindow.attributes
            attributes.screenBrightness = brightness.coerceIn(0.01f, 1f)
            privacyWindow.attributes = attributes
        }
    }

    private fun dismissPrivacyShield() {
        privacyDialog?.takeIf { it.isShowing }?.dismiss()
    }

    private fun ensureKeepAliveService() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val intent = Intent(this, StripchatPrivacyKeepAliveService::class.java).apply {
            action = StripchatPrivacyKeepAliveService.ACTION_START
        }
        runCatching { ContextCompat.startForegroundService(this, intent) }
    }

    private fun stopKeepAliveService() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching { stopService(Intent(this, StripchatPrivacyKeepAliveService::class.java)) }
    }

    private fun handleExitRequest() {
        val activeCount = slots.count { it.isRecording || it.pendingAutoRecord }
        if (activeCount == 0) {
            isFinishingExit = true
            finish()
            return
        }
        val dialog = AlertDialog.Builder(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert)
            .setTitle("結束多畫面監看")
            .setMessage("目前共有 $activeCount 路正在錄影，確定離開並於背景封裝儲存全部影片？")
            .setPositiveButton("停止並離開") { _, _ ->
                isFinishingExit = true
                stopAllRecordings(asyncFinalize = true)
                Toast.makeText(this, "已停止錄影，背景持續封裝完成後會自動存入影片庫", Toast.LENGTH_LONG).show()
                finish()
            }
            .setNegativeButton("繼續監看", null)
            .create()
        dialog.show()
        styleRoseAlertDialog(dialog)
    }

    /** 套用深暖霧粉圓角背景與按鈕文字色至 AlertDialog */
    private fun styleRoseAlertDialog(dialog: AlertDialog) {
        dialog.window?.setBackgroundDrawable(
            GradientDrawable().apply {
                setColor(Color.parseColor("#251C23"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.parseColor("#5A4052"))
            }
        )
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(Color.parseColor("#F48FB1"))
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(Color.parseColor("#D7BFC9"))
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(Color.parseColor("#F8BBD0"))
    }

    private fun extractStripchatUsername(url: String): String? = try {
        java.net.URI(url).path.orEmpty().trim('/').substringBefore('/').takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    /**
     * 每個監看格 WebView 啟動前注入之 Document-Start JS：
     * 1. JS 雙重過濾 Master .m3u8 變體，並監看房間 API JSON 補充觀看人數。
     * 2. 攔截 MSE addSourceBuffer / appendBuffer，支援獨立 sessionId 非同步二進位無損直錄。
     * 3. 全滿版播放 `<video>` + 底部透明無底色即時聊天疊層 + 即時觀眾人數擷取 + interactive AudioContext 控制。
     */
    private fun buildDocumentStartScript(qualityLockMode: String): String = """
(function() {
  try {
    if (!/(^|\.)stripchat\.com${'$'}/i.test(location.hostname || '')) return;

    var qualityLockMode = ${JSONObject.quote(qualityLockMode)};
    var pageModelName = (location.pathname || '').replace(/^\/+|\/+$/g, '').split('/')[0].toLowerCase();
    var cachedViewers = '';
    var cachedRoomStatus = '';
    var chatOverlayVisible = true;
    var lastChatSignature = '';
    var wsChatMessages = [];
    var wsChatSeenKeys = {};
    var wsChatSeenCount = 0;

    // ---------------------------------------------------------
    // 1. Master .m3u8 單一畫質鎖定 + API 觀眾數旁路讀取
    // ---------------------------------------------------------
    function parseResolutionShortSide(extLine, uriLine) {
      var m = /RESOLUTION\s*=\s*(\d+)\s*x\s*(\d+)/i.exec(extLine || '');
      if (m) {
        var w = parseInt(m[1], 10) || 0;
        var h = parseInt(m[2], 10) || 0;
        if (w > 0 && h > 0) return Math.min(w, h);
      }
      var nm = /NAME\s*=\s*"?(\d{3,4})p/i.exec(extLine || '');
      if (nm) return parseInt(nm[1], 10) || 0;
      var um = /[_\/-](\d{3,4})p(?:\D|${'$'})/i.exec(uriLine || '');
      if (um) return parseInt(um[1], 10) || 0;
      return 0;
    }

    function parseBandwidth(extLine) {
      var bm = /(?:AVERAGE-)?BANDWIDTH\s*=\s*(\d+)/i.exec(extLine || '');
      return bm ? (parseInt(bm[1], 10) || 0) : 0;
    }

    function pickHighestVariant(variants) {
      return variants.slice().sort(function(a, b) {
        if (b.shortSide !== a.shortSide) return b.shortSide - a.shortSide;
        if (b.bandwidth !== a.bandwidth) return b.bandwidth - a.bandwidth;
        return a.order - b.order;
      })[0];
    }

    function filterMasterM3u8(text) {
      if (qualityLockMode === 'auto') return text;
      if (typeof text !== 'string' || text.indexOf('#EXT-X-STREAM-INF') === -1) return text;
      var lines = text.split(/\r?\n/);
      var headerLines = [];
      var variants = [];
      for (var i = 0; i < lines.length; i++) {
        var line = lines[i];
        if (line.indexOf('#EXT-X-STREAM-INF') === 0) {
          var uriLine = '';
          var j = i + 1;
          while (j < lines.length) {
            var candidate = lines[j];
            if (candidate && candidate.trim().length > 0 && candidate.trim().charAt(0) !== '#') {
              uriLine = candidate;
              i = j;
              break;
            }
            if (candidate && candidate.indexOf('#EXT-') === 0) {
              i = j - 1;
              break;
            }
            j++;
          }
          if (uriLine) {
            variants.push({
              ext: line,
              uri: uriLine,
              shortSide: parseResolutionShortSide(line, uriLine),
              bandwidth: parseBandwidth(line),
              order: variants.length
            });
          }
        } else {
          headerLines.push(line);
        }
      }
      if (variants.length <= 1) return text;
      var chosen = null;
      if (qualityLockMode === '720p') {
        var atLeast720 = variants.filter(function(v) { return v.shortSide >= 720; });
        if (atLeast720.length > 0) {
          chosen = atLeast720.slice().sort(function(a, b) {
            if (a.shortSide !== b.shortSide) return a.shortSide - b.shortSide;
            if (b.bandwidth !== a.bandwidth) return b.bandwidth - a.bandwidth;
            return a.order - b.order;
          })[0];
        } else {
          chosen = pickHighestVariant(variants);
        }
      } else {
        chosen = pickHighestVariant(variants);
      }
      var out = headerLines.slice();
      out.push(chosen.ext);
      out.push(chosen.uri);
      return out.join('\n');
    }

    function looksLikePlaylistUrl(url) {
      if (!url) return false;
      var u = String(url).toLowerCase();
      return u.indexOf('.m3u8') !== -1 && u.indexOf('.mp4') === -1 && u.indexOf('.m4s') === -1 && u.indexOf('.ts') === -1;
    }

    function pushChatRecord(author, text, isTip, dedupId) {
      var cleanAuthor = String(author || '').replace(/\s+/g, ' ').trim();
      var cleanText = String(text || '').replace(/\s+/g, ' ').trim();
      if (!cleanAuthor && !cleanText) return;
      if (cleanText.length > 160) cleanText = cleanText.slice(0, 160);
      var rawLine = cleanAuthor ? (cleanAuthor + ': ' + cleanText) : cleanText;
      var key = dedupId ? ('id:' + String(dedupId)) : ('txt:' + cleanAuthor + '|' + cleanText);
      if (wsChatSeenKeys[key]) return;
      if (wsChatSeenCount > 160) {
        wsChatSeenKeys = {};
        wsChatSeenCount = 0;
      }
      wsChatSeenKeys[key] = true;
      wsChatSeenCount++;
      wsChatMessages.push({ author: cleanAuthor, text: cleanText, raw: rawLine, isTip: !!isTip });
      if (wsChatMessages.length > 20) {
        wsChatMessages.shift();
      }
      try {
        injectMonitorStyle();
        refreshChatOverlay();
      } catch (e) {}
    }

    function getObjectModelName(o) {
      if (!o || typeof o !== 'object') return '';
      var cand = o.username || o.modelName || o.login ||
        (o.user && o.user.user && o.user.user.username) ||
        (o.user && o.user.username) ||
        (o.model && (o.model.username || o.model.modelName)) || '';
      return cand ? String(cand).trim().toLowerCase() : '';
    }

    function extractChatAndViewersFromObject(obj, depth) {
      if (!obj || typeof obj !== 'object' || depth > 6) return;
      if (Array.isArray(obj)) {
        for (var a = 0; a < obj.length && a < 40; a++) {
          extractChatAndViewersFromObject(obj[a], depth + 1);
        }
        return;
      }
      var objModelName = getObjectModelName(obj);
      var isOtherModel = !!(pageModelName && objModelName && objModelName !== pageModelName);
      if (!isOtherModel) {
        if (obj.viewersCount != null && !isNaN(Number(obj.viewersCount))) {
          cachedViewers = String(Math.max(0, Math.floor(Number(obj.viewersCount))));
        }
        var rawStatusCandidate = '';
        if (obj.cam && typeof obj.cam.status === 'string') rawStatusCandidate = obj.cam.status;
        else if (obj.model && typeof obj.model.status === 'string') rawStatusCandidate = obj.model.status;
        else if (obj.user && obj.user.user && typeof obj.user.user.status === 'string') rawStatusCandidate = obj.user.user.status;
        else if (objModelName && objModelName === pageModelName && typeof obj.status === 'string') rawStatusCandidate = obj.status;
        if (rawStatusCandidate) {
          var stLower = rawStatusCandidate.toLowerCase();
          if (/^(public|private|p2p|p2pvoice|groupshow|ticketshow|virtualprivate|off|offline|idle|away)${'$'}/.test(stLower)) {
            cachedRoomStatus = stLower;
          }
        }
      }
      var details = (obj.details && typeof obj.details === 'object') ? obj.details : null;
      var uObj = obj.userData || obj.user || obj.sender ||
        (details && (details.userData || details.user || details.sender)) || null;
      var author = (uObj && (uObj.username || uObj.screenName || uObj.nick || uObj.name)) ||
        obj.username || obj.author || '';
      var msgText = (details && (details.body || details.text || details.message)) ||
        obj.body || obj.text || '';
      var tipAmount = (details && details.amount != null)
        ? Number(details.amount)
        : (obj.amount != null ? Number(obj.amount) : 0);
      var msgType = String(obj.type || (details && details.type) || '').toLowerCase();
      var looksLikeChat = (msgType === 'text' || msgType === 'tip' || msgType === 'lovense' ||
        msgType === 'king' || msgType === 'goal' || msgType === 'fanclub' ||
        (details != null && (msgText || tipAmount > 0)) ||
        (author && msgText && (obj.id != null || obj.createdAt != null)));

      if (looksLikeChat && msgType !== 'topic' && msgType !== 'status') {
        var hasTip = isFinite(tipAmount) && tipAmount > 0;
        var finalText = msgText ? String(msgText) : '';
        if (hasTip) {
          finalText = '打賞 ' + Math.floor(tipAmount) + ' tk' + (finalText ? (' · ' + finalText) : '');
        }
        if (finalText) {
          pushChatRecord(author, finalText, hasTip, obj.id || (details && details.id) || '');
        }
      }

      var walkKeys = ['push', 'pub', 'result', 'data', 'publications', 'messages', 'message', 'payload', 'event', 'cam', 'user'];
      for (var w = 0; w < walkKeys.length; w++) {
        var child = obj[walkKeys[w]];
        if (child && typeof child === 'object') {
          extractChatAndViewersFromObject(child, depth + 1);
        }
      }
    }

    function ingestWsPayload(rawData) {
      if (typeof rawData !== 'string' || rawData.indexOf('{') === -1) return;
      var lines = rawData.indexOf('\n') !== -1 ? rawData.split('\n') : [rawData];
      for (var i = 0; i < lines.length; i++) {
        var line = lines[i].trim();
        if (!line || line.charAt(0) !== '{') continue;
        try {
          extractChatAndViewersFromObject(JSON.parse(line), 0);
        } catch (e) {}
      }
    }

    if (typeof window.WebSocket === 'function' && !window.WebSocket.__javChatHooked) {
      var OrigWebSocket = window.WebSocket;
      var WrappedWebSocket = function(url, protocols) {
        var ws = arguments.length >= 2
          ? new OrigWebSocket(url, protocols)
          : new OrigWebSocket(url);
        try {
          ws.addEventListener('message', function(ev) {
            if (ev && typeof ev.data === 'string') {
              ingestWsPayload(ev.data);
            }
          });
        } catch (e) {}
        return ws;
      };
      WrappedWebSocket.prototype = OrigWebSocket.prototype;
      WrappedWebSocket.CONNECTING = OrigWebSocket.CONNECTING;
      WrappedWebSocket.OPEN = OrigWebSocket.OPEN;
      WrappedWebSocket.CLOSING = OrigWebSocket.CLOSING;
      WrappedWebSocket.CLOSED = OrigWebSocket.CLOSED;
      WrappedWebSocket.__javChatHooked = true;
      window.WebSocket = WrappedWebSocket;
    }

    if (typeof window.fetch === 'function' && !window.fetch.__jav720Patched) {
      var origFetch = window.fetch;
      var wrappedFetch = function(input, init) {
        var reqUrl = typeof input === 'string' ? input : (input && input.url ? input.url : '');
        return origFetch.apply(this, arguments).then(function(resp) {
          try {
            var targetUrl = (resp && resp.url) || reqUrl;
            var ct = (resp && resp.headers && resp.headers.get('content-type')) || '';
            if (qualityLockMode !== 'auto' && resp && resp.ok && (looksLikePlaylistUrl(targetUrl) || ct.toLowerCase().indexOf('mpegurl') !== -1)) {
              return resp.clone().text().then(function(rawText) {
                var filtered = filterMasterM3u8(rawText);
                if (filtered === rawText) return resp;
                return new Response(filtered, {
                  status: resp.status,
                  statusText: resp.statusText,
                  headers: resp.headers
                });
              }).catch(function() { return resp; });
            }
            if (resp && resp.ok && /\/api\/front\/.*?(?:models|chat|messages)/i.test(String(targetUrl))) {
              resp.clone().text().then(function(txt) {
                try { extractChatAndViewersFromObject(JSON.parse(txt), 0); } catch (e) {}
              }).catch(function() {});
            }
          } catch (e) {}
          return resp;
        });
      };
      wrappedFetch.__jav720Patched = true;
      window.fetch = wrappedFetch;
    }

    if (window.XMLHttpRequest && window.XMLHttpRequest.prototype && !window.XMLHttpRequest.prototype.__jav720XhrPatched) {
      window.XMLHttpRequest.prototype.__jav720XhrPatched = true;
      var origXhrOpen = window.XMLHttpRequest.prototype.open;
      window.XMLHttpRequest.prototype.open = function(method, url) {
        try { this.__javXhrUrl = typeof url === 'string' ? url : ''; } catch (e) {}
        return origXhrOpen.apply(this, arguments);
      };
      var respTextDesc = Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype, 'responseText');
      if (respTextDesc && respTextDesc.get) {
        Object.defineProperty(XMLHttpRequest.prototype, 'responseText', {
          get: function() {
            var raw = respTextDesc.get.call(this);
            try {
              var u = this.responseURL || this.__javXhrUrl || '';
              if (qualityLockMode !== 'auto' && typeof raw === 'string' && (looksLikePlaylistUrl(u) || raw.indexOf('#EXT-X-STREAM-INF') !== -1)) {
                return filterMasterM3u8(raw);
              }
            } catch (e) {}
            return raw;
          },
          configurable: true
        });
      }
      var respDesc = Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype, 'response');
      if (respDesc && respDesc.get) {
        Object.defineProperty(XMLHttpRequest.prototype, 'response', {
          get: function() {
            var raw = respDesc.get.call(this);
            try {
              var u = this.responseURL || this.__javXhrUrl || '';
              if (qualityLockMode !== 'auto' && typeof raw === 'string' && (looksLikePlaylistUrl(u) || raw.indexOf('#EXT-X-STREAM-INF') !== -1)) {
                return filterMasterM3u8(raw);
              }
            } catch (e) {}
            return raw;
          },
          configurable: true
        });
      }
    }

    // ---------------------------------------------------------
    // 2. MSE 無損直錄 Hook (多工位獨立 sessionId 二進位橋接)
    // ---------------------------------------------------------
    if (!window.__javStripchatMse) {
      var TRACK_MUXED = 0;
      var TRACK_VIDEO = 1;
      var TRACK_AUDIO = 2;
      var FLAG_INIT = 1;
      var FLAG_MEDIA = 2;

      var nextSlotId = 1;
      var slotMeta = new WeakMap();
      var recentSlots = [];
      var recording = false;
      var currentSessionId = 0;
      var sentInitSlots = {};
      var sentMediaCount = 0;
      var lastAppendAt = 0;

      function classifyTrack(mimeType) {
        var m = String(mimeType || '').toLowerCase();
        var hasVideoCodec = /(avc1|hev1|hvc1|vp8|vp9|av01)/.test(m);
        var hasAudioCodec = /(mp4a|opus|vorbis|ac-3|ec-3)/.test(m);
        if (hasVideoCodec && hasAudioCodec) return TRACK_MUXED;
        if (m.indexOf('audio/') === 0) return TRACK_AUDIO;
        if (m.indexOf('video/') === 0) {
          if (m.indexOf('mp2t') !== -1) return TRACK_MUXED;
          return TRACK_VIDEO;
        }
        return TRACK_MUXED;
      }

      function toUint8View(data) {
        if (!data) return null;
        if (data instanceof ArrayBuffer) return new Uint8Array(data);
        if (ArrayBuffer.isView(data)) {
          return new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
        }
        return null;
      }

      function inspectMp4Boxes(bytes) {
        var flags = 0;
        var firstMoofOffset = -1;
        var offset = 0;
        var len = bytes.byteLength;
        var steps = 0;
        while (offset + 8 <= len && steps < 64) {
          steps++;
          var size = ((bytes[offset] << 24) | (bytes[offset + 1] << 16) | (bytes[offset + 2] << 8) | bytes[offset + 3]) >>> 0;
          var type = String.fromCharCode(bytes[offset + 4], bytes[offset + 5], bytes[offset + 6], bytes[offset + 7]);
          if (type === 'ftyp' || type === 'moov') {
            flags |= FLAG_INIT;
          } else if (type === 'moof' || type === 'mdat') {
            flags |= FLAG_MEDIA;
            if (type === 'moof' && firstMoofOffset < 0) firstMoofOffset = offset;
          }
          if (size === 0) break;
          if (size === 1) {
            if (offset + 16 > len) break;
            var hi = ((bytes[offset + 8] << 24) | (bytes[offset + 9] << 16) | (bytes[offset + 10] << 8) | bytes[offset + 11]) >>> 0;
            var lo = ((bytes[offset + 12] << 24) | (bytes[offset + 13] << 16) | (bytes[offset + 14] << 8) | bytes[offset + 15]) >>> 0;
            size = hi * 4294967296 + lo;
          }
          if (size < 8) break;
          offset += size;
        }
        return { flags: flags, firstMoofOffset: firstMoofOffset };
      }

      function postPacket(trackKind, flags, slotId, sessionId, bytes) {
        var bridge = window.JavStripchatMseBridge;
        if (!bridge || typeof bridge.postMessage !== 'function' || !bytes || bytes.byteLength === 0) return false;
        var packet = new Uint8Array(8 + bytes.byteLength);
        packet[0] = trackKind & 0xFF;
        packet[1] = flags & 0xFF;
        packet[2] = (slotId >>> 8) & 0xFF;
        packet[3] = slotId & 0xFF;
        packet[4] = (sessionId >>> 24) & 0xFF;
        packet[5] = (sessionId >>> 16) & 0xFF;
        packet[6] = (sessionId >>> 8) & 0xFF;
        packet[7] = sessionId & 0xFF;
        packet.set(bytes, 8);
        var buf = packet.buffer;
        setTimeout(function() {
          try { bridge.postMessage(buf); } catch (e) {}
        }, 0);
        return true;
      }

      function registerSlot(sb, mimeType) {
        if (!sb) return null;
        var existing = slotMeta.get(sb);
        if (existing) return existing;
        var info = {
          slotId: nextSlotId++,
          mimeType: String(mimeType || ''),
          trackKind: classifyTrack(mimeType),
          lastInit: null,
          lastSeenAt: Date.now()
        };
        slotMeta.set(sb, info);
        recentSlots.push(info);
        if (recentSlots.length > 16) recentSlots.shift();
        return info;
      }

      function hookMediaSourceCtor(ctor) {
        if (!ctor || !ctor.prototype || ctor.prototype.__javMseHooked) return;
        ctor.prototype.__javMseHooked = true;
        var origAdd = ctor.prototype.addSourceBuffer;
        if (typeof origAdd === 'function') {
          ctor.prototype.addSourceBuffer = function(mimeType) {
            var sb = origAdd.apply(this, arguments);
            try { registerSlot(sb, mimeType); } catch (e) {}
            return sb;
          };
        }
      }

      hookMediaSourceCtor(window.MediaSource);
      hookMediaSourceCtor(window.ManagedMediaSource);

      if (window.SourceBuffer && window.SourceBuffer.prototype && !window.SourceBuffer.prototype.__javSbHooked) {
        window.SourceBuffer.prototype.__javSbHooked = true;
        var origAppend = window.SourceBuffer.prototype.appendBuffer;
        window.SourceBuffer.prototype.appendBuffer = function(data) {
          try {
            var bytes = toUint8View(data);
            if (bytes && bytes.byteLength >= 8) {
              var info = slotMeta.get(this) || registerSlot(this, '');
              info.lastSeenAt = Date.now();
              lastAppendAt = info.lastSeenAt;
              var inspected = inspectMp4Boxes(bytes);
              if (inspected.flags & FLAG_INIT) {
                var initSlice = (inspected.firstMoofOffset > 0)
                  ? bytes.subarray(0, inspected.firstMoofOffset)
                  : bytes;
                info.lastInit = new Uint8Array(initSlice);
              }
              if (recording && currentSessionId > 0 && inspected.flags !== 0) {
                if (!sentInitSlots[info.slotId]) {
                  if (inspected.flags & FLAG_INIT) {
                    if (postPacket(info.trackKind, inspected.flags, info.slotId, currentSessionId, bytes)) {
                      sentInitSlots[info.slotId] = true;
                      if (inspected.flags & FLAG_MEDIA) sentMediaCount++;
                    }
                  } else if (info.lastInit && info.lastInit.byteLength > 0) {
                    if (postPacket(info.trackKind, FLAG_INIT, info.slotId, currentSessionId, info.lastInit)) {
                      sentInitSlots[info.slotId] = true;
                    }
                    if (postPacket(info.trackKind, inspected.flags, info.slotId, currentSessionId, bytes)) {
                      if (inspected.flags & FLAG_MEDIA) sentMediaCount++;
                    }
                  }
                } else if (inspected.flags & FLAG_MEDIA) {
                  var mediaBytes = ((inspected.flags & FLAG_INIT) && inspected.firstMoofOffset > 0)
                    ? bytes.subarray(inspected.firstMoofOffset)
                    : bytes;
                  if (postPacket(info.trackKind, FLAG_MEDIA, info.slotId, currentSessionId, mediaBytes)) {
                    sentMediaCount++;
                  }
                }
              }
            }
          } catch (e) {}
          return origAppend.apply(this, arguments);
        };
      }

      window.__javStripchatMse = {
        isReady: function() {
          if (!window.JavStripchatMseBridge || typeof window.JavStripchatMseBridge.postMessage !== 'function') {
            return false;
          }
          var now = Date.now();
          for (var i = recentSlots.length - 1; i >= 0; i--) {
            if (recentSlots[i].lastInit && (now - recentSlots[i].lastSeenAt) < 30000) return true;
          }
          return (now - lastAppendAt) < 15000;
        },
        start: function(sessionId) {
          if (!sessionId || !window.JavStripchatMseBridge) return false;
          currentSessionId = sessionId | 0;
          sentInitSlots = {};
          sentMediaCount = 0;
          recording = true;
          var now = Date.now();
          var latestByKind = {};
          for (var i = 0; i < recentSlots.length; i++) {
            var s = recentSlots[i];
            if (!s.lastInit || (now - s.lastSeenAt) > 30000) continue;
            var prev = latestByKind[s.trackKind];
            if (!prev || s.lastSeenAt >= prev.lastSeenAt) {
              latestByKind[s.trackKind] = s;
            }
          }
          var kinds = Object.keys(latestByKind);
          for (var k = 0; k < kinds.length; k++) {
            var slot = latestByKind[kinds[k]];
            if (postPacket(slot.trackKind, FLAG_INIT, slot.slotId, currentSessionId, slot.lastInit)) {
              sentInitSlots[slot.slotId] = true;
            }
          }
          return true;
        },
        stop: function() {
          recording = false;
          currentSessionId = 0;
          sentInitSlots = {};
        },
        hasSentMedia: function() {
          return sentMediaCount > 0;
        },
        lastAppendAgeMs: function() {
          return lastAppendAt > 0 ? Math.max(0, Date.now() - lastAppendAt) : -1;
        },
        getSentMediaCount: function() {
          return sentMediaCount;
        }
      };
    }

    // ---------------------------------------------------------
    // 3. 全螢幕播放器 + 透明聊天疊層 + 觀眾數 + interactive 音訊
    // ---------------------------------------------------------
    var desiredMuted = true;
    var desiredVideoFit = 'contain';
    var desiredPosX = 50;
    var desiredPosY = 50;
    var manualZoom = 0;
    var interactiveCtx = null;
    var connectedVideo = null;
    var gainNode = null;
    var styleInjected = false;

    function findPrimaryVideo() {
      var list = document.querySelectorAll('video');
      var best = null;
      var bestScore = -1;
      for (var i = 0; i < list.length; i++) {
        var v = list[i];
        var rect = v.getBoundingClientRect();
        var score = (v.readyState >= 2 ? 100000 : 0) + (v.videoWidth * v.videoHeight) + (rect.width * rect.height);
        if (score > bestScore) {
          bestScore = score;
          best = v;
        }
      }
      return best;
    }

    function injectMonitorStyle() {
      if (styleInjected || !document.head) return;
      styleInjected = true;
      var style = document.createElement('style');
      style.id = 'jav-monitor-style';
      style.textContent =
        'html, body { background: #000 !important; overflow: hidden !important; }' +
        '.jav-monitor-video {' +
        '  position: fixed !important; inset: 0 !important;' +
        '  width: 100vw !important; height: 100vh !important;' +
        '  max-width: 100vw !important; max-height: 100vh !important;' +
        '  object-fit: contain !important; background: #000 !important;' +
        '  z-index: 2147483640 !important;' +
        '}' +
        '.jav-monitor-video.jav-fit-cover {' +
        '  object-fit: cover !important;' +
        '}' +
        '#jav-monitor-chat-overlay {' +
        '  position: fixed !important; left: 4px !important; right: 4px !important; bottom: 4px !important;' +
        '  max-height: 36vh !important; overflow: hidden !important; pointer-events: none !important;' +
        '  z-index: 2147483645 !important; display: flex; flex-direction: column;' +
        '  justify-content: flex-end; gap: 1px; font-family: sans-serif;' +
        '}' +
        '.jav-chat-line {' +
        '  font-size: clamp(9px, 2.8vw, 12px); line-height: 1.25; color: #FFF5F8;' +
        '  text-shadow: 0 1px 2px #000, 0 0 4px #000, 1px 0 2px #000;' +
        '  white-space: nowrap; overflow: hidden; text-overflow: ellipsis;' +
        '  background: transparent !important;' +
        '}' +
        '.jav-chat-user { color: #F8BBD0; font-weight: 700; margin-right: 4px; }' +
        '.jav-chat-tip { color: #FFE08A; font-weight: 700; }';
      document.head.appendChild(style);
    }

    function ensureChatOverlay() {
      var host = document.documentElement || document.body;
      if (!host) return null;
      var el = document.getElementById('jav-monitor-chat-overlay');
      if (!el) {
        el = document.createElement('div');
        el.id = 'jav-monitor-chat-overlay';
        host.appendChild(el);
      }
      el.style.display = chatOverlayVisible ? 'flex' : 'none';
      return el;
    }

    function extractViewerCountFromDom() {
      try {
        var selectors = [
          '[data-testid*="viewer" i]',
          '[class*="viewer" i]',
          '[class*="audience" i]',
          '[class*="online-users" i]',
          '[class*="users-count" i]',
          '[aria-label*="viewer" i]',
          '[aria-label*="觀眾"]'
        ];
        var nodes = document.querySelectorAll(selectors.join(','));
        for (var i = 0; i < nodes.length && i < 25; i++) {
          var node = nodes[i];
          if (node.closest && node.closest('#jav-monitor-chat-overlay')) continue;
          var txt = (node.innerText || node.textContent || node.getAttribute('aria-label') || '').trim();
          if (!txt || txt.length > 24) continue;
          var m = /(\d[\d.,]*\s*[kKwW萬]?)/.exec(txt);
          if (m) {
            var val = m[1].replace(/\s+/g, '');
            cachedViewers = val;
            return val;
          }
        }
      } catch (e) {}
      return cachedViewers;
    }

    function collectRecentChatMessages() {
      var merged = [];
      var dedup = {};
      function appendUnique(item) {
        if (!item || !item.raw) return;
        var key = (item.author ? (item.author + '|' + item.text) : item.raw).toLowerCase();
        if (dedup[key]) return;
        dedup[key] = true;
        merged.push(item);
      }
      try {
        var nodes = document.querySelectorAll(
          '.messages-list > *, [class*="chat-message" i], [class*="MessageList" i] [class*="message" i], [data-testid*="message" i], [class*="regular-message" i], [class*="tip-message" i]'
        );
        var startIdx = Math.max(0, nodes.length - 16);
        for (var i = startIdx; i < nodes.length; i++) {
          var node = nodes[i];
          if (node.closest && node.closest('#jav-monitor-chat-overlay')) continue;
          if (node.querySelector && node.querySelector('[class*="chat-message" i], [class*="regular-message" i], [class*="tip-message" i]')) continue;
          var raw = (node.innerText || node.textContent || '').replace(/\s+/g, ' ').trim();
          if (!raw || raw.length < 2 || raw.length > 140) continue;
          if (/^(loading|connecting|system|tip menu)$/i.test(raw)) continue;

          var cls = String(node.className || '').toLowerCase();
          var isTip = cls.indexOf('tip') !== -1 || /tipped|tokens|打賞|代幣/i.test(raw);
          var authorEl = node.querySelector && node.querySelector('[class*="user" i], [class*="author" i], [class*="nick" i], strong');
          var author = authorEl ? (authorEl.textContent || '').replace(/\s+/g, ' ').trim() : '';
          var bodyText = raw;
          if (author && raw.indexOf(author) === 0 && raw.length > author.length + 1) {
            bodyText = raw.slice(author.length).replace(/^[\s:：]+/, '').trim();
          } else {
            author = '';
          }
          appendUnique({ author: author, text: bodyText, raw: raw, isTip: isTip });
        }
      } catch (e) {}
      for (var w = 0; w < wsChatMessages.length; w++) {
        appendUnique(wsChatMessages[w]);
      }
      return merged.slice(-4);
    }

    function refreshChatOverlay() {
      var overlay = ensureChatOverlay();
      if (!overlay) return;
      if (!chatOverlayVisible) return;
      var items = collectRecentChatMessages();
      var sig = items.map(function(m) { return m.raw; }).join('\n');
      if (sig === lastChatSignature) return;
      lastChatSignature = sig;

      while (overlay.firstChild) {
        overlay.removeChild(overlay.firstChild);
      }
      for (var i = 0; i < items.length; i++) {
        var item = items[i];
        var line = document.createElement('div');
        line.className = item.isTip ? 'jav-chat-line jav-chat-tip' : 'jav-chat-line';
        if (item.author) {
          var userSpan = document.createElement('span');
          userSpan.className = 'jav-chat-user';
          userSpan.textContent = item.author + ':';
          line.appendChild(userSpan);
          line.appendChild(document.createTextNode(item.text));
        } else {
          line.textContent = item.raw;
        }
        overlay.appendChild(line);
      }
    }

    function applyAudioRouting(video) {
      if (!video) return;
      video.playsInline = true;
      video.autoplay = true;
      if (desiredMuted) {
        video.muted = true;
        video.volume = 0;
        if (gainNode && interactiveCtx) {
          try { gainNode.gain.setValueAtTime(0, interactiveCtx.currentTime); } catch (e) {}
        }
        return;
      }

      try {
        var Ctx = window.AudioContext || window.webkitAudioContext;
        if (Ctx && !interactiveCtx) {
          interactiveCtx = new Ctx({ latencyHint: 'interactive' });
        }
        if (interactiveCtx && connectedVideo !== video) {
          var src = interactiveCtx.createMediaElementSource(video);
          gainNode = interactiveCtx.createGain();
          src.connect(gainNode);
          gainNode.connect(interactiveCtx.destination);
          connectedVideo = video;
        }
        if (interactiveCtx && interactiveCtx.state === 'suspended') {
          interactiveCtx.resume().catch(function() {});
        }
        if (gainNode && interactiveCtx) {
          gainNode.gain.setValueAtTime(1, interactiveCtx.currentTime);
        }
      } catch (e) {}
      video.muted = false;
      video.volume = 1;
    }

    function detectRoomState(video, appendAgeMs) {
      if (cachedRoomStatus === 'off' || cachedRoomStatus === 'offline' || cachedRoomStatus === 'idle' || cachedRoomStatus === 'away') {
        return { label: '離線', isNonPublic: true };
      }
      if (cachedRoomStatus === 'p2p' || cachedRoomStatus === 'p2pvoice') {
        return { label: '一對一', isNonPublic: true };
      }
      if (cachedRoomStatus === 'private' || cachedRoomStatus === 'virtualprivate' || cachedRoomStatus === 'groupshow' || cachedRoomStatus === 'ticketshow') {
        return { label: '私密', isNonPublic: true };
      }
      if (video && video.videoWidth > 0 && video.videoHeight > 0 && Math.min(video.videoWidth, video.videoHeight) <= 200) {
        return { label: '私密', isNonPublic: true };
      }
      if (video && video.videoWidth > 0 && video.videoHeight > 0 && !video.paused && (appendAgeMs < 0 || appendAgeMs < 10000)) {
        return { label: '直播中', isNonPublic: false };
      }
      if (!video || video.paused || video.readyState < 2 || appendAgeMs >= 6000) {
        var bodyText = (document.body && document.body.innerText) ? document.body.innerText.slice(0, 1400) : '';
        if (/private|p2p|exclusive|ticket\s*show|group\s*show|spy|私密|一對一|門票|專享|vip/i.test(bodyText)) {
          return { label: '私密', isNonPublic: true };
        }
        if (/offline|not\s+online|is\s+offline|離線|目前不在線|已下播/i.test(bodyText)) {
          return { label: '離線', isNonPublic: true };
        }
        if (/18\+|enter|我已滿|同意/i.test(bodyText)) {
          try {
            var btns = document.querySelectorAll('button, a');
            for (var i = 0; i < btns.length && i < 20; i++) {
              var t = (btns[i].textContent || '').trim();
              if (/^(enter|i agree|進入|同意|我已滿18)/i.test(t)) {
                btns[i].click();
                break;
              }
            }
          } catch (e) {}
        }
      }
      return { label: '連線中', isNonPublic: false };
    }

    function applyVideoFit(video) {
      if (!video) return;
      if (!manualZoom && desiredVideoFit === 'cover') {
        video.classList.add('jav-fit-cover');
      } else {
        video.classList.remove('jav-fit-cover');
      }
      video.style.setProperty('object-position', desiredPosX + '% ' + desiredPosY + '%', 'important');
      video.style.setProperty('transform-origin', desiredPosX + '% ' + desiredPosY + '%', 'important');
      video.style.setProperty('transform', manualZoom ? 'scale(' + manualZoom + ')' : 'none', 'important');
    }

    window.__javMonitorCtrl = {
      setMuted: function(muted) {
        desiredMuted = !!muted;
        var v = findPrimaryVideo();
        applyAudioRouting(v);
      },
      setVideoFit: function(fit) {
        desiredVideoFit = (fit === 'cover') ? 'cover' : 'contain';
        var v = findPrimaryVideo();
        applyVideoFit(v);
      },
      setVideoPosition: function(xPct, yPct, zoom) {
        manualZoom = Number(zoom) || 0;
        var x = Number(xPct);
        var y = Number(yPct);
        if (isFinite(x)) desiredPosX = Math.max(0, Math.min(100, x));
        if (isFinite(y)) desiredPosY = Math.max(0, Math.min(100, y));
        var v = findPrimaryVideo();
        applyVideoFit(v);
      },
      setChatVisible: function(visible) {
        chatOverlayVisible = !!visible;
        var overlay = ensureChatOverlay();
        if (overlay && chatOverlayVisible) {
          lastChatSignature = '';
          refreshChatOverlay();
        }
      },
      tickAndReport: function() {
        injectMonitorStyle();
        var v = findPrimaryVideo();
        if (v) {
          if (!v.classList.contains('jav-monitor-video')) {
            var prev = document.querySelectorAll('video.jav-monitor-video');
            for (var i = 0; i < prev.length; i++) prev[i].classList.remove('jav-monitor-video');
            v.classList.add('jav-monitor-video');
          }
          applyVideoFit(v);
          applyAudioRouting(v);
          if (v.paused && v.readyState >= 2) {
            try { v.play().catch(function() {}); } catch (e) {}
          }
        }
        refreshChatOverlay();
        var viewers = extractViewerCountFromDom();
        var appendAge = (window.__javStripchatMse && window.__javStripchatMse.lastAppendAgeMs)
          ? window.__javStripchatMse.lastAppendAgeMs() : -1;
        var sentCount = (window.__javStripchatMse && window.__javStripchatMse.getSentMediaCount)
          ? window.__javStripchatMse.getSentMediaCount() : 0;
        var stateInfo = detectRoomState(v, appendAge);
        return JSON.stringify({
          mseReady: !!(window.__javStripchatMse && window.__javStripchatMse.isReady()),
          hasSentMedia: !!(window.__javStripchatMse && window.__javStripchatMse.hasSentMedia()),
          videoWidth: v ? (v.videoWidth || 0) : 0,
          videoHeight: v ? (v.videoHeight || 0) : 0,
          paused: v ? !!v.paused : true,
          readyState: v ? (v.readyState || 0) : 0,
          playbackTime: v ? v.currentTime : null,
          pageUrl: location.href,
          roomState: stateInfo.label,
          isNonPublic: !!stateInfo.isNonPublic,
          lastAppendAgeMs: appendAge,
          sentMediaCount: sentCount,
          roomStatusRaw: cachedRoomStatus,
          viewers: viewers
        });
      }
    };
  } catch (e) {}
})();
    """.trimIndent()
}
