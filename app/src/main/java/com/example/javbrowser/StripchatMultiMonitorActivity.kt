package com.example.javbrowser

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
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

    private data class M3u8Variant(
        val extLine: String,
        val uriLine: String,
        val shortSide: Int,
        val originalOrder: Int,
    )

    private class MonitorSlot(
        val index: Int,
        var target: SlotTarget,
        val container: FrameLayout,
        val webView: WebView,
        val tvBadge: TextView,
        val slotActionBar: LinearLayout,
        val btnMute: TextView,
        val btnRecord: TextView,
        val btnZoom: TextView,
        val btnReload: TextView,
        val btnSwitch: TextView,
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
        var nonPublicStreak: Int = 0
        var lastObservedSentMediaCount: Int = 0
        var lastMediaProgressAtMs: Long = 0L
        var waitingPublicReason: String = ""
    }

    private val recordingStore by lazy { StripchatStreamRecordingStore.getInstance(applicationContext) }
    private val blockList by lazy { AdFilterRules(this).getCommonBlockList().toSet() }
    private val privacySettings by lazy { PrivacySettings(this) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val slots = mutableListOf<MonitorSlot>()

    private val hlsClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private lateinit var gridContainer: LinearLayout
    private lateinit var topRow: LinearLayout
    private lateinit var bottomRow: LinearLayout
    private lateinit var floatingTopBar: LinearLayout
    private lateinit var btnCornerMenu: TextView
    private lateinit var privacyBackdropView: View
    private lateinit var tvHeaderStatus: TextView
    private lateinit var btnLayoutToggle: Button
    private lateinit var btnPageToggle: Button
    private lateinit var btnBatchRecord: Button
    private lateinit var btnPrivacy: Button
    private lateinit var btnChatToggle: Button
    private lateinit var btnMuteAll: Button

    // 2 = 2 格分割，4 = 4 格分割
    private var gridMode: Int = 4
    private var currentPage: Int = 0
    private var focusedSlotIndex: Int = -1
    private var activeSlotMenuIndex: Int = -1
    private var controlsVisible: Boolean = false
    private var chatOverlayVisible: Boolean = true
    private var isFinishingExit: Boolean = false

    private var privacyDialog: Dialog? = null
    private var privacyHidePinRunnable: Runnable? = null

    private val autoHideControlsRunnable = Runnable {
        hideTransientControls()
    }

    private val telemetryRunnable = object : Runnable {
        override fun run() {
            if (isDestroyed || isFinishing || isFinishingExit) return
            pollAllSlotTelemetry()
            mainHandler.postDelayed(this, TELEMETRY_INTERVAL_MS)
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

        val urls = intent.getStringArrayListExtra(EXTRA_URLS).orEmpty()
        val titles = intent.getStringArrayListExtra(EXTRA_TITLES).orEmpty()
        val targets = urls.mapIndexedNotNull { idx, rawUrl ->
            val url = rawUrl.trim()
            if (url.isBlank()) return@mapIndexedNotNull null
            val username = extractStripchatUsername(url) ?: "主播${idx + 1}"
            val label = titles.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: username
            SlotTarget(url = url, title = label, username = username)
        }.distinctBy { it.username.lowercase(Locale.US) }
            .take(StripchatStreamRecordingStore.MAX_CONCURRENT_MULTI_SESSIONS)

        if (targets.isEmpty()) {
            Toast.makeText(this, "沒有可監看的 Stripchat 主播", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        gridMode = if (targets.size <= 2) 2 else 4
        buildRootUi(targets)
        applyGridLayout()

        // 錯開 450ms 依序載入，避免多 WebView 同時解析 JS 搶主執行緒
        slots.forEachIndexed { idx, slot ->
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed && !isFinishingExit) {
                    slot.webView.loadUrl(slot.target.url)
                }
            }, idx * STAGGER_LOAD_MS)
        }

        mainHandler.postDelayed(telemetryRunnable, TELEMETRY_INTERVAL_MS)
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

        // 100% 滿版分割畫面容器（不留多餘邊距）
        gridContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, 0)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        gridContainer.addView(topRow)
        gridContainer.addView(bottomRow)
        root.addView(gridContainer)

        // 建立各工位格子
        targets.forEachIndexed { idx, target ->
            val slot = createMonitorSlot(idx, target)
            slots.add(slot)
            if (idx < 2) {
                topRow.addView(slot.container)
            } else {
                bottomRow.addView(slot.container)
            }
        }

        // 頂部極簡浮動工具列（預設隱藏，懸浮覆蓋在頂層，不擠壓畫面）
        floatingTopBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#CC12161C"))
            setPadding(dp(6), dp(3), dp(44), dp(3))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(38),
                Gravity.TOP
            )
        }

        val btnBack = createHeaderButton("←", "#2A303B") {
            handleExitRequest()
        }
        floatingTopBar.addView(btnBack)

        tvHeaderStatus = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(6), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        floatingTopBar.addView(tvHeaderStatus)

        btnLayoutToggle = createHeaderButton(if (gridMode == 2) "2格" else "4格", "#1E88E5") {
            if (slots.size <= 2) {
                Toast.makeText(this, "目前僅 ${slots.size} 路畫面", Toast.LENGTH_SHORT).show()
                return@createHeaderButton
            }
            focusedSlotIndex = -1
            gridMode = if (gridMode == 4) 2 else 4
            currentPage = 0
            applyGridLayout()
            scheduleAutoHideControls()
        }
        if (targets.size <= 2) {
            btnLayoutToggle.visibility = View.GONE
        }
        floatingTopBar.addView(btnLayoutToggle)

        btnPageToggle = createHeaderButton("1/2", "#455A64") {
            focusedSlotIndex = -1
            currentPage = if (currentPage == 0) 1 else 0
            applyGridLayout()
            scheduleAutoHideControls()
        }
        btnPageToggle.visibility = View.GONE
        floatingTopBar.addView(btnPageToggle)

        btnBatchRecord = createHeaderButton("●全錄", "#D32F2F") {
            toggleBatchRecording()
            scheduleAutoHideControls()
        }
        floatingTopBar.addView(btnBatchRecord)

        btnPrivacy = createHeaderButton("◼隱私", "#263238") {
            hideTransientControls()
            requestPrivacyMode()
        }
        floatingTopBar.addView(btnPrivacy)

        btnChatToggle = createHeaderButton("💬", "#00897B") {
            chatOverlayVisible = !chatOverlayVisible
            slots.forEach { applySlotChatVisibility(it) }
            updateHeaderControls()
            scheduleAutoHideControls()
        }
        floatingTopBar.addView(btnChatToggle)

        btnMuteAll = createHeaderButton("🔇", "#37474F") {
            muteAllSlots()
            Toast.makeText(this, "已切換為全靜音", Toast.LENGTH_SHORT).show()
            scheduleAutoHideControls()
        }
        floatingTopBar.addView(btnMuteAll)

        root.addView(floatingTopBar)

        // 右上角極小半透明控制膠囊（平時僅占 24dp 高度，長按秒進黑幕隱私）
        btnCornerMenu = TextView(this).apply {
            text = "☰"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), 0, dp(8), 0)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#8812161C"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                dp(24),
                Gravity.TOP or Gravity.END
            ).apply {
                setMargins(0, dp(4), dp(4), 0)
            }
            setOnClickListener {
                if (controlsVisible) {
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

    private fun createHeaderButton(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            isAllCaps = false
            isSingleLine = true
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(5).toFloat()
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
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }

        val webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        configureSlotWebView(index, webView)
        container.addView(webView)

        // 左上極簡單行角標（不遮擋畫面，顯示 主播名 · 畫質 · 👁 人數）
        val tvBadge = TextView(this).apply {
            text = "${target.username} · 載入中"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(5), dp(1), dp(5), dp(1))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#77000000"))
                cornerRadius = dp(4).toFloat()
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

        // 底部中央浮動迷你按鈕膠囊（預設隱藏，輕點該格才浮出，3.8秒後自動消失）
        val slotActionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(3), dp(4), dp(3))
            visibility = View.GONE
            isClickable = true
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#BA12161C"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#33FFFFFF"))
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
        val btnReload = createSlotIconButton("↻", first = false)
        val btnSwitch = createSlotIconButton("⇄", first = false)

        slotActionBar.addView(btnMute)
        slotActionBar.addView(btnRecord)
        slotActionBar.addView(btnZoom)
        slotActionBar.addView(btnReload)
        slotActionBar.addView(btnSwitch)
        container.addView(slotActionBar)

        val slot = MonitorSlot(
            index = index,
            target = target,
            container = container,
            webView = webView,
            tvBadge = tvBadge,
            slotActionBar = slotActionBar,
            btnMute = btnMute,
            btnRecord = btnRecord,
            btnZoom = btnZoom,
            btnReload = btnReload,
            btnSwitch = btnSwitch,
        )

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
        btnReload.setOnClickListener {
            reloadSlot(slot)
            scheduleAutoHideControls()
        }
        btnSwitch.setOnClickListener {
            mainHandler.removeCallbacks(autoHideControlsRunnable)
            showSwitchChannelDialog(slot)
        }

        // 輕點 WebView 喚出/收合該格控制列與頂部懸浮條（一律回傳 false，不攔截網頁自身互動）
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var downTime = 0L
        webView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downTime = System.currentTimeMillis()
                }
                MotionEvent.ACTION_UP -> {
                    val elapsed = System.currentTimeMillis() - downTime
                    val dx = abs(event.x - downX)
                    val dy = abs(event.y - downY)
                    if (elapsed < 260L && dx <= touchSlop && dy <= touchSlop) {
                        if (controlsVisible && activeSlotMenuIndex == slot.index) {
                            hideTransientControls()
                        } else {
                            showTransientControls(slot.index)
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
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#38FFFFFF"))
                cornerRadius = dp(13).toFloat()
            }
            val lp = LinearLayout.LayoutParams(dp(28), dp(26)).apply {
                if (!first) marginStart = dp(4)
            }
            layoutParams = lp
        }
    }

    private fun showTransientControls(slotIndex: Int) {
        controlsVisible = true
        activeSlotMenuIndex = slotIndex
        floatingTopBar.visibility = View.VISIBLE
        slots.forEach { slot ->
            slot.slotActionBar.visibility = if (slot.index == slotIndex) View.VISIBLE else View.GONE
        }
        scheduleAutoHideControls()
    }

    private fun hideTransientControls() {
        mainHandler.removeCallbacks(autoHideControlsRunnable)
        controlsVisible = false
        activeSlotMenuIndex = -1
        floatingTopBar.visibility = View.GONE
        slots.forEach { slot ->
            slot.slotActionBar.visibility = View.GONE
        }
    }

    private fun scheduleAutoHideControls() {
        mainHandler.removeCallbacks(autoHideControlsRunnable)
        mainHandler.postDelayed(autoHideControlsRunnable, AUTO_HIDE_CONTROLS_MS)
    }

    private fun configureSlotWebView(slotIndex: Int, webView: WebView) {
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
                buildDocumentStartScript(),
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
                if (request.method.equals("GET", ignoreCase = true) && looksLikeM3u8PlaylistUrl(url)) {
                    interceptAndFilterM3u8(url, request.requestHeaders)?.let { return it }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val slot = slots.getOrNull(slotIndex) ?: return
                applySlotControlScript(slot)
                applySlotChatVisibility(slot)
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
                    filterMasterM3u8To720Plus(bodyText, url)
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

    private fun filterMasterM3u8To720Plus(rawText: String, sourceUrl: String): String {
        if (!rawText.contains("#EXT-X-STREAM-INF")) return rawText
        val lines = rawText.split(Regex("\r?\n"))
        val headerLines = mutableListOf<String>()
        val variants = mutableListOf<M3u8Variant>()

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                var uriLine = ""
                var j = i + 1
                while (j < lines.size) {
                    val candidate = lines[j].trim()
                    if (candidate.isNotEmpty() && !candidate.startsWith("#")) {
                        uriLine = lines[j]
                        i = j
                        break
                    }
                    if (candidate.startsWith("#EXT-")) {
                        i = j - 1
                        break
                    }
                    j++
                }
                if (uriLine.isNotEmpty()) {
                    variants.add(
                        M3u8Variant(
                            extLine = line,
                            uriLine = uriLine,
                            shortSide = parseM3u8VariantShortSide(line, uriLine),
                            originalOrder = variants.size,
                        )
                    )
                }
            } else {
                headerLines.add(line)
            }
            i++
        }

        if (variants.size <= 1) return rawText

        val hdVariants = variants
            .filter { it.shortSide >= 720 }
            .sortedWith(compareByDescending<M3u8Variant> { it.shortSide }.thenBy { it.originalOrder })

        val kept = if (hdVariants.isNotEmpty()) {
            hdVariants
        } else {
            listOf(variants.maxByOrNull { it.shortSide } ?: variants.first())
        }

        Log.i(
            "MultiMonitor720",
            "Filtered master m3u8 variants ${variants.size}->${kept.size} kept=${kept.map { it.shortSide }} url=$sourceUrl"
        )

        val out = ArrayList<String>(headerLines.size + kept.size * 2)
        out.addAll(headerLines)
        kept.forEach { variant ->
            out.add(variant.extLine)
            out.add(variant.uriLine)
        }
        return out.joinToString("\n")
    }

    private fun parseM3u8VariantShortSide(extLine: String, uriLine: String): Int {
        val resMatch = Regex("""RESOLUTION\s*=\s*(\d+)\s*x\s*(\d+)""", RegexOption.IGNORE_CASE).find(extLine)
        if (resMatch != null) {
            val w = resMatch.groupValues[1].toIntOrNull() ?: 0
            val h = resMatch.groupValues[2].toIntOrNull() ?: 0
            if (w > 0 && h > 0) return minOf(w, h)
        }
        val nameMatch = Regex("""NAME\s*=\s*"?(\d{3,4})p""", RegexOption.IGNORE_CASE).find(extLine)
        if (nameMatch != null) {
            nameMatch.groupValues[1].toIntOrNull()?.let { return it }
        }
        val uriMatch = Regex("""[_/-](\d{3,4})p(?:\D|$)""", RegexOption.IGNORE_CASE).find(uriLine)
        if (uriMatch != null) {
            uriMatch.groupValues[1].toIntOrNull()?.let { return it }
        }
        return 0
    }

    private fun applyGridLayout() {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        if (focusedSlotIndex in slots.indices) {
            val focused = slots[focusedSlotIndex]
            val inTop = focusedSlotIndex < 2
            topRow.visibility = if (inTop) View.VISIBLE else View.GONE
            bottomRow.visibility = if (!inTop) View.VISIBLE else View.GONE
            topRow.orientation = LinearLayout.HORIZONTAL
            bottomRow.orientation = LinearLayout.HORIZONTAL
            slots.forEach { slot ->
                slot.container.visibility = if (slot === focused) View.VISIBLE else View.GONE
                val lp = slot.container.layoutParams as LinearLayout.LayoutParams
                lp.width = 0
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                lp.weight = 1f
                slot.container.layoutParams = lp
            }
            updateHeaderControls()
            slots.forEach(::refreshSlotChrome)
            return
        }

        if (gridMode == 2) {
            val startIdx = if (slots.size > 2 && currentPage == 1) 2 else 0
            val showTop = startIdx == 0
            topRow.visibility = if (showTop) View.VISIBLE else View.GONE
            bottomRow.visibility = if (!showTop) View.VISIBLE else View.GONE

            val rowOrientation = if (isLandscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            topRow.orientation = rowOrientation
            bottomRow.orientation = rowOrientation

            slots.forEach { slot ->
                val inVisibleRow = (slot.index < 2 && showTop) || (slot.index >= 2 && !showTop)
                slot.container.visibility = if (inVisibleRow) View.VISIBLE else View.GONE
                val lp = slot.container.layoutParams as LinearLayout.LayoutParams
                if (isLandscape) {
                    lp.width = 0
                    lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                } else {
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                    lp.height = 0
                }
                lp.weight = 1f
                slot.container.layoutParams = lp
            }
        } else {
            // 4 格 2x2 配置
            topRow.orientation = LinearLayout.HORIZONTAL
            bottomRow.orientation = LinearLayout.HORIZONTAL
            topRow.visibility = View.VISIBLE
            bottomRow.visibility = if (slots.size > 2) View.VISIBLE else View.GONE

            slots.forEach { slot ->
                slot.container.visibility = View.VISIBLE
                val lp = slot.container.layoutParams as LinearLayout.LayoutParams
                lp.width = 0
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                lp.weight = 1f
                slot.container.layoutParams = lp
            }
        }

        updateHeaderControls()
        slots.forEach(::refreshSlotChrome)
    }

    private fun toggleSlotZoom(slot: MonitorSlot) {
        focusedSlotIndex = if (focusedSlotIndex == slot.index) -1 else slot.index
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
        slot.mseReady = false
        slot.viewerCount = ""
        slot.roomState = "重載"
        refreshSlotChrome(slot)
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
                "已啟動 $startedNow 路 720p+ 無損直錄"
            waitingInit > 0 ->
                "串流初始化中，就緒後將自動開始 $waitingInit 路錄影"
            else ->
                "目前無可啟動之錄影工位"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun beginSlotRecording(slot: MonitorSlot, manualTrigger: Boolean): Boolean {
        if (slot.isRecording) return true
        if (!slot.mseReady) {
            slot.pendingAutoRecord = true
            refreshSlotChrome(slot)
            if (manualTrigger) {
                Toast.makeText(this, "${slot.target.username} 等待串流就緒後自動開錄", Toast.LENGTH_SHORT).show()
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
        slot.nonPublicStreak = 0
        slot.lastObservedSentMediaCount = 0
        slot.lastMediaProgressAtMs = slot.recordStartedAtMs
        slot.webView.evaluateJavascript(
            "window.__javStripchatMse && window.__javStripchatMse.start($sessionId);",
            null
        )
        ensureKeepAliveService()
        refreshSlotChrome(slot)
        updateHeaderControls()
        return true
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
        slot.nonPublicStreak = 0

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

    private fun pollAllSlotTelemetry() {
        val now = System.currentTimeMillis()
        slots.forEach { slot ->
            slot.webView.evaluateJavascript(
                "(function(){return window.__javMonitorCtrl ? window.__javMonitorCtrl.tickAndReport() : null;})();"
            ) { raw ->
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
                slot.viewerCount = parsed.optString("viewers", "")

                val isNonPublic = parsed.optBoolean("isNonPublic", false)
                val lastAppendAgeMs = parsed.optLong("lastAppendAgeMs", -1L)
                val sentMediaCount = parsed.optInt("sentMediaCount", 0)

                if (slot.isRecording) {
                    if (sentMediaCount > slot.lastObservedSentMediaCount) {
                        slot.lastObservedSentMediaCount = sentMediaCount
                        slot.lastMediaProgressAtMs = now
                    }
                    val stalledByState = isNonPublic && (lastAppendAgeMs < 0L || lastAppendAgeMs >= 4500L)
                    if (stalledByState) {
                        slot.nonPublicStreak++
                    } else {
                        slot.nonPublicStreak = 0
                    }

                    val recordingAgeMs = now - slot.recordStartedAtMs
                    val mediaIdleMs = if (slot.lastMediaProgressAtMs > 0L) now - slot.lastMediaProgressAtMs else 0L

                    if (slot.nonPublicStreak >= 3) {
                        val stateLabel = slot.roomState.ifBlank { "非公開" }
                        stopSlotRecording(
                            slot,
                            asyncFinalize = true,
                            keepWaitingForPublic = true,
                            waitingReason = "${stateLabel}待機"
                        )
                        Toast.makeText(
                            this,
                            "${slot.target.username} 進入${stateLabel}，已自動存檔並轉待機續錄",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@evaluateJavascript
                    } else if (recordingAgeMs >= 15_000L && mediaIdleMs >= 20_000L) {
                        stopSlotRecording(
                            slot,
                            asyncFinalize = true,
                            keepWaitingForPublic = true,
                            waitingReason = "等待公開"
                        )
                        Toast.makeText(
                            this,
                            "${slot.target.username} 串流中斷，已自動存檔並轉待機續錄",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@evaluateJavascript
                    }
                } else if (slot.pendingAutoRecord) {
                    val canResumePublic = slot.mseReady &&
                        !isNonPublic &&
                        slot.videoWidth > 0 &&
                        slot.videoHeight > 0 &&
                        lastAppendAgeMs in 0L..8000L
                    if (canResumePublic) {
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
                    }
                }

                refreshSlotChrome(slot)
            }
        }
        updateHeaderControls()
    }

    /**
     * 開啟單格快速換台對話框，依 Stripchat 即時開播快取優先排序，僅替換當前格位不中斷其餘畫面。
     */
    private fun showSwitchChannelDialog(slot: MonitorSlot) {
        val favorites = FavoritesManager(this).getFavorites()
            .filter { it.url.contains("stripchat.com", ignoreCase = true) }
            .distinctBy { (extractStripchatUsername(it.url) ?: it.url).lowercase(Locale.US) }

        if (favorites.isEmpty()) {
            Toast.makeText(this, "書籤內沒有可切換的 Stripchat 主播", Toast.LENGTH_SHORT).show()
            applyImmersiveFullscreen()
            return
        }

        val cacheRoot = runCatching {
            val raw = getSharedPreferences("stripchat_live_status_cache", MODE_PRIVATE)
                .getString("entries_v4", "{}") ?: "{}"
            JSONObject(raw)
        }.getOrNull() ?: JSONObject()

        val occupiedSlotByUser = HashMap<String, Int>()
        slots.forEach { s ->
            occupiedSlotByUser[s.target.username.lowercase(Locale.US)] = s.index
        }

        data class SwitchCandidate(
            val target: SlotTarget,
            val status: String,
            val roomStatus: String,
            val occupiedIndex: Int?,
            val sortRank: Int,
        )

        val candidates = favorites.map { item ->
            val username = extractStripchatUsername(item.url) ?: item.url
            val label = item.title.ifBlank { username }
            val info = cacheRoot.optJSONObject(item.url)
            val status = info?.optString("status").orEmpty()
            val roomStatus = info?.optString("roomStatus").orEmpty().lowercase(Locale.US)
            val occupiedIdx = occupiedSlotByUser[username.lowercase(Locale.US)]

            val rank = when {
                occupiedIdx != null -> 4
                status == "LIVE" && (roomStatus.isBlank() || roomStatus == "public") -> 0
                status == "LIVE" -> 1
                status.isBlank() -> 2
                else -> 3
            }
            SwitchCandidate(
                target = SlotTarget(url = item.url, title = label, username = username),
                status = status,
                roomStatus = roomStatus,
                occupiedIndex = occupiedIdx,
                sortRank = rank,
            )
        }.sortedWith(compareBy<SwitchCandidate> { it.sortRank }.thenBy { it.target.username.lowercase(Locale.US) })

        val labels = candidates.map { c ->
            val prefix = when {
                c.occupiedIndex == slot.index -> "▶ 目前"
                c.occupiedIndex != null -> "📺 第${c.occupiedIndex + 1}格"
                c.status == "LIVE" && (c.roomStatus.isBlank() || c.roomStatus == "public") -> "🔴 LIVE"
                c.status == "LIVE" -> "🟡 私密/付費"
                c.status == "OFFLINE" -> "⚪ 離線"
                else -> "❔ 未查詢"
            }
            "$prefix · ${c.target.username}"
        }.toTypedArray()

        val dialog = AlertDialog.Builder(this)
            .setTitle("換台 · 第 ${slot.index + 1} 格 (${slot.target.username})")
            .setItems(labels) { _, which ->
                val chosen = candidates.getOrNull(which) ?: return@setItems
                switchSlotToTarget(slot, chosen.target, chosen.occupiedIndex)
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnDismissListener {
            applyImmersiveFullscreen()
            if (controlsVisible) scheduleAutoHideControls()
        }
        dialog.show()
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
        slot.mseReady = false
        slot.videoWidth = 0
        slot.videoHeight = 0
        slot.viewerCount = ""
        slot.roomState = "切換中"
        slot.lastAppendHasData = false
        slot.nonPublicStreak = 0
        slot.lastObservedSentMediaCount = 0
        slot.lastMediaProgressAtMs = 0L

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

    private fun applySlotChatVisibility(slot: MonitorSlot) {
        slot.webView.evaluateJavascript(
            "window.__javMonitorCtrl && window.__javMonitorCtrl.setChatVisible($chatOverlayVisible);",
            null
        )
    }

    private fun refreshSlotChrome(slot: MonitorSlot) {
        val borderColor = when {
            slot.isRecording -> "#E53935"
            slot.pendingAutoRecord -> "#FB8C00"
            !slot.isMuted -> "#00ACC1"
            else -> "#1C2228"
        }
        val borderWidth = if (slot.isRecording || !slot.isMuted || slot.pendingAutoRecord) dp(1) else dp(1)
        slot.container.setPadding(borderWidth, borderWidth, borderWidth, borderWidth)
        slot.container.background = GradientDrawable().apply {
            setColor(Color.BLACK)
            setStroke(
                if (slot.isRecording || !slot.isMuted || slot.pendingAutoRecord) dp(2) else dp(1),
                Color.parseColor(borderColor)
            )
        }

        val recPrefix = when {
            slot.isRecording && slot.recordStartedAtMs > 0L -> {
                val sec = ((System.currentTimeMillis() - slot.recordStartedAtMs) / 1000L).coerceAtLeast(0L)
                String.format(Locale.US, "●%02d:%02d ", sec / 60L, sec % 60L)
            }
            slot.isRecording -> "● "
            slot.pendingAutoRecord -> "⏳ "
            else -> ""
        }
        val resText = when {
            slot.pendingAutoRecord && !slot.isRecording && slot.waitingPublicReason.isNotBlank() ->
                slot.waitingPublicReason
            slot.videoWidth > 0 && slot.videoHeight > 0 ->
                "${minOf(slot.videoWidth, slot.videoHeight)}p"
            else ->
                slot.roomState.ifBlank { "連線中" }
        }
        val viewerSuffix = if (slot.viewerCount.isNotBlank()) " · 👁 ${slot.viewerCount}" else ""
        slot.tvBadge.text = "$recPrefix${slot.target.username} · $resText$viewerSuffix"
        slot.tvBadge.setTextColor(
            Color.parseColor(
                when {
                    slot.isRecording -> "#FF8A80"
                    slot.pendingAutoRecord -> "#FFCC80"
                    else -> "#FFFFFF"
                }
            )
        )

        slot.btnMute.text = if (slot.isMuted) "🔇" else "🔊"
        (slot.btnMute.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (slot.isMuted) "#38FFFFFF" else "#CC00838F")
        )

        slot.btnRecord.text = when {
            slot.isRecording -> "■"
            slot.pendingAutoRecord -> "⏳"
            else -> "●"
        }
        (slot.btnRecord.background as? GradientDrawable)?.setColor(
            Color.parseColor(
                when {
                    slot.isRecording -> "#E53935"
                    slot.pendingAutoRecord -> "#FB8C00"
                    else -> "#38FFFFFF"
                }
            )
        )

        val isFocused = focusedSlotIndex == slot.index
        slot.btnZoom.text = if (isFocused) "縮" else "⛶"
        (slot.btnZoom.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (isFocused) "#CC1E88E5" else "#38FFFFFF")
        )
    }

    private fun updateHeaderControls() {
        val activeRecCount = slots.count { it.isRecording || it.pendingAutoRecord }
        val gridLabel = if (focusedSlotIndex in slots.indices) {
            "#${focusedSlotIndex + 1}"
        } else if (gridMode == 2) {
            "2格"
        } else {
            "4格"
        }
        tvHeaderStatus.text = "${slots.size}路($gridLabel) · 錄$activeRecCount"

        btnLayoutToggle.text = if (gridMode == 4) "2格" else "4格"
        val showPageBtn = (focusedSlotIndex !in slots.indices) && gridMode == 2 && slots.size > 2
        btnPageToggle.visibility = if (showPageBtn) View.VISIBLE else View.GONE
        btnPageToggle.text = "${currentPage + 1}/2"

        if (activeRecCount > 0) {
            btnBatchRecord.text = "■停($activeRecCount)"
            (btnBatchRecord.background as? GradientDrawable)?.setColor(Color.parseColor("#B71C1C"))
            btnCornerMenu.text = "●$activeRecCount"
            btnCornerMenu.setTextColor(Color.parseColor("#FF8A80"))
        } else {
            btnBatchRecord.text = "●全錄"
            (btnBatchRecord.background as? GradientDrawable)?.setColor(Color.parseColor("#D32F2F"))
            btnCornerMenu.text = "☰"
            btnCornerMenu.setTextColor(Color.WHITE)
        }

        (btnChatToggle.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (chatOverlayVisible) "#00897B" else "#455A64")
        )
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
            setPadding(48, 20, 48, 20)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("設定錄影隱私 PIN")
            .setMessage("設定四位數字。之後觸碰黑色隱私畫面時，必須輸入此 PIN 才能繼續操作。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("儲存並啟用", null)
            .create()
        dialog.setOnShowListener {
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
                setColor(Color.rgb(17, 17, 17))
                cornerRadius = 22f * resources.displayMetrics.density
                setStroke((1f * resources.displayMetrics.density).toInt(), Color.DKGRAY)
            }
        }
        val title = TextView(this).apply {
            text = "輸入四位 PIN 解鎖"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(12, 6, 12, 14)
        }
        val pinDisplay = TextView(this).apply {
            text = "○ ○ ○ ○"
            textSize = 25f
            setTextColor(Color.LTGRAY)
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
                if (error) Color.rgb(239, 83, 80) else Color.LTGRAY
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

        fun numberButton(label: String, action: () -> Unit): Button =
            Button(this).apply {
                text = label
                textSize = 20f
                setTextColor(Color.WHITE)
                minWidth = 0
                minHeight = 0
                backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(35, 35, 35))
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
        pinGrid.addView(numberButton("隱藏") {
            enteredPin.clear()
            updatePinDisplay()
            hidePinPad(pinPanel, dialog)
        })
        pinGrid.addView(numberButton("0") {
            if (enteredPin.length < 4) enteredPin.append('0')
            updatePinDisplay()
            unlockIfValid()
        })
        pinGrid.addView(numberButton("⌫") {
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
        AlertDialog.Builder(this)
            .setTitle("結束多畫面監看")
            .setMessage("目前共有 $activeCount 路正在錄影，確定離開並於背景封裝儲存全部影片？")
            .setPositiveButton("停止並離開") { _, _ ->
                isFinishingExit = true
                stopAllRecordings(asyncFinalize = true)
                Toast.makeText(this, "已停止錄影，背景持續封裝完成後會自動存入影片庫", Toast.LENGTH_LONG).show()
                finish()
            }
            .setNegativeButton("繼續監看", null)
            .show()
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
    private fun buildDocumentStartScript(): String = """
(function() {
  try {
    if (!/(^|\.)stripchat\.com${'$'}/i.test(location.hostname || '')) return;

    var cachedViewers = '';
    var cachedRoomStatus = '';
    var chatOverlayVisible = true;
    var lastChatSignature = '';
    var wsChatMessages = [];
    var wsChatSeenKeys = {};
    var wsChatSeenCount = 0;

    // ---------------------------------------------------------
    // 1. 720p+ Master .m3u8 畫質鎖定 + API 觀眾數旁路讀取
    // ---------------------------------------------------------
    function parseResolutionShortSide(extLine) {
      var m = /RESOLUTION\s*=\s*(\d+)\s*x\s*(\d+)/i.exec(extLine || '');
      if (m) {
        var w = parseInt(m[1], 10) || 0;
        var h = parseInt(m[2], 10) || 0;
        return Math.min(w, h);
      }
      var nm = /NAME\s*=\s*"?(\d{3,4})p/i.exec(extLine || '');
      if (nm) return parseInt(nm[1], 10) || 0;
      return 0;
    }

    function filterMasterM3u8To720Plus(text) {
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
              shortSide: parseResolutionShortSide(line)
            });
          }
        } else {
          headerLines.push(line);
        }
      }
      if (variants.length <= 1) return text;
      var hdVariants = variants.filter(function(v) { return v.shortSide >= 720; });
      var kept = hdVariants.length > 0
        ? hdVariants.slice().sort(function(a, b) { return b.shortSide - a.shortSide; })
        : [variants.slice().sort(function(a, b) { return b.shortSide - a.shortSide; })[0]];
      var out = headerLines.slice();
      for (var k = 0; k < kept.length; k++) {
        out.push(kept[k].ext);
        out.push(kept[k].uri);
      }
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

    function extractChatAndViewersFromObject(obj, depth) {
      if (!obj || typeof obj !== 'object' || depth > 6) return;
      if (Array.isArray(obj)) {
        for (var a = 0; a < obj.length && a < 40; a++) {
          extractChatAndViewersFromObject(obj[a], depth + 1);
        }
        return;
      }
      if (obj.viewersCount != null && !isNaN(Number(obj.viewersCount))) {
        cachedViewers = String(Math.max(0, Math.floor(Number(obj.viewersCount))));
      }
      var rawStatusCandidate = '';
      if (obj.cam && typeof obj.cam.status === 'string') rawStatusCandidate = obj.cam.status;
      else if (obj.model && typeof obj.model.status === 'string') rawStatusCandidate = obj.model.status;
      else if (obj.user && obj.user.user && typeof obj.user.user.status === 'string') rawStatusCandidate = obj.user.user.status;
      else if (typeof obj.status === 'string') rawStatusCandidate = obj.status;
      if (rawStatusCandidate) {
        var stLower = rawStatusCandidate.toLowerCase();
        if (/^(public|private|p2p|p2pvoice|groupshow|ticketshow|virtualprivate|off|offline|idle|away)$/.test(stLower)) {
          cachedRoomStatus = stLower;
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
            if (resp && resp.ok && (looksLikePlaylistUrl(targetUrl) || ct.toLowerCase().indexOf('mpegurl') !== -1)) {
              return resp.clone().text().then(function(rawText) {
                var filtered = filterMasterM3u8To720Plus(rawText);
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
              if (typeof raw === 'string' && (looksLikePlaylistUrl(u) || raw.indexOf('#EXT-X-STREAM-INF') !== -1)) {
                return filterMasterM3u8To720Plus(raw);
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
              if (typeof raw === 'string' && (looksLikePlaylistUrl(u) || raw.indexOf('#EXT-X-STREAM-INF') !== -1)) {
                return filterMasterM3u8To720Plus(raw);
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
        '#jav-monitor-chat-overlay {' +
        '  position: fixed !important; left: 4px !important; right: 4px !important; bottom: 4px !important;' +
        '  max-height: 36vh !important; overflow: hidden !important; pointer-events: none !important;' +
        '  z-index: 2147483645 !important; display: flex; flex-direction: column;' +
        '  justify-content: flex-end; gap: 1px; font-family: sans-serif;' +
        '}' +
        '.jav-chat-line {' +
        '  font-size: clamp(9px, 2.8vw, 12px); line-height: 1.25; color: #ffffff;' +
        '  text-shadow: 0 1px 2px #000, 0 0 4px #000, 1px 0 2px #000;' +
        '  white-space: nowrap; overflow: hidden; text-overflow: ellipsis;' +
        '  background: transparent !important;' +
        '}' +
        '.jav-chat-user { color: #80DEEA; font-weight: 700; margin-right: 4px; }' +
        '.jav-chat-tip { color: #FFD54F; font-weight: 700; }';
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

    window.__javMonitorCtrl = {
      setMuted: function(muted) {
        desiredMuted = !!muted;
        var v = findPrimaryVideo();
        applyAudioRouting(v);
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
