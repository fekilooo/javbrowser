package com.example.javbrowser

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import java.net.URLEncoder
import androidx.appcompat.app.AppCompatActivity
import java.io.ByteArrayInputStream
import java.util.Locale

class MainActivity : LocalizedActivity() {

    private lateinit var webView: WebView
    private var pendingFileChooser: android.webkit.ValueCallback<Array<Uri>>? = null
    private var fileChooserInFlight = false
    private val chooseWebFiles = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        fileChooserInFlight = false
        val callback = pendingFileChooser
        pendingFileChooser = null
        val selected = android.webkit.WebChromeClient.FileChooserParams
            .parseResult(result.resultCode, result.data)
            ?.filter { it.scheme == "content" }?.toTypedArray()?.takeIf { it.isNotEmpty() }
        callback?.onReceiveValue(selected)
    }

    private fun cancelPendingFileChooser() {
        val callback = pendingFileChooser
        pendingFileChooser = null
        callback?.onReceiveValue(null)
    }
    private lateinit var adFilterRules: AdFilterRules
    private lateinit var domainConfig: DomainConfig
    private lateinit var btnPlay: com.google.android.material.button.MaterialButton
    private lateinit var btnHome: com.google.android.material.button.MaterialButton
    private lateinit var btnAddFavorite: com.google.android.material.button.MaterialButton
    private lateinit var btnViewFavorites: com.google.android.material.button.MaterialButton
    private lateinit var btnSettings: com.google.android.material.button.MaterialButton
    private lateinit var btnDownloads: com.google.android.material.button.MaterialButton
    private lateinit var btnCrossSiteSearch: com.google.android.material.button.MaterialButton
    private lateinit var btnJavDbReviews: com.google.android.material.button.MaterialButton
    private lateinit var tvJavDbReviewBadge: android.widget.TextView
    private lateinit var btnCopyPageUrl: com.google.android.material.button.MaterialButton
    private val javDbPrefetchClient by lazy { JavDbNativeClient(this) }
    private val javDbPrefetchExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var javDbPrefetchGen = 0
    private var javDbReviewCountForCode: Pair<String, String>? = null
    private lateinit var progressBar: android.widget.ProgressBar
    private lateinit var favoritesManager: FavoritesManager
    private lateinit var privacySettings: PrivacySettings
    private lateinit var biometricHelper: BiometricHelper
    private var currentVideoUrl: String? = null
    private val supjavMediaResolver by lazy { SupjavMediaResolver(this) { webView.settings.userAgentString } }
    private val supjavPlayerHook by lazy { assets.open("supjav-player-hook.js").bufferedReader(Charsets.UTF_8).use { it.readText() } }
    private val javrateAdLayoutHook by lazy { assets.open("javrate-ad-layout.js").bufferedReader(Charsets.UTF_8).use { it.readText() } }
    private var supjavSelectionGeneration = 0L

    private fun setHomeButtonVisual(isClose: Boolean) {
        btnHome.text = ""
        btnHome.setIconResource(if (isClose) R.drawable.ic_nav_close else R.drawable.ic_nav_home)
        btnHome.iconTint = android.content.res.ColorStateList.valueOf(
            android.graphics.Color.parseColor(if (isClose) "#F8BBD0" else "#FFE4EE")
        )
    }

    private fun setFavoriteButtonVisual(isFavorited: Boolean) {
        btnAddFavorite.text = ""
        btnAddFavorite.setIconResource(
            if (isFavorited) R.drawable.ic_nav_heart_filled else R.drawable.ic_nav_heart_outline
        )
        btnAddFavorite.iconTint = android.content.res.ColorStateList.valueOf(
            android.graphics.Color.parseColor(if (isFavorited) "#FF6B9D" else "#FFE4EE")
        )
    }

    private fun setPlayButtonPlayIcon() {
        btnPlay.text = ""
        btnPlay.setIconResource(R.drawable.ic_nav_play)
        btnPlay.iconTint = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
    }

    private fun setPlayButtonLabel(label: String) {
        btnPlay.icon = null
        btnPlay.text = label
    }

    private fun clearSupjavSource() {
        supjavSelectionGeneration++
        supjavMediaResolver.close()
        currentVideoUrl = null
        currentVideoReferer = null
        btnPlay.visibility = View.GONE
        btnPlay.contentDescription = null
        btnPlay.isEnabled = true
        setPlayButtonPlayIcon()
    }

    private fun resolveSupjavSource(embed: String, label: String) {
        val page = webView.url ?: currentPageUrl
        if (!AdditionalSiteMedia.hostMatches(page, "supjav.com")) return
        clearSupjavSource()
        val generation = supjavSelectionGeneration
        supjavMediaResolver.resolve(embed, page, { media, referer ->
            if (generation == supjavSelectionGeneration && currentPageUrl == page) {
                currentVideoUrl = media
                currentVideoReferer = referer
                btnPlay.contentDescription = LanguageManager.text(this, "播放：$label", "Play: $label")
                showPlayButtonIfAllowed()
            }
        }, {
            if (generation == supjavSelectionGeneration && currentPageUrl == page) {
                Toast.makeText(this, LanguageManager.text(this,
                    "$label 尚未取得影片，請先於網頁播放或完成驗證，也可切換其他 Server。",
                    "$label has no detected video. Play or complete verification on the webpage, or choose another Server."), Toast.LENGTH_LONG).show()
            }
        })
    }
    private val blockedPopupViews = mutableSetOf<WebView>()

    private fun clearBlockedPopupViews() {
        blockedPopupViews.toList().forEach { it.destroy() }
        blockedPopupViews.clear()
    }
    private var currentVideoReferer: String? = null
    private var currentRouEpisodes: List<VideoExtractor.RouVideoEpisode> = emptyList()
    private var currentJavdayEpisodes: List<VideoExtractor.AdditionalVideoEpisode> = emptyList()
    private var pendingHomeClipboardLink: HomeClipboardLink.Match? = null
    private var lastHomeClipboardText = ""
    private var dismissedHomeClipboardUrl: String? = null
    private val homeClipboardListener = android.content.ClipboardManager.OnPrimaryClipChangedListener {
        if (::webView.isInitialized) webView.post { refreshHomeClipboard() }
    }
    private var currentMissAvThumbnailConfig: MissAvThumbnailConfig? = null
    private var currentJableVttUrl: String? = null
    private var isOnJavDbVideoPage = false
    private var isOnJavTrailersVideoPage = false
    private var crossSiteCode: String? = null
    @Volatile private var currentPageUrl: String = ""   // safe to read from background thread
    private var lastStripchatModelUrl: String? = null
    private var videoFoundToastShown = false
    // 全螢幕播放支援
    private var customView: android.view.View? = null
    private var customViewCallback: android.webkit.WebChromeClient.CustomViewCallback? = null
    private lateinit var fullscreenContainer: android.widget.FrameLayout
    private var isStripchatOverlayActive = false
    private var videoProxyServer: VideoProxyServer? = null
    private var cachedBlockList: Set<String> = emptySet()
    @Volatile private var cachedSiteRules: Map<String, SiteAdRuleSet> = emptyMap()
    private var isUnlocked = false
    private var isFreshStart = true
    private val REQUEST_CODE_FAVORITES = 1001
    private val REQUEST_CODE_LOCK = 1002
    private val REQUEST_CODE_STRIPCHAT_RECORDING = 1003
    private var screenSecureClearedForRecording = false
    private val stripchatStreamRecordingStore by lazy { StripchatStreamRecordingStore.getInstance(applicationContext) }
    private var stripchatPrivacyDialog: android.app.Dialog? = null
    private val stripchatPrivacyHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var stripchatPrivacyHidePinRunnable: Runnable? = null
    private val stripchatRecordingStatusHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val stripchatHistoryHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var stripchatHistoryActive = false
    private var stripchatHistoryKey: String? = null
    private var stripchatHistoryRecorded = false
    private val stripchatRecordingStatusExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val stripchatRecordingStatusGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val stripchatRecordingStatusCheckInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val stripchatRecordingStatusClient = okhttp3.OkHttpClient.Builder()
        .connectTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
        .build()
    private var stripchatRecordingStatusRunnable: Runnable? = null
    private var stripchatRecordingStatusUrl: String = ""
    @Volatile private var stripchatRecordingModelId: Long = 0L
    private val stripchatStopTracker = StripchatStopConfirmationTracker()
    @Volatile private var stripchatLastAutoStopAtMs = 0L
    @Volatile private var stripchatWatchSessionActive = false
    @Volatile private var stripchatWatchSessionRecording = false
    @Volatile private var stripchatWatchSessionStarting = false
    @Volatile private var stripchatWatchLiveState: Boolean? = null
    @Volatile private var stripchatWatchStatusChecked = false
    @Volatile private var stripchatCurrentViewerCount: Int? = null
    private val stripchatPlaybackProbeJs by lazy {
        assets.open("stripchat-playback-probe.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
    private val stripchatWatchControlsJs by lazy {
        assets.open("stripchat-watch-controls.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
    private var stripchatWatchSessionUrl: String = ""
    private var stripchatWatchSessionModelKey: String = ""
    private var stripchatWatchStartRequestedAt = 0L
    private var stripchatLastErrorToastAt = 0L
    // 只有使用者主動按 Home 鍵（真正離開 app）時才設為 true
    private var userLeftApp = false
    // 從銷售排行開啟網頁時，沒有 WebView 上一頁後返回排行頁。
    private var returnToSalesRanking = false
    // 從 Stripchat 即時熱度榜開啟直播房時，返回直接回到原熱度榜畫面與位置。
    private var returnToStripchatLiveBoard = false

    companion object {
        // 書籤頁設定 URL，MainActivity.onResume 讀取後清空
        @JvmStatic
        var pendingFavoriteUrl: String? = null
        // LocalBroadcast action: 書籤頁傳送 URL 給 MainActivity
        const val ACTION_LOAD_URL = "com.example.javbrowser.LOAD_URL"
        const val EXTRA_URL = "url"
        const val EXTRA_CLEAR_HISTORY = "clear_history"
        const val EXTRA_RETURN_TO_SALES = "return_to_sales_ranking"
        const val EXTRA_RETURN_TO_LIVE_BOARD = "return_to_stripchat_live_board"
    }

    // 接收書籤頁傳來的 URL
    private val favUrlReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            val url = intent?.getStringExtra(EXTRA_URL) ?: return
            val clearHistory = intent.getBooleanExtra(EXTRA_CLEAR_HISTORY, false)
            android.util.Log.d("MAIN", "BroadcastReceiver: 收到書籤 URL = $url clearHistory=$clearHistory")
            loadIncomingUrl(url, clearHistory, "broadcast")
        }
    }

    private val stripchatRecordingReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val active = intent?.getBooleanExtra(StripchatRecordingService.EXTRA_ACTIVE, false) == true
            val message = intent?.getStringExtra(StripchatRecordingService.EXTRA_MESSAGE).orEmpty()
            if (!active) {
                restoreSecureWindowAfterRecording()
                stripchatWatchSessionRecording = false
                if (stripchatWatchSessionActive) {
                    startStripchatRecordingStatusMonitor(stripchatWatchSessionUrl)
                } else {
                    stopStripchatRecordingStatusMonitor()
                }
                notifyStripchatWatchState()
            }
            if (::webView.isInitialized) {
                webView.evaluateJavascript(
                    "if(window.__javSetStripchatRecordingState) window.__javSetStripchatRecordingState($active);",
                    null
                )
            }
            if (message.isNotBlank()) Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadIncomingUrl(url: String, clearHistory: Boolean, source: String) {
        val updatedUrl = domainConfig.updateUrlIfNeeded(url)
        rememberStripchatModelUrl(updatedUrl)
        android.util.Log.d("NAV_DEBUG", "loadIncomingUrl source=$source clearHistory=$clearHistory url=$updatedUrl canGoBackBefore=${webView.canGoBack()}")
        webView.post {
            progressBar.visibility = View.VISIBLE
            progressBar.progress = 10
            startLoadTimeout()
            if (clearHistory) {
                webView.stopLoading()
                webView.clearHistory()
            }
            webView.loadUrl(updatedUrl)
        }
    }

    private fun rememberStripchatModelUrl(url: String?) {
        if (url.isNullOrBlank() || !url.contains("stripchat.com", ignoreCase = true)) return
        val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return
        val host = parsed.host.orEmpty()
        if (!host.contains("stripchat.com", ignoreCase = true)) return
        val path = parsed.path.orEmpty().trim('/')
        if (path.isBlank() || path.contains('/')) return
        if (path.equals("login", true) ||
            path.equals("signup", true) ||
            path.equals("favorites", true) ||
            path.equals("models", true) ||
            path.equals("search", true) ||
            path.equals("category", true) ||
            path.equals("tags", true)) return

        lastStripchatModelUrl = parsed.buildUpon().clearQuery().fragment(null).build().toString().trimEnd('/')
        android.util.Log.d("STRIPCHAT_HLS", "remember model url=$lastStripchatModelUrl")
    }
    
    // Loading Timeout & Progress
    private var loadStartTime: Long = 0
    private var timeoutHandler: android.os.Handler? = null
    private var timeoutRunnable: Runnable? = null
    private var timeoutGeneration = 0L
    private var loadTimeoutDialog: LifecycleDialog? = null
    private val webConsoleDiagnostics = WebConsoleDiagnostics()
    private val TIMEOUT_DURATION = 30000L // 30 seconds
    private var backPressedTime: Long = 0
    // 儲存每個 URL 對應的滾動位置，格式為 url -> Pair(scrollX, scrollY)
    private val scrollPositionMap = HashMap<String, Pair<Int, Int>>()
    // 標記下一次 onPageFinished 是否需要恢復滾動位置（因為是 goBack 觸發的）
    private var pendingScrollRestoreUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        returnToSalesRanking = intent?.getBooleanExtra(EXTRA_RETURN_TO_SALES, false) == true
        returnToStripchatLiveBoard = intent?.getBooleanExtra(EXTRA_RETURN_TO_LIVE_BOARD, false) == true
        android.util.Log.d("NAV_DEBUG", "onCreate intentUrl=${intent?.getStringExtra("url")} action=${intent?.action}")
        // 開啟 Chrome Remote DevTools（chrome://inspect/#devices）
        WebView.setWebContentsDebuggingEnabled(true)
        // Prevent screenshots and hide content in recent apps
        if (PrivacySettings(this).isScreenSecure) {
            window.setFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE, android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
        setContentView(R.layout.activity_main)

        favoritesManager = FavoritesManager(this)

        // Start local proxy for CDN-protected video (e.g. avjoy.me)
        startVideoProxyServer()

        adFilterRules = AdFilterRules(this)
        domainConfig = DomainConfig(adFilterRules)

        // 載入初始封鎖清單（從 SharedPreferences 快取）
        cachedBlockList = adFilterRules.getCommonBlockList().toSet()
        cachedSiteRules = adFilterRules.getSiteRules()
        adFilterRules.refreshRouVideoDomain()

        adFilterRules.updateRulesFromCloud(AdFilterRules.DEFAULT_CLOUD_URL) { success, msg ->
            if (success) {
                // 雲端規則更新成功，刷新快取
                cachedBlockList = adFilterRules.getCommonBlockList().toSet()
                cachedSiteRules = adFilterRules.getSiteRules()
                adFilterRules.refreshRouVideoDomain()
                android.util.Log.d(
                    "AdBlock",
                    "Rules updated: $msg, common=${cachedBlockList.size}, sites=${cachedSiteRules.size}"
                )
            } else {
                android.util.Log.e("AdBlock", "Rules update failed: $msg")
            }
        }

        privacySettings = PrivacySettings(this)
        StripchatLiveNotificationWorker.syncSchedule(applicationContext)
        // biometricHelper = BiometricHelper(this) // Moved to LockActivity
        
        webView = findViewById(R.id.webView)
        btnPlay = findViewById(R.id.btn_play)
        btnHome = findViewById(R.id.btn_home)
        fullscreenContainer = findViewById(R.id.fullscreen_container)
        btnAddFavorite = findViewById(R.id.btn_add_favorite)
        btnViewFavorites = findViewById(R.id.btn_view_favorites)
        btnSettings = findViewById(R.id.btn_settings)
        btnDownloads = findViewById(R.id.btn_downloads)
        btnCrossSiteSearch = findViewById(R.id.btn_cross_site_search)
        btnJavDbReviews = findViewById(R.id.btn_javdb_reviews)
        tvJavDbReviewBadge = findViewById(R.id.tv_javdb_review_badge)
        btnJavDbReviews.setOnClickListener {
            val code = crossSiteCode
            if (code.isNullOrBlank()) {
                Toast.makeText(this, "尚未偵測到目前頁面的番號", Toast.LENGTH_SHORT).show()
            } else {
                JavDbReviewSheet.showForCode(
                    activity = this,
                    javCode = code,
                    onReviewsLoaded = { badgeText ->
                        if (crossSiteCode.equals(code, ignoreCase = true)) {
                            javDbReviewCountForCode = code to badgeText
                            updateJavDbReviewBadgeUi()
                        }
                    },
                    onOpenUrlInBrowser = { targetUrl ->
                        webView.loadUrl(targetUrl)
                    },
                    onFavoriteChanged = {
                        updateFavoriteIcon()
                    },
                )
            }
        }
        btnJavDbReviews.setOnLongClickListener {
            val code = crossSiteCode.orEmpty()
            Toast.makeText(
                this,
                if (code.isNotBlank()) "查看 $code 的 JavDB 評分、短評與女優作品" else "查看 JavDB 短評",
                Toast.LENGTH_SHORT
            ).show()
            true
        }
        btnCopyPageUrl = findViewById(R.id.btn_copy_page_url)
        btnCopyPageUrl.setOnClickListener { copyCurrentPageUrl() }
        btnCopyPageUrl.setOnLongClickListener {
            Toast.makeText(this, LanguageManager.text(this, "複製目前網頁網址", "Copy current page URL"), Toast.LENGTH_SHORT).show()
            true
        }
        progressBar = findViewById(R.id.progressBar)

        // 在 onCreate 就 register，確保 FavoritesActivity 發廣播時（MainActivity 已 pause）也能收到
        androidx.localbroadcastmanager.content.LocalBroadcastManager.getInstance(this)
            .registerReceiver(favUrlReceiver, android.content.IntentFilter(ACTION_LOAD_URL))

        val recordingFilter = android.content.IntentFilter(StripchatRecordingService.ACTION_STATE)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stripchatRecordingReceiver, recordingFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(stripchatRecordingReceiver, recordingFilter)
        }

        initializeApp()
    }
    
    private fun initializeApp() {
        android.util.Log.d("NAV_DEBUG", "initializeApp start intentUrl=${intent?.getStringExtra("url")}")
        setupWebView()
        FooterHelper.setup(this)
        setupPlayButton()
        setupHomeButton()
        setupFavoritesButtons()
        setupSettingsButton()
        setupDownloadsButton()
        setupCrossSiteSearchButton()

        // 優先：若有其他頁面（TodayNewActivity / FavoritesActivity）傳來的 URL
        // 就直接載入該 URL，跳過 loadLandingPage()
        val navPrefs = getSharedPreferences("nav_state", android.content.Context.MODE_PRIVATE)
        val pendingNavUrl = navPrefs.getString("pending_fav_url", null)
        if (pendingNavUrl != null) {
            navPrefs.edit().remove("pending_fav_url").apply()
            val updatedUrl = domainConfig.updateUrlIfNeeded(pendingNavUrl)
            android.util.Log.d("NAV_DEBUG", "initializeApp pendingNavUrl -> loadUrl=$updatedUrl")
            webView.loadUrl(updatedUrl)
            return
        }

        if (handleIncomingIntent(intent)) {
            android.util.Log.d("NAV_DEBUG", "initializeApp handled incoming intent")
            return
        }

        android.util.Log.d("NAV_DEBUG", "initializeApp fallback -> loadLandingPage")
        loadLandingPage()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        android.util.Log.d("NAV_DEBUG", "onNewIntent intentUrl=${intent?.getStringExtra("url")} action=${intent?.action}")
        setIntent(intent)
        returnToSalesRanking = intent?.getBooleanExtra(EXTRA_RETURN_TO_SALES, false) == true
        returnToStripchatLiveBoard = intent?.getBooleanExtra(EXTRA_RETURN_TO_LIVE_BOARD, false) == true
        if (::btnHome.isInitialized) updateHomeButtonForNavigationContext()
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        android.util.Log.d("NAV_DEBUG", "handleIncomingIntent start intentUrl=${intent.getStringExtra("url")} action=${intent.action}")

        var urlToLoad: String? = null

        // 從書籤頁點選進來
        val favUrl = intent.getStringExtra("url")
        if (favUrl != null) {
            val clearHistory = intent.getBooleanExtra(EXTRA_CLEAR_HISTORY, false)
            android.util.Log.d("NAV_DEBUG", "handleIncomingIntent direct url clearHistory=$clearHistory")
            loadIncomingUrl(favUrl, clearHistory, "intent")
            return true
        }

        if (intent.action == Intent.ACTION_VIEW) {
            val data: Uri? = intent.data
            if (data != null) {
                urlToLoad = data.toString()
            }
        } else if (intent.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (sharedText != null) {
                urlToLoad = extractUrl(sharedText)
                if (urlToLoad == null) {
                    val javCodes = extractJavCodesFromText(sharedText)
                    if (javCodes.isNotEmpty()) {
                        pendingJavCodesFromShare = javCodes
                        // 確保首頁已載入（若目前在外站頁面則跳回首頁）
                        android.util.Log.d("NAV_DEBUG", "handleIncomingIntent share codes -> loadLandingPage")
                        webView.post { loadLandingPage() }
                        return true
                    } else {
                        runOnUiThread {
                            Toast.makeText(this, "無法從分享的內容中找到網址", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }

        if (urlToLoad != null) {
            val updatedUrl = domainConfig.updateUrlIfNeeded(urlToLoad)
            // Use post to ensure webview is fully initialized
            android.util.Log.d("NAV_DEBUG", "handleIncomingIntent parsed url -> loadUrl=$updatedUrl")
            webView.post {
                webView.loadUrl(updatedUrl)
            }
            return true
        }

        android.util.Log.d("NAV_DEBUG", "handleIncomingIntent no-op")
        return false
    }

    private fun extractUrl(text: String): String? {
        val urlRegex = "(https?://[-a-zA-Z0-9+&@#/%?=~_|!:,.;]*[-a-zA-Z0-9+&@#/%=~_|])".toRegex()
        val matchResult = urlRegex.find(text)
        return matchResult?.value
    }

    // ... (rest of the file)

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) AppTelemetry.siteContext(AppTelemetry.Feature.BROWSER, TelemetrySite.fromUrl(webView.url))
        if (::webView.isInitialized) LocalErrorDiagnostics.page(webView.url, webView.title.orEmpty())
        if (::progressBar.isInitialized && progressBar.visibility == View.VISIBLE) startLoadTimeout()
        stripchatHistoryActive = true
        stripchatHistoryHandler.postDelayed(stripchatHistoryPoll, 1700L)
        (getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
            .addPrimaryClipChangedListener(homeClipboardListener)
        android.util.Log.d("MAIN", "onResume: isUnlocked=$isUnlocked, isFreshStart=$isFreshStart")
        android.util.Log.d("NAV_DEBUG", "onResume currentUrl=${webView.url} intentUrl=${intent?.getStringExtra("url")}")

        // 最高優先：從書籤頁傳來的 URL（用 SharedPreferences，跨進程有效）
        val prefs = getSharedPreferences("nav_state", android.content.Context.MODE_PRIVATE)
        val favUrl = prefs.getString("pending_fav_url", null)
        if (favUrl != null) {
            prefs.edit().remove("pending_fav_url").apply()
            android.util.Log.d("MAIN", "onResume: SharedPrefs 載入書籤 URL = $favUrl")
            val updatedUrl = domainConfig.updateUrlIfNeeded(favUrl)
            webView.post { webView.loadUrl(updatedUrl) }
            userLeftApp = false
            isFreshStart = false
            return
        }

        // 重設「使用者離開 app」的旗標
        userLeftApp = false
        // Check if lock is needed when returning from background or fresh start
        if (privacySettings.isLockEnabled && !isUnlocked) {
            if (isInternalChildBrowserLaunch(intent) && !privacySettings.shouldLock()) {
                isUnlocked = true
            } else if (isFreshStart || privacySettings.shouldLock()) {
                android.util.Log.d("MAIN", "onResume: 啟動鎖定畫面")
                val intent = Intent(this, LockActivity::class.java)
                startActivityForResult(intent, REQUEST_CODE_LOCK)
            }
        }
        isFreshStart = false

        webView.post { refreshHomeClipboard() }
    }

    private fun isInternalChildBrowserLaunch(targetIntent: Intent?): Boolean {
        if (targetIntent == null) return false
        return targetIntent.getBooleanExtra(EXTRA_RETURN_TO_LIVE_BOARD, false) ||
            targetIntent.getBooleanExtra(EXTRA_RETURN_TO_SALES, false) ||
            targetIntent.getBooleanExtra(BrowserNavigator.EXTRA_RETURN_TO_SEARCH, false) ||
            targetIntent.getBooleanExtra(BrowserNavigator.EXTRA_RETURN_TO_HISTORY, false) ||
            targetIntent.getBooleanExtra(BrowserNavigator.EXTRA_RETURN_TO_JAVDB, false)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::webView.isInitialized) webView.post { refreshHomeClipboard() }
    }

    private fun refreshHomeClipboard() {
        if (!::webView.isInitialized || !::privacySettings.isInitialized || !::domainConfig.isInitialized) return
        android.util.Log.d("HOME_CLIPBOARD", "homeUrl=${webView.url} focused=${hasWindowFocus()} locked=${privacySettings.isLockEnabled && !isUnlocked}")
        if (!hasWindowFocus() || (privacySettings.isLockEnabled && !isUnlocked) ||
            webView.url != "https://javbrowser.app/"
        ) return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clip = clipboard.primaryClip
        val item = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
        val raw = (item?.text?.toString() ?: item?.uri?.takeIf {
            it.scheme == "https" || it.scheme == "http"
        }?.toString()).orEmpty().take(16000)
        if (raw != lastHomeClipboardText) {
            lastHomeClipboardText = raw
            dismissedHomeClipboardUrl = null
        }
        val configuredSites = mapOf(
            domainConfig.getMissAvDomain() to "MissAV", domainConfig.getJableDomain() to "Jable",
            domainConfig.getRouVideoDomain() to "Rou.Video", domainConfig.getAvJoyDomain() to "AvJoy",
            domainConfig.getPigAvDomain() to "PigAV", domainConfig.get7MmTvDomain() to "7MMTV",
            domainConfig.getAvpleDomain() to "Avple", domainConfig.getWhosDomain() to "Whos.tv"
        )
        val detectedLink = HomeClipboardLink.find(raw, configuredSites)
        android.util.Log.d("HOME_CLIPBOARD", "items=${clip?.itemCount ?: 0} supported=${detectedLink != null}")
        pendingHomeClipboardLink = detectedLink?.takeUnless { it.url == dismissedHomeClipboardUrl }
        val linkJson = pendingHomeClipboardLink?.let {
            org.json.JSONObject().put("url", it.url).put("site", it.site).toString()
        } ?: "null"
        webView.evaluateJavascript(
            "if(typeof onClipboardResult==='function') onClipboardResult(${org.json.JSONObject.quote(if (detectedLink == null) raw else "")}, $linkJson)", null
        )
    }

    override fun onPause() {
        cancelLoadTimeout()
        stripchatHistoryActive = false
        stripchatHistoryHandler.removeCallbacks(stripchatHistoryPoll)
        super.onPause()
        (getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
            .removePrimaryClipChangedListener(homeClipboardListener)
        // 注意：favUrlReceiver 在 onDestroy 才 unregister，
        // 這樣 FavoritesActivity 發廣播時（此時 MainActivity 已 pause）也能收到
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // 使用者主動按 Home 鍵或切到其他 app，才標記為「真正離開」
        // 注意：進入書籤頁等內部 Activity 時「不會」觸發此方法
        userLeftApp = true
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE_STRIPCHAT_RECORDING) {
            if (resultCode == RESULT_OK && data != null) {
                val sourceUrl = webView.url ?: currentPageUrl
                val serviceIntent = Intent(this, StripchatRecordingService::class.java).apply {
                    action = StripchatRecordingService.ACTION_START
                    putExtra(StripchatRecordingService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(StripchatRecordingService.EXTRA_RESULT_DATA, data)
                    putExtra(StripchatRecordingService.EXTRA_SOURCE_URL, sourceUrl)
                }
                androidx.core.content.ContextCompat.startForegroundService(this, serviceIntent)
                startStripchatRecordingStatusMonitor(sourceUrl)
            } else {
                restoreSecureWindowAfterRecording()
                Toast.makeText(this, "已取消直播錄製", Toast.LENGTH_SHORT).show()
            }
        } else if (requestCode == REQUEST_CODE_FAVORITES && resultCode == RESULT_OK) {
            val url = data?.getStringExtra("url")
            if (url != null) {
                val updatedUrl = domainConfig.updateUrlIfNeeded(url)
                webView.loadUrl(updatedUrl)
            }
        } else if (requestCode == REQUEST_CODE_LOCK) {
            if (resultCode == RESULT_OK) {
                isUnlocked = true
                privacySettings.updateUnlockTime()
            } else {
                // Lock failed or cancelled, finish app
                finish()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // 只有在使用者真正離開 app（按 Home 鍵）時才重設解鎖狀態
        // 若只是切換到書籤頁等內部 Activity，userLeftApp=false，不重設
        if (privacySettings.isLockEnabled && userLeftApp) {
            isUnlocked = false
        }
    }

    private fun siteRulesForPage(pageUrl: String?): SiteAdRuleSet? {
        val host = try {
            Uri.parse(pageUrl.orEmpty()).host.orEmpty().lowercase()
        } catch (e: Exception) {
            ""
        }
        if (host.isEmpty()) return null
        return cachedSiteRules.entries.firstOrNull { (ruleHost, _) ->
            host == ruleHost || host.endsWith(".$ruleHost")
        }?.value ?: if (isRouVideoUrl(pageUrl.orEmpty())) {
            cachedSiteRules.entries.firstOrNull { RouVideoDomains.isHost(it.key) }?.value
        } else null
    }

    private fun applySiteDomRules(view: WebView?, pageUrl: String?) {
        // Avple 的影片元素本身可能使用 growcdnssedge.com。舊版雲端規則曾把
        // `video[src*=growcdnssedge.com]` 當成廣告，這會直接移除主播放器。
        // 影片元素不套用這類 Avple DOM 規則，串流請求仍由下方的精確條件處理。
        val isAvplePage = pageUrl?.contains("avple.tv", ignoreCase = true) == true
        val rules = siteRulesForPage(pageUrl)?.domRemove.orEmpty()
            .filterNot { isAvplePage && it.selector.contains("video", ignoreCase = true) }
            .toMutableList()
        if (pageUrl?.let(::isRouVideoUrl) == true) {
            // ROU 新版把站內廣告統一導向 /api/hop/；只移除這些明確的
            // 廣告連結與其純廣告容器，不碰 data-slot=card 的影片卡片。
            rules.add(
                0,
                SiteDomRemoveRule("div:has(> a[href*='/api/hop/'])")
            )
            rules.add(SiteDomRemoveRule("a[href*='/api/hop/']"))
        }
        if (view == null || rules.isEmpty()) return
        val payload = org.json.JSONArray()
        rules.forEach { rule ->
            payload.put(org.json.JSONObject().apply {
                put("selector", rule.selector)
                rule.closest?.let { put("closest", it) }
            })
        }
        val js = """
            (function(rules) {
                try {
                    if (window.__javBrowserSiteAdObserver) {
                        window.__javBrowserSiteAdObserver.disconnect();
                    }
                } catch (e) {}

                function removeMatchedAds(root) {
                    var scope = root && root.querySelectorAll ? root : document;
                    rules.forEach(function(rule) {
                        try {
                            var nodes = [];
                            if (scope.matches && scope.matches(rule.selector)) nodes.push(scope);
                            scope.querySelectorAll(rule.selector).forEach(function(node) { nodes.push(node); });
                            nodes.forEach(function(node) {
                                var target = node;
                                if (rule.closest) target = node.closest(rule.closest) || node;
                                if (!target || !target.tagName) return;
                                var tag = target.tagName.toLowerCase();
                                if (tag === 'html' || tag === 'body') return;
                                target.remove();
                            });
                        } catch (e) {}
                    });
                }

                removeMatchedAds(document);
                try {
                    window.__javBrowserSiteAdObserver = new MutationObserver(function(mutations) {
                        mutations.forEach(function(mutation) {
                            mutation.addedNodes.forEach(function(node) {
                                if (node && node.nodeType === 1) removeMatchedAds(node);
                            });
                        });
                    });
                    window.__javBrowserSiteAdObserver.observe(
                        document.documentElement,
                        { childList: true, subtree: true }
                    );
                } catch (e) {}
            })($payload);
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    private fun isRouVideoUrl(url: String): Boolean {
        return RouVideoDomains.isUrl(url, domainConfig.getRouVideoDomain())
    }

    /**
     * 在影片網站頁面插入跨站搜尋按鈕。番號由目前頁面的 URL、標題與主要標題自動辨識，
     * 只在已知影片網站出現，避免在一般網站或 App 首頁誤插入。
     */
    private fun injectLegacyCrossSiteSearchButtons(view: WebView?, pageUrl: String?) {
        if (view == null || pageUrl.isNullOrBlank()) return

        val english = LanguageManager.isEnglish(this)
        val sites = org.json.JSONArray().apply {
            put(org.json.JSONObject().apply {
                put("label", "MissAV")
                put("template", "${domainConfig.getMissAvBaseUrl().trimEnd('/')}/search/{code}")
            })
            put(org.json.JSONObject().apply {
                put("label", "Jable.TV")
                put("template", "https://jable.tv/search/{code}/")
            })
            put(org.json.JSONObject().apply {
                put("label", "AvJoy")
                put("template", "https://${domainConfig.getAvJoyDomain()}/search/videos/{code}")
            })
            put(org.json.JSONObject().apply {
                put("label", "PigAV")
                put("template", "https://pigav.ws/search?search={code}&searchTarget=local")
            })
            put(org.json.JSONObject().apply {
                put("label", "AVToday")
                put("template", "https://avtoday.io/search?s={code}")
            })
            put(org.json.JSONObject().apply {
                put("label", "JavHDPorn")
                put("template", "https://www.javhdporn.net/?s={code}")
            })
            put(org.json.JSONObject().apply {
                put("label", "7MMTV")
                put("template", "https://${domainConfig.get7MmTvDomain()}/zh/searchall_search/all/{code}/1.html")
            })
            put(org.json.JSONObject().apply {
                put("label", "Avple")
                put("template", "https://${domainConfig.getAvpleDomain()}/search?key={code}")
            })
            put(org.json.JSONObject().apply {
                put("label", "Whos.tv")
                put("template", "https://${domainConfig.getWhosDomain()}/result?search={code}")
            })
            put(org.json.JSONObject().apply {
                put("label", "JAVDAY")
                put("template", "https://javday.app/search/wd/{code}/")
            })
            put(org.json.JSONObject().apply {
                put("label", "SUPJAV")
                put("template", "https://supjav.com/?s={code}")
            })
            put(org.json.JSONObject().apply {
                put("label", "JavRate")
                put("template", "https://www.javrate.com/search/{code}")
            })
        }
        val panelTitle = org.json.JSONObject.quote(if (english) "Cross-site search" else "跨站搜尋")
        val searchPrefix = org.json.JSONObject.quote(if (english) "Search " else "在 ")
        val searchSuffix = org.json.JSONObject.quote(if (english) " for: " else " 搜尋：")

        val js = """
            (function(sites, panelTitle, searchPrefix, searchSuffix) {
                'use strict';

                var host = (window.location.hostname || '').toLowerCase();
                var supported = /(^|\.)javdb\.com$/.test(host) ||
                    /(^|\.)javtrailers\.com$/.test(host) ||
                    /(^|\.)javhdporn\.net$/.test(host) ||
                    /(^|\.)missav\./.test(host) ||
                    /(^|\.)jable\.tv$/.test(host) ||
                    /(^|\.)avjoy\.me$/.test(host) ||
                    /(^|\.)pigav\.ws$/.test(host) ||
                    /(^|\.)avtoday\.io$/.test(host) ||
                    /(^|\.)7mmtv\.sx$/.test(host) ||
                    /(^|\.)7tv\d*\.com$/.test(host) ||
                    /(^|\.)avple\.tv$/.test(host) ||
                    /(^|\.)whos\.tv$/.test(host) ||
                    /(^|\.)javday\.app$/.test(host) || /(^|\.)supjav\.com$/.test(host) || /(^|\.)javrate\.com$/.test(host);
                var panelId = 'jav-cross-site-search';

                if (!supported) {
                    var stale = document.getElementById(panelId);
                    if (stale) stale.remove();
                    return;
                }

                function normalizeCode(value) {
                    var text = String(value || '').toUpperCase();
                    var fc2 = text.match(/FC2(?:[-_\s]?PPV)?[-_\s]?\d{5,10}/i);
                    if (fc2) {
                        var digits = fc2[0].match(/\d{5,10}/);
                        return digits ? 'FC2-PPV-' + digits[0] : null;
                    }

                    var dashed = text.match(/(?:^|[^A-Z0-9])([A-Z0-9]{2,10})[-_\s](\d{1,5}(?:[-_\s]\d{2,5})?)(?=$|[^A-Z0-9])/i);
                    if (dashed && /[A-Z]/.test(dashed[1])) {
                        return dashed[1].replace(/[-_\s]+/g, '-') + '-' + dashed[2].replace(/[-_\s]+/g, '');
                    }

                    // Compact codes (e.g. ABC123) must not start in the middle of
                    // an opaque numeric JavDB /v/ identifier such as 0eER10.
                    var compact = text.match(/(?:^|[^A-Z0-9])([A-Z]{2,8})(\d{2,7})(?=$|[^A-Z0-9])/i);
                    if (compact) return compact[1] + '-' + compact[2];
                    return null;
                }

                function extractCode() {
                    var metaTitle = document.querySelector('meta[property="og:title"], meta[name="twitter:title"]');
                    // Prefer human-readable page metadata. JavDB /v/<id> is an
                    // internal identifier and must be the final fallback.
                    var sources = [
                        document.title,
                        metaTitle ? metaTitle.content : '',
                        document.querySelector('h1') ? document.querySelector('h1').innerText : '',
                        document.querySelector('.video-title, .entry-title, .title, [class*="video-code"], [class*="video-code"]')?.innerText || '',
                        window.location.pathname,
                        window.location.search,
                        window.location.hash
                    ];
                    for (var i = 0; i < sources.length; i++) {
                        var code = normalizeCode(sources[i]);
                        if (code) return code;
                    }
                    return null;
                }

                function buildUrl(template, code) {
                    return String(template || '').replace('{code}', encodeURIComponent(code));
                }

                function ensurePanel() {
                    var panel = document.getElementById(panelId);
                    if (panel || !document.body) return panel;

                    panel = document.createElement('section');
                    panel.id = panelId;
                    panel.setAttribute('aria-label', panelTitle);
                    panel.innerHTML =
                        '<div data-role="head">' +
                            '<span data-role="title"></span>' +
                            '<button type="button" data-role="toggle" aria-label="toggle">−</button>' +
                        '</div>' +
                        '<div data-role="grid"></div>';

                    var style = document.createElement('style');
                    style.id = '__javCrossSiteSearchStyle';
                    style.textContent =
                        '#jav-cross-site-search {' +
                            'position:sticky!important;top:0!important;z-index:2147483000!important;' +
                            'display:block!important;box-sizing:border-box!important;width:100%!important;' +
                            'max-width:760px!important;margin:0 auto 10px!important;padding:8px!important;' +
                            'background:rgba(37,28,35,.97)!important;color:#FFF5F8!important;' +
                            'border:1px solid #D85A87!important;border-radius:0 0 14px 14px!important;' +
                            'box-shadow:0 3px 12px rgba(0,0,0,.35)!important;font:14px sans-serif!important;' +
                        '}' +
                        '#jav-cross-site-search [data-role="head"] {' +
                            'display:flex!important;align-items:center!important;justify-content:space-between!important;' +
                            'gap:8px!important;margin:0 0 7px!important;font-weight:700!important;' +
                        '}' +
                        '#jav-cross-site-search [data-role="toggle"] {' +
                            'width:28px!important;height:26px!important;padding:0!important;border:0!important;' +
                            'border-radius:8px!important;background:#D85A87!important;color:#FFF5F8!important;' +
                            'font-size:20px!important;line-height:22px!important;cursor:pointer!important;' +
                        '}' +
                        '#jav-cross-site-search [data-role="grid"] {' +
                            'display:grid!important;grid-template-columns:repeat(2,minmax(0,1fr))!important;gap:6px!important;' +
                        '}' +
                        '#jav-cross-site-search [data-role="grid"] button {' +
                            'display:block!important;width:100%!important;min-height:34px!important;padding:7px 5px!important;' +
                            'border:0!important;border-radius:10px!important;background:#F48FB1!important;color:#2B1420!important;' +
                            'font:700 13px/1.2 sans-serif!important;text-align:center!important;white-space:normal!important;' +
                            'cursor:pointer!important;overflow-wrap:anywhere!important;' +
                        '}' +
                        '#jav-cross-site-search [data-role="grid"] button:active {' +
                            'background:#D85A87!important;color:#FFF5F8!important;transform:scale(.99)!important;' +
                        '}';
                    (document.head || document.documentElement).appendChild(style);
                    document.body.insertBefore(panel, document.body.firstElementChild || null);

                    panel.querySelector('[data-role="toggle"]').onclick = function(event) {
                        event.preventDefault();
                        event.stopPropagation();
                        var grid = panel.querySelector('[data-role="grid"]');
                        var toggle = panel.querySelector('[data-role="toggle"]');
                        var collapsed = grid.style.getPropertyValue('display') === 'none';
                        grid.style.setProperty('display', collapsed ? 'grid' : 'none', 'important');
                        toggle.textContent = collapsed ? '−' : '+';
                    };
                    return panel;
                }

                function render() {
                    var code = extractCode();
                    var panel = document.getElementById(panelId);
                    if (!code) {
                        if (panel) panel.style.display = 'none';
                        return;
                    }
                    panel = ensurePanel();
                    if (!panel) return;
                    panel.style.display = 'block';
                    panel.querySelector('[data-role="title"]').textContent = panelTitle + ': ' + code;
                    var grid = panel.querySelector('[data-role="grid"]');
                    var collapsed = grid.style.getPropertyValue('display') === 'none';
                    grid.innerHTML = '';
                    sites.forEach(function(site) {
                        var button = document.createElement('button');
                        button.type = 'button';
                        button.textContent = searchPrefix + site.label + searchSuffix + code;
                        button.setAttribute('data-search-url', buildUrl(site.template, code));
                        button.onclick = function(event) {
                            event.preventDefault();
                            event.stopPropagation();
                            var target = button.getAttribute('data-search-url');
                            if (window.Android && Android.navigateToUrl) Android.navigateToUrl(target);
                            else window.location.href = target;
                        };
                        grid.appendChild(button);
                    });
                    grid.style.setProperty('display', collapsed ? 'none' : 'grid', 'important');
                    panel.querySelector('[data-role="toggle"]').textContent = collapsed ? '+' : '−';
                }

                render();
                if (window.__javCrossSiteSearchTimer) clearInterval(window.__javCrossSiteSearchTimer);
                window.__javCrossSiteSearchTimer = setInterval(render, 1500);
            })($sites, $panelTitle, $searchPrefix, $searchSuffix);
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    /**
     * 只在網頁內辨識番號並回傳給 Android，不再把跨站按鈕插入網站 DOM。
     * 網頁內容會自己重繪，因此使用 MutationObserver 觸發防抖偵測，避免固定輪詢與版面佔高。
     */
    private fun injectCrossSiteSearchButtons(view: WebView?, pageUrl: String?) {
        if (view == null || pageUrl.isNullOrBlank()) return

        val js = """
            (function() {
                'use strict';

                var host = (window.location.hostname || '').toLowerCase();
                var supported = /(^|\.)javdb\.com$/.test(host) ||
                    /(^|\.)javtrailers\.com$/.test(host) ||
                    /(^|\.)javhdporn\.net$/.test(host) ||
                    /(^|\.)missav\./.test(host) ||
                    /(^|\.)jable\.tv$/.test(host) ||
                    /(^|\.)avjoy\.me$/.test(host) ||
                    /(^|\.)pigav\.ws$/.test(host) ||
                    /(^|\.)avtoday\.io$/.test(host) ||
                    /(^|\.)7mmtv\.sx$/.test(host) ||
                    /(^|\.)7tv\d*\.com$/.test(host) ||
                    /(^|\.)avple\.tv$/.test(host) ||
                    /(^|\.)whos\.tv$/.test(host) ||
                    /(^|\.)javday\.app$/.test(host) || /(^|\.)supjav\.com$/.test(host) || /(^|\.)javrate\.com$/.test(host);
                var stateKey = '__javCrossSiteDetectorState';

                function notify(value) {
                    var code = value || '';
                    if (window[stateKey] === code) return;
                    window[stateKey] = code;
                    try {
                        if (window.Android && Android.onCrossSiteCodeDetected) {
                            Android.onCrossSiteCodeDetected(code);
                        }
                    } catch (e) {}
                }

                if (!supported) {
                    notify('');
                    return;
                }

                function normalizeCode(value) {
                    var text = String(value || '').toUpperCase();
                    var fc2 = text.match(/FC2(?:[-_\s]?PPV)?[-_\s]?\d{5,10}/i);
                    if (fc2) {
                        var digits = fc2[0].match(/\d{5,10}/);
                        return digits ? 'FC2-PPV-' + digits[0] : null;
                    }

                    var dashed = text.match(/(?:^|[^A-Z0-9])([A-Z0-9]{2,10})[-_\s](\d{1,5}(?:[-_\s]\d{2,5})?)(?=$|[^A-Z0-9])/i);
                    if (dashed && /[A-Z]/.test(dashed[1])) {
                        return dashed[1].replace(/[-_\s]+/g, '-') + '-' + dashed[2].replace(/[-_\s]+/g, '');
                    }

                    var compact = text.match(/(?:^|[^A-Z0-9])([A-Z]{2,8})(\d{2,7})(?=$|[^A-Z0-9])/i);
                    if (compact) return compact[1] + '-' + compact[2];
                    return null;
                }

                function extractCode() {
                    var metaTitle = document.querySelector('meta[property="og:title"], meta[name="twitter:title"]');
                    var heading = document.querySelector('h1');
                    var titleNode = document.querySelector('.video-title, .entry-title, .title, [class*="video-code"]');
                    var sources = [
                        document.title,
                        metaTitle ? metaTitle.content : '',
                        heading ? heading.innerText : '',
                        titleNode ? titleNode.innerText : '',
                        window.location.pathname,
                        window.location.search,
                        window.location.hash
                    ];
                    for (var i = 0; i < sources.length; i++) {
                        var code = normalizeCode(sources[i]);
                        if (code) return code;
                    }
                    return null;
                }

                if (window.__javCrossSiteSearchObserver) {
                    try { window.__javCrossSiteSearchObserver.disconnect(); } catch (e) {}
                }
                if (window.__javCrossSiteSearchTimer) {
                    clearTimeout(window.__javCrossSiteSearchTimer);
                }

                function scan() {
                    window.__javCrossSiteSearchTimer = null;
                    notify(extractCode() || '');
                }

                function schedule() {
                    if (window.__javCrossSiteSearchTimer) return;
                    window.__javCrossSiteSearchTimer = setTimeout(scan, 250);
                }

                var observer = new MutationObserver(schedule);
                if (document.documentElement) {
                    observer.observe(document.documentElement, {
                        childList: true,
                        subtree: true,
                        characterData: true
                    });
                }
                window.__javCrossSiteSearchObserver = observer;
                window.addEventListener('popstate', schedule);
                window.addEventListener('hashchange', schedule);
                scan();
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    private fun setupWebView() {
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.setSupportMultipleWindows(true)   // 讓 onCreateWindow 能攔截 popup
        settings.userAgentString = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        // Add JS interface globally
        webView.addJavascriptInterface(object {
            @android.webkit.JavascriptInterface
            fun onVideoFound(videoUrl: String) {
                runOnUiThread {
                    // The new sites use episode lists / nested players. Only their validated
                    // network request may replace the selected stream.
                    if (AdditionalSiteMedia.isPage(webView.url ?: currentPageUrl) || AvTodayMedia.isPage(webView.url ?: currentPageUrl)) return@runOnUiThread
                    val pageUrl = webView.url ?: currentPageUrl
                    if (RouVideoStreams.playlistForPage(pageUrl) != null && !RouVideoStreams.accepts(pageUrl, videoUrl)) {
                        android.util.Log.d("ROU_PLAYER", "ignored non-video or other-episode request=$videoUrl")
                        return@runOnUiThread
                    }
                    currentVideoUrl = videoUrl
                    if (currentVideoReferer == null &&
                        (pageUrl.contains("missav", ignoreCase = true) ||
                         pageUrl.contains("pigav.ws", ignoreCase = true) ||
                         pageUrl.contains("avtoday.io", ignoreCase = true) ||
                         pageUrl.contains("avjoy.me", ignoreCase = true) ||
                         pageUrl.contains("7mmtv", ignoreCase = true) ||
                         pageUrl.contains("7tv", ignoreCase = true) ||
                         pageUrl.contains("avple.tv", ignoreCase = true) ||
                         pageUrl.contains("whos.tv", ignoreCase = true) ||
                         pageUrl.contains("stripchat.com", ignoreCase = true))) {
                        currentVideoReferer = originForUrl(pageUrl)
                    }
                    if (isRouVideoUrl(pageUrl)) {
                        currentVideoReferer = originForUrl(pageUrl)
                    }
                    showPlayButtonIfAllowed()
                    maybeStartStripchatWatchRecording(videoUrl)
                }
            }

            @android.webkit.JavascriptInterface
            fun onAvTodayMedia(media: String, player: String, sourcePage: String) {
                runOnUiThread {
                    val page = webView.url ?: currentPageUrl
                    if (sourcePage == page && AvTodayMedia.accepts(page, player, media)) {
                        currentVideoUrl = media
                        currentVideoReferer = player
                        showPlayButtonIfAllowed()
                    }
                }
            }

            @android.webkit.JavascriptInterface
            fun onCrossSiteCodeDetected(code: String) {
                runOnUiThread {
                    updateCrossSiteCode(code)
                }
            }

            @android.webkit.JavascriptInterface
            fun onAdditionalEpisode(videoUrl: String) {
                runOnUiThread {
                    val page = webView.url ?: currentPageUrl
                    if ((AdditionalSiteMedia.hostMatches(page, "javday.app") ||
                            AdditionalSiteMedia.hostMatches(page, "javrate.com")) &&
                        AdditionalSiteMedia.accepts(page, videoUrl, page)) {
                        currentVideoUrl = videoUrl
                        currentVideoReferer = originForUrl(page)
                        showPlayButtonIfAllowed()
                    }
                }
            }

            @android.webkit.JavascriptInterface
            fun onAdditionalEpisodes(html: String, sourcePage: String) {
                val episodes = VideoExtractor.extractJavdayEpisodes(html, sourcePage)
                runOnUiThread {
                    val page = webView.url ?: currentPageUrl
                    if (page == sourcePage && episodes.isNotEmpty()) {
                        currentJavdayEpisodes = episodes
                        if (currentVideoUrl !in episodes.map { it.url }) {
                            currentVideoUrl = episodes.first().url
                        }
                        currentVideoReferer = originForUrl(page)
                        showPlayButtonIfAllowed()
                    }
                }
            }

            @android.webkit.JavascriptInterface
            fun onAdditionalPlayerFrame(embedUrl: String) {
                runOnUiThread {
                    val sourcePage = webView.url ?: currentPageUrl
                    if (AdditionalSiteMedia.hostMatches(sourcePage, "javrate.com")) {
                        if (JavrateStreams.isPlayer(embedUrl)) {
                            currentVideoUrl = embedUrl
                            currentVideoReferer = sourcePage
                            showPlayButtonIfAllowed()
                        }
                        return@runOnUiThread
                    }
                    if (!AdditionalSiteMedia.hostMatches(sourcePage, "supjav.com")) return@runOnUiThread
                    resolveSupjavSource(embedUrl, "")
                }
            }

            @android.webkit.JavascriptInterface
            fun onSupjavServerChanging() {
                runOnUiThread {
                    if (AdditionalSiteMedia.hostMatches(webView.url ?: currentPageUrl, "supjav.com")) clearSupjavSource()
                }
            }

            @android.webkit.JavascriptInterface
            fun onSupjavPlayerFrame(embedUrl: String, label: String) {
                runOnUiThread { resolveSupjavSource(embedUrl, label.take(80)) }
            }

            @android.webkit.JavascriptInterface
            fun onStripchatDebug(message: String) {
                android.util.Log.d("STRIPCHAT_HLS", message.take(1000))
            }

            @android.webkit.JavascriptInterface
            fun setStripchatPlayerOverlayVisible(visible: Boolean) {
                runOnUiThread {
                    setStripchatPlayerChromeHidden(visible)
                }
            }

            @android.webkit.JavascriptInterface
            fun toggleStripchatRecording() {
                runOnUiThread { toggleStripchatRecordingFromPlayer() }
            }

            @android.webkit.JavascriptInterface
            fun stopStripchatRecording() {
                runOnUiThread {
                    if (StripchatRecordingService.isRecording) {
                        startService(
                            Intent(this@MainActivity, StripchatRecordingService::class.java)
                                .setAction(StripchatRecordingService.ACTION_STOP)
                        )
                    }
                }
            }

            @android.webkit.JavascriptInterface
            fun isStripchatRecording(): Boolean = StripchatRecordingService.isRecording

            @android.webkit.JavascriptInterface
            fun getStripchatViewerCount(): Int = stripchatCurrentViewerCount ?: -1

            @android.webkit.JavascriptInterface
            fun reportStripchatPageRoomStatus(jsonText: String) {
                if (jsonText.isBlank()) return
                val parsed = runCatching { org.json.JSONObject(jsonText) }.getOrNull() ?: return
                val viewers = extractStripchatViewerCount(parsed)
                val evaluation = StripchatRoomBroadcastEvaluator.evaluateJson(parsed, viewers)
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    if (viewers != null) {
                        stripchatCurrentViewerCount = viewers
                        notifyStripchatViewerCount(viewers)
                    }
                    handleStripchatPageStatusEvaluation("webview-api", evaluation)
                }
            }

            @android.webkit.JavascriptInterface
            fun reportStripchatPagePrivateDetected(reason: String) {
                val safeReason = reason.trim().ifBlank { "偵測到主播進入私密／付費秀，自動停止錄製" }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    handleStripchatPageStatusEvaluation(
                        "webview-dom",
                        StripchatRoomBroadcastEvaluator.Evaluation(
                            isPublicLive = false,
                            stopReason = safeReason,
                        ),
                    )
                }
            }

            @android.webkit.JavascriptInterface
            fun reportStripchatVideoResolution(width: Int, height: Int) {
                if (width <= 0 || height <= 0) return
                if (!StripchatRoomBroadcastEvaluator.isLowResolutionPrivatePreview(width, height)) return
                val shortSide = minOf(width, height)
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    handleStripchatPageStatusEvaluation(
                        "video-res-${width}x${height}",
                        StripchatRoomBroadcastEvaluator.Evaluation(
                            isPublicLive = false,
                            stopReason = "畫面已降為 ${shortSide}p（私人／付費秀），自動停止錄製",
                        ),
                    )
                }
            }

            @android.webkit.JavascriptInterface
            fun beginStripchatStreamRecording(
                mimeType: String,
                sourceUrl: String,
                width: Int,
                height: Int
            ): Boolean {
                val accepted = stripchatStreamRecordingStore.begin(mimeType, sourceUrl, width, height)
                if (accepted) runOnUiThread {
                    stripchatWatchSessionRecording = true
                    stripchatWatchSessionStarting = false
                    stripchatWatchStartRequestedAt = 0L
                    startStripchatRecordingStatusMonitor(
                        stripchatWatchSessionUrl.takeIf { stripchatWatchSessionActive && it.isNotBlank() }
                            ?: sourceUrl,
                    )
                    notifyStripchatWatchState()
                }
                return accepted
            }

            @android.webkit.JavascriptInterface
            fun beginStripchatMseRecording(
                sourceUrl: String,
                width: Int,
                height: Int
            ): Int {
                val sessionId = stripchatStreamRecordingStore.beginMsePassthrough(sourceUrl, width, height)
                if (sessionId > 0) runOnUiThread {
                    stripchatWatchSessionRecording = true
                    stripchatWatchSessionStarting = false
                    stripchatWatchStartRequestedAt = 0L
                    startStripchatRecordingStatusMonitor(
                        stripchatWatchSessionUrl.takeIf { stripchatWatchSessionActive && it.isNotBlank() }
                            ?: sourceUrl,
                    )
                    notifyStripchatWatchState()
                }
                return sessionId
            }

            @android.webkit.JavascriptInterface
            fun abortStripchatMseForFallback() {
                stripchatStreamRecordingStore.abortSilently()
            }

            @android.webkit.JavascriptInterface
            fun getStripchatStreamRecordingSessionId(): Int =
                stripchatStreamRecordingStore.currentSessionId()

            @android.webkit.JavascriptInterface
            fun hasStripchatMseMedia(): Boolean =
                stripchatStreamRecordingStore.hasReceivedMseMedia()

            @android.webkit.JavascriptInterface
            fun supportsStripchatBinaryBridge(): Boolean =
                androidx.webkit.WebViewFeature.isFeatureSupported(
                    androidx.webkit.WebViewFeature.WEB_MESSAGE_LISTENER
                ) && androidx.webkit.WebViewFeature.isFeatureSupported(
                    androidx.webkit.WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER
                )

            @android.webkit.JavascriptInterface
            fun appendStripchatStreamRecordingChunk(base64: String): Boolean =
                stripchatStreamRecordingStore.appendBase64(base64)

            @android.webkit.JavascriptInterface
            fun finishStripchatStreamRecording(success: Boolean, detail: String) {
                val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                val appContext = applicationContext
                val accepted = stripchatStreamRecordingStore.finishAsync(success, detail) { result ->
                    mainHandler.post {
                        Toast.makeText(appContext, result.message, Toast.LENGTH_LONG).show()
                    }
                }
                runOnUiThread {
                    stripchatWatchSessionRecording = false
                    stripchatWatchSessionStarting = false
                    stripchatWatchStartRequestedAt = 0L
                    if (stripchatWatchSessionActive) {
                        startStripchatRecordingStatusMonitor(
                            stripchatWatchSessionUrl,
                            initialDelayOverrideMs = StripchatBroadcastPolicy.POST_STOP_RESUME_COOLDOWN_MS,
                        )
                    } else {
                        stopStripchatRecordingStatusMonitor()
                    }
                    webView.evaluateJavascript(
                        "if(window.__javSetStripchatRecordingState) window.__javSetStripchatRecordingState(false);",
                        null
                    )
                    notifyStripchatWatchState()
                    if (detail.contains("下播")) handleStripchatAutoStopPrivacyState()
                    if (accepted && success) {
                        Toast.makeText(
                            this@MainActivity,
                            "已停止錄影，正在背景封裝影片…",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }

            @android.webkit.JavascriptInterface
            fun isStripchatStreamRecording(): Boolean = stripchatStreamRecordingStore.isActive()

            @android.webkit.JavascriptInterface
            fun beginStripchatWatchSession(sourceUrl: String): Boolean {
                val modelKey = stripchatModelKey(sourceUrl) ?: return false
                if (stripchatWatchSessionActive && stripchatWatchSessionModelKey != modelKey) {
                    runOnUiThread {
                        Toast.makeText(
                            this@MainActivity,
                            "已有其他主播正在監錄，請先停止原工作",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    return false
                }
                stripchatWatchSessionActive = true
                stripchatWatchSessionRecording = stripchatStreamRecordingStore.isActive() ||
                    StripchatRecordingService.isRecording
                stripchatWatchSessionStarting = false
                stripchatWatchSessionUrl = normalizeStripchatModelUrl(sourceUrl)
                stripchatWatchSessionModelKey = modelKey
                stripchatWatchStartRequestedAt = 0L
                stripchatLastAutoStopAtMs = 0L
                runOnUiThread {
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    androidx.core.content.ContextCompat.startForegroundService(
                        this@MainActivity,
                        Intent(this@MainActivity, StripchatPrivacyKeepAliveService::class.java)
                            .setAction(StripchatPrivacyKeepAliveService.ACTION_START),
                    )
                    startStripchatRecordingStatusMonitor(stripchatWatchSessionUrl)
                    notifyStripchatWatchState()
                    Toast.makeText(
                        this@MainActivity,
                        if (stripchatWatchSessionRecording) LanguageManager.text(this@MainActivity, "已啟用持續監錄", "Continuous recording enabled")
                        else LanguageManager.text(this@MainActivity, "已啟用監錄，正在確認直播狀態", "Watch enabled; checking live status"),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                return true
            }

            @android.webkit.JavascriptInterface
            fun stopStripchatWatchSession() {
                runOnUiThread { stopStripchatWatchSession(manual = true) }
            }

            @android.webkit.JavascriptInterface
            fun isStripchatWatchSessionActive(sourceUrl: String): Boolean {
                val modelKey = stripchatModelKey(sourceUrl) ?: return false
                return stripchatWatchSessionActive && stripchatWatchSessionModelKey == modelKey
            }

            @android.webkit.JavascriptInterface
            fun getStripchatWatchStateLabel(sourceUrl: String): String {
                val active = stripchatWatchSessionActive &&
                    stripchatModelKey(sourceUrl) == stripchatWatchSessionModelKey
                return when (StripchatWatchState.resolve(active,
                    stripchatWatchSessionRecording || stripchatStreamRecordingStore.isActive() ||
                        StripchatRecordingService.isRecording,
                    stripchatWatchSessionStarting, stripchatWatchLiveState, stripchatWatchStatusChecked)) {
                    StripchatWatchState.INACTIVE -> LanguageManager.text(this@MainActivity, "◎ 監錄", "Watch and record")
                    StripchatWatchState.RECORDING -> LanguageManager.text(this@MainActivity, "■ 停止監錄", "Stop recording")
                    StripchatWatchState.STARTING -> LanguageManager.text(this@MainActivity, "◌ 正在啟動監錄", "Starting recording")
                    StripchatWatchState.LIVE_RETRY -> LanguageManager.text(this@MainActivity, "◌ 直播中，重試錄製", "Live; retrying recording")
                    StripchatWatchState.WAITING -> LanguageManager.text(this@MainActivity, "◌ 等待公開直播", "Waiting for public broadcast")
                    StripchatWatchState.CHECKING -> LanguageManager.text(this@MainActivity, "◌ 正在確認直播狀態", "Checking live status")
                    StripchatWatchState.UNKNOWN -> LanguageManager.text(this@MainActivity, "◌ 狀態無法確認，重試中", "Status unavailable; retrying")
                }
            }

            @android.webkit.JavascriptInterface
            fun onStripchatWatchAutoStartFailed() {
                runOnUiThread {
                    if (!stripchatWatchSessionActive) return@runOnUiThread
                    stripchatWatchSessionStarting = false
                    stripchatWatchStartRequestedAt = 0L
                    notifyStripchatWatchState()
                    scheduleStripchatRecordingStatusCheck(StripchatBroadcastPolicy.API_POLL_RETRY_MS)
                }
            }

            @android.webkit.JavascriptInterface
            fun enterStripchatPrivacyMode() {
                runOnUiThread { requestStripchatPrivacyMode() }
            }

            @android.webkit.JavascriptInterface
            fun isStripchatPrivacyMode(): Boolean =
                stripchatPrivacyDialog?.isShowing == true

            @android.webkit.JavascriptInterface
            fun onStripchatRecordingHealth(message: String) {
                android.util.Log.w("STRIPCHAT_RECORD_HEALTH", message.take(1000))
                if (message.contains("no source progress", ignoreCase = true) ||
                    message.contains("source video ended", ignoreCase = true)
                ) {
                    runOnUiThread { scheduleStripchatRecordingStatusCheck(0L) }
                }
            }

            @android.webkit.JavascriptInterface
            fun onStripchatRecordingError(stage: String, detail: String) {
                val safeStage = stage.takeIf { it in setOf("capability", "source", "canvas", "storage", "recorder", "start", "write", "overlay") }
                    ?: "recording"
                val safeDetail = detail.replace(Regex("https?://[^\\s\"<>]+"), "[URL]").take(240)
                android.util.Log.e("STRIPCHAT_RECORD_ERROR", "stage=$safeStage detail=$safeDetail")
                runOnUiThread {
                    val now = System.currentTimeMillis()
                    if (now - stripchatLastErrorToastAt >= 30_000L) {
                        stripchatLastErrorToastAt = now
                        Toast.makeText(this@MainActivity, LanguageManager.text(this@MainActivity,
                            "錄製失敗：$safeDetail", "Recording failed: $safeDetail"), Toast.LENGTH_LONG).show()
                    }
                }
            }

            @android.webkit.JavascriptInterface
            fun onStripchatLocationChanged(url: String) {
                runOnUiThread {
                    if (stripchatModelKey(url) == null) return@runOnUiThread
                    currentPageUrl = url
                    rememberStripchatModelUrl(url)
                    // Stripchat 是 SPA；先清空上一位主播的狀態，再查目前主播。
                    setFavoriteButtonVisual(false)
                    updateFavoriteIcon(url)
                    injectStripchatWatchButton(webView, url)
                }
            }
            
            @android.webkit.JavascriptInterface
            fun openUnifiedSearch(query: String) {
                runOnUiThread {
                    // Only the app-owned landing page may invoke this entry point.
                    if (webView.url?.startsWith("https://javbrowser.app/") == true || isOnLandingPage()) {
                        startActivity(Intent(this@MainActivity, UnifiedSearchActivity::class.java).apply {
                            putExtra(UnifiedSearchActivity.EXTRA_QUERY, query.trim().take(500))
                        })
                    }
                }
            }

            @android.webkit.JavascriptInterface
            fun navigateToUrl(url: String) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Connecting...", Toast.LENGTH_SHORT).show()
                    progressBar.visibility = View.VISIBLE
                    progressBar.progress = 10
                    webView.loadUrl(domainConfig.updateUrlIfNeeded(url))
                    startLoadTimeout()
                }
            }
            
            @android.webkit.JavascriptInterface
            fun showHelpDialog() {
                runOnUiThread {
                    this@MainActivity.showHelpDialog()
                }
            }
            
            @android.webkit.JavascriptInterface
            fun loadLandingPage() {
                runOnUiThread {
                    this@MainActivity.loadLandingPage()
                }
            }

            @android.webkit.JavascriptInterface
            fun onPatchLoaded(frameUrl: String) {
                android.util.Log.d("JAVHD_DEBUG", "patch loaded in frame: $frameUrl")
                // video1.javhdporn.net/p/... 播放器頁面：設為 currentVideoUrl，點 ▶ 後在 WebView 內開啟
                if (frameUrl.contains("video1.javhdporn.net/p/")) {
                    runOnUiThread {
                        if (currentVideoUrl != frameUrl) {
                            currentVideoUrl = frameUrl
                            showPlayButtonIfAllowed()
                        }
                    }
                }
            }

            @android.webkit.JavascriptInterface
            fun onStreamtapeEmbedFound(payload: String) {
                // payload 格式：frameUrl|||interceptedUrl
                val parts = payload.split("|||", limit = 2)
                val frameUrl = if (parts.size == 2) parts[0] else ""
                val rawUrl   = if (parts.size == 2) parts[1] else payload
                val url = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl

                android.util.Log.d("JAVHD_DEBUG", "intercepted frame=$frameUrl url=$url")

                // 只接受來自 javhdporn.net 相關 frame 的 URL，過濾廣告 frame
                val isJavhdFrame = frameUrl.contains("javhdporn.net") || frameUrl.contains("video1.javhdporn")
                if (!isJavhdFrame) {
                    android.util.Log.d("JAVHD_DEBUG", "skipped (ad frame): $frameUrl")
                    return
                }

                runOnUiThread {
                    when {
                        // m3u8 / mp4 / tapecontent → 直接可播放
                        url.contains(".m3u8") || url.contains(".mp4") ||
                        url.contains("tapecontent") || url.contains("get_video") -> {
                            if (currentVideoUrl != url) {
                                currentVideoUrl = url
                                // streamhls.click 不鎖 Referer，直接給外部播放器即可
                                // 不設 currentVideoReferer，playVideo() 走直連
                                currentVideoReferer = null
                                showPlayButtonIfAllowed()
                                android.util.Log.d("JAVHD_DEBUG", "direct video URL: $url")
                            }
                        }
                        // Streamtape embed URL → hidden WebView 取真實 URL
                        url.contains("streamtape") && url.contains("/e/") -> {
                            extractStreamtapeUrl(url) { videoUrl ->
                                android.util.Log.d("JAVHD_DEBUG", "video URL from embed: $videoUrl")
                                if (videoUrl != null) {
                                    currentVideoUrl = videoUrl
                                    showPlayButtonIfAllowed()
                                }
                            }
                        }
                        else -> {
                            android.util.Log.d("JAVHD_DEBUG", "unhandled url: $url")
                        }
                    }
                }
            }

            @android.webkit.JavascriptInterface
            fun saveJavCodes(codesJson: String) {
                try {
                    val arr = org.json.JSONArray(codesJson)
                    val codes = (0 until arr.length()).map { arr.getString(it) }
                    if (codes.isEmpty()) return
                    runOnUiThread { processJavCodeQueue(codes, 0) }
                } catch (e: Exception) {
                    android.util.Log.e("MainActivity", "saveJavCodes: ${e.message}")
                }
            }

            @android.webkit.JavascriptInterface
            fun checkClipboard() {
                runOnUiThread { refreshHomeClipboard() }
            }

            @android.webkit.JavascriptInterface
            fun openClipboardLink() {
                runOnUiThread {
                    val link = pendingHomeClipboardLink ?: return@runOnUiThread
                    if (webView.url == "https://javbrowser.app/" && (!privacySettings.isLockEnabled || isUnlocked)) {
                        webView.loadUrl(link.url)
                    }
                }
            }

            @android.webkit.JavascriptInterface
            fun dismissClipboardLink() {
                runOnUiThread {
                    if (webView.url == "https://javbrowser.app/") {
                        dismissedHomeClipboardUrl = pendingHomeClipboardLink?.url
                        pendingHomeClipboardLink = null
                    }
                }
            }
            @android.webkit.JavascriptInterface
            fun openTodayNew() {
                runOnUiThread {
                    startActivity(Intent(this@MainActivity, TodayNewActivity::class.java))
                }
            }

            @android.webkit.JavascriptInterface
            fun openPlaybackHistory() {
                runOnUiThread { startActivity(Intent(this@MainActivity, PlaybackHistoryActivity::class.java)) }
            }
            @android.webkit.JavascriptInterface
            fun openSalesRankings() {
                runOnUiThread {
                    startActivity(Intent(this@MainActivity, SalesRankingActivity::class.java))
                }
            }
            @android.webkit.JavascriptInterface
            fun openJavDbRanking() {
                runOnUiThread {
                    JavDbBrowseActivity.startRanking(this@MainActivity)
                }
            }
            @android.webkit.JavascriptInterface
            fun openStripchatLiveBoard() {
                runOnUiThread {
                    startActivity(Intent(this@MainActivity, StripchatLiveBoardActivity::class.java))
                }
            }
            @android.webkit.JavascriptInterface
            fun openStripchatLiveBoardFavorites() {
                runOnUiThread {
                    startActivity(Intent(this@MainActivity, StripchatLiveBoardActivity::class.java).apply {
                        putExtra(StripchatLiveBoardActivity.EXTRA_INITIAL_FILTER, "favorited")
                    })
                }
            }
            @android.webkit.JavascriptInterface
            fun openDownloads() {
                runOnUiThread {
                    startActivity(Intent(this@MainActivity, DownloadsActivity::class.java))
                }
            }
        }, "Android")

        // 在 javhdporn.net 每個 frame V8 建立時立即注入 Streamtape patch（document-start 等級）
        // 這保證 patch 在所有頁面 JS 之前執行，解決 blob iframe + document.write 時序問題
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            val stPatchScript = """
(function(){
  if(/(^|\.)stripchat\.com$/i.test(location.hostname || '')) return;
  if(window._javhd_patched) return;
  window._javhd_patched = true;
  try { Android.onPatchLoaded(location.href); } catch(e) {}
  function reportUrl(u) {
    // 把目前 frame URL 一起傳，讓 Kotlin 側判斷是否為廣告 frame
    try { Android.onStreamtapeEmbedFound(location.href + '|||' + u); } catch(e) {}
  }
  function extractST(text) {
    if(typeof text !== 'string') return;
    // Streamtape embed URL
    var m = text.match(/((?:https?:)?\/\/streamtape\.[a-z]+\/e\/[A-Za-z0-9_-]+)/);
    if(m) { reportUrl(m[1].indexOf('http')===0 ? m[1] : 'https:'+m[1]); return; }
    // tapecontent / streamtape get_video
    var m2 = text.match(/(https?:\/\/[^\s"'<>]*tapecontent[^\s"'<>]*\.(?:mp4|m3u8)[^\s"'<>]*)/);
    if(m2) { reportUrl(m2[1]); return; }
    // 任意 m3u8 URL
    var m3 = text.match(/(https?:\/\/[^\s"'<>]+\.m3u8[^\s"'<>]*)/);
    if(m3) { reportUrl(m3[1]); return; }
    // 任意 mp4 URL（至少含路徑）
    var m4 = text.match(/(https?:\/\/[^\s"'<>]+\/[^\s"'<>]+\.mp4[^\s"'<>]*)/);
    if(m4) { reportUrl(m4[1]); return; }
  }
  // Intercept XHR（player 常用 XHR 取得影片 URL）
  var _xhrOpen = XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open = function(method, url) {
    if(typeof url === 'string') extractST(url);
    return _xhrOpen.apply(this, arguments);
  };
  var _xhrResp = Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype, 'responseText');
  if(_xhrResp && _xhrResp.get) {
    Object.defineProperty(XMLHttpRequest.prototype, 'responseText', {
      get: function() {
        var r = _xhrResp.get.call(this);
        if(typeof r === 'string') extractST(r);
        return r;
      }, configurable: true
    });
  }
  // Intercept fetch（async 取得影片 URL）
  var _fetch = window.fetch;
  if(_fetch) {
    window.fetch = function(input, init) {
      var url = typeof input === 'string' ? input : (input && input.url ? input.url : '');
      extractST(url);
      return _fetch.call(this, input, init).then(function(resp) {
        var ct = resp.headers.get('content-type') || '';
        if(ct.indexOf('mpegurl') !== -1 || ct.indexOf('mp4') !== -1) {
          extractST(resp.url);
        }
        return resp;
      });
    };
  }
  // Intercept video/source element src setter
  var _mediaSrcDesc = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'src');
  if(_mediaSrcDesc && _mediaSrcDesc.set) {
    Object.defineProperty(HTMLMediaElement.prototype, 'src', {
      set: function(v) { if(typeof v==='string') extractST(v); return _mediaSrcDesc.set.call(this,v); },
      get: _mediaSrcDesc.get, configurable: true
    });
  }
  // Patch document.write / writeln
  var _w = Document.prototype.write;
  Document.prototype.write = function() {
    var c = Array.prototype.join.call(arguments,'');
    if(c.indexOf('streamtape') !== -1) extractST(c);
    return _w.apply(this, arguments);
  };
  var _wl = Document.prototype.writeln;
  Document.prototype.writeln = function() {
    var c = Array.prototype.join.call(arguments,'');
    if(c.indexOf('streamtape') !== -1) extractST(c);
    return _wl.apply(this, arguments);
  };
  // Patch innerHTML setter
  var _d = Object.getOwnPropertyDescriptor(Element.prototype,'innerHTML');
  if(_d && _d.set) {
    Object.defineProperty(Element.prototype,'innerHTML',{
      set: function(v) {
        if(typeof v==='string' && v.indexOf('streamtape')!==-1) extractST(v);
        return _d.set.call(this,v);
      },
      get: _d.get, configurable: true
    });
  }
  // Patch iframe src setter（最常見的動態注入方式）
  var _srcDesc = Object.getOwnPropertyDescriptor(HTMLIFrameElement.prototype,'src');
  if(_srcDesc && _srcDesc.set) {
    Object.defineProperty(HTMLIFrameElement.prototype,'src',{
      set: function(v) {
        if(typeof v==='string' && v.indexOf('streamtape')!==-1) extractST(v);
        return _srcDesc.set.call(this,v);
      },
      get: _srcDesc.get, configurable: true
    });
  }
  // Patch Element.setAttribute（有時直接 el.setAttribute('src','//streamtape...')）
  var _sa = Element.prototype.setAttribute;
  Element.prototype.setAttribute = function(name, value) {
    if(name==='src' && typeof value==='string' && value.indexOf('streamtape')!==-1) extractST(value);
    return _sa.call(this, name, value);
  };
  // Patch document.createElement 監控 iframe 建立後 src 的變化
  var _ce = document.createElement.bind(document);
  document.createElement = function(tag) {
    var el = _ce(tag);
    if(tag.toLowerCase()==='iframe') {
      var obs = new MutationObserver(function(muts) {
        muts.forEach(function(m) {
          if(m.attributeName==='src') {
            var s = el.getAttribute('src') || '';
            if(s.indexOf('streamtape')!==-1) extractST(s);
          }
        });
      });
      obs.observe(el, {attributes:true, attributeFilter:['src']});
    }
    return el;
  };
  // 攔截 contentDocument getter（主頁呼叫 blobIframe.contentDocument.write(...) 時觸發）
  // blob frame 雖然注入不進去，但主頁 JS 用 contentDocument 存取它時可以在主頁 context 攔截
  var _cdDesc = Object.getOwnPropertyDescriptor(HTMLIFrameElement.prototype, 'contentDocument');
  if(_cdDesc && _cdDesc.get) {
    Object.defineProperty(HTMLIFrameElement.prototype, 'contentDocument', {
      get: function() {
        var doc = _cdDesc.get.call(this);
        if(doc && !doc._javhd_write_patched) {
          doc._javhd_write_patched = true;
          // 直接在 document 實例上 patch write（不影響 prototype，只影響這個 doc）
          var _dw = doc.write ? doc.write.bind(doc) : null;
          if(_dw) {
            doc.write = function() {
              var c = Array.prototype.join.call(arguments,'');
              if(c.indexOf('streamtape')!==-1) extractST(c);
              return _dw.apply(null, arguments);
            };
          }
          var _dwl = doc.writeln ? doc.writeln.bind(doc) : null;
          if(_dwl) {
            doc.writeln = function() {
              var c = Array.prototype.join.call(arguments,'');
              if(c.indexOf('streamtape')!==-1) extractST(c);
              return _dwl.apply(null, arguments);
            };
          }
        }
        return doc;
      },
      configurable: true
    });
  }
})();
""".trimIndent()
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                webView, stPatchScript,
                setOf("*")   // 覆蓋所有 frame，包含 blob: iframe
            )
            android.util.Log.d("JAVHD_DEBUG", "addDocumentStartJavaScript registered")

            // Stripchat 專用 Document-Start MSE 無損串流攔截 Hook：
            // 讓官方 Doppio 播放器自行解開 MOUFLON v2 並餵給 MediaSource，
            // 錄影時直接以非同步 ArrayBuffer 透過 WebMessageListener 傳給原生端無損寫檔，
            // 徹底免去 Canvas 重繪、MediaRecorder 重編碼與同步 Base64 阻塞。
            val stripchatMseHookScript = """
(function() {
  try {
    if (!/(^|\.)stripchat\.com$/i.test(location.hostname || '')) return;
    if (window.__javStripchatMse) return;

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
      // 放到下一微任務/宏任務送出 IPC，絕不阻擋 appendBuffer 同步餵給解碼器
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
      postRawDirectChunk: function(sessionId, buffer) {
        var bytes = toUint8View(buffer);
        if (!bytes) return false;
        return postPacket(3, FLAG_MEDIA, 0, sessionId | 0, bytes);
      }
    };
  } catch (e) {}
})();
""".trimIndent()
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                webView, stripchatMseHookScript,
                setOf("https://*.stripchat.com", "https://stripchat.com")
            )
            android.util.Log.d("STRIPCHAT_HLS", "Stripchat MSE document-start hook registered")
        } else {
            android.util.Log.w("JAVHD_DEBUG", "DOCUMENT_START_SCRIPT not supported on this WebView version")
        }

        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.WEB_MESSAGE_LISTENER) &&
            androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)
        ) {
            androidx.webkit.WebViewCompat.addWebMessageListener(
                webView,
                "JavStripchatMseBridge",
                setOf("https://*.stripchat.com", "https://stripchat.com"),
            ) { _, message, _, _, _ ->
                if (message.type == androidx.webkit.WebMessageCompat.TYPE_ARRAY_BUFFER) {
                    val data = message.arrayBuffer
                    if (data.isNotEmpty()) {
                        stripchatStreamRecordingStore.enqueueBinaryPacket(data)
                    }
                }
            }
            android.util.Log.d("STRIPCHAT_HLS", "JavStripchatMseBridge WebMessageListener registered")
        } else {
            android.util.Log.w("STRIPCHAT_HLS", "WEB_MESSAGE_ARRAY_BUFFER not supported on this WebView")
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                val lowerUrl = url.lowercase()

                if (SupjavNavigation.blocks(currentPageUrl, url, request.isForMainFrame)) {
                    android.util.Log.d("AdBlock", "SUPJAV main-frame advertisement blocked")
                    return true
                }

                if (isRouVideoUrl(currentPageUrl) &&
                    request.url.path.orEmpty().startsWith("/api/hop/", ignoreCase = true)
                ) {
                    android.util.Log.d("AdBlock", "ROU ad navigation blocked target=$url")
                    return true
                }

                val navigationRules = siteRulesForPage(currentPageUrl)?.navigationBlock.orEmpty()
                if (navigationRules.any { it.matches(url, request.isForMainFrame) }) {
                    android.util.Log.d("AdBlock", "site navigation blocked page=$currentPageUrl target=$url")
                    return true
                }

                // Block Shopee and Lazada redirects
                if (lowerUrl.contains("shopee") || lowerUrl.contains("shp.ee") || lowerUrl.contains("lazada")) {
                    return true
                }

                // DMM region bypass: redirect "not-available-in-your-region" page
                if (lowerUrl.contains("dmm.co.jp/not-available-in-your-region") ||
                    lowerUrl.contains("dmm.com/not-available-in-your-region")) {
                    view?.loadUrl("https://video.dmm.co.jp/av/")
                    return true
                }
                
                // Handle APK download
                if (url.contains(".apk") || url.contains("down_ra")) {
                    downloadAndInstallApk(url)
                    return true
                }
                
                // 離開當前頁面前，先把目前的滾動位置存入 sessionStorage（以當前頁 URL 為 key）
                // 這樣按返回鍵回來時，onPageFinished 才能正確恢復位置
                view?.evaluateJavascript("""
                    (function() {
                        var sy = window.scrollY || window.pageYOffset || document.documentElement.scrollTop || 0;
                        if (sy > 0) {
                            var key = 'scrollPos__' + window.location.href;
                            sessionStorage.setItem(key, sy);
                        }
                    })();
                """.trimIndent(), null)
                
                // Allow navigation to target URLs
                return false
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url.toString()
                val lowerUrl = url.lowercase()
                val isMainFrame = request?.isForMainFrame ?: false

                if (isRouVideoUrl(currentPageUrl) &&
                    request?.url?.path.orEmpty().startsWith("/api/hop/", ignoreCase = true)
                ) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }

                /* AD BLOCKING DISABLED
                if (isAd(lowerUrl)) {
                    // Block ad
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream("".toByteArray()))
                }
                */

                // Video Sniffing: javhdporn.net / Streamtape CDN（必須在廣告封鎖之前，否則被提前 return 擋掉）
                // 全程 log：記錄所有含 streamtape/tapecontent 的請求，不限格式
                if (currentPageUrl.contains("javhdporn.net") &&
                    (url.contains("streamtape") || url.contains("tapecontent"))) {
                    android.util.Log.d("JAVHD_INTERCEPT", "intercepted: $url")
                }
                val isStreamtapeUrl = url.contains("streamtape") && (url.contains("get_video") || url.contains("/e/") || url.contains(".mp4"))
                val isTapecontentUrl = url.contains("tapecontent") && (url.contains(".mp4") || url.contains(".ts") || url.contains("m3u8"))
                if ((isStreamtapeUrl || isTapecontentUrl) && !AdditionalSiteMedia.isPage(currentPageUrl)) {
                    val sniffedUrl = url
                    view?.post {
                        if (currentVideoUrl != sniffedUrl) {
                            currentVideoUrl = sniffedUrl
                            showPlayButtonIfAllowed()
                        }
                    }
                    // 阻斷 WebView 繼續載入影片（節省流量）；使用者按 ▶ 才由外部播放器接管
                    return WebResourceResponse("text/plain", "utf-8", null)
                }

                // 網站專屬規則優先：allowRequests 可保護同網域封面、播放器與串流。
                val isAvplePage = currentPageUrl.contains("avple.tv", ignoreCase = true)
                val requestUri = runCatching { Uri.parse(url) }.getOrNull()
                val isAvpleMainHls = isAvplePage &&
                    (requestUri?.host.orEmpty().equals("cdnedge.live", ignoreCase = true) ||
                        requestUri?.host.orEmpty().endsWith(".cdnedge.live", ignoreCase = true)) &&
                    requestUri?.path.orEmpty().startsWith("/file/avple-asserts/hls/", ignoreCase = true) &&
                    lowerUrl.contains(".m3u8")
                // 部分 Avple 影片會改用 growcdnssedge.com 提供主 HLS；
                // 這類媒體不能被舊版 commonBlock / requestBlock 誤判為廣告。
                val isAvpleGrowMedia = isAvplePage &&
                    (requestUri?.host.orEmpty().equals("growcdnssedge.com", ignoreCase = true) ||
                        requestUri?.host.orEmpty().endsWith(".growcdnssedge.com", ignoreCase = true)) &&
                    (lowerUrl.contains(".m3u8") || lowerUrl.contains(".mp4") ||
                        lowerUrl.contains(".m4s") || lowerUrl.contains(".ts"))
                val isAvpleMediaRequest = isAvpleMainHls || isAvpleGrowMedia

                val siteRules = siteRulesForPage(currentPageUrl)
                val explicitlyAllowed = siteRules?.allowRequests?.any { it.matches(url, isMainFrame) } == true
                val siteBlocked = siteRules?.requestBlock?.any { it.matches(url, isMainFrame) } == true
                if (!explicitlyAllowed && siteBlocked && !isAvpleMediaRequest) {
                    android.util.Log.d("AdBlock", "site request blocked page=$currentPageUrl target=$url")
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream("".toByteArray()))
                }

                // Block ads dynamically from JSON rules (commonBlock)
                if (!explicitlyAllowed && !isAvpleMediaRequest && cachedBlockList.any { lowerUrl.contains(it) }) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream("".toByteArray()))
                }

                // Avple 頁面也會載入廣告 HLS；只有主影片的 cdnedge.live 路徑可以成為播放來源。
                if (isAvplePage && lowerUrl.contains(".m3u8") && !isAvpleMainHls) {
                    if (!isAvpleGrowMedia) return super.shouldInterceptRequest(view, request)
                }

                val additionalSite = AdditionalSiteMedia.isPage(currentPageUrl)
                val mediaReferer = request?.requestHeaders.orEmpty().entries
                    .firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value.orEmpty()
                if (additionalSite && !AdditionalSiteMedia.hostMatches(currentPageUrl, "supjav.com") &&
                    AdditionalSiteMedia.accepts(currentPageUrl, url, mediaReferer)) {
                    val sourcePage = currentPageUrl
                    view?.post {
                        if (currentPageUrl == sourcePage) {
                            currentVideoUrl = url
                            currentVideoReferer = mediaReferer.ifBlank { originForUrl(sourcePage).orEmpty() }
                            showPlayButtonIfAllowed()
                        }
                    }
                }
                // Video Sniffing: Check if request is for an m3u8 playlist
                // javhdporn.net 的廣告 CDN（如 streamhls.click）也會出 m3u8，跳過避免誤判
                if ((isAvpleMainHls || isAvpleGrowMedia || (url.contains(".m3u8") && !url.contains("minisite") &&
                    !currentPageUrl.contains("javhdporn.net") && !AvTodayMedia.isPage(currentPageUrl) &&
                    RouVideoStreams.playlistForPage(currentPageUrl) == null && !isAvplePage && !additionalSite))) {
                    // If URL is a resolution-specific variant (e.g. /640x360/video.m3u8),
                    // reconstruct the master playlist URL instead so we can select best quality later.
                    val normalizedUrl = normalizeMissavM3u8Url(url)
                    view?.post {
                         if (currentVideoUrl != normalizedUrl) {
                             currentVideoUrl = normalizedUrl
                             showPlayButtonIfAllowed()
                             val pageUrl = view?.url ?: ""
                             if (currentVideoReferer == null) {
                                 when {
                                     pageUrl.contains("missav") ->
                                         currentVideoReferer = originForUrl(pageUrl) ?: domainConfig.getMissAvBaseUrl()
                                     pageUrl.contains("pigav.ws") ->
                                         currentVideoReferer = originForUrl(pageUrl) ?: "https://pigav.ws/"
                                     pageUrl.contains("avtoday.io") ->
                                         currentVideoReferer = originForUrl(pageUrl) ?: "https://avtoday.io/"
                                     pageUrl.contains("avjoy.me") ->
                                         currentVideoReferer = "https://avjoy.me/"
                                     pageUrl.contains("avple.tv", ignoreCase = true) ->
                                         currentVideoReferer = originForUrl(pageUrl) ?: domainConfig.getAvpleBaseUrl()
                                     pageUrl.contains("whos.tv", ignoreCase = true) ->
                                         currentVideoReferer = originForUrl(pageUrl) ?: domainConfig.getWhosBaseUrl()
                                 }
                             }
                         }
                    }
                }
                
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                LocalErrorDiagnostics.page(url)
                AppTelemetry.siteContext(AppTelemetry.Feature.BROWSER, TelemetrySite.fromUrl(url))
                cancelPendingFileChooser()
                supjavSelectionGeneration++
                supjavMediaResolver.close()
                clearBlockedPopupViews()
                android.util.Log.d("NAV_DEBUG", "onPageStarted url=$url")
                currentPageUrl = url ?: ""   // 在 main thread 更新，供 shouldInterceptRequest 安全讀取
                if (url != null && isRouVideoUrl(url)) adFilterRules.rememberRouVideoDomain(url)
                rememberStripchatModelUrl(url)
                btnPlay.visibility = View.GONE
                setPlayButtonPlayIcon()
                clearCrossSiteCode()
                isOnJavDbVideoPage = false
                isOnJavTrailersVideoPage = false
                currentVideoUrl = null
                currentVideoReferer = null
                currentRouEpisodes = emptyList()
                currentJavdayEpisodes = emptyList()
                currentMissAvThumbnailConfig = null
                currentJableVttUrl = null
                videoFoundToastShown = false

                // DMM Cookie bypass: inject region-unlock cookie for all DMM domains
                if (url != null && (url.contains("dmm.co.jp") || url.contains("dmm.com"))) {
                    val cm = android.webkit.CookieManager.getInstance()
                    val cookie = "ckcy_remedied_check=ec_mrnhbtk; path=/"
                    cm.setCookie("https://dmm.co.jp", cookie)
                    cm.setCookie("https://special.dmm.co.jp", cookie)
                    cm.setCookie("https://video.dmm.co.jp", cookie)
                    cm.setCookie("https://www.dmm.co.jp", cookie)
                    cm.flush()
                }

                // javhdporn.net：patch Document.prototype.write 攔截 Streamtape URL
                // 頁面用空 blob iframe + contentDocument.write() 注入播放器，
                // 只需攔截 write() 的內容即可取得 Streamtape embed URL
                if (url?.contains("javhdporn.net") == true) {
                    view?.evaluateJavascript("""
                        (function(){
                            if(window._javhd_patched) return;
                            window._javhd_patched = true;
                            function extractST(text) {
                                var m = text.match(/((?:https?:)?\/\/streamtape\.[a-z]+\/e\/[A-Za-z0-9_-]+)/);
                                if(m) {
                                    var u = m[1];
                                    Android.onStreamtapeEmbedFound(u.indexOf('http') === 0 ? u : 'https:' + u);
                                }
                            }
                            // Patch document.write（父頁面寫入 blob iframe 用此方法）
                            var _write = Document.prototype.write;
                            Document.prototype.write = function() {
                                var content = Array.prototype.join.call(arguments, '');
                                if(content.indexOf('streamtape') !== -1) extractST(content);
                                return _write.apply(this, arguments);
                            };
                            // Patch document.writeln 以防萬一
                            var _writeln = Document.prototype.writeln;
                            Document.prototype.writeln = function() {
                                var content = Array.prototype.join.call(arguments, '');
                                if(content.indexOf('streamtape') !== -1) extractST(content);
                                return _writeln.apply(this, arguments);
                            };
                            // Patch innerHTML setter（有些頁面用 body.innerHTML 注入）
                            var _innerDesc = Object.getOwnPropertyDescriptor(Element.prototype, 'innerHTML');
                            if(_innerDesc && _innerDesc.set) {
                                Object.defineProperty(Element.prototype, 'innerHTML', {
                                    set: function(v) {
                                        if(typeof v === 'string' && v.indexOf('streamtape') !== -1) extractST(v);
                                        return _innerDesc.set.call(this, v);
                                    },
                                    get: _innerDesc.get,
                                    configurable: true
                                });
                            }
                        })();
                    """.trimIndent(), null)
                }

                // Show progress bar and start timeout
                if (!isOnLandingPage()) {
                    progressBar.visibility = View.VISIBLE
                    progressBar.progress = 0
                    startLoadTimeout()
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                applySiteDomRules(view, url)
                if (url != null && AdditionalSiteMedia.hostMatches(url, "javrate.com")) {
                    view?.evaluateJavascript(javrateAdLayoutHook, null)
                }
                injectCrossSiteSearchButtons(view, url)
                injectStripchatWatchButton(view, url)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                LocalErrorDiagnostics.page(url, view?.title.orEmpty())
                updateStripchatHistoryRoom(stripchatModelKey(url.orEmpty()))
                // 頁面歷史更新時（包含 goBack），重設恢復目標 URL
                // pendingScrollRestoreUrl 在 onBackPressed 中已設定好，這裡不需要額外處理
                if (url?.contains("stripchat.com", ignoreCase = true) == true && stripchatModelKey(url) != null) {
                    currentPageUrl = url
                    rememberStripchatModelUrl(url)
                    setFavoriteButtonVisual(false)
                    updateFavoriteIcon(url)
                    injectStripchatWatchButton(view, url)
                }
                if (url != null && isRouVideoUrl(url) && url != currentPageUrl) {
                    currentPageUrl = url
                    currentRouEpisodes = emptyList()
                    currentVideoUrl = null
                    currentVideoReferer = originForUrl(url)
                    if (Uri.parse(url).path.orEmpty().startsWith("/v/")) checkForVideo()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                LocalErrorDiagnostics.title(url, view?.title)
                if (url != null && AdditionalSiteMedia.isPage(url)) {
                    view?.evaluateJavascript("""
                        (function() {
                            var poster = document.getElementById('player-wrap');
                            if (poster) {
                                var match = getComputedStyle(poster).backgroundImage.match(/url\(["']?(.*?)["']?\)/);
                                if (match) window.__javMainPoster = match[1];
                            }
                            if (/(^|\.)javrate\.com${'$'}/i.test(location.hostname)) {
                                var frame = document.querySelector('#v2-player');
                                if (frame && frame.src) Android.onAdditionalPlayerFrame(frame.src);
                                return;
                            }
                            if (/(^|\.)supjav\.com${'$'}/i.test(location.hostname)) {
                                $supjavPlayerHook
                                return;
                            }
                            if (!/(^|\.)javday\.app${'$'}/i.test(location.hostname) || window.__javdayEpisodeHook) return;
                            window.__javdayEpisodeHook = true;
                            var episodePanel = document.getElementById('episodePanel');
                            if (episodePanel) Android.onAdditionalEpisodes(episodePanel.outerHTML, location.href);
                            document.addEventListener('click', function(event) {
                                var episode = event.target.closest('.episode-btn[data-url]');
                                if (episode) Android.onAdditionalEpisode(episode.getAttribute('data-url'));
                            }, true);
                            var first = document.querySelector('.episode-btn[data-url]');
                            var source = document.querySelector('video source[src], source[type="application/x-mpegURL"]');
                            var candidate = first ? first.getAttribute('data-url') : (source ? source.getAttribute('src') : '');
                            if (candidate && candidate.indexOf('${'$'}') < 0) Android.onAdditionalEpisode(candidate);
                        })();
                    """.trimIndent(), null)
                }
                android.util.Log.d("NAV_DEBUG", "onPageFinished url=$url")
                updateCopyPageUrlVisibility()
                
                // Hide progress bar and cancel timeout
                progressBar.visibility = View.GONE
                cancelLoadTimeout()

                // 利用網頁自身的 sessionStorage，以「自己的 URL」作為 key 恢復滾動位置
                // shouldOverrideUrlLoading 離開時已儲存；onBackPressed 返回時同樣儲存
                val restoreScript = """
                    (function() {
                        var key = 'scrollPos__' + window.location.href;
                        var savedY = sessionStorage.getItem(key);
                        if (savedY) {
                            var sy = parseInt(savedY, 10);
                            if (sy > 0) {
                                setTimeout(function() {
                                    window.scrollTo(0, sy);
                                    document.documentElement.scrollTop = sy;
                                    document.body.scrollTop = sy;
                                    sessionStorage.removeItem(key);
                                }, 300);
                            } else {
                                sessionStorage.removeItem(key);
                            }
                        }
                    })();
                """.trimIndent()
                view?.evaluateJavascript(restoreScript, null)
                applySiteDomRules(view, url)
                injectCrossSiteSearchButtons(view, url)
                // JavHDPorn 的固定彈窗與頁面內嵌廣告位會在載入後動態重建。
                // 只針對 JavHDPorn 移除已確認的廣告容器，避免影響其他網站的播放器 iframe。
                if (url?.contains("javhdporn.net", ignoreCase = true) == true) {
                    val javHdpornPopupCleanupJs = """
                        (function() {
                            if (window.__javHdpornPopupCleanup) return;
                            window.__javHdpornPopupCleanup = true;

                            var popupSelector = [
                                'iframe[title="bfh"]',
                                'iframe[src*="go.whitetrafsa.com"]',
                                'iframe[src*="creative.whitetrafsa.com/widgets"]',
                                'iframe[src*="cdn.pornfhd.com/files/banner_300x100.html"]',
                                'iframe[style*="2147483647"]',
                                '.header-ad-mobile',
                                '.under-player-ad-mobile',
                                'a[href*="go.javhdporn.live"]',
                                'a[href*="javhd-trk.com"]'
                            ].join(', ');

                            function removePopupFrames() {
                                try {
                                    document.querySelectorAll(popupSelector).forEach(function(frame) {
                                        frame.remove();
                                    });
                                } catch (e) {}
                            }

                            try {
                                var style = document.createElement('style');
                                style.id = '__javHdpornPopupCleanupStyle';
                                style.textContent = popupSelector + ' { display: none !important; visibility: hidden !important; }';
                                (document.head || document.documentElement).appendChild(style);
                            } catch (e) {}

                            removePopupFrames();
                            try {
                                var observer = new MutationObserver(removePopupFrames);
                                observer.observe(document.documentElement, { childList: true, subtree: true });
                                window.__javHdpornPopupObserver = observer;
                            } catch (e) {}
                        })();
                    """.trimIndent()
                    view?.evaluateJavascript(javHdpornPopupCleanupJs, null)
                }
                
                // Do NOT reset btnPlay or currentVideoUrl here, as video might have been found during load
                
                // Inject JS to remove specific ad elements
                val removeAdsJs = """
                    (function() {
                        function removeAds() {
                            // Remove iframes with ID starting with 'container-'
                            var iframes = document.querySelectorAll('iframe[id^="container-"]');
                            iframes.forEach(function(iframe) {
                                iframe.remove();
                            });
                            
                            // Remove elements with high z-index and fixed position (common for overlays)
                            var allElements = document.getElementsByTagName('*');
                            for (var i = 0; i < allElements.length; i++) {
                                var el = allElements[i];
                                var style = window.getComputedStyle(el);
                                if (style.position === 'fixed' && style.zIndex > 2000000000) {
                                    el.style.display = 'none';
                                    el.remove();
                                }
                            }

                            // Rou.Video specific ad removal - Enhanced
                            var rmpAds = document.querySelectorAll('.rmp-ad-container, .rootContent--OjJEv');
                            rmpAds.forEach(function(ad) { ad.remove(); });
                            
                            // PRIORITY: Remove ALL tscprts.com related elements (all sites)
                            var tscprtsElements = document.querySelectorAll('a[href*="tscprts.com"], a[href*="go.tscprts.com"]');
                            tscprtsElements.forEach(function(link) {
                                // Remove up to 3 levels of parent divs to ensure complete removal
                                var parent = link.parentElement;
                                for (var i = 0; i < 3 && parent; i++) {
                                    var nextParent = parent.parentElement;
                                    parent.remove();
                                    parent = nextParent;
                                }
                            });
                            
                            // Remove bottom-right floating ads by class patterns
                            var bottomRightAds = document.querySelectorAll('[class*="bottomRight"], [class*="slideAnimation"], [class*="root--"]');
                            bottomRightAds.forEach(function(ad) {
                                // Additional check: if it contains tscprts or doppiocdn links
                                if (ad.innerHTML && (ad.innerHTML.includes('tscprts.com') || ad.innerHTML.includes('doppiocdn.com'))) {
                                    ad.remove();
                                }
                            });
                            
                            // ENHANCED: Remove close-button ads and their parent containers (up to 2 levels)
                            // BUT exclude video player controls (vjs-*)
                            var closeButtons = document.querySelectorAll('[class*="close-button"]');
                            closeButtons.forEach(function(btn) {
                                // Skip if it's a video player control button
                                if (btn.className.includes('vjs-') || btn.className.includes('video-js')) {
                                    return; // Skip video player buttons
                                }
                                
                                // First, try to auto-click the button
                                try { btn.click(); } catch(e) {}
                                
                                // Remove up to 2 levels of parent to get the entire ad container
                                var parent = btn.parentElement;
                                if (parent) {
                                    var grandParent = parent.parentElement;
                                    if (grandParent) {
                                        grandParent.remove();
                                    } else {
                                        parent.remove();
                                    }
                                } else {
                                    btn.remove();
                                }
                            });
                            
                            // Remove dialog overlays by ID pattern or role
                            var dialogs = document.querySelectorAll('div[role="dialog"], div[id^="radix-"]');
                            dialogs.forEach(function(dialog) { dialog.remove(); });
                            
                            // Remove specific ad links/images - Enhanced with Safeguard
                            function isSafeToRemove(element) {
                                if (!element) return false;
                                if (element.id === 'player') return false;
                                if (element.classList.contains('video-js')) return false;
                                if (element.classList.contains('vjs-tech')) return false;
                                if (element.querySelector && (element.querySelector('#player') || element.querySelector('.video-js'))) return false;
                                return true;
                            }

                            var adLinks = document.querySelectorAll('a[href*="ra12.xyz"], a[href*="tscprts.com"], a[href*="doppiocdn.com"], img[src*="doppiocdn.com"]');
                            adLinks.forEach(function(link) { 
                                var parent = link.closest('div');
                                if (parent && isSafeToRemove(parent)) {
                                    parent.remove();
                                } else {
                                    link.remove(); 
                                }
                            });

                            // Generic removal for bottom floating ads (all sites now, not just rou.video)
                            var allDivs = document.getElementsByTagName('div');
                            for (var i = 0; i < allDivs.length; i++) {
                                var el = allDivs[i];
                                var style = window.getComputedStyle(el);
                                // Check for fixed position at bottom or bottom-right
                                if (style.position === 'fixed' && (style.bottom === '0px' || parseInt(style.bottom) < 100)) {
                                    // Check if contains ad indicators
                                    if (el.innerText.includes('Close') || el.innerHTML.includes('ra12.xyz') || 
                                        el.innerHTML.includes('tscprts') || el.innerHTML.includes('go.tscprts') ||
                                        el.innerHTML.includes('blob:') || style.zIndex > 100) {
                                        el.style.display = 'none';
                                        el.remove();
                                    }
                                }
                            }


                            // Auto-click "Close ad" buttons (but skip video player controls)
                            var buttons = document.querySelectorAll('button, div[role="button"], a');
                            buttons.forEach(function(btn) {
                                // Skip video player controls
                                if (btn.className.includes('vjs-') || btn.className.includes('video-js')) {
                                    return;
                                }
                                
                                var text = btn.innerText || "";
                                if (text.toLowerCase().includes("close ad") || (text.toLowerCase() === "close" && !btn.closest('.video-js')) || text.includes("×")) {
                                    // Check if it looks like an ad close button (heuristic)
                                    if (btn.className.includes("close") || btn.className.includes("dismiss") || 
                                        (btn.style.position === 'absolute' && btn.style.top)) {
                                        try { btn.click(); } catch(e) {}
                                        btn.remove(); // Remove it after clicking just in case
                                    }
                                }
                            });
                        }
                        
                        // Run immediately and periodically
                        removeAds();
                        setInterval(removeAds, 1000);
                    })();
                """.trimIndent()
                // view?.evaluateJavascript(removeAdsJs, null) // DISABLED FOR TESTING

                // New MISSAV Ad Blocking Logic
                if (url?.contains("missav") == true || url?.contains("jable") == true || url?.let(::isRouVideoUrl) == true || url?.contains("avjoy.me") == true || url?.contains("javhdporn.net") == true || url?.contains("7mmtv", ignoreCase = true) == true || url?.contains("7tv", ignoreCase = true) == true || url?.contains("avple.tv", ignoreCase = true) == true || url?.contains("whos.tv", ignoreCase = true) == true) {
                    val missavAdBlockJs = """
                        (function() {
                            'use strict';

                            // Avple 的播放器與 Whos 的登入/註冊對話框都屬於頁面內容，
                            // 不套用這段舊的通用 DOM 清理器；網路層的精確廣告規則仍會生效。
                            if (/((^|\.)avple\.tv|(^|\.)whos\.tv)$/i.test(window.location.hostname || '')) {
                                return;
                            }

                            // 1. 攔截彈窗與惡意跳轉邏輯
                            var websites = ["missav.com/pop", "tsyndicate.com/api", "${domainConfig.getMissAvDomain()}/pop"];
                            var url = window.location.href;
                            for (var i = 0; i < websites.length; i++) {
                                // 簡單的正則匹配
                                if (url.indexOf(websites[i]) !== -1) {
                                    // 在WebView中，window.close() 可能無效，通常需要透過 about:blank 停止加載
                                    window.location.href = "about:blank";
                                    return; // 停止後續執行
                                }
                            }

                            // 2. 移除廣告 DOM 元素的函數
                            function cleanAds() {
                                // 移除特定的廣告區塊 (class 僅為 mx-auto 的元素)
                                try {
                                    const mxauto = document.querySelectorAll('.mx-auto:not([class*=" "])');
                                    mxauto.forEach(node => node.remove());
                                } catch (e) {}

                                // 移除特定的 root + bottomRight 廣告區塊 (動態識別)
                                try {
                                    // 1. 注入 CSS 強制隱藏
                                    var style = document.createElement('style');
                                    style.innerHTML = `
                                        div[class*="root"][class*="bottomRight"],
                                        div[role="dialog"]:not([data-slot="sheet-content"]),
                                        div[id^="radix-"]:not([data-slot="sheet-content"]),
                                        div[id^="__clb-spot_"],
                                        div[id^="ts_ad_"],
                                        div[id^="exo-native-widget"],
                                        .exo-native-widget,
                                        div[data-banner-id],
                                        .rmp-ad-container,
                                        script[src*="magsrv.com"],
                                        ins[data-zoneid],
                                        ins {
                                            display: none !important;
                                        }
                                    `;
                                    document.head.appendChild(style);

                                    // 2. 使用 MutationObserver 監聽並移除
                                    var observer = new MutationObserver(function(mutations) {
                                        // Safeguard function
                                        function isSafeToRemove(element) {
                                            if (!element || !element.tagName) return false;
                                            var tag = element.tagName.toLowerCase();
                                            if (tag === 'html' || tag === 'body' || tag === 'video' || tag === 'iframe') return false;
                                            if (element.id === 'player') return false;
                                            if (element.classList && (element.classList.contains('video-js') || element.classList.contains('vjs-tech'))) return false;
                                            if (element.querySelector && (element.querySelector('video') || element.querySelector('iframe') || element.querySelector('#player') || element.querySelector('.video-js'))) return false;
                                            return true;
                                        }

                                        mutations.forEach(function(mutation) {
                                            mutation.addedNodes.forEach(function(node) {
                                                if (node.nodeType === 1) { // Element
                                                    // Check if node matches generic ad selectors
                                                    if (node.matches && (
                                                        node.matches('div[class*="root"][class*="bottomRight"]') ||
                                                        (node.matches('div[role="dialog"]') && node.getAttribute('data-slot') !== 'sheet-content') ||
                                                        (node.matches('div[id^="radix-"]') && node.getAttribute('data-slot') !== 'sheet-content') ||
                                                        node.matches('div[id^="__clb-spot_"]') ||
                                                        node.matches('div[id^="ts_ad_"]') ||
                                                        node.matches('div[data-banner-id]') ||
                                                        node.matches('.rmp-ad-container') ||
                                                        node.matches('ins')
                                                    )) {
                                                        if (isSafeToRemove(node)) {
                                                            node.remove();
                                                        }
                                                    }
                                                    
                                                    // Check for Rou.Video specific cards (已停用以避免誤刪播放器)
                                                    // if (node.matches && node.matches('div[data-slot="card"]')) {
                                                    //     if (isSafeToRemove(node) && (node.innerText.includes('通告') || node.innerHTML.includes('ra12.xyz'))) {
                                                    //         node.remove();
                                                    //     }
                                                    // }

                                                    // Check for dynamic ad links
                                                    if (node.matches && (node.matches('a[href*="ra12.xyz"]') || node.matches('a[href*="rdz1.xyz"]'))) {
                                                        // 安全容器查找：最多往上 3 層，且確保容器不含影片內容連結
                                                        var safeContainer = null;
                                                        var cur = node.parentElement;
                                                        for (var _i = 0; _i < 3 && cur; _i++) {
                                                            // 若容器含有影片內容連結，停止往上找（避免誤刪影片列表）
                                                            if (cur.querySelector && cur.querySelector('a[href^="/v/"]')) break;
                                                            safeContainer = cur;
                                                            cur = cur.parentElement;
                                                        }
                                                        if (safeContainer && isSafeToRemove(safeContainer)) {
                                                            safeContainer.remove();
                                                        } else {
                                                            node.remove();
                                                        }
                                                    }

                                                    // Check children of added node for ad links
                                                    var dynamicAdLinks = node.querySelectorAll('a[href*="ra12.xyz"], a[href*="rdz1.xyz"]');
                                                    dynamicAdLinks.forEach(link => {
                                                        // 安全容器查找：最多往上 3 層，且確保容器不含影片內容連結
                                                        var safeContainer = null;
                                                        var cur = link.parentElement;
                                                        for (var _j = 0; _j < 3 && cur; _j++) {
                                                            if (cur.querySelector && cur.querySelector('a[href^="/v/"]')) break;
                                                            safeContainer = cur;
                                                            cur = cur.parentElement;
                                                        }
                                                        if (safeContainer && isSafeToRemove(safeContainer)) {
                                                            safeContainer.remove();
                                                        } else {
                                                            link.remove();
                                                        }
                                                    });
                                                    
                                                    // Also check children
                                                    var ads = node.querySelectorAll('div[class*="root"][class*="bottomRight"], div[role="dialog"]:not([data-slot="sheet-content"]), div[id^="radix-"]:not([data-slot="sheet-content"]), div[id^="__clb-spot_"], div[id^="ts_ad_"], div[data-banner-id], .rmp-ad-container, ins');
                                                    ads.forEach(ad => {
                                                        if (isSafeToRemove(ad)) {
                                                            ad.remove();
                                                        }
                                                    });
                                                }
                                            });
                                        });
                                    });
                                    observer.observe(document.body, { childList: true, subtree: true });

                                    // 3. 初始移除 (播放器可能還沒載入，避免誤刪)
                                    function cleanAdsInitial() {
                                        // Safeguard
                                        function isSafeToRemove(element) {
                                            if (!element) return false;
                                            if (element.id === 'player') return false;
                                            if (element.classList.contains('video-js')) return false;
                                            if (element.classList.contains('vjs-tech')) return false;
                                            if (element.querySelector && (element.querySelector('#player') || element.querySelector('.video-js'))) return false;
                                            return true;
                                        }

                                        // Generic selectors (不包括 card，因為播放器可能還沒載入)
                                        const selectors = [
                                            'div[class*="root"][class*="bottomRight"]',
                                            'div[role="dialog"]:not([data-slot="sheet-content"])',
                                            'div[id^="radix-"]:not([data-slot="sheet-content"])',
                                            'div[id^="__clb-spot_"]',
                                            'div[id^="ts_ad_"]',
                                            'div[id^="exo-native-widget"]',
                                            '.exo-native-widget',
                                            'div[data-banner-id]',
                                            '.rmp-ad-container',
                                            'ins[data-zoneid]',
                                            'ins'
                                        ];
                                        
                                        selectors.forEach(selector => {
                                            document.querySelectorAll(selector).forEach(node => {
                                                if (isSafeToRemove(node)) {
                                                    node.style.display = 'none';
                                                    node.remove();
                                                }
                                            });
                                        });
                                        
                                        // Remove magsrv.com ad scripts (jable.tv)
                                        document.querySelectorAll('script[src*="magsrv.com"]').forEach(script => {
                                            script.remove();
                                        });
                                        
                                        // Generic ad links and their containers
                                        // 注意：不可使用 closest('.grid')，會誤刪整個影片列表！
                                        // 改為最多往上 3 層找容器，且確保容器不含影片內容連結
                                        document.querySelectorAll('a[href*="ra12.xyz"], a[href*="rdz1.xyz"]').forEach(link => {
                                            var safeContainer = null;
                                            var cur = link.parentElement;
                                            for (var _k = 0; _k < 3 && cur; _k++) {
                                                if (cur.querySelector && cur.querySelector('a[href^="/v/"]')) break;
                                                safeContainer = cur;
                                                cur = cur.parentElement;
                                            }
                                            if (safeContainer && isSafeToRemove(safeContainer)) {
                                                safeContainer.remove();
                                            } else {
                                                link.remove();
                                            }
                                        });
                                    }
                                    
                                    
                                    cleanAdsInitial();
                                } catch (e) {}

                                // 嘗試點擊各種類型的關閉按鈕
                                // 註：這些 Class 名稱可能是混淆過的，網站更新後可能失效
                                const closeSelectors = [
                                    ".close-button--wsOv0",
                                    ".absolute.top-1.right-1.p-0.5.bg-black.rounded-lg.opacity-70"
                                ];

                                closeSelectors.forEach(selector => {
                                    const btns = document.querySelectorAll(selector);
                                    btns.forEach(btn => btn.click());
                                });
                            }

                            // 執行邏輯
                            cleanAds();

                            // 延遲執行 (應對動態加載的廣告)
                            setTimeout(cleanAds, 1000);
                            setTimeout(cleanAds, 2500);
                            setTimeout(cleanAds, 5000);

                        })();
                    """.trimIndent()
                    view?.evaluateJavascript(missavAdBlockJs, null)
                }
                
                checkForVideo()
                updateFavoriteIcon()

                if (url?.contains("stripchat.com", ignoreCase = true) == true) {
                    injectStripchatWatchButton(view, url)
                    view?.evaluateJavascript(
                        """
                        (function() {
                            if (window.__javStripchatBookmarkWatcher) return;
                            window.__javStripchatBookmarkWatcher = true;
                            var lastUrl = '';
                            function notifyLocation() {
                                var current = location.href;
                                if (current === lastUrl) return;
                                lastUrl = current;
                                try { Android.onStripchatLocationChanged(current); } catch (e) {}
                            }
                            ['pushState', 'replaceState'].forEach(function(name) {
                                var original = history[name];
                                history[name] = function() {
                                    var result = original.apply(this, arguments);
                                    setTimeout(notifyLocation, 0);
                                    return result;
                                };
                            });
                            window.addEventListener('popstate', notifyLocation);
                            setInterval(notifyLocation, 500);
                            notifyLocation();
                        })();
                        """.trimIndent(),
                        null
                    )
                }

                // JavDB 影片詳情頁：收藏統一使用左側愛心，避免顯示重複的書籤按鈕。
                if (url?.matches(Regex("https://javdb\\.com/v/[A-Za-z0-9]+.*")) == true) {
                    isOnJavDbVideoPage = true
                    btnPlay.visibility = View.GONE
                }

                // JavTrailers 影片詳情頁也統一使用左側愛心收藏。
                if (url?.contains("javtrailers.com/ja/video/") == true) {
                    isOnJavTrailersVideoPage = true
                    btnPlay.visibility = View.GONE
                }

                // javtrailers.com/ja/videos：頁面載入後等 5 秒再點「本日の新着」開關
                if (url?.contains("javtrailers.com/ja/videos") == true) {
                    val autoClickNewArrivalJs = """
                        setTimeout(function() {
                            var sw = document.getElementById('flexSwitchCheckDefault');
                            if (sw && !sw.checked) {
                                sw.click();
                            }
                        }, 5000);
                    """.trimIndent()
                    view?.evaluateJavascript(autoClickNewArrivalJs, null)
                }

                // 分享傳入的番號：landing page 載完後注入
                if (url == "https://javbrowser.app/" && pendingJavCodesFromShare.isNotEmpty()) {
                    val codesJson = org.json.JSONArray(pendingJavCodesFromShare).toString()
                        .replace("\\", "\\\\").replace("'", "\\'")
                    view?.evaluateJavascript("prefillJavCodes('$codesJson')", null)
                    pendingJavCodesFromShare = emptyList()
                }
            }
        }

        webView.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                filePathCallback: android.webkit.ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (filePathCallback == null) return false
                if (fileChooserInFlight || fileChooserParams == null) {
                    filePathCallback.onReceiveValue(null)
                    return true
                }
                pendingFileChooser = filePathCallback
                try {
                    val pickerIntent = fileChooserParams.createIntent().apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    fileChooserInFlight = true
                    chooseWebFiles.launch(pickerIntent)
                } catch (_: Exception) {
                    fileChooserInFlight = false
                    cancelPendingFileChooser()
                    Toast.makeText(this@MainActivity,
                        LanguageManager.text(this@MainActivity, "無法開啟檔案選擇器", "Unable to open the file picker"),
                        Toast.LENGTH_SHORT).show()
                }
                return true
            }


            override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage?): Boolean {
                if (consoleMessage != null) {
                    webConsoleDiagnostics.sample(android.os.SystemClock.elapsedRealtime()) {
                        consoleMessage.message()
                    }?.let { android.util.Log.d("STRIPCHAT_HLS", it) }
                }
                // Consume discarded messages as well; do not forward oversized logs.
                return true
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                super.onReceivedTitle(view, title)
                LocalErrorDiagnostics.title(view?.url, title)
            }

            // 全螢幕：影片播放器按放大時呼叫
            override fun onShowCustomView(view: android.view.View?, callback: CustomViewCallback?) {
                if (customView != null) {
                    onHideCustomView()
                }
                customView = view
                customViewCallback = callback
                fullscreenContainer.addView(view)
                fullscreenContainer.visibility = android.view.View.VISIBLE
                btnCrossSiteSearch.visibility = View.GONE
                btnJavDbReviews.visibility = View.GONE
                if (::tvJavDbReviewBadge.isInitialized) tvJavDbReviewBadge.visibility = View.GONE
                btnCopyPageUrl.visibility = View.GONE
                val isStripchatFullscreen = webView.url
                    ?.contains("stripchat.com", ignoreCase = true) == true
                if (isStripchatFullscreen) {
                    // Stripchat 同時有直式與橫式直播；依實際影片比例選擇方向。
                    // 先保留手機目前方向，取得 metadata 後再鎖定對應感應方向。
                    requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    webView.evaluateJavascript(
                        "(function(){var v=document.querySelector('video.video-element,video');" +
                            "return !!(v&&v.videoWidth>0&&v.videoHeight>0&&v.videoHeight>v.videoWidth);})()"
                    ) { result ->
                        requestedOrientation = if (result == "true") {
                            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                        } else {
                            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        }
                    }
                } else {
                    // 其他網站維持原有的全螢幕橫向行為。
                    requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }
                // 沉浸模式
                window.decorView.systemUiVisibility =
                    android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                    android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            }

            // 全螢幕：關閉時呼叫（包含播放器內建的關閉按鈕）
            override fun onHideCustomView() {
                fullscreenContainer.removeAllViews()
                fullscreenContainer.visibility = android.view.View.GONE
                customViewCallback?.onCustomViewHidden()
                customView = null
                customViewCallback = null
                // 恢復直向 + 系統 UI
                requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                window.decorView.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_VISIBLE
                if (isStripchatOverlayActive) {
                    setStripchatPlayerChromeHidden(false)
                } else {
                    updateCrossSiteSearchButtonVisibility()
                }
            }

            // 封殺所有 popup（javhdporn.net / Streamtape 點播放時會彈廣告分頁）
            override fun onCreateWindow(
                view: android.webkit.WebView?, isDialog: Boolean,
                isUserGesture: Boolean, resultMsg: android.os.Message?
            ): Boolean {
                if ((AdditionalSiteMedia.hostMatches(currentPageUrl, "supjav.com") ||
                        AdditionalSiteMedia.hostMatches(currentPageUrl, "javrate.com")) && resultMsg != null) {
                    val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                    // A rejected window.open() may trigger the site's same-tab fallback.
                    // Accept an isolated, script-free window and discard its navigation instead.
                    val popup = WebView(this@MainActivity)
                    blockedPopupViews.add(popup)
                    fun discard() {
                        popup.post {
                            if (blockedPopupViews.remove(popup)) popup.destroy()
                        }
                    }
                    popup.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            discard()
                            return true
                        }

                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse =
                            WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    }
                    popup.webChromeClient = object : android.webkit.WebChromeClient() {
                        override fun onCloseWindow(window: WebView?) { discard() }
                    }
                    transport.webView = popup
                    resultMsg.sendToTarget()
                    popup.postDelayed({ discard() }, 15_000)
                    return true
                }
                return false
            }
        }
    }

    private fun isAd(url: String): Boolean {
        val adKeywords = listOf(
            // General ad networks
            "googleads", "doubleclick", "adservice", "googlesyndication",
            "adnxs", "advertising", "adsystem", "adtech", "adform",
            
            // Adult ad networks (common on these sites)
            "popunder", "juicyads", "exoclick", "trafficjunky", 
            "plugrush", "adsterra", "popcash", "propeller", "popads",
            "tsyndicate", "realsrv", "hilltopads", "adcash",
            
            // Tracking & Analytics that might show popups
            "pubmatic", "outbrain", "taboola", "smartadserver",
            "criteo", "bidvertiser", "vibrantmedia",
            
            // Keywords in URL paths
            "/ads/", "/ad/", "/banner/", "/popup/", "/popunder/",
            "banner", "sponsor", "tracking", "clicktrack",
            
            // Specific domains requested by user
            "myavlive.com", "snaptrckr.fun", "stripchat.com", 
            "adxadserv.com", "fluxtrck.site", "ra12.xyz"
        )
        
        // Check if URL contains any ad keyword
        return adKeywords.any { url.contains(it) }
    }

    private fun checkForVideo() {
        val url = webView.url ?: return
        
        // Only check on likely video pages to save resources
        // Jable: /videos/
        // MissAV: usually has UUID or just check all pages on missav domain
        
        // Inject JS to monitor video element for src changes and intercept network requests for rou.video
        if (isRouVideoUrl(url)) {
            val monitorJs = """
                (function() {
                    if (window.rouVideoMonitor) return; // Already monitoring
                    window.rouVideoMonitor = true;
                    
                    // 1. Monitor <video> tag (for older implementation)
                    var checkInterval = setInterval(function() {
                        var video = document.querySelector('video');
                        if (video && video.src && video.src.startsWith('http') && video.src.indexOf('.m3u8') !== -1) {
                            Android.onVideoFound(video.src);
                            clearInterval(checkInterval);
                        }
                    }, 1000); // Check every second
                    
                    // Stop checking after 30 seconds
                    setTimeout(function() { clearInterval(checkInterval); }, 30000);

                    function reportRouVideo(value) {
                        try {
                            var resolved = new URL(String(value || ''), location.href);
                            if (!resolved.searchParams.has('kind') &&
                                (/\/api\/hls\//i.test(resolved.pathname) || /\.m3u8(?:$|[?#])/i.test(resolved.href))) {
                                Android.onVideoFound(resolved.href);
                                return true;
                            }
                        } catch (e) {}
                        return false;
                    }

                    // 2. Intercept Fetch API；新版入口是沒有副檔名的 /api/hls/{id}
                    var originalFetch = window.fetch;
                    window.fetch = async function() {
                        var fetchUrl = arguments[0];
                        var urlStr = typeof fetchUrl === 'string' ? fetchUrl : (fetchUrl && fetchUrl.url ? fetchUrl.url : '');
                        reportRouVideo(urlStr);
                        return originalFetch.apply(this, arguments);
                    };

                    // 3. Intercept XHR to sniff
                    var originalXhrOpen = XMLHttpRequest.prototype.open;
                    XMLHttpRequest.prototype.open = function(method, requestUrl) {
                        reportRouVideo(requestUrl);
                        return originalXhrOpen.apply(this, arguments);
                    };
                })();
            """.trimIndent()
            webView.evaluateJavascript(monitorJs, null)
        }

        if (url.contains("pigav.ws")) {
            val monitorJs = """
                (function() {
                    if (window.pigAvMonitor) return;
                    window.pigAvMonitor = true;

                    function normalizeUrl(url) {
                        return String(url || '')
                            .replace(/\\u0026/g, '&')
                            .replace(/&amp;/g, '&');
                    }

                    function reportFromText(text) {
                        if (!text) return false;
                        var source = normalizeUrl(String(text));
                        var m3u8 = source.match(/https?:\/\/[^"'\\s<>]+\.m3u8[^"'\\s<>]*/i);
                        if (m3u8 && m3u8[0]) {
                            Android.onVideoFound(m3u8[0]);
                            return true;
                        }
                        var mp4 = source.match(/https?:\/\/[^"'\\s<>]+\.mp4[^"'\\s<>]*/i);
                        if (mp4 && mp4[0]) {
                            Android.onVideoFound(mp4[0]);
                            return true;
                        }
                        return false;
                    }

                    var checkInterval = setInterval(function() {
                        var video = document.querySelector('video');
                        if (video && video.src && video.src.startsWith('http')) {
                            if (reportFromText(video.src)) clearInterval(checkInterval);
                            return;
                        }
                        var source = document.querySelector('video source[src]');
                        if (source && source.src && source.src.startsWith('http')) {
                            if (reportFromText(source.src)) clearInterval(checkInterval);
                        }
                    }, 1000);

                    setTimeout(function() { clearInterval(checkInterval); }, 30000);

                    var originalFetch = window.fetch;
                    if (originalFetch) {
                        window.fetch = function() {
                            var fetchUrl = arguments[0];
                            var urlStr = typeof fetchUrl === 'string' ? fetchUrl : (fetchUrl && fetchUrl.url ? fetchUrl.url : '');
                            reportFromText(urlStr);
                            return originalFetch.apply(this, arguments).then(function(resp) {
                                try {
                                    reportFromText(resp && resp.url ? resp.url : '');
                                    var clone = resp.clone();
                                    clone.text().then(function(text) {
                                        reportFromText(text);
                                    }).catch(function(){});
                                } catch (e) {}
                                return resp;
                            });
                        };
                    }

                    var originalXhrOpen = XMLHttpRequest.prototype.open;
                    XMLHttpRequest.prototype.open = function(method, requestUrl) {
                        this._pigavRequestUrl = requestUrl;
                        if (typeof requestUrl === 'string') reportFromText(requestUrl);
                        return originalXhrOpen.apply(this, arguments);
                    };

                    var originalXhrSend = XMLHttpRequest.prototype.send;
                    XMLHttpRequest.prototype.send = function() {
                        this.addEventListener('load', function() {
                            try {
                                reportFromText(this.responseURL || this._pigavRequestUrl || '');
                                if (typeof this.responseText === 'string') reportFromText(this.responseText);
                            } catch (e) {}
                        });
                        return originalXhrSend.apply(this, arguments);
                    };

                    setTimeout(function() {
                        try {
                            var videoId = '';
                            var pathMatch = (location.pathname || '').match(/\/w\/([A-Za-z0-9_-]+)/);
                            if (pathMatch && pathMatch[1]) videoId = pathMatch[1];
                            if (!videoId) {
                                var ogVideo = document.querySelector('meta[property="og:video:url"]');
                                var embedUrl = ogVideo ? (ogVideo.getAttribute('content') || '') : '';
                                var embedMatch = embedUrl.match(/\/videos\/embed\/([A-Za-z0-9_-]+)/);
                                if (embedMatch && embedMatch[1]) videoId = embedMatch[1];
                            }
                            if (!videoId) return;
                            fetch(location.origin + '/api/v1/videos/' + encodeURIComponent(videoId))
                                .then(function(resp) { return resp.text(); })
                                .then(function(text) { reportFromText(text); })
                                .catch(function(){});
                        } catch (e) {}
                    }, 800);
                })();
            """.trimIndent()
            webView.evaluateJavascript(monitorJs, null)
        }

        if (url.contains("avtoday.io", ignoreCase = true)) {
            val monitorJs = """
                (function() {
                    if (window.avTodayMonitor) return;
                    window.avTodayMonitor = true;

                    function normalizeUrl(value) {
                        if (!value) return '';
                        try { return new URL(value, location.href).href; } catch (e) { return String(value); }
                    }

                    function applyPreviewPosters(root) {
                        var scope = root && root.querySelectorAll ? root : document;
                        scope.querySelectorAll('video.preview-video').forEach(function(video) {
                            if (video.getAttribute('poster')) return;
                            var background = video.style.backgroundImage ||
                                window.getComputedStyle(video).backgroundImage || '';
                            var match = background.match(/url\(["']?([^"')]+)["']?\)/i);
                            if (!match || !match[1]) return;
                            var posterUrl = normalizeUrl(match[1]);
                            if (posterUrl) video.setAttribute('poster', posterUrl);
                        });
                    }

                    function report(value, playerUrl) {
                        var candidate = normalizeUrl(value);
                        if (/^https?:\/\/[^"'\s<>]+\.(?:m3u8|mp4)(?:[?#][^"'\s<>]*)?$/i.test(candidate)) {
                            Android.onAvTodayMedia(candidate, playerUrl, location.href);
                            return true;
                        }
                        return false;
                    }

                    function reportFromText(text, playerUrl) {
                        if (!text) return false;
                        var match = String(text)
                            .replace(/\\u0026/g, '&')
                            .replace(/&amp;/g, '&')
                            .match(/(?:var|let|const)\s+(?:video_link|m3u8_url)\s*=\s*['"](https?:\/\/[^"'\s<>]+\.(?:m3u8|mp4)(?:[?#][^"'\s<>]*)?)['"]/i);
                        return !!(match && report(match[1], playerUrl));
                    }

                    function inspectPlayerFrame() {
                        var frame = document.querySelector('iframe.video-frame, iframe[src*="/player?s="]');
                        if (!frame) return;
                        var src = normalizeUrl(frame.getAttribute('src') || frame.src || '');
                        if (!src) return;
                        try {
                            var player = frame.contentWindow;
                            if (player && (report(player.video_link, src) || report(player.m3u8_url, src))) return;
                            var doc = frame.contentDocument;
                            if (doc && reportFromText(doc.documentElement.innerHTML || '', src)) return;
                        } catch (e) {}

                        fetch(src, { credentials: 'include' })
                            .then(function(response) { return response.text(); })
                            .then(function(text) { if (frame.src === src) reportFromText(text, src); })
                            .catch(function() {});
                    }

                    applyPreviewPosters(document);
                    try {
                        new MutationObserver(function(mutations) {
                            mutations.forEach(function(mutation) {
                                mutation.addedNodes.forEach(function(node) {
                                    if (!node || node.nodeType !== 1) return;
                                    if (node.matches && node.matches('video.preview-video')) {
                                        applyPreviewPosters(node.parentNode || document);
                                    } else {
                                        applyPreviewPosters(node);
                                    }
                                });
                            });
                        }).observe(document.documentElement, { childList: true, subtree: true });
                    } catch (e) {}
                    inspectPlayerFrame();
                    document.addEventListener('load', function(e) {
                        if (e.target && e.target.matches && e.target.matches('iframe.video-frame')) inspectPlayerFrame();
                    }, true);
                    setTimeout(function() { applyPreviewPosters(document); }, 500);
                    setTimeout(function() { applyPreviewPosters(document); }, 1800);
                    setTimeout(inspectPlayerFrame, 1200);
                    setTimeout(inspectPlayerFrame, 3000);
                })();
            """.trimIndent()
            webView.evaluateJavascript(monitorJs, null)
        }

        if (url.contains("stripchat.com", ignoreCase = true)) {
            val knownStripchatUrl = org.json.JSONObject.quote(lastStripchatModelUrl ?: url)
            val monitorJs = """
                (function() {
                    if (window.stripchatMonitor) return;
                    window.stripchatMonitor = true;
                    var knownModelUrl = $knownStripchatUrl;

                    function log(message) {
                        try { Android.onStripchatDebug(String(message)); } catch (e) {}
                        try { console.log('[STRIPCHAT_HLS] ' + message); } catch (e) {}
                    }
                    log('inject monitor url=' + location.href + ' known=' + knownModelUrl);

                    function normalizeUrl(value) {
                        return String(value || '')
                            .replace(/\\u0026/g, '&')
                            .replace(/&amp;/g, '&');
                    }

                    function looksLikePlayableHls(value) {
                        var url = normalizeUrl(value);
                        return /^https?:\/\/[^"'\\s<>]+\.m3u8[^"'\\s<>]*$/i.test(url) &&
                            /(?:doppiocdn|\/hls\/)/i.test(url);
                    }

                    function reportPlayableUrl(value, reason) {
                        var playableUrl = normalizeUrl(value);
                        if (looksLikePlayableHls(playableUrl)) {
                            log('found ' + reason + '=' + playableUrl);
                            Android.onVideoFound(playableUrl);
                            return true;
                        }
                        return false;
                    }

                    function usernameFromUrl(value) {
                        try {
                            var u = new URL(value, location.href);
                            var path = (u.pathname || '').replace(/^\/+|\/+$/g, '');
                            if (!path || path.indexOf('/') !== -1) return '';
                            if (/^(login|signup|favorites|models|search|category|tags)$/i.test(path)) return '';
                            return decodeURIComponent(path);
                        } catch (e) {
                            return '';
                        }
                    }

                    function usernameFromPath() {
                        var fromKnown = usernameFromUrl(knownModelUrl);
                        if (fromKnown) return fromKnown;
                        var fromPath = usernameFromUrl(location.href);
                        if (fromPath) return fromPath;
                        var canonical = document.querySelector('link[rel="canonical"]');
                        var fromCanonical = canonical ? usernameFromUrl(canonical.getAttribute('href') || '') : '';
                        if (fromCanonical) return fromCanonical;
                        var ogUrl = document.querySelector('meta[property="og:url"]');
                        return ogUrl ? usernameFromUrl(ogUrl.getAttribute('content') || '') : '';
                    }

                    function reportApiPayload(payload) {
                        try {
                            var user = payload && payload.user && payload.user.user ? payload.user.user : null;
                            var cam = payload && (payload.cam || (payload.model && payload.model.cam) || {});
                            var roomId = (user && user.id) || cam.roomId || cam.room_id || cam.id || '';
                            var status = (user && (user.status || user.isLive)) || cam.status || cam.isCamAvailable || '';
                            if (!roomId) {
                                log('api payload missing room id status=' + status);
                                return false;
                            }
                            var candidates = [
                                'https://edge-hls.doppiocdn.com/hls/' + roomId + '/master/' + roomId + '_auto.m3u8',
                                'https://edge-hls.doppiocdn.org/hls/' + roomId + '/master/' + roomId + '_auto.m3u8',
                                'https://edge-hls.doppiocdn.net/hls/' + roomId + '/master/' + roomId + '_auto.m3u8',
                                'https://edge-hls.doppiocdn.com/hls/' + roomId + '/master/' + roomId + '.m3u8',
                                'https://edge-hls.doppiocdn.org/hls/' + roomId + '/master/' + roomId + '.m3u8',
                                'https://edge-hls.doppiocdn.net/hls/' + roomId + '/master/' + roomId + '.m3u8'
                            ];
                            log('api roomId=' + roomId + ' status=' + status + ' candidate=' + candidates[0]);
                            Android.onVideoFound(candidates[0]);
                            return true;
                        } catch (e) {
                            log('api parse failed=' + e);
                            return false;
                        }
                    }

                    function shouldInspectApiUrl(u) {
                        if (!u || typeof u !== 'string') return false;
                        return /\/api\/front\/(?:v\d+\/)?models\//i.test(u) &&
                            !/\.(?:mp4|m4s|ts|m3u8|webm|jpg|jpeg|png|webp|js|css)(?:$|[?#])/i.test(u);
                    }

                    var originalFetch = window.fetch;
                    if (originalFetch) {
                        window.fetch = function() {
                            var fetchUrl = arguments[0];
                            var urlStr = typeof fetchUrl === 'string' ? fetchUrl : (fetchUrl && fetchUrl.url ? fetchUrl.url : '');
                            reportPlayableUrl(urlStr, 'request hls');
                            return originalFetch.apply(this, arguments).then(function(resp) {
                                try {
                                    var respUrl = resp && resp.url ? resp.url : urlStr;
                                    reportPlayableUrl(respUrl, 'response hls');
                                    var ct = '';
                                    try { ct = (resp && resp.headers && resp.headers.get('content-type')) || ''; } catch (e) {}
                                    if (shouldInspectApiUrl(respUrl) && ct.toLowerCase().indexOf('json') !== -1) {
                                        var clone = resp.clone();
                                        clone.text().then(function(text) {
                                            if (text && (text.indexOf('"user"') !== -1 || text.indexOf('"cam"') !== -1)) {
                                                try { reportApiPayload(JSON.parse(text)); } catch (e) {}
                                                try { if (window.Android && Android.reportStripchatPageRoomStatus) Android.reportStripchatPageRoomStatus(text); } catch (e) {}
                                            }
                                        }).catch(function(){});
                                    }
                                } catch (e) {}
                                return resp;
                            });
                        };
                    }

                    var originalXhrOpen = XMLHttpRequest.prototype.open;
                    XMLHttpRequest.prototype.open = function(method, requestUrl) {
                        this._stripchatRequestUrl = requestUrl;
                        if (typeof requestUrl === 'string') reportPlayableUrl(requestUrl, 'xhr hls');
                        return originalXhrOpen.apply(this, arguments);
                    };

                    var originalXhrSend = XMLHttpRequest.prototype.send;
                    XMLHttpRequest.prototype.send = function() {
                        this.addEventListener('load', function() {
                            try {
                                var xhrUrl = this.responseURL || this._stripchatRequestUrl || '';
                                reportPlayableUrl(xhrUrl, 'xhr response hls');
                                if ((this.responseType === '' || this.responseType === 'text') &&
                                    shouldInspectApiUrl(xhrUrl) &&
                                    typeof this.responseText === 'string') {
                                    if (this.responseText.indexOf('"user"') !== -1 || this.responseText.indexOf('"cam"') !== -1) {
                                        try { reportApiPayload(JSON.parse(this.responseText)); } catch (e) {}
                                        try { if (window.Android && Android.reportStripchatPageRoomStatus) Android.reportStripchatPageRoomStatus(this.responseText); } catch (e) {}
                                    }
                                }
                            } catch (e) {}
                        });
                        return originalXhrSend.apply(this, arguments);
                    };

                    setTimeout(function() {
                        var username = usernameFromPath();
                        if (!username) {
                            log('no model username from path=' + location.pathname);
                            return;
                        }
                        var apiBases = [location.origin, 'https://stripchat.com'];
                        function tryApi(index) {
                            if (index >= apiBases.length) return;
                            var base = apiBases[index];
                            var idUrl = base + '/api/front/users/user-ids/' + encodeURIComponent(username);
                            log('fetch model id=' + idUrl);
                            fetch(idUrl, { credentials: 'include' })
                                .then(function(resp) { return resp.json(); })
                                .then(function(idPayload) {
                                    var modelId = idPayload && idPayload.id;
                                    if (!modelId) throw new Error('model id missing');
                                    var camUrl = base + '/api/front/v2/models/' + encodeURIComponent(modelId) +
                                        '/cam?uniq=' + Math.floor(Math.random() * 1000000000);
                                    log('fetch cam=' + camUrl);
                                    return fetch(camUrl, { credentials: 'include' });
                                })
                                .then(function(resp) { return resp.json(); })
                                .then(function(payload) {
                                    if (!reportApiPayload(payload)) tryApi(index + 1);
                                })
                                .catch(function(e) { log('api fetch failed=' + e); tryApi(index + 1); });
                        }
                        tryApi(0);
                    }, 1200);
                })();
            """.trimIndent()
            webView.evaluateJavascript(monitorJs, null)
        }

        // Stripchat 為單頁動態應用且由專用監控腳本處理，跳過龐大的 outerHTML 序列化以維持主執行緒流暢
        if (!url.contains("stripchat.com", ignoreCase = true)) {
            // Also parse HTML to extract URL instantly for all supported sites
            webView.evaluateJavascript("(function() { return document.documentElement.outerHTML; })();") { html ->
                // html is a JSON string, e.g. "\u003Chtml>..."
                // We need to unescape it.
                val rawHtml = unescapeJsString(html)

                var extractedUrl: String? = null

                if (url.contains("jable.tv")) {
                    currentJableVttUrl = VideoExtractor.extractJableVttUrl(rawHtml)
                    extractedUrl = VideoExtractor.extractJable(rawHtml)
                } else if (url.contains("missav")) {
                    currentMissAvThumbnailConfig = VideoExtractor.extractMissAvThumbnailConfig(rawHtml)
                    extractedUrl = VideoExtractor.extractMissAV(rawHtml)
                    if (extractedUrl != null) {
                        currentVideoReferer = originForUrl(url) ?: domainConfig.getMissAvBaseUrl()
                        android.util.Log.d("MISSAV_PATH", "page=$url extracted=$extractedUrl referer=$currentVideoReferer")
                    }
                } else if (isRouVideoUrl(url)) {
                    extractedUrl = VideoExtractor.extractRouVideo(rawHtml, url)
                    currentRouEpisodes = VideoExtractor.extractRouEpisodes(rawHtml)
                    if (extractedUrl != null) {
                        currentVideoReferer = originForUrl(url)
                        android.util.Log.d("ROU_PLAYER", "page=$url extracted=$extractedUrl")
                    }
                } else if (AdditionalSiteMedia.hostMatches(url, "javday.app")) {
                    currentJavdayEpisodes = VideoExtractor.extractJavdayEpisodes(rawHtml, url)
                    extractedUrl = currentJavdayEpisodes.firstOrNull()?.url
                    if (extractedUrl != null) currentVideoReferer = originForUrl(url)
                } else if (url.contains("avjoy.me")) {
                    extractedUrl = VideoExtractor.extractAvJoy(rawHtml)
                    if (extractedUrl != null) {
                        currentVideoReferer = "https://avjoy.me/"
                    }
                } else if (url.contains("pigav.ws")) {
                    extractedUrl = VideoExtractor.extractPigAV(rawHtml)
                    if (extractedUrl != null) {
                        currentVideoReferer = originForUrl(url) ?: "https://pigav.ws/"
                    }
                } else if (url.contains("avtoday.io", ignoreCase = true)) {
                    // The selected player supplies signed MP4 or HLS; page HTML also contains previews.
                    extractedUrl = null
                } else if (url.contains("7mmtv", ignoreCase = true) ||
                    url.contains("7tv", ignoreCase = true)) {
                    // 7MMTV 詳情頁的 JSON-LD 會提供 Playmogo embed；頁面內其他卡片
                    // 也含有預覽 MP4，故只接受主要嵌入播放器網址。
                    val embed = Regex(
                        """(?:embedUrl|contentUrl)\s*[:=]\s*[\"'](https?://[^\"']*(?:playmogo|dood)[^\"']*)""",
                        RegexOption.IGNORE_CASE
                    ).find(rawHtml)?.groupValues?.getOrNull(1)
                        ?: Regex("""https?://(?:www\.)?playmogo\.com/e/[A-Za-z0-9_-]+""", RegexOption.IGNORE_CASE)
                            .find(rawHtml)?.value
                    if (!embed.isNullOrBlank()) {
                        extractedUrl = embed.replace("\\/", "/").replace("&amp;", "&")
                        currentVideoReferer = extractedUrl
                    }
                } else if (url.contains("avple.tv", ignoreCase = true)) {
                    // Avple 的主影片是動態分配 CDN，實際 HLS 由 shouldInterceptRequest
                    // 以 cdnedge.live/file/avple-asserts/hls/ 精確攔截。
                    webView.evaluateJavascript(
                        """
                        (function() {
                            if (window.__javAvpleMonitor) return;
                            window.__javAvpleMonitor = true;
                            function report(value) {
                                try {
                                    var u = new URL(String(value || ''), location.href);
                                    if (/\\.cdnedge\\.live$/i.test(u.hostname) &&
                                        /^\\/file\\/avple-asserts\\/hls\\//i.test(u.pathname) &&
                                        /\\.m3u8(?:$|[?#])/i.test(u.href)) {
                                        Android.onVideoFound(u.href);
                                    }
                                } catch (e) {}
                            }
                            document.querySelectorAll('video, source').forEach(function(node) {
                                report(node.currentSrc || node.src || node.getAttribute('src') || '');
                            });
                            var oldFetch = window.fetch;
                            if (oldFetch) window.fetch = function(input, init) {
                                report(typeof input === 'string' ? input : (input && input.url));
                                return oldFetch.call(this, input, init).then(function(response) {
                                    report(response && response.url);
                                    return response;
                                });
                            };
                            var oldOpen = XMLHttpRequest.prototype.open;
                            XMLHttpRequest.prototype.open = function(method, requestUrl) {
                                report(requestUrl);
                                return oldOpen.apply(this, arguments);
                            };
                        })();
                        """.trimIndent(), null
                    )
                } else if (url.contains("whos.tv", ignoreCase = true)) {
                    // Whos.tv 詳情頁的主播放器以 data-preview-source/source 提供 HLS。
                    // 只取 data-main="true" 的播放器，避免抓到推薦卡片的預覽串流。
                    val mainPlayer = Regex(
                        """data-main=["']true["'][\s\S]*?data-preview-source=["'](https?://[^"']+\.m3u8[^"']*)""",
                        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
                    ).find(rawHtml)?.groupValues?.getOrNull(1)
                        ?: Regex("""data-main=["']true["'][\s\S]*?<source[^>]+src=["'](https?://[^"']+\.m3u8[^"']*)""",
                            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                            .find(rawHtml)?.groupValues?.getOrNull(1)
                    if (!mainPlayer.isNullOrBlank()) {
                        extractedUrl = mainPlayer.replace("\\/", "/").replace("&amp;", "&")
                        currentVideoReferer = originForUrl(url) ?: domainConfig.getWhosBaseUrl()
                    }
                } else if (url.contains("javhdporn.net")) {
                    // 全程監控：每秒掃描一次頁面所有 innerHTML / script 內容，
                    // 找出 streamtape embed URL，持續 60 秒直到找到為止。
                    // 同時也嘗試從 blob iframe 的 contentDocument 或 src 取得 URL。
                    webView.evaluateJavascript("""
                        (function(){
                            if(window._javhd_scan) return;
                            window._javhd_scan = true;
                            var maxTries = 60;
                            var tries = 0;
                            function scan() {
                                tries++;
                                if(tries > maxTries) return;

                                // 1. 掃描整個頁面 HTML（包含 script 內容）
                                var html = document.documentElement.innerHTML || '';
                                var m = html.match(/(?:https?:)?\/\/streamtape\.[a-z]+\/e\/[A-Za-z0-9_-]+/);
                                if(m){ Android.onStreamtapeEmbedFound(m[0].indexOf('http') === 0 ? m[0] : 'https:' + (m[0].indexOf('//') === 0 ? m[0] : '//' + m[0])); return; }

                                // 2. 試圖讀取 blob iframe contentDocument（有時同源可讀）
                                var frames = document.querySelectorAll('iframe');
                                for(var i=0;i<frames.length;i++){
                                    try {
                                        var doc = frames[i].contentDocument || (frames[i].contentWindow && frames[i].contentWindow.document);
                                        if(doc){
                                            var inner = doc.documentElement ? doc.documentElement.innerHTML : '';
                                            var m2 = inner.match(/(?:https?:)?\/\/streamtape\.[a-z]+\/e\/[A-Za-z0-9_-]+/);
                                            if(m2){ Android.onStreamtapeEmbedFound('https:' + (m2[0].indexOf('//') === 0 ? m2[0] : '//' + m2[0])); return; }
                                        }
                                    } catch(e){}
                                    // 3. 嘗試讀取 iframe 的目前 src（blob 導航後可能已是 streamtape URL）
                                    try {
                                        var fsrc = frames[i].src || '';
                                        if(fsrc.indexOf('streamtape') !== -1){
                                            Android.onStreamtapeEmbedFound(fsrc.indexOf('http') === 0 ? fsrc : 'https:' + fsrc);
                                            return;
                                        }
                                    } catch(e){}
                                }

                                setTimeout(scan, 1000);
                            }
                            scan();
                        })();
                    """.trimIndent(), null)
                    return@evaluateJavascript  // 非同步，此 branch 不用 extractedUrl
                }

                if (extractedUrl != null) {
                    currentVideoUrl = extractedUrl
                    showPlayButtonIfAllowed()
                    // Toast.makeText(this, R.string.video_found, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * 用隱藏 WebView 把 Streamtape embed URL 當主框架載入，
     * 攔截 shouldInterceptRequest 取得真實 mp4 URL。
     * Android 13+ cross-origin iframe 不觸發 shouldInterceptRequest，
     * 必須用此方式繞過。
     */
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun extractStreamtapeUrl(embedUrl: String, callback: (String?) -> Unit) {
        // 用 Handler 確保所有 WebView 操作在 main thread
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var hiddenWebView: WebView? = null
        var found = false

        val timeoutRunnable = Runnable {
            if (!found) {
                found = true
                hiddenWebView?.destroy()
                hiddenWebView = null
                callback(null)
            }
        }

        handler.post {
            val wv = WebView(this)
            hiddenWebView = wv

            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                userAgentString = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                mediaPlaybackRequiresUserGesture = false
            }
            android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

            wv.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val reqUrl = request?.url?.toString() ?: return null
                    // DEBUG: 記錄所有請求
                    android.util.Log.d("JAVHD_HIDDEN", "request: $reqUrl")
                    val isStreamtape = reqUrl.contains("streamtape") && reqUrl.contains("get_video")
                    val isTapecontent = reqUrl.contains("tapecontent") && reqUrl.contains(".mp4")
                    if ((isStreamtape || isTapecontent) && !found) {
                        found = true
                        handler.removeCallbacks(timeoutRunnable)
                        val captured = reqUrl
                        handler.post {
                            hiddenWebView?.destroy()
                            hiddenWebView = null
                            callback(captured)
                        }
                        return WebResourceResponse("text/plain", "utf-8",
                            ByteArrayInputStream(ByteArray(0)))
                    }
                    return null
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    android.util.Log.d("JAVHD_HIDDEN", "onPageFinished: $url")
                    // 等 2 秒讓 JS 生成播放按鈕，再模擬點擊
                    handler.postDelayed({
                        if (!found) {
                            // DEBUG: 先印出頁面上的元素
                            view?.evaluateJavascript("""
                                (function(){
                                    var els = document.querySelectorAll('*[id],[class*="play"],[class*="btn"],[class*="overlay"]');
                                    var ids = [];
                                    for(var i=0;i<Math.min(els.length,20);i++){
                                        ids.push(els[i].tagName+':'+(els[i].id||els[i].className).substring(0,30));
                                    }
                                    return JSON.stringify(ids);
                                })();
                            """.trimIndent()) { elementsRaw ->
                                android.util.Log.d("JAVHD_HIDDEN", "Elements: $elementsRaw")
                            }
                            view?.evaluateJavascript("""
                                (function(){
                                    var selectors = ['#overlay','#mainvideo','video','[id*="play"]','[class*="play"]','[class*="btn"]'];
                                    for(var i=0;i<selectors.length;i++){
                                        var el=document.querySelector(selectors[i]);
                                        if(el){el.click();return 'clicked:'+selectors[i];}
                                    }
                                    return 'no element found';
                                })();
                            """.trimIndent()) { clickResult ->
                                android.util.Log.d("JAVHD_HIDDEN", "Click result: $clickResult")
                            }
                        }
                    }, 2000)
                }
            }

            android.util.Log.d("JAVHD_DEBUG", "Loading hidden WebView: $embedUrl")
            wv.loadUrl(embedUrl)
            // 10 秒逾時
            handler.postDelayed(timeoutRunnable, 10000)
        }
    }

    private fun unescapeJsString(jsString: String): String {
        // Remove surrounding quotes
        var s = jsString
        if (s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length - 1)
        }
        try {
            return org.json.JSONTokener(jsString).nextValue().toString()
        } catch (e: Exception) {
            return s.replace("\\u003C", "<").replace("\\\"", "\"").replace("\\\\", "\\")
        }
    }

    /**
     * 解析 7MMTV 使用的 Playmogo/Dood 類嵌入播放器。
     * 播放網址由 pass_md5 產生短效 token，所以只在使用者按下播放時解析。
     */
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun resolvePlaymogoVideo(embedUrl: String, callback: (String?) -> Unit) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var hiddenWebView: WebView? = null
        var finished = false

        fun finish(result: String?) {
            if (finished) return
            finished = true
            handler.removeCallbacksAndMessages(null)
            hiddenWebView?.stopLoading()
            hiddenWebView?.destroy()
            hiddenWebView = null
            callback(result)
        }

        handler.post {
            val wv = WebView(this)
            hiddenWebView = wv
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                userAgentString = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
            }
            android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

            val timeout = Runnable { finish(null) }
            handler.postDelayed(timeout, 15_000)

            wv.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val candidate = request?.url?.toString().orEmpty()
                    val lower = candidate.lowercase()
                    val host = request?.url?.host.orEmpty().lowercase()
                    val isPlayable = candidate.startsWith("http", ignoreCase = true) &&
                        !lower.contains("pass_md5") &&
                        (lower.contains(".mp4") || host.contains("cloudatacdn") || host.contains("doodcdn"))
                    if (isPlayable) {
                        handler.post { finish(candidate) }
                        return WebResourceResponse("video/mp4", "binary", ByteArrayInputStream(ByteArray(0)))
                    }
                    return null
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    handler.postDelayed({
                        if (finished) return@postDelayed
                        view?.evaluateJavascript(
                            """
                            (function() {
                                var nodes = document.querySelectorAll('video, source, [data-src]');
                                var urls = [];
                                nodes.forEach(function(node) {
                                    ['src', 'data-src'].forEach(function(name) {
                                        var value = node.getAttribute && node.getAttribute(name);
                                        if (value) urls.push(value);
                                    });
                                    if (node.currentSrc) urls.push(node.currentSrc);
                                });
                                var buttons = document.querySelectorAll('#play, .play, [class*=play], [id*=play]');
                                if (buttons.length) { try { buttons[0].click(); } catch (e) {} }
                                return JSON.stringify(urls);
                            })();
                            """.trimIndent()
                        ) { raw ->
                            val decoded = runCatching { org.json.JSONTokener(raw).nextValue().toString() }
                                .getOrDefault("")
                            val array = runCatching { org.json.JSONArray(decoded) }.getOrNull()
                            val direct = (0 until (array?.length() ?: 0)).asSequence()
                                .mapNotNull { array?.optString(it) }
                                .map { it.replace("\\/", "/") }
                                .firstOrNull {
                                    it.startsWith("http", ignoreCase = true) &&
                                        !it.contains("pass_md5", ignoreCase = true) &&
                                        (it.contains(".mp4", ignoreCase = true) ||
                                            it.contains("cloudatacdn", ignoreCase = true) ||
                                            it.contains("doodcdn", ignoreCase = true))
                                }
                            if (direct != null) finish(direct)
                        }
                    }, 900)
                }
            }
            wv.loadUrl(embedUrl)
        }
    }

    private fun injectStripchatWatchButton(view: WebView?, pageUrl: String?) {
        if (view == null || stripchatModelKey(pageUrl.orEmpty()) == null) return
        view.evaluateJavascript(stripchatWatchControlsJs) { result ->
            android.util.Log.i("STRIPCHAT_WATCH_UI", "control mount=$result")
        }
    }

    private fun originForUrl(url: String): String? {
        return try {
            val uri = Uri.parse(url)
            val scheme = uri.scheme ?: return null
            val host = uri.host ?: return null
            val port = if (uri.port != -1) ":${uri.port}" else ""
            "$scheme://$host$port/"
        } catch (e: Exception) {
            null
        }
    }

    private fun setupPlayButton() {
        btnPlay.setOnClickListener {
            // ── JavDB 影片頁：存入書籤 ───────────────────────────
            if (isOnJavDbVideoPage) {
                saveJavDbPageAsBookmark()
                return@setOnClickListener
            }
            // ── JavTrailers 影片頁：存入書籤 ─────────────────────
            if (isOnJavTrailersVideoPage) {
                saveJavTrailersPageAsBookmark()
                return@setOnClickListener
            }
            // ── 原有播放邏輯 ──────────────────────────────────────
            val pageUrl = webView.url ?: currentPageUrl
            RouVideoStreams.playlistForPage(pageUrl)?.let { playlist ->
                currentVideoUrl = playlist
                currentVideoReferer = originForUrl(pageUrl)
                playVideo(playlist)
                return@setOnClickListener
            }
            currentVideoUrl?.let { url ->
                if ((url.contains("playmogo.com", ignoreCase = true) ||
                        url.contains("dood", ignoreCase = true)) &&
                    (currentPageUrl.contains("7mmtv", ignoreCase = true) ||
                        currentPageUrl.contains("7tv", ignoreCase = true))) {
                    btnPlay.isEnabled = false
                    setPlayButtonLabel("…")
                    resolvePlaymogoVideo(url) { resolved ->
                        runOnUiThread {
                            btnPlay.isEnabled = true
                            setPlayButtonPlayIcon()
                            if (resolved.isNullOrBlank()) {
                                Toast.makeText(this, "7MMTV 播放網址解析失敗", Toast.LENGTH_SHORT).show()
                            } else {
                                currentVideoUrl = resolved
                                currentVideoReferer = url
                                playVideo(resolved)
                            }
                        }
                    }
                    return@let
                }
                when {
                    url.contains("streamhls") || url.contains(".m3u8") -> playVideo(url)
                    url.contains("video1.javhdporn.net/p/") -> webView.loadUrl(url)
                    else -> playVideo(url)
                }
            }
        }
    }

    private fun saveJavDbPageAsBookmark() {
        val pageUrl = webView.url ?: return

        // Toggle：已收藏則移除
        val favorites = favoritesManager.getFavorites()
        val existing = favorites.find { it.url == pageUrl }
        if (existing != null) {
            favoritesManager.removeFavorite(pageUrl)
            Toast.makeText(this, "已從書籤移除", Toast.LENGTH_SHORT).show()
            updateFavoriteIcon(pageUrl)
            return
        }

        setPlayButtonLabel("⏳")
        btnPlay.isEnabled = false
        btnAddFavorite.isEnabled = false

        // 從當前 JavDB DOM 抽取完整資料（與 JavDbWebViewScraper.extractDetailData 一致）
        val js = """
            (function() {
                var codeEl = document.querySelector('.title strong:not(.current-title)');
                var currentTitleEl = document.querySelector('.current-title');
                var coverImg = document.querySelector('.video-cover');
                function findStrong(lbl) {
                    var els = document.querySelectorAll('strong');
                    for (var i = 0; i < els.length; i++) {
                        if (els[i].textContent.indexOf(lbl) !== -1) return els[i];
                    }
                    return null;
                }
                function metaVal() {
                    for (var i = 0; i < arguments.length; i++) {
                        var el = findStrong(arguments[i]);
                        if (el && el.nextElementSibling) return el.nextElementSibling.textContent.trim();
                    }
                    return '';
                }
                function metaList() {
                    for (var i = 0; i < arguments.length; i++) {
                        var el = findStrong(arguments[i]);
                        if (el && el.nextElementSibling) {
                            var links = el.nextElementSibling.querySelectorAll('a');
                            var r = [];
                            for (var k = 0; k < links.length; k++) {
                                var t = links[k].textContent.trim();
                                if (t) r.push(t);
                            }
                            if (r.length) return r;
                        }
                    }
                    return [];
                }
                function extractActors() {
                    for (var i = 0; i < arguments.length; i++) {
                        var el = findStrong(arguments[i]);
                        if (!el || !el.nextElementSibling) continue;
                        var links = el.nextElementSibling.querySelectorAll('a');
                        var r = [];
                        for (var k = 0; k < links.length; k++) {
                            var name = links[k].textContent.trim();
                            if (!name) continue;
                            var sym = links[k].nextElementSibling;
                            var s = (sym && sym.classList && sym.classList.contains('symbol'))
                                ? sym.textContent.trim() : '';
                            r.push(name + s);
                        }
                        if (r.length) return r;
                    }
                    return [];
                }
                return {
                    code:        codeEl ? codeEl.textContent.trim() : '',
                    title:       currentTitleEl ? currentTitleEl.textContent.trim() : '',
                    coverUrl:    coverImg ? (coverImg.getAttribute('src') || '') : '',
                    releaseDate: metaVal('\u65E5\u671F:', '\u767C\u884C\u65E5\u671F:', 'Released Date:'),
                    rating:      metaVal('\u8A55\u5206:', 'Rating:').trim(),
                    maker:       metaVal('\u7247\u5546:', '\u767C\u884C\u5546:', 'Maker:'),
                    series:      metaVal('\u7CFB\u5217:', 'Series:'),
                    genres:      metaList('\u985E\u5225:', '\u6A19\u7C64:', 'Tags:'),
                    actors:      extractActors('\u6F14\u54E1:', '\u5973\u512A:', 'Actor(s):')
                };
            })()
        """.trimIndent()

        webView.evaluateJavascript(js) { result ->
            runOnUiThread {
                btnPlay.isEnabled = true
                btnAddFavorite.isEnabled = true
                setPlayButtonLabel("📚 書籤")
                if (result == null || result == "null") {
                    Toast.makeText(this, "無法取得頁面資料", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                try {
                    val obj = org.json.JSONObject(result)
                    val code     = obj.optString("code", "").trim()
                    val title    = obj.optString("title", "").trim()
                    val coverUrl = obj.optString("coverUrl", "").trim()
                    val genres   = mutableListOf<String>().also { list ->
                        val arr = obj.optJSONArray("genres")
                        if (arr != null) for (i in 0 until arr.length()) list.add(arr.getString(i))
                    }
                    val actors   = mutableListOf<String>().also { list ->
                        val arr = obj.optJSONArray("actors")
                        if (arr != null) for (i in 0 until arr.length()) list.add(arr.getString(i))
                    }

                    val displayTitle = when {
                        code.isNotEmpty() && title.isNotEmpty() -> "$code $title".trim()
                        code.isNotEmpty() -> code
                        else -> webView.title ?: pageUrl
                    }

                    val added = favoritesManager.addFavorite(
                        displayTitle,
                        pageUrl,
                        coverUrl.ifEmpty { null },
                        javCode = code.takeIf { it.isNotEmpty() }
                    )
                    if (!added) {
                        Toast.makeText(this, "已在書籤中", Toast.LENGTH_SHORT).show()
                        updateFavoriteIcon(pageUrl)
                        return@runOnUiThread
                    }

                    if (code.isNotEmpty()) {
                        val detail = JavVideoDetail(
                            code      = code,
                            title     = title,
                            coverUrl  = coverUrl,
                            date      = obj.optString("releaseDate", ""),
                            duration  = "",
                            maker     = obj.optString("maker", ""),
                            series    = obj.optString("series", ""),
                            rating    = obj.optString("rating", ""),
                            genres    = genres,
                            actors    = actors,
                            detailUrl = pageUrl
                        )
                        favoritesManager.updateFavoriteDetail(pageUrl, detail)
                        CrossSiteChecker.checkAll(this, code, pageUrl) { found ->
                            if (found.isNotEmpty()) favoritesManager.updateRelatedUrls(pageUrl, found)
                        }
                    }
                    Toast.makeText(this, "📚 已加入書籤：$displayTitle", Toast.LENGTH_SHORT).show()
                    updateFavoriteIcon(pageUrl)
                } catch (e: Exception) {
                    android.util.Log.e("MainActivity", "saveJavDbPageAsBookmark: ${e.message}")
                    Toast.makeText(this, "書籤儲存失敗", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun saveJavTrailersPageAsBookmark() {
        val pageUrl = webView.url ?: return

        // Toggle：已收藏則移除
        val favorites = favoritesManager.getFavorites()
        if (favorites.any { it.url == pageUrl }) {
            favoritesManager.removeFavorite(pageUrl)
            Toast.makeText(this, "已從書籤移除", Toast.LENGTH_SHORT).show()
            updateFavoriteIcon()
            return
        }

        setPlayButtonLabel("⏳")
        btnPlay.isEnabled = false

        // 從頁面 DOM 抽取標題 + 封面
        val js = """
            (function(){
                var h1 = document.querySelector('h1.lead');
                var title = h1 ? h1.textContent.trim() : (document.title || '');
                var cover = '';
                var largeImg = document.querySelector('img[data-src*="pl.jpg"]')
                            || document.querySelector('img[src*="pl.jpg"]');
                if (largeImg) cover = largeImg.getAttribute('data-src') || largeImg.getAttribute('src') || '';
                if (!cover) {
                    var thumb = document.querySelector('#thumbnailContainer img');
                    if (thumb) cover = thumb.getAttribute('src') || thumb.getAttribute('data-src') || '';
                }
                return { title: title, cover: cover };
            })()
        """.trimIndent()

        webView.evaluateJavascript(js) { raw ->
            runOnUiThread {
                btnPlay.isEnabled = true
                setPlayButtonLabel("📚 書籤")
                try {
                    val obj = org.json.JSONObject(raw ?: "{}")
                    val pageTitle = obj.optString("title", "").trim()
                    val coverUrl  = obj.optString("cover", "").trim()

                    // 從標題萃取番號；若失敗則從 URL 路徑推導
                    val javCode: String? = JavDbScraper.extractFc2Code(pageUrl, pageTitle)
                        ?: JavDbScraper.extractJavCode(pageTitle)
                        ?: run {
                            // URL: /ja/video/mida00271 → MIDA-271
                            val seg = pageUrl.substringAfterLast("/video/").substringBefore("?").lowercase()
                            val m = Regex("^([a-z]+?)(\\d+)$").find(seg)
                            if (m != null) {
                                val num = m.groupValues[2].trimStart('0').ifEmpty { "0" }
                                JavDbScraper.normalizeJavCode("${m.groupValues[1].uppercase()}-$num")
                            } else null
                        }

                    val displayTitle = pageTitle.ifEmpty { javCode ?: pageUrl }
                    val added = favoritesManager.addFavorite(
                        displayTitle, pageUrl, coverUrl.ifEmpty { null }, javCode = javCode
                    )
                    if (!added) {
                        Toast.makeText(this, "已在書籤中", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }

                    Toast.makeText(this, "📚 已加入書籤：$displayTitle", Toast.LENGTH_SHORT).show()
                    updateFavoriteIcon()

                    // 背景：JavDB enrichment + CrossSiteChecker
                    if (javCode != null) {
                        CrossSiteChecker.checkAll(this, javCode, pageUrl) { found ->
                            if (found.isNotEmpty()) {
                                favoritesManager.updateRelatedUrls(pageUrl, found)
                                androidx.localbroadcastmanager.content.LocalBroadcastManager
                                    .getInstance(this)
                                    .sendBroadcast(android.content.Intent(FavoritesActivity.ACTION_FAVORITE_ENRICHED))
                            }
                        }
                        enrichMetadataForCode(javCode) { detail ->
                            if (detail != null) {
                                favoritesManager.updateFavoriteDetail(pageUrl, detail)
                                runOnUiThread {
                                    Toast.makeText(this,
                                        "已補充 $javCode 資料：${detail.actors.joinToString("、").ifEmpty { "無演員" }}",
                                        Toast.LENGTH_LONG).show()
                                    androidx.localbroadcastmanager.content.LocalBroadcastManager
                                        .getInstance(this)
                                        .sendBroadcast(android.content.Intent(FavoritesActivity.ACTION_FAVORITE_ENRICHED))
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("MainActivity", "saveJavTrailersPageAsBookmark: ${e.message}")
                    Toast.makeText(this, "書籤儲存失敗", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun savePigAvPageAsBookmark() {
        val pageUrl = webView.url ?: return

        val favorites = favoritesManager.getFavorites()
        val existing = favorites.find { it.url == pageUrl }
        if (existing != null) {
            favoritesManager.removeFavorite(pageUrl)
            Toast.makeText(this, "已從收藏移除", Toast.LENGTH_SHORT).show()
            setFavoriteButtonVisual(false)
            return
        }

        val js = """
            (function() {
                function meta(selector) {
                    var el = document.querySelector(selector);
                    return el ? (el.getAttribute('content') || '').trim() : '';
                }
                function text(selector) {
                    var el = document.querySelector(selector);
                    return el ? (el.textContent || '').trim() : '';
                }
                function normalizeUrl(value) {
                    if (!value) return '';
                    try { return new URL(value, location.href).href; } catch (e) { return value; }
                }
                function scoreCover(url) {
                    if (!url) return -9999;
                    var value = normalizeUrl(url);
                    var score = 0;
                    if (/\/thumbnails?\//i.test(value)) score += 1000;
                    if (/lazy-static\/thumbnails\//i.test(value)) score += 1200;
                    if (/vjs-poster/i.test(value)) score += 50;
                    if (/\.jpe?g(?:\?|$)/i.test(value)) score += 20;
                    if (/\/avatars?\//i.test(value)) score -= 2000;
                    if (/\/client\//i.test(value)) score -= 2000;
                    if (/default|placeholder|blank/i.test(value)) score -= 500;
                    return score;
                }
                function collectCandidates() {
                    var values = [];
                    function push(value) {
                        var normalized = normalizeUrl(value);
                        if (normalized && values.indexOf(normalized) === -1) values.push(normalized);
                    }
                    [
                        'picture.vjs-poster img',
                        'div.vjs-poster picture.vjs-poster img',
                        '.vjs-poster img',
                        'video[poster]',
                        'meta[property="og:image"]',
                        'meta[name="twitter:image"]'
                    ].forEach(function(selector) {
                        document.querySelectorAll(selector).forEach(function(el) {
                            push(el.currentSrc || el.src || el.getAttribute('poster') || el.getAttribute('content') || '');
                        });
                    });
                    document.querySelectorAll('img[src], source[srcset]').forEach(function(el) {
                        var value = el.currentSrc || el.src || el.getAttribute('srcset') || '';
                        if (/thumbnails?/i.test(value)) push(value.split(/\s+/)[0]);
                    });
                    return values;
                }
                var title = text('h1.video-info-name') || meta('meta[property="og:title"]') || document.title || '';
                title = title.replace(/\s*-\s*PIGAV[^-]*$/i, '').trim();
                var coverCandidates = collectCandidates();
                var cover = coverCandidates
                    .map(function(value) { return { value: value, score: scoreCover(value) }; })
                    .sort(function(a, b) { return b.score - a.score; })
                    .map(function(item) { return item.value; })
                    .find(function(value) { return scoreCover(value) > 0; }) || '';
                var tags = Array.prototype.slice.call(
                    document.querySelectorAll('.attribute.attribute-tags a.attribute-value')
                ).map(function(el) {
                    return (el.textContent || '').trim();
                }).filter(function(text) { return text.length > 0; });
                return {
                    title: title,
                    coverUrl: cover,
                    tags: tags,
                    debugCoverCandidates: coverCandidates
                };
            })()
        """.trimIndent()

        btnAddFavorite.isEnabled = false
        webView.evaluateJavascript(js) { raw ->
            runOnUiThread {
                btnAddFavorite.isEnabled = true
                try {
                    val obj = org.json.JSONObject(raw ?: "{}")
                    val title = obj.optString("title", "").trim().ifEmpty { webView.title ?: pageUrl }
                    val coverUrl = obj.optString("coverUrl", "").trim()
                    android.util.Log.d("PIGAV_BOOKMARK", "page=$pageUrl cover=$coverUrl raw=${obj.optJSONArray("debugCoverCandidates")}")
                    val tags = mutableListOf<String>().also { list ->
                        val arr = obj.optJSONArray("tags")
                        if (arr != null) for (i in 0 until arr.length()) list.add(arr.getString(i).trim())
                    }.filter { it.isNotEmpty() }

                    val javCode = JavDbScraper.extractFc2Code(pageUrl, title, tags.joinToString(" "))
                        ?: JavDbScraper.extractJavCode(title)
                        ?: tags.firstNotNullOfOrNull { tag -> JavDbScraper.extractJavCode(tag) }
                        ?: crossSiteCode?.takeIf { it.isNotBlank() }
                        ?: extractJavCodesFromText("$pageUrl $title").firstOrNull()
                            ?.let { JavDbScraper.normalizeJavCode(it) }

                    val added = favoritesManager.addFavorite(
                        title = title,
                        url = pageUrl,
                        thumbnailUrl = coverUrl.ifEmpty { null },
                        javCode = javCode
                    )

                    if (!added) {
                        Toast.makeText(this, "已在書籤中", Toast.LENGTH_SHORT).show()
                        setFavoriteButtonVisual(true)
                        return@runOnUiThread
                    }

                    if (tags.isNotEmpty()) {
                        val genreTags = tags.filterNot { tag ->
                            JavDbScraper.extractJavCode(tag) != null
                        }
                        favoritesManager.updateFavoriteDetail(
                            pageUrl,
                            JavVideoDetail(
                                code = javCode ?: "",
                                title = title,
                                coverUrl = coverUrl,
                                date = "",
                                duration = "",
                                maker = "",
                                series = "",
                                rating = "",
                                genres = genreTags,
                                actors = emptyList(),
                                detailUrl = pageUrl
                            )
                        )
                    }

                    Toast.makeText(this, "已加入收藏", Toast.LENGTH_SHORT).show()
                    setFavoriteButtonVisual(true)

                    if (javCode != null) {
                        CrossSiteChecker.checkAll(this, javCode, pageUrl) { found ->
                            if (found.isNotEmpty()) {
                                favoritesManager.updateRelatedUrls(pageUrl, found)
                                androidx.localbroadcastmanager.content.LocalBroadcastManager
                                    .getInstance(this)
                                    .sendBroadcast(android.content.Intent(FavoritesActivity.ACTION_FAVORITE_ENRICHED))
                            }
                        }

                        enrichMetadataForCode(javCode) { detail ->
                            if (detail != null) {
                                favoritesManager.updateFavoriteDetail(pageUrl, detail)
                                runOnUiThread {
                                    androidx.localbroadcastmanager.content.LocalBroadcastManager
                                        .getInstance(this)
                                        .sendBroadcast(android.content.Intent(FavoritesActivity.ACTION_FAVORITE_ENRICHED))
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("MainActivity", "savePigAvPageAsBookmark: ${e.message}")
                    Toast.makeText(this, "書籤儲存失敗", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun saveAvTodayPageAsBookmark() {
        val pageUrl = webView.url ?: return
        val existing = favoritesManager.getFavorites().find { it.url == pageUrl }
        if (existing != null) {
            favoritesManager.removeFavorite(pageUrl)
            Toast.makeText(this, "已從書籤移除", Toast.LENGTH_SHORT).show()
            setFavoriteButtonVisual(false)
            return
        }

        val js = """
            (function() {
                function content(selector) {
                    var el = document.querySelector(selector);
                    return el ? (el.getAttribute('content') || '').trim() : '';
                }
                function text(selector) {
                    var el = document.querySelector(selector);
                    return el ? (el.textContent || '').trim() : '';
                }
                function absolute(value) {
                    if (!value) return '';
                    try { return new URL(value, location.href).href; } catch (e) { return value; }
                }
                var title = content('meta[property="og:title"]') || text('h1.title') || document.title || '';
                var cover = content('meta[property="og:image"]') || content('meta[name="twitter:image"]');
                var code = text('.video-info span') || '';
                if (!code) {
                    var match = (location.pathname + ' ' + title).match(/(FC2(?:[-_\s]?PPV)?[-_\s]?\d{5,10}|[A-Za-z]{2,8}-\d{1,5}(?:-[A-Za-z])?)/i);
                    code = match ? match[1] : '';
                }
                return { title: title, cover: absolute(cover), code: code };
            })();
        """.trimIndent()

        btnAddFavorite.isEnabled = false
        webView.evaluateJavascript(js) { raw ->
            runOnUiThread {
                btnAddFavorite.isEnabled = true
                try {
                    val obj = org.json.JSONObject(raw ?: "{}")
                    val title = obj.optString("title", "").trim().ifEmpty { webView.title ?: pageUrl }
                    val cover = obj.optString("cover", "").trim()
                    val javCode = JavDbScraper.extractFc2Code(pageUrl, title, obj.optString("code", ""))
                        ?: JavDbScraper.extractJavCode(obj.optString("code", ""))
                        ?: JavDbScraper.extractJavCode(title)
                        ?: crossSiteCode?.takeIf { it.isNotBlank() }
                        ?: extractJavCodesFromText("$pageUrl $title").firstOrNull()
                            ?.let { JavDbScraper.normalizeJavCode(it) }
                    val added = favoritesManager.addFavorite(
                        title = title,
                        url = pageUrl,
                        thumbnailUrl = cover.ifEmpty { null },
                        javCode = javCode
                    )
                    if (!added) {
                        Toast.makeText(this, "已在書籤中", Toast.LENGTH_SHORT).show()
                        setFavoriteButtonVisual(true)
                        return@runOnUiThread
                    }

                    Toast.makeText(this, "已加入書籤", Toast.LENGTH_SHORT).show()
                    setFavoriteButtonVisual(true)
                    if (javCode != null) {
                        CrossSiteChecker.checkAll(this, javCode, pageUrl) { found ->
                            if (found.isNotEmpty()) {
                                favoritesManager.updateRelatedUrls(pageUrl, found)
                                androidx.localbroadcastmanager.content.LocalBroadcastManager
                                    .getInstance(this)
                                    .sendBroadcast(android.content.Intent(FavoritesActivity.ACTION_FAVORITE_ENRICHED))
                            }
                        }
                        enrichMetadataForCode(javCode) { detail ->
                            if (detail != null) {
                                favoritesManager.updateFavoriteDetail(pageUrl, detail)
                                androidx.localbroadcastmanager.content.LocalBroadcastManager
                                    .getInstance(this)
                                    .sendBroadcast(android.content.Intent(FavoritesActivity.ACTION_FAVORITE_ENRICHED))
                            }
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("AVTODAY_BOOKMARK", "save failed: ${e.message}")
                    Toast.makeText(this, "書籤儲存失敗", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * If the URL is a resolution-specific HLS variant (e.g. surrit.com/UUID/640x360/video.m3u8),
     * return the master playlist URL (surrit.com/UUID/playlist.m3u8) instead.
     * This ensures fetchBestQualityUrl can compare all available resolutions.
     */
    private fun normalizeMissavM3u8Url(url: String): String {
        val variantPattern = Regex(
            """(https?://[^/]+/[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12})/(?:\d+x\d+|\d+p)/[^?#]*\.m3u8""",
            RegexOption.IGNORE_CASE
        )
        val match = variantPattern.find(url)
        return if (match != null) "${match.groupValues[1]}/playlist.m3u8" else url
    }

    private fun setupFavoritesButtons() {
        btnAddFavorite.setOnClickListener {
            val url = webView.url
            if (url != null && url.startsWith("http")) {
                // JavDB 頁面沿用專用解析流程；收藏結果仍寫入同一份 App 書籤。
                if (isOnJavDbVideoPage || url.matches(Regex("https://javdb\\.com/v/[A-Za-z0-9]+.*"))) {
                    saveJavDbPageAsBookmark()
                    return@setOnClickListener
                }
                if (url.contains("pigav.ws", ignoreCase = true)) {
                    savePigAvPageAsBookmark()
                    return@setOnClickListener
                }
                if (url.contains("avtoday.io", ignoreCase = true) &&
                    url.contains("/video/", ignoreCase = true)) {
                    saveAvTodayPageAsBookmark()
                    return@setOnClickListener
                }
                resolveCurrentFavoriteUrl(url) { effectiveUrl ->
                    val title = webView.title ?: "Unknown Page"
                    val favorites = favoritesManager.getFavorites()
                    val currentNormUrl = favoriteComparisonKey(effectiveUrl)
                    val isFavorite = favorites.any { favoriteComparisonKey(it.url) == currentNormUrl }

                    if (isFavorite) {
                        favorites.find { favoriteComparisonKey(it.url) == currentNormUrl }?.let {
                            favoritesManager.removeFavorite(it.url)
                        }
                        Toast.makeText(this, "已從書籤移除", Toast.LENGTH_SHORT).show()
                        setFavoriteButtonVisual(false)
                    } else {
                        webView.evaluateJavascript("""
                            (function() {
                                function normalizeUrl(value) {
                                    if (!value) return '';
                                    try { return new URL(value, location.href).href; } catch (e) { return value; }
                                }
                                var thumbnail = '';
                                var phPoster = document.querySelector('.mgp_videoPoster picture img, .mgp_videoPoster img');
                                if (phPoster) {
                                    thumbnail = phPoster.currentSrc || phPoster.src || '';
                                }
                                var video = document.querySelector('video[poster]');
                                if (!thumbnail && video && video.poster) {
                                    thumbnail = video.poster;
                                }
                                if (!thumbnail) {
                                    var ogImage = document.querySelector('meta[property="og:image"]');
                                    if (ogImage) thumbnail = ogImage.content;
                                }
                                if (!thumbnail) {
                                    var twitterImage = document.querySelector('meta[name="twitter:image"]');
                                    if (twitterImage) thumbnail = twitterImage.content;
                                }
                                if (!thumbnail) {
                                    thumbnail = window.__javMainPoster || '';
                                    var playerPoster = document.getElementById('player-wrap');
                                    if (!thumbnail && playerPoster) {
                                        var background = getComputedStyle(playerPoster).backgroundImage.match(/url\(["']?(.*?)["']?\)/);
                                        if (background) thumbnail = background[1];
                                    }
                                }
                                if (!thumbnail) {
                                    var img = document.querySelector('img');
                                    if (img) thumbnail = img.src;
                                }
                                return normalizeUrl(thumbnail);
                            })();
                        """.trimIndent()) { thumbnailUrl ->
                            val cleanedThumbnailUrl = thumbnailUrl?.trim('"')?.takeIf { it.isNotEmpty() && it != "null" }
                            val isStripchat = effectiveUrl.contains("stripchat.com", ignoreCase = true)
                            val javCode = if (isStripchat) null else
                                JavDbScraper.extractFc2Code(effectiveUrl, title)
                                    ?: JavDbScraper.extractJavCode(title)
                                    ?: crossSiteCode?.takeIf { it.isNotBlank() }
                                    ?: extractJavCodesFromText("$effectiveUrl $title").firstOrNull()
                                        ?.let { JavDbScraper.normalizeJavCode(it) }
                            favoritesManager.addFavorite(title, effectiveUrl, cleanedThumbnailUrl, javCode = javCode)
                            Toast.makeText(this, "已加入書籤", Toast.LENGTH_SHORT).show()
                            setFavoriteButtonVisual(true)

                            if (javCode != null) {
                                CrossSiteChecker.checkAll(this, javCode, effectiveUrl) { found ->
                                    if (found.isNotEmpty()) {
                                        favoritesManager.updateRelatedUrls(effectiveUrl, found)
                                        androidx.localbroadcastmanager.content.LocalBroadcastManager
                                            .getInstance(this)
                                            .sendBroadcast(android.content.Intent(FavoritesActivity.ACTION_FAVORITE_ENRICHED))
                                    }
                                }

                                enrichMetadataForCode(javCode) { detail ->
                                    if (detail != null) {
                                        favoritesManager.updateFavoriteDetail(effectiveUrl, detail)
                                        runOnUiThread {
                                            androidx.localbroadcastmanager.content.LocalBroadcastManager
                                                .getInstance(this)
                                                .sendBroadcast(android.content.Intent(FavoritesActivity.ACTION_FAVORITE_ENRICHED))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                Toast.makeText(this, "Cannot add this page", Toast.LENGTH_SHORT).show()
            }
        }

        btnViewFavorites.setOnClickListener {
            startActivity(Intent(this, FavoritesActivity::class.java))
        }
    }

    private fun updateFavoriteIcon(explicitUrl: String? = null) {
        val url = explicitUrl ?: webView.url
        if (url != null && url.startsWith("http")) {
            val requestedKey = favoriteComparisonKey(url)
            resolveCurrentFavoriteUrl(url) { effectiveUrl ->
                if (url.contains("stripchat.com", ignoreCase = true)) {
                    val latestUrl = currentPageUrl.takeIf { it.contains("stripchat.com", ignoreCase = true) }
                        ?: webView.url.orEmpty()
                    if (favoriteComparisonKey(latestUrl) != requestedKey) return@resolveCurrentFavoriteUrl
                }
                val favorites = favoritesManager.getFavorites()
                val currentNormUrl = favoriteComparisonKey(effectiveUrl)
                val isStripchat = effectiveUrl.contains("stripchat.com", ignoreCase = true)
                val isFavorite = favorites.any { favoriteComparisonKey(it.url) == currentNormUrl } ||
                    (!isStripchat && !crossSiteCode.isNullOrBlank() &&
                        favoritesManager.findFavoriteByCodeOrUrl(code = crossSiteCode, url = effectiveUrl) != null)
                setFavoriteButtonVisual(isFavorite)
            }
        } else {
            setFavoriteButtonVisual(false)
        }
    }

    private fun resolveCurrentFavoriteUrl(currentUrl: String, callback: (String) -> Unit) {
        if (!currentUrl.contains("stripchat.com", ignoreCase = true)) {
            callback(currentUrl)
            return
        }
        val parsed = runCatching { Uri.parse(currentUrl) }.getOrNull()
        val modelKey = stripchatModelKey(currentUrl)
        if (parsed != null && modelKey != null) {
            callback(parsed.buildUpon().clearQuery().fragment(null).build().toString().trimEnd('/'))
        } else {
            callback(currentUrl.substringBefore('#').substringBefore('?').trimEnd('/'))
        }
    }

    private fun favoriteComparisonKey(url: String): String {
        return stripchatModelKey(url) ?: domainConfig.updateUrlIfNeeded(url)
    }

    private fun stripchatModelKey(url: String): String? {
        if (!url.contains("stripchat.com", ignoreCase = true)) return null
        val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val host = parsed.host.orEmpty()
        if (!host.equals("stripchat.com", ignoreCase = true) &&
            !host.endsWith(".stripchat.com", ignoreCase = true)) return null
        val path = parsed.path.orEmpty().trim('/')
        if (path.isBlank() || path.contains('/')) return null
        if (path.lowercase() in setOf(
                "login", "signup", "favorites", "models", "search", "category", "tags", "live"
            )) return null
        return "stripchat:${path.lowercase()}"
    }
    private fun playVideo(url: String) {
        val page = webView.url ?: currentPageUrl
        if (AdditionalSiteMedia.hostMatches(page, "javrate.com")) {
            webView.evaluateJavascript("document.querySelector('#v2-player')?.src || ''") { raw ->
                val embed = runCatching { org.json.JSONTokener(raw).nextValue() as? String }.getOrNull().orEmpty()
                if (JavrateStreams.isPlayer(embed)) {
                    recordPlaybackPage(page, webView.title.orEmpty())
                    startActivity(Intent(this, FullscreenInternalPlayerActivity::class.java).apply {
                        putExtra(FullscreenInternalPlayerActivity.EXTRA_JAVRATE_PLAYER, embed)
                        putExtra(FullscreenInternalPlayerActivity.EXTRA_DOWNLOAD_NAME, webView.title ?: "video")
                        putExtra(FullscreenInternalPlayerActivity.EXTRA_PAGE_URL, page)
                    })
                } else {
                    Toast.makeText(this, "請先開啟網站播放器", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        playResolvedVideo(url)
    }

    private fun playResolvedVideo(url: String) {
        val referer = currentVideoReferer
        val cookieManager = android.webkit.CookieManager.getInstance()
        val currentPageUrl = webView.url ?: referer ?: ""
        // javhdporn.net：cookie 需要從主頁和 video1 子域都取
        val cookies = if (AdditionalSiteMedia.hostMatches(currentPageUrl, "supjav.com")) {
            cookieManager.getCookie(url).orEmpty().ifEmpty { cookieManager.getCookie(referer.orEmpty()).orEmpty() }
        } else if (referer?.contains("javhdporn.net") == true) {
            listOf(
                cookieManager.getCookie("https://www.javhdporn.net/"),
                cookieManager.getCookie("https://video1.javhdporn.net/")
            ).filterNotNull().filter { it.isNotEmpty() }.joinToString("; ")
        } else {
            cookieManager.getCookie(currentPageUrl) ?: cookieManager.getCookie(referer ?: "") ?: ""
        }

        if (privacySettings.alwaysUseInternalPlayer) {
            val isStripchatPage = referer?.contains("stripchat.com", ignoreCase = true) == true ||
                currentPageUrl.contains("stripchat.com", ignoreCase = true)
            if (isStripchatPage) {
                // Stripchat 的 MOUFLON v2 片段檔名由官方 Doppio 播放器動態解碼。
                // 沿用頁面上已正常播放的 video/MSE，避免把假 media.mp4 URL
                // 交給一般 HLS 播放器後得到 404。
                playInsideCurrentWebView(url, reusePageVideo = true)
                return
            }
            val internalReferer = referer
                ?: currentPageUrl.takeIf { it.startsWith("http") }
                ?: url
            launchFullscreenInternalPlayer(url, internalReferer)
            return
        }

        // Copy real URL to clipboard (not proxy URL)
        val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clip = android.content.ClipData.newPlainText("Video URL", url)
        clipboard.setPrimaryClip(clip)
        Toast.makeText(this, "Video URL copied to clipboard", Toast.LENGTH_SHORT).show()

        if (referer != null && MediaStreamFormats.isHls(url)) {
            // For HLS with referer protection: fetch master m3u8 via proxy to pick highest quality,
            // then pass the best-quality proxy URL to the external player.
            btnPlay.isEnabled = false
            setPlayButtonLabel("...")
            withHealthyProxy { proxy ->
                val proxyMasterUrl = proxy.buildProxyUrl(url, referer, cookies)
                runPlaybackPreflight(url, referer, cookies, proxyMasterUrl) { ok, report ->
                    if (!ActivityDialogGuard.canShow(this)) {
                        btnPlay.isEnabled = true
                        setPlayButtonPlayIcon()
                        return@runPlaybackPreflight
                    }
                    if (!ok) {
                        btnPlay.isEnabled = true
                        setPlayButtonPlayIcon()
                        if (isCloudflareBlocked(report)) {
                            Toast.makeText(
                                this,
                                "外部 proxy 被 Cloudflare 擋住，改用內建 WebView 播放",
                                Toast.LENGTH_LONG
                            ).show()
                            launchFullscreenInternalPlayer(url, referer)
                        } else {
                            showPlaybackDebugDialog(report)
                        }
                        return@runPlaybackPreflight
                    }

                    VideoExtractor.fetchBestQualityUrl(proxyMasterUrl) { bestUrl ->
                        if (!ActivityDialogGuard.canShow(this)) {
                            if (!isFinishing && !isDestroyed) {
                                btnPlay.isEnabled = true
                                setPlayButtonPlayIcon()
                            }
                            return@fetchBestQualityUrl
                        }
                        btnPlay.isEnabled = true
                        setPlayButtonPlayIcon()
                        // bestUrl is already a proxy URL (rewritten by proxy from the m3u8)
                        launchExternalPlayer(bestUrl)
                    }
                }
            }
        } else {
            if (referer != null) {
                withHealthyProxy { proxy ->
                    launchExternalPlayer(proxy.buildProxyUrl(url, referer, cookies))
                }
            } else {
                launchExternalPlayer(url)
            }
        }
    }

    private fun isCloudflareBlocked(report: String): Boolean {
        return report.contains("Cloudflare", ignoreCase = true) ||
            report.contains("Attention Required", ignoreCase = true) ||
            report.contains("HTTP 403")
    }

    private fun launchFullscreenInternalPlayer(videoUrl: String, referer: String) {
        recordPlaybackPage(webView.url ?: currentPageUrl, webView.title.orEmpty())
        val isMissAv = referer.contains("missav", ignoreCase = true) ||
            currentPageUrl.contains("missav", ignoreCase = true)
        val internalVideoUrl = if (isMissAv) normalizeMissavM3u8Url(videoUrl) else videoUrl
        val thumbnailConfig = currentMissAvThumbnailConfig.takeIf {
            referer.contains("missav", ignoreCase = true) ||
                currentPageUrl.contains("missav", ignoreCase = true)
        }
        val jableVttUrl = currentJableVttUrl.takeIf {
            referer.contains("jable.tv", ignoreCase = true) ||
                currentPageUrl.contains("jable.tv", ignoreCase = true)
        }
        val intent = Intent(this, FullscreenInternalPlayerActivity::class.java).apply {
            putExtra(FullscreenInternalPlayerActivity.EXTRA_VIDEO_URL, internalVideoUrl)
            putExtra(FullscreenInternalPlayerActivity.EXTRA_REFERER, referer)
            val playerPageUrl = webView.url ?: currentPageUrl
            putExtra(FullscreenInternalPlayerActivity.EXTRA_PAGE_URL, playerPageUrl)
            putExtra(FullscreenInternalPlayerActivity.EXTRA_DOWNLOAD_NAME, webView.title ?: "video")
            if (AdditionalSiteMedia.hostMatches(playerPageUrl, "javday.app") && currentJavdayEpisodes.size > 1) {
                val episodesJson = org.json.JSONArray()
                currentJavdayEpisodes.forEach { episode ->
                    episodesJson.put(org.json.JSONObject().apply {
                        put("url", episode.url)
                        put("title", episode.title)
                    })
                }
                putExtra(FullscreenInternalPlayerActivity.EXTRA_ADDITIONAL_EPISODES_JSON, episodesJson.toString())
            }
            if (isRouVideoUrl(playerPageUrl) && currentRouEpisodes.size > 1) {
                val episodesJson = org.json.JSONArray()
                currentRouEpisodes.forEach { episode ->
                    episodesJson.put(org.json.JSONObject().apply {
                        put("id", episode.id)
                        put("number", episode.number)
                    })
                }
                putExtra(FullscreenInternalPlayerActivity.EXTRA_ROU_EPISODES_JSON, episodesJson.toString())
            }
            thumbnailConfig?.let {
                putExtra(FullscreenInternalPlayerActivity.EXTRA_THUMB_PIC_NUM, it.picNum)
                putExtra(FullscreenInternalPlayerActivity.EXTRA_THUMB_WIDTH, it.width)
                putExtra(FullscreenInternalPlayerActivity.EXTRA_THUMB_HEIGHT, it.height)
                putExtra(FullscreenInternalPlayerActivity.EXTRA_THUMB_COLUMNS, it.columns)
                putExtra(FullscreenInternalPlayerActivity.EXTRA_THUMB_ROWS, it.rows)
                putExtra(FullscreenInternalPlayerActivity.EXTRA_THUMB_URL_TEMPLATE, it.urlTemplate)
            }
            jableVttUrl?.let {
                putExtra(FullscreenInternalPlayerActivity.EXTRA_PREVIEW_VTT_URL, it)
            }
        }
        startActivity(intent)
    }

    private fun recordPlaybackPage(pageUrl: String, title: String) {
        PlaybackHistoryRepository.record(this, pageUrl, title)
        val stripchatKey = stripchatModelKey(pageUrl)
        if (stripchatKey != null) {
            val username = stripchatKey.removePrefix("stripchat:")
            val cookie = runCatching {
                android.webkit.CookieManager.getInstance().getCookie("https://stripchat.com/")
            }.getOrNull().orEmpty()
            kotlin.concurrent.thread(name = "StripchatHistoryArt") {
                runCatching {
                    val snapshot = StripchatStatusApi.fetchSnapshot(
                        client = stripchatRecordingStatusClient,
                        username = username,
                        referer = pageUrl,
                        cookie = cookie,
                    )
                    val user = snapshot?.root?.optJSONObject("user")?.optJSONObject("user")
                    var cover: String? = null
                    var displayName = username
                    if (user != null) {
                        val rawStatus = user.optString("status").trim()
                        val isLive = (user.optBoolean("isLive", false) ||
                            (!user.has("isLive") && user.optBoolean("isOnline", false))) &&
                            !rawStatus.equals("off", ignoreCase = true) &&
                            !rawStatus.equals("offline", ignoreCase = true)
                        val resolvedId = snapshot.modelId.takeIf { it > 0L } ?: user.optLong("id", 0L)
                        val snapTs = user.optLong("snapshotTimestamp", 0L)
                        val liveThumb = if (snapTs > 0L && resolvedId > 0L) {
                            "https://img.doppiocdn.com/thumbs/$snapTs/$resolvedId"
                        } else ""
                        val persistentThumb = user.optString("previewUrlThumbBig")
                            .ifBlank { user.optString("previewUrlThumbSmall") }
                            .ifBlank { user.optString("previewUrl") }
                            .ifBlank { user.optString("avatarUrlThumb") }
                            .ifBlank { user.optString("avatarUrl") }
                        cover = if (isLive) {
                            liveThumb.ifBlank { persistentThumb }.ifBlank { null }
                        } else {
                            persistentThumb.ifBlank { liveThumb }.ifBlank { null }
                        }
                        displayName = user.optString("username").trim().ifBlank { username }
                    }
                    PlaybackHistoryRepository.updateArtwork(
                        applicationContext,
                        pageUrl,
                        cover,
                        "https://stripchat.com/favicon.ico",
                        listOf(displayName)
                    )
                }
            }
        }
        webView.evaluateJavascript("""
            (function() {
                var video = document.querySelector('video[poster]');
                var meta = document.querySelector('meta[property="og:image"], meta[name="twitter:image"]');
                var cover = (video && video.poster) || window.__javMainPoster || (meta && meta.content) || '';
                if (!cover) {
                    var poster = document.querySelector('.art-poster, #player-wrap');
                    var match = poster && getComputedStyle(poster).backgroundImage.match(/url\(["']?(.*?)["']?\)/);
                    if (match) cover = match[1];
                }
                var icon = document.querySelector('link[rel="icon"], link[rel="shortcut icon"], link[rel="apple-touch-icon"]');
                function absolute(value) { try { return value ? new URL(value, location.href).href : ''; } catch(e) { return ''; } }
                var metadata = [];
                var actorLabel = /^(女優|女优|演員|演员|主演|Actress(es)?|Actor(s|\(s\))?|Cast|出演)[：:\s]*$/i;
                document.querySelectorAll('strong,b,span,dt,th,label,div,p').forEach(function(el) {
                    var own = Array.from(el.childNodes).filter(function(n) { return n.nodeType === 3; })
                        .map(function(n) { return n.textContent; }).join('').trim();
                    if (actorLabel.test(own) && el.parentElement && el.parentElement.outerHTML.length < 100000) {
                        metadata.push(el.parentElement.outerHTML);
                    }
                });
                document.querySelectorAll('a[href*="/actress/"],a[href*="/actresses/"],a[href*="/actor/"],a[href*="/star/"],a[href*="/models/"],.actor-name,.actress-name,script[type="application/ld+json"]').forEach(function(el) {
                    for (var p = el.parentElement; p; p = p.parentElement) {
                        if (/recommend|related|sidebar|footer|header|nav/i.test(p.className + ' ' + p.id) || /^(NAV|FOOTER|HEADER)$/.test(p.tagName)) return;
                    }
                    metadata.push(el.outerHTML);
                });
                return JSON.stringify({ cover: absolute(cover), icon: icon ? icon.href : absolute('/favicon.ico'),
                    actorsHtml: metadata.join('\n').slice(0, 300000) });
            })();
        """.trimIndent()) { raw ->
            if (webView.url != pageUrl) return@evaluateJavascript
            runCatching {
                val json = org.json.JSONTokener(raw).nextValue() as? String ?: return@runCatching
                val images = org.json.JSONObject(json)
                PlaybackHistoryRepository.updateArtwork(this, pageUrl, images.optString("cover"), images.optString("icon"),
                    PlaybackHistoryArtwork.actresses(images.optString("actorsHtml")))
            }
        }
    }

    private fun playInsideCurrentWebView(videoUrl: String, reusePageVideo: Boolean = false) {
        recordPlaybackPage(webView.url ?: currentPageUrl, webView.title.orEmpty())
        val videoUrlJson = org.json.JSONObject.quote(videoUrl)
        val reusePageVideoJs = if (reusePageVideo) "true" else "false"
        val shortSeekSeconds = privacySettings.playerShortSeekSeconds
        val longSeekSeconds = privacySettings.playerLongSeekSeconds
        val speedOptionsJson = org.json.JSONArray(privacySettings.playbackSpeedOptions).toString()
        webView.post {
            webView.evaluateJavascript(
                """
                (function() {
                    var targetUrl = $videoUrlJson;
                    var reusePageVideo = $reusePageVideoJs;
                    $stripchatPlaybackProbeJs
                    var shortSeekSeconds = $shortSeekSeconds;
                    var longSeekSeconds = $longSeekSeconds;
                    var speedOptions = $speedOptionsJson;
                    var oldPanel = document.getElementById('jav-internal-player-panel');
                    if (reusePageVideo && oldPanel &&
                        oldPanel.getAttribute('data-jav-model-url') === location.href &&
                        typeof window.__javStartStripchatDirectRecording === 'function') return 'overlay-ready';
                    if (oldPanel) oldPanel.remove();

                    var video = reusePageVideo
                        ? window.__javStripchatPlaybackProbe.selectVideo()
                        : document.createElement('video');
                    if (!video) return 'stripchat-video-not-ready';
                    var originalParent = reusePageVideo ? video.parentNode : null;
                    var originalNextSibling = reusePageVideo ? video.nextSibling : null;
                    var originalStyle = reusePageVideo ? video.getAttribute('style') : null;

                    var panel = document.createElement('div');
                    panel.id = 'jav-internal-player-panel';
                    panel.setAttribute('data-jav-model-url', location.href);
                    panel.style.cssText = [
                        'position:fixed',
                        'left:0',
                        'right:0',
                        'top:0',
                        'z-index:2147483647',
                        'background:#1A1419',
                        'border-bottom:2px solid #D85A87',
                        'box-shadow:0 8px 24px rgba(0,0,0,.55)',
                        'padding:10px',
                        'box-sizing:border-box'
                    ].join(';');

                    var bar = document.createElement('div');
                    bar.style.cssText = 'display:flex;align-items:center;justify-content:space-between;color:#FFF5F8;font-size:14px;margin-bottom:8px;';

                    var status = document.createElement('div');
                    status.textContent = '內建播放器：載入中';
                    status.style.cssText = 'overflow:hidden;text-overflow:ellipsis;white-space:nowrap;padding-right:8px;';

                    var close = document.createElement('button');
                    close.textContent = '關閉';
                    close.style.cssText = 'background:#D85A87;color:#FFF5F8;border:1px solid rgba(248,187,208,.45);border-radius:999px;padding:7px 14px;font-size:13px;font-weight:700;';
                    close.onclick = function() {
                        try {
                            if (reusePageVideo && window.__javStopStripchatDirectRecording) {
                                window.__javStopStripchatDirectRecording();
                            }
                            if (reusePageVideo && window.Android && Android.stopStripchatRecording) {
                                Android.stopStripchatRecording();
                            }
                            if (document.fullscreenElement && document.exitFullscreen) {
                                document.exitFullscreen();
                            }
                            if (reusePageVideo && originalParent) {
                                if (originalNextSibling && originalNextSibling.parentNode === originalParent) {
                                    originalParent.insertBefore(video, originalNextSibling);
                                } else {
                                    originalParent.appendChild(video);
                                }
                                if (originalStyle === null) video.removeAttribute('style');
                                else video.setAttribute('style', originalStyle);
                            } else {
                                video.pause();
                            }
                        } catch (e) {}
                        try {
                            if (reusePageVideo && hiddenPageSiblings && hiddenPageSiblings.length) {
                                for (var hi = 0; hi < hiddenPageSiblings.length; hi++) {
                                    var item = hiddenPageSiblings[hi];
                                    if (item.prevDisplay) item.el.style.setProperty('display', item.prevDisplay, item.prevPriority || '');
                                    else item.el.style.removeProperty('display');
                                }
                                hiddenPageSiblings = [];
                            }
                        } catch (e) {}
                        try {
                            if (overlaySyncTimer) {
                                clearInterval(overlaySyncTimer);
                                overlaySyncTimer = 0;
                            }
                            if (window.__javUpdateStripchatViewerCount) {
                                delete window.__javUpdateStripchatViewerCount;
                            }
                        } catch (e) {}
                        panel.remove();
                        if (reusePageVideo && window.Android && Android.setStripchatPlayerOverlayVisible) {
                            Android.setStripchatPlayerOverlayVisible(false);
                        }
                    };

                    var expand = document.createElement('button');
                    expand.textContent = '大視窗';
                    expand.style.cssText = 'background:#332631;color:#FFF5F8;border:1px solid #5A4052;border-radius:999px;padding:7px 14px;font-size:13px;white-space:nowrap;flex-shrink:0;';

                    var record = document.createElement('button');
                    record.id = 'jav-stripchat-player-watch-button';
                    record.style.cssText = 'background:rgba(216,74,103,.92);color:#FFF5F8;border:1px solid rgba(255,198,212,.52);border-radius:999px;padding:7px 12px;font-size:13px;font-weight:700;backdrop-filter:blur(8px);white-space:nowrap;flex-shrink:0;max-width:128px;overflow:hidden;text-overflow:ellipsis;';
                    var privacy = document.createElement('button');
                    privacy.textContent = '◼ 隱私';
                    privacy.style.cssText = 'background:rgba(37,28,35,.88);color:#F8BBD0;border:1px solid rgba(244,143,177,.46);border-radius:999px;padding:7px 11px;font-size:13px;font-weight:700;backdrop-filter:blur(8px);white-space:nowrap;flex-shrink:0;';
                    privacy.onclick = function(e) {
                        e.preventDefault();
                        e.stopPropagation();
                        try { Android.enterStripchatPrivacyMode(); } catch (err) {}
                    };
                    var chatOverlayVisible = true;
                    var cachedScreenRec = false;
                    var overlaySyncTimer = 0;
                    var chatToggleBtn = document.createElement('button');
                    chatToggleBtn.textContent = '💬';
                    chatToggleBtn.title = '切換聊天顯示';
                    chatToggleBtn.style.cssText = 'background:rgba(78,138,125,.86);color:#FFF5F8;border:1px solid rgba(154,214,200,.52);border-radius:999px;padding:7px 10px;font-size:13px;backdrop-filter:blur(8px);white-space:nowrap;flex-shrink:0;';
                    var directRecorder = null;
                    var directMseActive = false;
                    var directMseFallbackTimer = 0;
                    var directRecordingFailed = false;
                    var directStopDetail = '';
                    var directChunkChain = Promise.resolve();
                    var directDrawFrameId = 0;
                    var directDrawUsesVideoFrameCallback = false;
                    var directFrameWatchdogId = 0;
                    var directLastFrameAt = 0;
                    var directLastVideoTime = -1;
                    var directStallStartedAt = 0;
                    var directCanvasStream = null;
                    var directSourceStream = null;

                    function clearMseFallbackTimer() {
                        if (directMseFallbackTimer) {
                            clearTimeout(directMseFallbackTimer);
                            directMseFallbackTimer = 0;
                        }
                    }

                    function stopDirectFramePump() {
                        if (directDrawFrameId) {
                            try {
                                if (directDrawUsesVideoFrameCallback && video.cancelVideoFrameCallback) {
                                    video.cancelVideoFrameCallback(directDrawFrameId);
                                } else {
                                    cancelAnimationFrame(directDrawFrameId);
                                }
                            } catch (e) {}
                        }
                        directDrawFrameId = 0;
                        directDrawUsesVideoFrameCallback = false;
                        if (directFrameWatchdogId) clearInterval(directFrameWatchdogId);
                        directFrameWatchdogId = 0;
                    }
                    function setRecordingState(active) {
                        var watching = false;
                        try { watching = Android.isStripchatWatchSessionActive(location.href); } catch (e) {}
                        try { cachedScreenRec = !!(Android.isStripchatRecording && Android.isStripchatRecording()); } catch (e) {}
                        try { record.textContent = Android.getStripchatWatchStateLabel(location.href); }
                        catch (e) { record.textContent = watching ? '◌ 正在確認直播狀態' : '◎ 監錄'; }
                        record.style.background = active
                            ? 'rgba(168,50,76,.95)'
                            : (watching ? 'rgba(204,118,72,.92)' : 'rgba(216,74,103,.92)');
                        try { if (window.__javSyncStripchatOverlayVis) window.__javSyncStripchatOverlayVis(); } catch (e) {}
                        try { if (window.__javRefreshStripchatWatchUi) window.__javRefreshStripchatWatchUi(); } catch (e) {}
                    }
                    var initialRecording = false;
                    try {
                        initialRecording = reusePageVideo &&
                            (Android.isStripchatRecording() || Android.isStripchatStreamRecording());
                    } catch (e) {}
                    setRecordingState(initialRecording);
                    window.__javSetStripchatRecordingState = setRecordingState;

                    function arrayBufferToBase64(buffer) {
                        var bytes = new Uint8Array(buffer);
                        var binary = '';
                        var step = 32768;
                        for (var i = 0; i < bytes.length; i += step) {
                            binary += String.fromCharCode.apply(null, bytes.subarray(i, Math.min(i + step, bytes.length)));
                        }
                        return btoa(binary);
                    }

                    function finishDirectRecording(success, detail) {
                        directChunkChain.then(function() {
                            try { Android.finishStripchatStreamRecording(success && !directRecordingFailed, detail || ''); } catch (e) {}
                        });
                    }

                    function stopDirectRecording(detail) {
                        if (directMseActive) {
                            clearMseFallbackTimer();
                            directMseActive = false;
                            try { if (window.__javStripchatMse) window.__javStripchatMse.stop(); } catch (e) {}
                            try { Android.finishStripchatStreamRecording(true, detail || ''); } catch (e) {}
                            return true;
                        }
                        if (directRecorder && directRecorder.state !== 'inactive') {
                            directStopDetail = detail || '';
                            try { directRecorder.stop(); } catch (e) {
                                finishDirectRecording(false, e && e.message ? e.message : '停止錄製失敗');
                            }
                            return true;
                        }
                        return false;
                    }
                    window.__javStopStripchatDirectRecording = stopDirectRecording;
                    window.__javAutoStopStripchatRecording = function(detail) {
                        return stopDirectRecording(detail || '主播已下播，自動停止錄製');
                    };

                    function startMsePassthroughRecording() {
                        try {
                            if (!window.__javStripchatMse || !window.__javStripchatMse.isReady()) return false;
                            if (!Android.supportsStripchatBinaryBridge || !Android.supportsStripchatBinaryBridge()) return false;
                            var w = Math.max(0, video.videoWidth || 0);
                            var h = Math.max(0, video.videoHeight || 0);
                            var sessionId = Android.beginStripchatMseRecording(location.href, w, h);
                            if (!sessionId || sessionId <= 0) return false;
                            if (!window.__javStripchatMse.start(sessionId)) {
                                try { Android.abortStripchatMseForFallback(); } catch (e) {}
                                return false;
                            }
                            directMseActive = true;
                            directRecordingFailed = false;
                            setRecordingState(true);
                            clearMseFallbackTimer();
                            directMseFallbackTimer = setTimeout(function() {
                                directMseFallbackTimer = 0;
                                if (!directMseActive) return;
                                var hasMedia = false;
                                try {
                                    hasMedia = (window.__javStripchatMse && window.__javStripchatMse.hasSentMedia()) ||
                                        Android.hasStripchatMseMedia();
                                } catch (e) {}
                                if (!hasMedia) {
                                    // 若該房間走 WebRTC 而非 MSE，無縫退回輕量化 MediaRecorder 備援
                                    directMseActive = false;
                                    try { if (window.__javStripchatMse) window.__javStripchatMse.stop(); } catch (e) {}
                                    try { Android.abortStripchatMseForFallback(); } catch (e) {}
                                    if (!startCanvasRecorderFallback()) {
                                        setRecordingState(false);
                                        try { Android.onStripchatWatchAutoStartFailed(); } catch (e) {}
                                    }
                                }
                            }, 4500);
                            return true;
                        } catch (e) {
                            directMseActive = false;
                            clearMseFallbackTimer();
                            try { if (window.__javStripchatMse) window.__javStripchatMse.stop(); } catch (err) {}
                            return false;
                        }
                    }

                    function startCanvasRecorderFallback() {
                        var storeOpened = false;
                        var recordingStage = 'capability';
                        function reportRecordingError(stage, detail) {
                            try { Android.onStripchatRecordingError(stage, detail); } catch (_) {}
                        }
                        try {
                            var capture = video.captureStream || video.mozCaptureStream;
                            var canvas = document.createElement('canvas');
                            if (!capture || typeof canvas.captureStream !== 'function' ||
                                typeof MediaRecorder === 'undefined') {
                                reportRecordingError('capability', 'This WebView does not support live media capture');
                                return false;
                            }

                            recordingStage = 'source';
                            directSourceStream = capture.call(video);
                            if (!directSourceStream || directSourceStream.getVideoTracks().length === 0) {
                                if (directSourceStream) directSourceStream.getTracks().forEach(function(track){ track.stop(); });
                                directSourceStream = null;
                                reportRecordingError('source', 'No live video track is available; start the webpage video first');
                                return false;
                            }
                            var fixedWidth = Math.max(2, video.videoWidth || 720);
                            var fixedHeight = Math.max(2, video.videoHeight || 1280);
                            fixedWidth -= fixedWidth % 2;
                            fixedHeight -= fixedHeight % 2;
                            canvas.width = fixedWidth;
                            canvas.height = fixedHeight;
                            var context2d = canvas.getContext('2d', { alpha: false });
                            if (!context2d) {
                                directSourceStream.getTracks().forEach(function(track){ track.stop(); });
                                directSourceStream = null;
                                reportRecordingError('canvas', 'Unable to create the recording canvas');
                                return false;
                            }
                            recordingStage = 'canvas';

                            function scheduleNextVideoFrame() {
                                if (typeof video.requestVideoFrameCallback === 'function') {
                                    directDrawUsesVideoFrameCallback = true;
                                    directDrawFrameId = video.requestVideoFrameCallback(drawVideoFrame);
                                } else {
                                    directDrawUsesVideoFrameCallback = false;
                                    directDrawFrameId = requestAnimationFrame(drawVideoFrame);
                                }
                            }
                            function drawVideoFrame() {
                                try {
                                    context2d.drawImage(video, 0, 0, fixedWidth, fixedHeight);
                                    directLastFrameAt = Date.now();
                                } catch (drawError) {
                                    try { Android.onStripchatRecordingHealth('drawImage: ' + (drawError.message || drawError)); } catch (e) {}
                                }
                                scheduleNextVideoFrame();
                            }
                            context2d.drawImage(video, 0, 0, fixedWidth, fixedHeight);
                            directLastFrameAt = Date.now();
                            directLastVideoTime = Number(video.currentTime || 0);
                            scheduleNextVideoFrame();
                            directFrameWatchdogId = setInterval(function() {
                                if (!directRecorder || directRecorder.state === 'inactive') return;
                                var now = Date.now();
                                var currentTime = Number(video.currentTime || 0);
                                if (Math.abs(currentTime - directLastVideoTime) < 0.05) {
                                    if (!directStallStartedAt) directStallStartedAt = now;
                                    if (now - directStallStartedAt > 8000) {
                                        try {
                                            Android.onStripchatRecordingHealth(
                                                'no source progress for ' + Math.round((now - directStallStartedAt) / 1000) +
                                                's; readyState=' + video.readyState
                                            );
                                        } catch (e) {}
                                        directStallStartedAt = now;
                                        try { video.play(); } catch (e) {}
                                    }
                                } else {
                                    directStallStartedAt = 0;
                                    directLastVideoTime = currentTime;
                                }
                                // 某些 WebView 會暫停動畫回呼；在仍有可用畫面時補畫一幀。
                                if (now - directLastFrameAt > 2500 && video.readyState >= 2) {
                                    try {
                                        context2d.drawImage(video, 0, 0, fixedWidth, fixedHeight);
                                        directLastFrameAt = now;
                                    } catch (e) {}
                                }
                            }, 2500);
                            directCanvasStream = canvas.captureStream(30);
                            directSourceStream.getAudioTracks().forEach(function(track) {
                                directCanvasStream.addTrack(track);
                            });
                            // 影片軌一律來自固定尺寸 Canvas；原始動態影片軌不送進編碼器。
                            directSourceStream.getVideoTracks().forEach(function(track) { track.stop(); });
                            var mediaStream = directCanvasStream;

                            var candidates = [
                                'video/mp4;codecs=avc1.42E01E,mp4a.40.2',
                                'video/webm;codecs=vp9,opus',
                                'video/webm;codecs=vp8,opus',
                                'video/webm'
                            ];
                            var mime = '';
                            for (var i = 0; i < candidates.length; i++) {
                                if (MediaRecorder.isTypeSupported(candidates[i])) {
                                    mime = candidates[i];
                                    break;
                                }
                            }
                            var options = {
                                videoBitsPerSecond: 3500000,
                                audioBitsPerSecond: 128000
                            };
                            if (mime) options.mimeType = mime;
                            recordingStage = 'recorder';
                            directRecorder = new MediaRecorder(mediaStream, options);
                            var actualMime = directRecorder.mimeType || mime || 'video/webm';
                            var sourceUrl = location.href;
                            recordingStage = 'storage';
                            var accepted = Android.beginStripchatStreamRecording(
                                actualMime,
                                sourceUrl,
                                fixedWidth,
                                fixedHeight
                            );
                            if (!accepted) {
                                directRecorder = null;
                                mediaStream.getTracks().forEach(function(track){ track.stop(); });
                                stopDirectFramePump();
                                directCanvasStream = null;
                                directSourceStream = null;
                                reportRecordingError('storage', 'Unable to create the recording file, or another recording is active');
                                return false;
                            }
                            storeOpened = true;
                            var fallbackSessionId = 0;
                            try { fallbackSessionId = Android.getStripchatStreamRecordingSessionId(); } catch (e) {}
                            var useBinaryBridge = fallbackSessionId > 0 &&
                                window.__javStripchatMse &&
                                typeof window.__javStripchatMse.postRawDirectChunk === 'function' &&
                                window.JavStripchatMseBridge;

                            directRecordingFailed = false;
                            directChunkChain = Promise.resolve();
                            directRecorder.ondataavailable = function(event) {
                                if (!event.data || event.data.size === 0) return;
                                var blob = event.data;
                                directChunkChain = directChunkChain.then(function() {
                                    return blob.arrayBuffer();
                                }).then(function(buffer) {
                                    if (useBinaryBridge) {
                                        if (!window.__javStripchatMse.postRawDirectChunk(fallbackSessionId, buffer)) {
                                            if (!directRecordingFailed) reportRecordingError('write', 'Unable to write recorded media data');
                                            directRecordingFailed = true;
                                            stopDirectRecording('Unable to write recorded media data');
                                        }
                                    } else if (!Android.appendStripchatStreamRecordingChunk(arrayBufferToBase64(buffer))) {
                                        if (!directRecordingFailed) reportRecordingError('write', 'Unable to write recorded media data');
                                        directRecordingFailed = true;
                                        stopDirectRecording('Unable to write recorded media data');
                                    }
                                }).catch(function(error) {
                                    if (!directRecordingFailed) reportRecordingError('write', error && error.message ? error.message : 'Unable to prepare recorded media data');
                                    directRecordingFailed = true;
                                    stopDirectRecording('Unable to prepare recorded media data');
                                });
                            };
                            directRecorder.onerror = function(event) {
                                directRecordingFailed = true;
                                var error = event && event.error;
                                directStopDetail = error && error.message ? error.message : 'Browser media recorder failed';
                                reportRecordingError('recorder', directStopDetail);
                                if (directRecorder && directRecorder.state !== 'inactive') {
                                    try { directRecorder.stop(); } catch (e) {}
                                } else {
                                    finishDirectRecording(false, error && error.message ? error.message : '瀏覽器錄製失敗');
                                }
                            };
                            directRecorder.onstop = function() {
                                stopDirectFramePump();
                                mediaStream.getTracks().forEach(function(track){ track.stop(); });
                                var completionDetail = directStopDetail ||
                                    (mediaStream.getAudioTracks().length > 0 ? '' : '來源未提供可錄製音軌');
                                finishDirectRecording(true, completionDetail);
                                directStopDetail = '';
                                directRecorder = null;
                                directCanvasStream = null;
                                directSourceStream = null;
                            };
                            recordingStage = 'start';
                            directRecorder.start(2000);
                            video.addEventListener('ended', function() {
                                try { Android.onStripchatRecordingHealth('source video ended'); } catch (e) {}
                            }, { once: true });
                            setRecordingState(true);
                            return true;
                        } catch (e) {
                            var failure = (e && e.name ? e.name + ': ' : '') +
                                (e && e.message ? e.message : 'Unable to start recording');
                            reportRecordingError(recordingStage, failure);
                            stopDirectFramePump();
                            if (directCanvasStream) directCanvasStream.getTracks().forEach(function(track){ track.stop(); });
                            if (directSourceStream) directSourceStream.getTracks().forEach(function(track){ track.stop(); });
                            directCanvasStream = null;
                            directSourceStream = null;
                            directRecorder = null;
                            if (storeOpened) {
                                try { Android.finishStripchatStreamRecording(false, failure); } catch (_) {}
                            }
                            return false;
                        }
                    }

                    function startDirectRecording() {
                        if (startMsePassthroughRecording()) return true;
                        return startCanvasRecorderFallback();
                    }
                    window.__javStartStripchatDirectRecording = startDirectRecording;

                    record.onclick = function(e) {
                        e.preventDefault();
                        e.stopPropagation();
                        try {
                            if (Android.isStripchatWatchSessionActive(location.href)) {
                                Android.stopStripchatWatchSession();
                                if (stopDirectRecording('已手動停止監錄')) return;
                                if (Android.isStripchatRecording()) Android.toggleStripchatRecording();
                                setRecordingState(false);
                                return;
                            }
                            if (!Android.beginStripchatWatchSession(location.href)) return;
                            if (Android.isStripchatRecording()) {
                                Android.toggleStripchatRecording();
                                return;
                            }
                            if (!startDirectRecording()) {
                                Android.onStripchatWatchAutoStartFailed();
                            }
                        } catch (err) {}
                    };

                    var actions = document.createElement('div');
                    actions.style.cssText = 'display:flex;align-items:center;gap:6px;flex-shrink:0;max-width:100%;';
                    if (!reusePageVideo) actions.appendChild(expand);
                    if (reusePageVideo) actions.appendChild(chatToggleBtn);
                    if (reusePageVideo) actions.appendChild(record);
                    if (reusePageVideo) actions.appendChild(privacy);
                    actions.appendChild(close);

                    if (!reusePageVideo) bar.appendChild(status);
                    bar.appendChild(actions);

                    video.controls = false;
                    video.autoplay = true;
                    if (!reusePageVideo) video.muted = false;
                    video.playsInline = false;
                    video.setAttribute('playsinline', 'false');
                    video.setAttribute('webkit-playsinline', 'false');
                    video.style.cssText = 'display:block;width:100%;height:auto;max-height:58vh;background:#000;';

                    if (reusePageVideo) {
                        panel.style.bottom = '0';
                        panel.style.height = '100vh';
                        panel.style.overflow = 'hidden';
                        panel.style.padding = '0';
                        panel.style.border = '0';
                        panel.style.boxShadow = 'none';
                        bar.style.cssText = 'position:absolute;top:10px;right:10px;z-index:5;display:flex;align-items:center;gap:6px;max-width:calc(100% - 115px);margin:0;';
                        close.style.cssText = 'background:rgba(216,90,135,.9);color:#FFF5F8;border:1px solid rgba(248,187,208,.55);border-radius:999px;padding:7px 13px;font-size:13px;font-weight:700;backdrop-filter:blur(8px);white-space:nowrap;flex-shrink:0;';
                        video.style.cssText = 'display:block;width:100%;height:100%;max-height:none;background:#000;object-fit:contain;';
                    }

                    panel.appendChild(bar);
                    panel.appendChild(video);

                    if (reusePageVideo) {
                        // 透明浮層（左上角在線人數 + 下方純文字聊天室）：
                        // 直錄模式（MSE Passthrough / Canvas Video Capture）只擷取 <video> 媒體流，
                        // 不會把這些 DOM 浮層錄進影片；若處於螢幕錄影模式則自動隱藏以確保不錄進去。
                        var viewerBadge = document.createElement('div');
                        viewerBadge.id = 'jav-stripchat-viewer-badge';
                        viewerBadge.style.cssText = [
                            'position:absolute',
                            'top:14px',
                            'left:12px',
                            'z-index:4',
                            'pointer-events:none',
                            'background:transparent',
                            'color:rgba(255,245,248,.96)',
                            'font:700 13px/1.2 sans-serif',
                            'letter-spacing:.2px',
                            'text-shadow:0 1px 3px rgba(0,0,0,.98),0 0 6px rgba(0,0,0,.9)',
                            'user-select:none'
                        ].join(';');
                        viewerBadge.textContent = '👁 --';
                        panel.appendChild(viewerBadge);

                        var chatOverlay = document.createElement('div');
                        chatOverlay.id = 'jav-stripchat-chat-overlay';
                        chatOverlay.style.cssText = [
                            'position:absolute',
                            'left:10px',
                            'right:10px',
                            'bottom:12px',
                            'max-height:36vh',
                            'z-index:3',
                            'pointer-events:none',
                            'background:transparent',
                            'overflow:hidden',
                            'contain:layout style',
                            'display:flex',
                            'flex-direction:column',
                            'justify-content:flex-end',
                            'gap:3px',
                            'padding:14px 4px 2px 4px',
                            'box-sizing:border-box',
                            '-webkit-mask-image:linear-gradient(to bottom,transparent 0%,rgba(0,0,0,.95) 20%,#000 100%)',
                            'mask-image:linear-gradient(to bottom,transparent 0%,rgba(0,0,0,.95) 20%,#000 100%)'
                        ].join(';');
                        panel.appendChild(chatOverlay);

                        chatToggleBtn.onclick = function(e) {
                            e.preventDefault();
                            e.stopPropagation();
                            chatOverlayVisible = !chatOverlayVisible;
                            chatToggleBtn.style.opacity = chatOverlayVisible ? '1' : '0.78';
                            chatToggleBtn.style.background = chatOverlayVisible ? 'rgba(78,138,125,.86)' : 'rgba(51,38,49,.82)';
                            chatToggleBtn.style.borderColor = chatOverlayVisible ? 'rgba(154,214,200,.52)' : 'rgba(244,143,177,.35)';
                            syncOverlayVisibility();
                        };

                        var apiViewerCount = -1;
                        try {
                            if (window.Android && Android.getStripchatViewerCount) {
                                apiViewerCount = Android.getStripchatViewerCount();
                            }
                        } catch (e) {}

                        function formatViewerNumber(n) {
                            if (typeof n !== 'number' || !isFinite(n) || n < 0) return '--';
                            try { return n.toLocaleString('en-US'); } catch (e) { return String(n); }
                        }

                        function parseViewerCountText(raw) {
                            if (!raw) return -1;
                            var text = String(raw).replace(/\s+/g, ' ').trim();
                            if (!text || text.length > 40) return -1;
                            if (/token|tk|goal|tip|menu|coin/i.test(text)) return -1;
                            var m = text.match(/(\d+(?:[.,]\d+)?)\s*([kKmM])?/);
                            if (!m) return -1;
                            var rawNum = m[1];
                            var suffix = (m[2] || '').toLowerCase();
                            var value = suffix
                                ? parseFloat(rawNum.replace(/,/g, '')) * (suffix === 'm' ? 1000000 : 1000)
                                : parseInt(rawNum.replace(/[.,]/g, ''), 10);
                            if (!isFinite(value) || value < 0 || value > 5000000) return -1;
                            return Math.round(value);
                        }

                        var cachedViewerNode = null;
                        var lastViewerScanAt = 0;
                        function readDomViewerCount() {
                            if (cachedViewerNode && document.contains(cachedViewerNode) && !panel.contains(cachedViewerNode)) {
                                var cachedVal = parseViewerCountText(
                                    cachedViewerNode.textContent || cachedViewerNode.getAttribute('aria-label') || ''
                                );
                                if (cachedVal >= 0) return cachedVal;
                                cachedViewerNode = null;
                            }
                            var now = Date.now();
                            if (now - lastViewerScanAt < 6000) return -1;
                            lastViewerScanAt = now;
                            var selectors = [
                                '[data-testid*="viewer" i]',
                                '[class*="viewers-count" i]',
                                '[class*="viewer-count" i]',
                                '[class*="viewersCount" i]',
                                '[class*="viewers" i]',
                                '[class*="watching" i]',
                                '[aria-label*="viewer" i]'
                            ];
                            for (var si = 0; si < selectors.length; si++) {
                                var nodes = document.querySelectorAll(selectors[si]);
                                for (var ni = 0; ni < nodes.length; ni++) {
                                    var node = nodes[ni];
                                    if (panel.contains(node)) continue;
                                    var candidate = parseViewerCountText(node.textContent || node.getAttribute('aria-label') || '');
                                    if (candidate >= 0) {
                                        cachedViewerNode = node;
                                        return candidate;
                                    }
                                }
                            }
                            return -1;
                        }

                        var lastViewerText = '';
                        function updateViewerBadge() {
                            var domCount = readDomViewerCount();
                            var shown = domCount >= 0 ? domCount : apiViewerCount;
                            var nextText = shown >= 0
                                ? ('👁 ' + formatViewerNumber(shown) + ' 在線')
                                : '👁 --';
                            if (nextText !== lastViewerText) {
                                lastViewerText = nextText;
                                viewerBadge.textContent = nextText;
                            }
                        }

                        window.__javUpdateStripchatViewerCount = function(count) {
                            if (typeof count === 'number' && isFinite(count) && count >= 0) {
                                apiViewerCount = Math.round(count);
                                updateViewerBadge();
                            }
                        };

                        var chatContainerSelectors = [
                            '[class*="messages-list" i]',
                            '[class*="chat-messages" i]',
                            '[data-testid*="messages" i]',
                            '[data-testid*="chat-list" i]',
                            '[role="log"]',
                            '.messages'
                        ];
                        var chatItemSelector = '[class*="message-base" i], [class*="chat-message" i], [data-testid*="message" i], .message';
                        var cachedChatContainer = null;
                        var lastChatScanAt = 0;
                        function findChatMessageNodes() {
                            if (cachedChatContainer && document.contains(cachedChatContainer) && !panel.contains(cachedChatContainer)) {
                                var cachedItems = cachedChatContainer.querySelectorAll(chatItemSelector);
                                if (cachedItems && cachedItems.length > 0) return Array.prototype.slice.call(cachedItems);
                                if (cachedChatContainer.children && cachedChatContainer.children.length > 0) {
                                    return Array.prototype.slice.call(cachedChatContainer.children);
                                }
                            }
                            var now = Date.now();
                            if (now - lastChatScanAt < 4500) return null;
                            lastChatScanAt = now;
                            for (var ci = 0; ci < chatContainerSelectors.length; ci++) {
                                var containers = document.querySelectorAll(chatContainerSelectors[ci]);
                                for (var j = 0; j < containers.length; j++) {
                                    var box = containers[j];
                                    if (panel.contains(box)) continue;
                                    var items = box.querySelectorAll(chatItemSelector);
                                    if (items && items.length > 0) {
                                        cachedChatContainer = box;
                                        return Array.prototype.slice.call(items);
                                    }
                                    if (box.children && box.children.length > 0) {
                                        cachedChatContainer = box;
                                        return Array.prototype.slice.call(box.children);
                                    }
                                }
                            }
                            var fallback = document.querySelectorAll(chatItemSelector);
                            var filtered = [];
                            for (var fi = 0; fi < fallback.length; fi++) {
                                if (!panel.contains(fallback[fi])) filtered.push(fallback[fi]);
                            }
                            return filtered;
                        }

                        function extractChatMessage(node) {
                            if (!node) return null;
                            var rawText = (node.textContent || '').replace(/\s+/g, ' ').trim();
                            if (!rawText || rawText.length > 260) return null;
                            var cls = String(node.className || '');
                            var isTip = /tip|goal|lovense|king|system|notice|fan-club|broadcast/i.test(cls) ||
                                /\btipped\b|\btokens?\b|\btk\b|打賞|小費|送出/i.test(rawText);
                            var authorNode = node.querySelector(
                                '[class*="user-name" i], [class*="username" i], [class*="author" i], [class*="nick" i], [data-testid*="username" i]'
                            );
                            var bodyNode = node.querySelector(
                                '[class*="message-body" i], [class*="message-text" i], [class*="body" i], [class*="text" i]'
                            );
                            var author = authorNode ? (authorNode.textContent || '').replace(/\s+/g, ' ').trim().replace(/[:：]+$/, '') : '';
                            var body = bodyNode ? (bodyNode.textContent || '').replace(/\s+/g, ' ').trim() : '';
                            if (!body) {
                                body = rawText;
                                if (author && body.indexOf(author) === 0) {
                                    body = body.slice(author.length).replace(/^[\s:：]+/, '');
                                }
                            }
                            if (!body && !author) return null;
                            return { author: author, body: body, isTip: isTip };
                        }

                        var lastChatSignature = '';
                        function updateChatOverlay() {
                            if (!chatOverlayVisible) return;
                            var nodes = findChatMessageNodes();
                            if (!nodes || nodes.length === 0) return;
                            var startIdx = Math.max(0, nodes.length - 15);
                            var parsed = [];
                            for (var i = startIdx; i < nodes.length; i++) {
                                var entry = extractChatMessage(nodes[i]);
                                if (entry) parsed.push(entry);
                            }
                            if (parsed.length === 0) return;
                            var sig = parsed.map(function(m) { return m.author + '|' + m.body; }).join('\n');
                            if (sig === lastChatSignature) return;
                            lastChatSignature = sig;

                            var frag = document.createDocumentFragment();
                            for (var pi = 0; pi < parsed.length; pi++) {
                                var msg = parsed[pi];
                                var line = document.createElement('div');
                                line.style.cssText = [
                                    'background:transparent',
                                    'font:500 13px/1.35 sans-serif',
                                    'word-break:break-word',
                                    'color:' + (msg.isTip ? '#FFE08A' : '#FFF5F8'),
                                    'text-shadow:0 1px 3px rgba(0,0,0,.98),0 0 5px rgba(0,0,0,.92)'
                                ].join(';');
                                if (msg.author) {
                                    var nameSpan = document.createElement('span');
                                    nameSpan.textContent = msg.author + ': ';
                                    nameSpan.style.cssText = 'font-weight:700;color:' + (msg.isTip ? '#FFC857' : '#F8BBD0') + ';';
                                    line.appendChild(nameSpan);
                                }
                                line.appendChild(document.createTextNode(msg.body));
                                frag.appendChild(line);
                            }
                            chatOverlay.textContent = '';
                            chatOverlay.appendChild(frag);
                        }

                        function syncOverlayVisibility() {
                            viewerBadge.style.display = cachedScreenRec ? 'none' : 'block';
                            chatOverlay.style.display = (!cachedScreenRec && chatOverlayVisible) ? 'flex' : 'none';
                        }
                        window.__javSyncStripchatOverlayVis = syncOverlayVisibility;

                        var pageModelId = 0;
                        var pageRoomCheckInFlight = false;
                        var lastPageRoomCheckAt = 0;
                        var lastObservedVideoTime = -1;
                        var videoStallSince = 0;
                        var peakShortSide = 0;
                        var lowResSince = 0;

                        function getPageUsername() {
                            var seg = location.pathname.replace(/^\/+|\/+$/g, '');
                            if (!seg || seg.indexOf('/') !== -1) return '';
                            return seg;
                        }

                        function checkPageRoomStatusViaSameOrigin() {
                            if (pageRoomCheckInFlight) return;
                            var now = Date.now();
                            if (now - lastPageRoomCheckAt < 3000) return;
                            var username = getPageUsername();
                            if (!username) return;
                            pageRoomCheckInFlight = true;
                            lastPageRoomCheckAt = now;

                            function fetchCamById(id) {
                                return fetch('/api/front/v2/models/' + id + '/cam?uniq=' + Date.now(), {
                                    credentials: 'same-origin',
                                    headers: { 'X-Requested-With': 'XMLHttpRequest' }
                                }).then(function(resp) {
                                    return resp.ok ? resp.text() : null;
                                });
                            }

                            function fetchCamByUsername() {
                                return fetch('/api/front/v2/models/username/' + encodeURIComponent(username) + '/cam?uniq=' + Date.now(), {
                                    credentials: 'same-origin',
                                    headers: { 'X-Requested-With': 'XMLHttpRequest' }
                                }).then(function(resp) {
                                    return resp.ok ? resp.text() : null;
                                });
                            }

                            var task = pageModelId > 0
                                ? fetchCamById(pageModelId).then(function(text) {
                                    return text || fetchCamByUsername();
                                })
                                : fetch('/api/front/users/user-ids/' + encodeURIComponent(username), {
                                    credentials: 'same-origin',
                                    headers: { 'X-Requested-With': 'XMLHttpRequest' }
                                }).then(function(resp) {
                                    return resp.ok ? resp.json() : null;
                                }).then(function(data) {
                                    if (data && data.id) {
                                        pageModelId = data.id;
                                        return fetchCamById(pageModelId).then(function(text) {
                                            return text || fetchCamByUsername();
                                        });
                                    }
                                    return fetchCamByUsername();
                                });

                            task.then(function(text) {
                                if (text && window.Android && Android.reportStripchatPageRoomStatus) {
                                    Android.reportStripchatPageRoomStatus(text);
                                }
                            }).catch(function() {}).then(function() {
                                pageRoomCheckInFlight = false;
                            });
                        }

                        function checkVideoResolutionPrivateDrop() {
                            var w = Number(video.videoWidth || 0);
                            var h = Number(video.videoHeight || 0);
                            if (w <= 0 || h <= 0) return;
                            var shortSide = Math.min(w, h);
                            if (shortSide > peakShortSide) peakShortSide = shortSide;
                            var now = Date.now();
                            if (shortSide <= 200) {
                                if (!lowResSince) lowResSince = now;
                                var minHoldMs = peakShortSide >= 240 ? 1500 : 3000;
                                if (now - lowResSince >= minHoldMs) {
                                    try {
                                        if (window.Android && Android.reportStripchatVideoResolution) {
                                            Android.reportStripchatVideoResolution(w, h);
                                        }
                                    } catch (e) {}
                                }
                            } else {
                                lowResSince = 0;
                            }
                        }

                        function checkPageDomPrivateState() {
                            var now = Date.now();
                            var curTime = Number(video.currentTime || 0);
                            var stalled = false;
                            if (video.ended || video.readyState < 2) {
                                stalled = true;
                            } else if (Math.abs(curTime - lastObservedVideoTime) < 0.05) {
                                if (!videoStallSince) videoStallSince = now;
                                if (now - videoStallSince >= 6000) stalled = true;
                            } else {
                                lastObservedVideoTime = curTime;
                                videoStallSince = 0;
                            }
                            if ((directMseActive || (directRecorder && directRecorder.state !== 'inactive')) &&
                                (video.ended || (videoStallSince && now - videoStallSince >= 12000))) {
                                try {
                                    if (window.Android && Android.reportStripchatPagePrivateDetected) {
                                        Android.reportStripchatPagePrivateDetected('直播串流中斷，自動停止錄製');
                                    }
                                } catch (e) {}
                                return;
                            }
                            var privateNodes = document.querySelectorAll(
                                '[class*="private-show" i], [class*="group-show" i], [class*="ticket-show" i], ' +
                                '[class*="spy-mode" i], [class*="spy-show" i], [class*="exclusive-private" i], ' +
                                '[class*="model-offline" i], [class*="private-overlay" i], [class*="blur-overlay" i], ' +
                                '[data-testid*="private-show" i], [data-testid*="group-show" i], [data-testid*="ticket-show" i]'
                            );
                            for (var pi = 0; pi < privateNodes.length; pi++) {
                                var node = privateNodes[pi];
                                if (panel.contains(node)) continue;
                                var tag = (node.tagName || '').toUpperCase();
                                if (tag === 'BUTTON' || tag === 'A') continue;
                                var txt = (node.textContent || '').replace(/\s+/g, ' ').trim();
                                if (stalled || /in\s+(?:a\s+)?(?:private|group|ticket|exclusive)|spy\s+on|join\s+group|私人秀|團體秀|購票秀|偷窺|私密|付費/i.test(txt)) {
                                    try {
                                        if (window.Android && Android.reportStripchatPagePrivateDetected) {
                                            Android.reportStripchatPagePrivateDetected('偵測到主播進入私密／付費秀，自動停止錄製');
                                        }
                                    } catch (e) {}
                                    return;
                                }
                            }
                        }

                        video.addEventListener('resize', checkVideoResolutionPrivateDrop);
                        syncOverlayVisibility();
                        updateViewerBadge();
                        updateChatOverlay();
                        checkPageRoomStatusViaSameOrigin();
                        checkVideoResolutionPrivateDrop();
                        overlaySyncTimer = setInterval(function() {
                            if (!document.body.contains(panel)) {
                                clearInterval(overlaySyncTimer);
                                overlaySyncTimer = 0;
                                try { video.removeEventListener('resize', checkVideoResolutionPrivateDrop); } catch (e) {}
                                return;
                            }
                            checkVideoResolutionPrivateDrop();
                            checkPageRoomStatusViaSameOrigin();
                            checkPageDomPrivateState();
                            if (document.hidden) return;
                            updateViewerBadge();
                            updateChatOverlay();
                        }, 1500);
                    }

                    var controls = document.createElement('div');
                    controls.style.cssText = [
                        'display:flex',
                        'flex-wrap:wrap',
                        'gap:6px',
                        'margin-top:8px'
                    ].join(';');

                    function addControl(label, action) {
                        var btn = document.createElement('button');
                        btn.textContent = label;
                        btn.style.cssText = [
                            'flex:1 1 22%',
                            'background:#251C23',
                            'color:#FFF5F8',
                            'border:1px solid #5A4052',
                            'border-radius:12px',
                            'padding:8px 4px',
                            'font-size:13px'
                        ].join(';');
                        btn.onclick = function(e) {
                            e.preventDefault();
                            e.stopPropagation();
                            action();
                        };
                        controls.appendChild(btn);
                    }

                    var playBtn = null;

                    function updatePlayButton() {
                        if (playBtn) playBtn.textContent = video.paused ? '播放' : '暫停';
                    }

                    function seekBy(seconds) {
                        try {
                            video.currentTime = Math.max(0, video.currentTime + seconds);
                            setStatus('跳轉到 ' + Math.floor(video.currentTime) + 's');
                        } catch (e) {
                            setStatus('跳轉失敗');
                        }
                    }

                    function setSpeed(rate) {
                        try {
                            video.playbackRate = rate;
                            setStatus('速度 ' + rate + 'x');
                        } catch (e) {
                            setStatus('速度設定失敗');
                        }
                    }

                    playBtn = document.createElement('button');
                    playBtn.textContent = '播放';
                    playBtn.style.cssText = [
                        'flex:1 1 22%',
                        'background:#D85A87',
                        'color:#FFF5F8',
                        'border:1px solid #F48FB1',
                        'border-radius:12px',
                        'padding:8px 4px',
                        'font-size:13px',
                        'font-weight:700'
                    ].join(';');
                    playBtn.onclick = function(e) {
                        e.preventDefault();
                        e.stopPropagation();
                        if (video.paused) {
                            var p = video.play();
                            if (p && p.catch) p.catch(function(err){ setStatus('播放失敗：' + (err && err.message ? err.message : 'unknown')); });
                        } else {
                            video.pause();
                        }
                        updatePlayButton();
                    };
                    controls.appendChild(playBtn);

                    addControl('⟲ ' + shortSeekSeconds + 's', function(){ seekBy(-shortSeekSeconds); });
                    addControl(shortSeekSeconds + 's ⟳', function(){ seekBy(shortSeekSeconds); });
                    addControl('⟲ ' + longSeekSeconds + 's', function(){ seekBy(-longSeekSeconds); });
                    addControl(longSeekSeconds + 's ⟳', function(){ seekBy(longSeekSeconds); });

                    var speedSelect = document.createElement('select');
                    speedSelect.style.cssText = [
                        'flex:1 1 46%',
                        'background:#251C23',
                        'color:#FFF5F8',
                        'border:1px solid #5A4052',
                        'border-radius:12px',
                        'padding:8px 4px',
                        'font-size:13px'
                    ].join(';');
                    speedOptions.forEach(function(rate) {
                        var option = document.createElement('option');
                        option.value = String(rate);
                        option.textContent = rate + 'x';
                        if (rate === 1) option.selected = true;
                        speedSelect.appendChild(option);
                    });
                    speedSelect.onchange = function(e) {
                        e.preventDefault();
                        e.stopPropagation();
                        setSpeed(parseFloat(speedSelect.value));
                    };
                    controls.appendChild(speedSelect);

                    var progress = document.createElement('input');
                    progress.type = 'range';
                    progress.min = '0';
                    progress.max = '1000';
                    progress.value = '0';
                    progress.style.cssText = 'flex:1 1 100%;accent-color:#E8709B;';
                    progress.oninput = function() {
                        if (video.duration && isFinite(video.duration)) {
                            video.currentTime = video.duration * (parseInt(progress.value, 10) / 1000);
                        }
                    };
                    controls.appendChild(progress);

                    var expanded = false;
                    expand.onclick = function(e) {
                        e.preventDefault();
                        e.stopPropagation();
                        expanded = !expanded;
                        if (expanded) {
                            panel.style.bottom = '0';
                            panel.style.height = '100vh';
                            panel.style.overflow = 'auto';
                            video.style.maxHeight = '72vh';
                            expand.textContent = '縮小';
                        } else {
                            panel.style.bottom = '';
                            panel.style.height = '';
                            panel.style.overflow = '';
                            video.style.maxHeight = '58vh';
                            expand.textContent = '大視窗';
                        }
                    };

                    if (!reusePageVideo) panel.appendChild(controls);
                    document.body.appendChild(panel);
                    var hiddenPageSiblings = [];
                    if (reusePageVideo) {
                        try {
                            var bodyChildren = document.body.children;
                            for (var ci = 0; ci < bodyChildren.length; ci++) {
                                var child = bodyChildren[ci];
                                if (child === panel || !child.style) continue;
                                hiddenPageSiblings.push({
                                    el: child,
                                    prevDisplay: child.style.getPropertyValue('display'),
                                    prevPriority: child.style.getPropertyPriority('display')
                                });
                                child.style.setProperty('display', 'none', 'important');
                            }
                        } catch (e) {}
                    }
                    if (reusePageVideo && window.Android && Android.setStripchatPlayerOverlayVisible) {
                        Android.setStripchatPlayerOverlayVisible(true);
                    }
                    // 繞過 Chromium WebView 預設 AAudio POWER_SAVING (Deep Buffer) 音訊時鐘在
                    // 直播 1~2 分鐘後發生 overrun 導致畫面掉到 5 FPS 的問題：
                    // 改由 interactive AudioContext 驅動音訊輸出，維持 30 FPS 並保留完整聲音。
                    if (reusePageVideo) {
                        try {
                            var AudioCtx = window.AudioContext || window.webkitAudioContext;
                            if (AudioCtx) {
                                if (!video.__javAudioCtx) {
                                    var ac = new AudioCtx({ latencyHint: 'interactive' });
                                    var src = ac.createMediaElementSource(video);
                                    src.connect(ac.destination);
                                    video.__javAudioCtx = ac;
                                    var resumeAc = function() {
                                        try {
                                            if (video.__javAudioCtx && video.__javAudioCtx.state === 'suspended') {
                                                video.__javAudioCtx.resume();
                                            }
                                        } catch (e) {}
                                    };
                                    video.addEventListener('play', resumeAc);
                                    video.addEventListener('playing', resumeAc);
                                    document.addEventListener('visibilitychange', function() {
                                        if (!document.hidden) resumeAc();
                                    });
                                }
                                if (video.__javAudioCtx.state === 'suspended') {
                                    video.__javAudioCtx.resume();
                                }
                            }
                        } catch (e) {}
                    }

                    function setStatus(text) {
                        status.textContent = '內建播放器：' + text;
                    }

                    try {
                        video.addEventListener('loadstart', function(){ setStatus('開始載入'); });
                        video.addEventListener('loadedmetadata', function(){ setStatus('已載入 metadata'); });
                        video.addEventListener('canplay', function(){ setStatus('可播放'); });
                        video.addEventListener('playing', function(){ setStatus('播放中'); updatePlayButton(); });
                        video.addEventListener('pause', updatePlayButton);
                        video.addEventListener('timeupdate', function() {
                            if (video.duration && isFinite(video.duration)) {
                                progress.value = String(Math.floor((video.currentTime / video.duration) * 1000));
                            }
                        });
                        video.addEventListener('waiting', function(){ setStatus('緩衝中'); });
                        video.addEventListener('error', function(){
                            var err = video.error;
                            var code = err ? err.code : 'unknown';
                            setStatus('載入失敗 code=' + code);
                        });
                        if (!reusePageVideo) {
                            video.src = targetUrl;
                            video.load();
                        } else {
                            setStatus('使用 Stripchat 官方串流');
                        }

                        var p = video.play();
                        if (p && p.catch) {
                            p.catch(function(e) {
                                setStatus('等待手動播放：' + (e && e.message ? e.message : 'play rejected'));
                            });
                        }
                        if (reusePageVideo && panel.requestFullscreen) {
                            var fullscreenPromise = panel.requestFullscreen();
                            if (fullscreenPromise && fullscreenPromise.catch) fullscreenPromise.catch(function(){});
                        }
                        return 'overlay-injected:' + targetUrl;
                    } catch (e) {
                        return 'inject-error:' + e.message;
                    }
                })();
                """.trimIndent()
            ) { result ->
                android.util.Log.d("InternalPlayback", "result=$result url=${webView.url}")
                val overlayResult = runCatching { org.json.JSONTokener(result).nextValue() as? String }.getOrNull().orEmpty()
                if (overlayResult != "overlay-ready" && !overlayResult.startsWith("overlay-injected:")) {
                    val detail = if (overlayResult == "stripchat-video-not-ready") {
                        LanguageManager.text(this, "找不到可播放的直播畫面，請先啟動網頁影片", "No live player found; start the webpage video first")
                    } else LanguageManager.text(this, "無法準備播放介面，請重新開啟影片", "Unable to prepare the player; reopen the video")
                    android.util.Log.w("STRIPCHAT_RECORD_ERROR", "stage=overlay result=" +
                        overlayResult.replace(Regex("https?://[^\\s\"<>]+"), "[URL]").take(200))
                    Toast.makeText(this, detail, Toast.LENGTH_LONG).show()
                    if (reusePageVideo && stripchatWatchSessionActive) {
                        stripchatWatchSessionStarting = false
                        stripchatWatchStartRequestedAt = 0L
                        notifyStripchatWatchState()
                        scheduleStripchatRecordingStatusCheck(StripchatBroadcastPolicy.API_POLL_RETRY_MS)
                    }
                    return@evaluateJavascript
                }
                if (reusePageVideo && stripchatWatchSessionActive &&
                    !stripchatStreamRecordingStore.isActive()
                ) {
                    webView.postDelayed({
                        if (!stripchatWatchSessionActive || stripchatStreamRecordingStore.isActive()) {
                            return@postDelayed
                        }
                        webView.evaluateJavascript(
                            """
                            (function() {
                                try {
                                    if (window.__javStartStripchatDirectRecording) {
                                        return !!window.__javStartStripchatDirectRecording();
                                    }
                                } catch (e) {}
                                return false;
                            })();
                            """.trimIndent(),
                        ) { started ->
                            if (!started.equals("true", ignoreCase = true)) {
                                stripchatWatchSessionStarting = false
                                stripchatWatchStartRequestedAt = 0L
                                notifyStripchatWatchState()
                                scheduleStripchatRecordingStatusCheck(StripchatBroadcastPolicy.API_POLL_RETRY_MS)
                            }
                        }
                    }, 1_200L)
                }
            }
        }
    }

    private fun setStripchatPlayerChromeHidden(hidden: Boolean) {
        if (hidden) {
            val pageUrl = webView.url ?: currentPageUrl
            if (!pageUrl.contains("stripchat.com", ignoreCase = true)) return
        }

        isStripchatOverlayActive = hidden
        findViewById<View>(R.id.nav_container).visibility = if (hidden) View.GONE else View.VISIBLE
        btnSettings.visibility = if (hidden) View.GONE else View.VISIBLE
        btnPlay.visibility = if (!hidden && currentVideoUrl != null) View.VISIBLE else View.GONE
        updateCrossSiteSearchButtonVisibility()
        findViewById<View>(R.id.tv_footer_github).visibility = if (hidden) View.GONE else View.VISIBLE
        if (hidden) progressBar.visibility = View.GONE

        window.decorView.systemUiVisibility = if (hidden) {
            android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        } else {
            android.view.View.SYSTEM_UI_FLAG_VISIBLE
        }

        val params = webView.layoutParams
        if (params is android.view.ViewGroup.MarginLayoutParams) {
            params.topMargin = if (hidden) {
                0
            } else {
                (60 * resources.displayMetrics.density).toInt()
            }
            webView.layoutParams = params
        }
    }

    private fun showPlayButtonIfAllowed() {
        btnPlay.visibility = if (
            isStripchatOverlayActive || isOnJavDbVideoPage || isOnJavTrailersVideoPage
        ) View.GONE else View.VISIBLE
    }

    private fun toggleStripchatRecordingFromPlayer() {
        if (StripchatRecordingService.isRecording) {
            startService(
                Intent(this, StripchatRecordingService::class.java)
                    .setAction(StripchatRecordingService.ACTION_STOP)
            )
            return
        }
        val pageUrl = webView.url ?: currentPageUrl
        if (!pageUrl.contains("stripchat.com", ignoreCase = true)) {
            Toast.makeText(this, "直播錄製僅支援 Stripchat 播放介面", Toast.LENGTH_SHORT).show()
            return
        }

        if (privacySettings.isScreenSecure) {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            screenSecureClearedForRecording = true
        }
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as
            android.media.projection.MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CODE_STRIPCHAT_RECORDING)
    }

    private fun requestStripchatPrivacyMode() {
        val isRecording = stripchatStreamRecordingStore.isActive() ||
            StripchatRecordingService.isRecording
        if (!isRecording && !stripchatWatchSessionActive) {
            Toast.makeText(this, "請先開始 Stripchat 監錄", Toast.LENGTH_SHORT).show()
            return
        }
        if (stripchatPrivacyDialog?.isShowing == true) return
        val pin = privacySettings.pinCode.orEmpty()
        if (!pin.matches(Regex("\\d{4}"))) {
            showSetStripchatPrivacyPinDialog()
            return
        }
        showStripchatPrivacyShield()
    }

    private fun showSetStripchatPrivacyPinDialog() {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(android.text.InputFilter.LengthFilter(4))
            hint = "4 位數字"
            setPadding(48, 20, 48, 20)
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("設定錄影隱私 PIN")
            .setMessage("設定四位數字。之後觸碰黑色隱私畫面時，必須輸入此 PIN 才能繼續操作。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("儲存並啟用", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pin = input.text?.toString().orEmpty()
                if (!pin.matches(Regex("\\d{4}"))) {
                    input.error = "請輸入四位數字"
                    return@setOnClickListener
                }
                privacySettings.pinCode = pin
                dialog.dismiss()
                showStripchatPrivacyShield()
            }
        }
        dialog.show()
    }

    private fun showStripchatPrivacyShield() {
        if (isFinishing || isDestroyed || stripchatPrivacyDialog?.isShowing == true) return
        val dialog = android.app.Dialog(this, android.R.style.Theme_Material_NoActionBar_Fullscreen)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)

        val root = android.widget.FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            isClickable = true
            isFocusable = true
        }
        val pinPanel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            visibility = View.GONE
            setPadding(28, 24, 28, 24)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#251C23"))
                cornerRadius = 24f * resources.displayMetrics.density
                setStroke(
                    (1f * resources.displayMetrics.density).toInt().coerceAtLeast(1),
                    android.graphics.Color.parseColor("#5A4052")
                )
            }
        }
        val title = android.widget.TextView(this).apply {
            text = "輸入四位 PIN 解鎖"
            textSize = 16f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(android.graphics.Color.parseColor("#FFF5F8"))
            gravity = android.view.Gravity.CENTER
            setPadding(12, 6, 12, 14)
        }
        val pinDisplay = android.widget.TextView(this).apply {
            text = "○ ○ ○ ○"
            textSize = 25f
            setTextColor(android.graphics.Color.parseColor("#F48FB1"))
            gravity = android.view.Gravity.CENTER
            setPadding(12, 4, 12, 16)
        }
        val pinGrid = android.widget.GridLayout(this).apply {
            columnCount = 3
            rowCount = 4
            alignmentMode = android.widget.GridLayout.ALIGN_BOUNDS
        }
        val enteredPin = StringBuilder()

        fun updatePinDisplay(error: Boolean = false) {
            pinDisplay.text = (0 until 4).joinToString(" ") { index ->
                if (index < enteredPin.length) "●" else "○"
            }
            pinDisplay.setTextColor(
                android.graphics.Color.parseColor(if (error) "#E05A6D" else "#F48FB1")
            )
        }

        fun unlockIfValid() {
            if (enteredPin.length != 4) return
            if (privacySettings.validatePin(enteredPin.toString())) {
                dismissStripchatPrivacyShield()
            } else {
                updatePinDisplay(error = true)
                enteredPin.clear()
                stripchatPrivacyHandler.postDelayed({ updatePinDisplay() }, 650L)
            }
        }

        fun numberButton(
            label: String,
            textColorHex: String = "#FFF5F8",
            textSizeSp: Float = 20f,
            action: () -> Unit,
        ): android.widget.Button =
            android.widget.Button(this).apply {
                text = label
                textSize = textSizeSp
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(android.graphics.Color.parseColor(textColorHex))
                isAllCaps = false
                minWidth = 0
                minHeight = 0
                backgroundTintList = null
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor("#332631"))
                    cornerRadius = 28f * resources.displayMetrics.density
                    setStroke(
                        (1f * resources.displayMetrics.density).toInt().coerceAtLeast(1),
                        android.graphics.Color.parseColor("#5A4052")
                    )
                }
                layoutParams = android.widget.GridLayout.LayoutParams().apply {
                    width = (72f * resources.displayMetrics.density).toInt()
                    height = (56f * resources.displayMetrics.density).toInt()
                    setMargins(5, 5, 5, 5)
                }
                setOnClickListener {
                    scheduleStripchatPinPadHide(pinPanel, dialog)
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
            hideStripchatPinPad(pinPanel, dialog)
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
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.CENTER,
            ),
        )
        root.setOnClickListener {
            if (pinPanel.visibility != View.VISIBLE) {
                pinPanel.visibility = View.VISIBLE
                setStripchatPrivacyBrightness(dialog, 0.18f)
                scheduleStripchatPinPadHide(pinPanel, dialog)
            }
        }
        pinPanel.setOnClickListener { scheduleStripchatPinPadHide(pinPanel, dialog) }

        dialog.setContentView(root)
        dialog.window?.let { privacyWindow ->
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(privacyWindow, false)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                privacyWindow.attributes = privacyWindow.attributes.apply {
                    layoutInDisplayCutoutMode =
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
        dialog.setOnDismissListener {
            stripchatPrivacyHidePinRunnable?.let(stripchatPrivacyHandler::removeCallbacks)
            stripchatPrivacyHidePinRunnable = null
            if (!stripchatWatchSessionActive) {
                stopService(Intent(this, StripchatPrivacyKeepAliveService::class.java))
            }
            stripchatPrivacyDialog = null
        }
        dialog.show()
        dialog.window?.apply {
            setLayout(
                android.view.WindowManager.LayoutParams.MATCH_PARENT,
                android.view.WindowManager.LayoutParams.MATCH_PARENT,
            )
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK))
            addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(this, false)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                attributes = attributes.apply {
                    layoutInDisplayCutoutMode =
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            androidx.core.view.WindowInsetsControllerCompat(this, decorView).apply {
                systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            }
            decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
        setStripchatPrivacyBrightness(dialog, 0.01f)
        stripchatPrivacyDialog = dialog
        androidx.core.content.ContextCompat.startForegroundService(
            this,
            Intent(this, StripchatPrivacyKeepAliveService::class.java)
                .setAction(StripchatPrivacyKeepAliveService.ACTION_START),
        )
    }

    private fun scheduleStripchatPinPadHide(
        pinPanel: View,
        dialog: android.app.Dialog,
    ) {
        stripchatPrivacyHidePinRunnable?.let(stripchatPrivacyHandler::removeCallbacks)
        stripchatPrivacyHidePinRunnable = Runnable {
            hideStripchatPinPad(pinPanel, dialog)
        }.also { stripchatPrivacyHandler.postDelayed(it, 12_000L) }
    }

    private fun hideStripchatPinPad(pinPanel: View, dialog: android.app.Dialog) {
        pinPanel.visibility = View.GONE
        setStripchatPrivacyBrightness(dialog, 0.01f)
    }

    private fun setStripchatPrivacyBrightness(dialog: android.app.Dialog, brightness: Float) {
        dialog.window?.let { privacyWindow ->
            val attributes = privacyWindow.attributes
            attributes.screenBrightness = brightness.coerceIn(0.01f, 1f)
            privacyWindow.attributes = attributes
        }
    }

    private fun dismissStripchatPrivacyShield() {
        stripchatPrivacyDialog?.takeIf { it.isShowing }?.dismiss()
    }

    private fun restoreSecureWindowAfterRecording() {
        if (screenSecureClearedForRecording && privacySettings.isScreenSecure) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
        screenSecureClearedForRecording = false
    }

    private fun startStripchatRecordingStatusMonitor(
        sourceUrl: String,
        initialDelayOverrideMs: Long? = null,
    ) {
        stripchatWatchLiveState = null
        stripchatWatchStatusChecked = false
        stripchatCurrentViewerCount = null
        stripchatStopTracker.reset()
        stripchatRecordingStatusUrl = sourceUrl
        stripchatRecordingModelId = 0L
        stripchatRecordingStatusCheckInFlight.set(false)
        stripchatRecordingStatusGeneration.incrementAndGet()
        val delayMs = initialDelayOverrideMs ?: if (stripchatWatchSessionActive && !stripchatWatchSessionRecording) {
            0L
        } else {
            StripchatBroadcastPolicy.API_POLL_RECORDING_MS
        }
        scheduleStripchatRecordingStatusCheck(delayMs)
    }

    private fun stopStripchatRecordingStatusMonitor() {
        stripchatWatchLiveState = null
        stripchatWatchStatusChecked = false
        stripchatCurrentViewerCount = null
        stripchatStopTracker.reset()
        stripchatRecordingStatusGeneration.incrementAndGet()
        stripchatRecordingStatusRunnable?.let(stripchatRecordingStatusHandler::removeCallbacks)
        stripchatRecordingStatusRunnable = null
        stripchatRecordingStatusUrl = ""
        stripchatRecordingModelId = 0L
        stripchatRecordingStatusCheckInFlight.set(false)
    }

    private fun scheduleStripchatRecordingStatusCheck(delayMs: Long) {
        if (!stripchatStreamRecordingStore.isActive() &&
            !StripchatRecordingService.isRecording &&
            stripchatRecordingStatusUrl.isBlank()
        ) return
        if (stripchatRecordingStatusUrl.isBlank()) {
            stripchatRecordingStatusUrl = webView.url ?: currentPageUrl
        }
        val generation = stripchatRecordingStatusGeneration.get()
        stripchatRecordingStatusRunnable?.let(stripchatRecordingStatusHandler::removeCallbacks)
        stripchatRecordingStatusRunnable = Runnable {
            performStripchatRecordingStatusCheck(generation)
        }.also { stripchatRecordingStatusHandler.postDelayed(it, delayMs) }
    }

    private fun performStripchatRecordingStatusCheck(generation: Int) {
        if (generation != stripchatRecordingStatusGeneration.get()) return
        if (!stripchatRecordingStatusCheckInFlight.compareAndSet(false, true)) return
        val sourceUrl = stripchatRecordingStatusUrl
        val username = runCatching {
            Uri.parse(sourceUrl).path.orEmpty().trim('/').substringBefore('/')
        }.getOrDefault("")
        if (username.isBlank()) {
            stripchatRecordingStatusCheckInFlight.set(false)
            scheduleStripchatRecordingStatusCheck(15_000L)
            return
        }
        val cookie = android.webkit.CookieManager.getInstance()
            .getCookie("https://stripchat.com/").orEmpty()
        stripchatRecordingStatusExecutor.execute {
            val evaluation = fetchStripchatRecordingLiveState(username, sourceUrl, cookie)
            val isLive = evaluation.isPublicLive
            runOnUiThread {
                if (generation != stripchatRecordingStatusGeneration.get()) return@runOnUiThread
                fun applyState(isLive: Boolean?, pageLive: Boolean = false) {
                if (generation != stripchatRecordingStatusGeneration.get() || isDestroyed) return
                stripchatRecordingStatusCheckInFlight.set(false)
                stripchatWatchLiveState = isLive
                stripchatWatchStatusChecked = true
                val now = System.currentTimeMillis()
                if (stripchatWatchSessionStarting &&
                    now - stripchatWatchStartRequestedAt >= 20_000L) {
                    stripchatWatchSessionStarting = false
                    stripchatWatchStartRequestedAt = 0L
                }
                val recordingActive = stripchatStreamRecordingStore.isActive() ||
                    StripchatRecordingService.isRecording
                var shouldStopNow = false
                var resumeCooldownRemainingMs: Long? = null
                when (isLive) {
                    true -> {
                        stripchatStopTracker.reset()
                        if (stripchatWatchSessionActive && !recordingActive) {
                            if (StripchatBroadcastPolicy.canResumeAfterAutoStop(stripchatLastAutoStopAtMs, now)) {
                                startStripchatWatchRecordingIfReady(pageLive)
                            } else {
                                resumeCooldownRemainingMs =
                                    (StripchatBroadcastPolicy.POST_STOP_RESUME_COOLDOWN_MS - (now - stripchatLastAutoStopAtMs))
                                        .coerceAtLeast(500L)
                            }
                        }
                    }
                    false -> {
                        if (recordingActive) {
                            shouldStopNow = stripchatStopTracker.recordNonPublic(
                                source = "native-api",
                                reason = evaluation.stopReason,
                                shortLabel = evaluation.shortLabel,
                                nowMs = now,
                            )
                            android.util.Log.i(
                                "STRIPCHAT_RECORD_STATUS",
                                "$username unavailable confirmation ${stripchatStopTracker.count}/2 reason=${stripchatStopTracker.lastReason}",
                            )
                        } else {
                            stripchatStopTracker.reset()
                            stripchatWatchSessionStarting = false
                            stripchatWatchStartRequestedAt = 0L
                            notifyStripchatWatchState()
                        }
                    }
                    null -> {
                        android.util.Log.w("STRIPCHAT_RECORD_STATUS", "$username status unknown; keeping recording")
                    }
                }
                notifyStripchatWatchState()
                if (recordingActive && shouldStopNow) {
                    val stopReason = stripchatStopTracker.lastReason.ifBlank {
                        "公開直播已結束（下播或私密／付費秀），自動停止錄製"
                    }
                    autoStopStripchatRecording(stopReason)
                } else {
                    val baseDelay = when {
                        recordingActive && stripchatStopTracker.count > 0 -> StripchatBroadcastPolicy.API_POLL_CONFIRMING_MS
                        recordingActive -> StripchatBroadcastPolicy.API_POLL_RECORDING_MS
                        stripchatWatchSessionActive && stripchatWatchSessionStarting -> 10_000L
                        isLive == null -> StripchatBroadcastPolicy.API_POLL_RETRY_MS
                        stripchatWatchSessionActive -> StripchatBroadcastPolicy.API_POLL_WAITING_MS
                        else -> StripchatBroadcastPolicy.API_POLL_WAITING_MS
                    }
                    val nextDelay = resumeCooldownRemainingMs?.let { minOf(it, baseDelay) } ?: baseDelay
                    scheduleStripchatRecordingStatusCheck(nextDelay)
                }
                }
                if (isLive == false) applyState(false)
                else probeStripchatPagePlayback(sourceUrl) { pageLive ->
                    applyState(isLive ?: true.takeIf { pageLive }, pageLive)
                }
            }
        }
    }

    private fun handleStripchatPageStatusEvaluation(
        sourceLabel: String,
        evaluation: StripchatRoomBroadcastEvaluator.Evaluation,
    ) {
        val recordingActive = stripchatStreamRecordingStore.isActive() ||
            StripchatRecordingService.isRecording
        if (!recordingActive) {
            if (evaluation.isPublicLive != null) {
                stripchatWatchLiveState = evaluation.isPublicLive
                stripchatWatchStatusChecked = true
                notifyStripchatWatchState()
                val now = System.currentTimeMillis()
                if (stripchatWatchSessionActive &&
                    !stripchatWatchSessionStarting &&
                    evaluation.isPublicLive == true &&
                    StripchatBroadcastPolicy.canResumeAfterAutoStop(stripchatLastAutoStopAtMs, now)
                ) {
                    probeStripchatPagePlayback(stripchatWatchSessionUrl) { pageLive ->
                        if (stripchatWatchSessionActive && !stripchatWatchSessionStarting &&
                            !stripchatStreamRecordingStore.isActive() && !StripchatRecordingService.isRecording
                        ) {
                            startStripchatWatchRecordingIfReady(pageLive)
                        }
                    }
                }
            }
            return
        }
        val now = System.currentTimeMillis()
        when (evaluation.isPublicLive) {
            true -> {
                stripchatWatchLiveState = true
                stripchatWatchStatusChecked = true
                if (sourceLabel == "webview-api") {
                    stripchatStopTracker.reset()
                }
            }
            false -> {
                stripchatWatchLiveState = false
                stripchatWatchStatusChecked = true
                val shouldStopNow = stripchatStopTracker.recordNonPublic(
                    source = sourceLabel,
                    reason = evaluation.stopReason,
                    shortLabel = evaluation.shortLabel,
                    nowMs = now,
                )
                android.util.Log.i(
                    "STRIPCHAT_RECORD_STATUS",
                    "[$sourceLabel] unavailable confirmation ${stripchatStopTracker.count}/2 reason=${stripchatStopTracker.lastReason}",
                )
                if (shouldStopNow) {
                    val stopReason = stripchatStopTracker.lastReason.ifBlank {
                        "公開直播已結束（下播或私密／付費秀），自動停止錄製"
                    }
                    autoStopStripchatRecording(stopReason)
                } else {
                    // 頁內或低解析度剛抓到第 1 次非公開訊號時，立刻排程原生 API 1.5s 後複驗
                    scheduleStripchatRecordingStatusCheck(StripchatBroadcastPolicy.API_POLL_CONFIRMING_MS)
                }
            }
            null -> Unit
        }
    }

    private fun updateStripchatHistoryRoom(key: String?) {
        if (stripchatHistoryKey != key) {
            stripchatHistoryKey = key
            stripchatHistoryRecorded = false
        }
    }

    private val stripchatHistoryPoll = object : Runnable {
        override fun run() {
            if (!stripchatHistoryActive || isFinishing || isDestroyed) return
            val page = webView.url.orEmpty()
            val key = stripchatModelKey(page)
            updateStripchatHistoryRoom(key)
            if (key != null && !stripchatHistoryRecorded && (!privacySettings.isLockEnabled || isUnlocked)) {
                val sample = "window.__javStripchatPlaybackProbe.sample(${org.json.JSONObject.quote(page)}, 'history')"
                webView.evaluateJavascript(stripchatPlaybackProbeJs + "\n" + sample) { value ->
                    if (value == "true" && stripchatHistoryActive && !isDestroyed && !isFinishing &&
                        !stripchatHistoryRecorded && stripchatHistoryKey == key &&
                        stripchatModelKey(webView.url.orEmpty()) == key) {
                        stripchatHistoryRecorded = true
                        recordPlaybackPage(page.substringBefore('?').substringBefore('#'), webView.title.orEmpty())
                    }
                }
            }
            stripchatHistoryHandler.postDelayed(this, 1700L)
        }
    }

    private fun probeStripchatPagePlayback(sourceUrl: String, callback: (Boolean) -> Unit) {
        val expectedKey = stripchatModelKey(sourceUrl)
        fun samePage() = expectedKey != null && !isDestroyed &&
            stripchatModelKey(webView.url.orEmpty()) == expectedKey
        if (!samePage()) { callback(false); return }
        val sample = "window.__javStripchatPlaybackProbe.sample(${org.json.JSONObject.quote(sourceUrl)})"
        webView.evaluateJavascript(stripchatPlaybackProbeJs + "\n" + sample) {
            webView.postDelayed({
                if (!samePage()) { callback(false); return@postDelayed }
                webView.evaluateJavascript(sample) { value -> callback(samePage() && value == "true") }
            }, 1_250L)
        }
    }

    private fun fetchStripchatRecordingLiveState(
        username: String,
        sourceUrl: String,
        cookie: String,
    ): StripchatRoomBroadcastEvaluator.Evaluation {
        return try {
            val snapshot = StripchatStatusApi.fetchSnapshot(
                client = stripchatRecordingStatusClient,
                username = username,
                referer = sourceUrl,
                cookie = cookie,
                knownModelId = stripchatRecordingModelId,
            ) ?: return StripchatRoomBroadcastEvaluator.Evaluation(null)
            stripchatRecordingModelId = snapshot.modelId
            val root = snapshot.root
            val viewersCount = extractStripchatViewerCount(root)
            if (viewersCount != null) {
                stripchatCurrentViewerCount = viewersCount
                runOnUiThread { notifyStripchatViewerCount(viewersCount) }
            }
            val user = root.optJSONObject("user")?.optJSONObject("user")
            val cam = root.optJSONObject("cam")
            val evaluation = StripchatRoomBroadcastEvaluator.evaluateJson(root, viewersCount)
            android.util.Log.d(
                "STRIPCHAT_RECORD_STATUS",
                "$username isPublicLive=${evaluation.isPublicLive} " +
                    "isLive=${user?.optBoolean("isLive", false)} " +
                    "isOnline=${user?.optBoolean("isOnline", false)} " +
                    "status=${user?.optString("status")} " +
                    "showMode=${cam?.optJSONObject("show")?.optString("mode")} " +
                    "camAvail=${cam?.optBoolean("isCamAvailable", true)} " +
                    "viewers=$viewersCount",
            )
            evaluation
        } catch (e: Exception) {
            android.util.Log.w("STRIPCHAT_RECORD_STATUS", "$username lookup failed", e)
            StripchatRoomBroadcastEvaluator.Evaluation(null)
        }
    }

    private fun extractStripchatViewerCount(root: org.json.JSONObject): Int? =
        StripchatRoomBroadcastEvaluator.extractViewerCount(root)

    private fun notifyStripchatViewerCount(count: Int) {
        if (!::webView.isInitialized || isDestroyed) return
        webView.evaluateJavascript(
            "try{if(window.__javUpdateStripchatViewerCount)window.__javUpdateStripchatViewerCount($count);}catch(e){}",
            null,
        )
    }

    private fun autoStopStripchatRecording(reason: String) {
        stripchatLastAutoStopAtMs = System.currentTimeMillis()
        stopStripchatRecordingStatusMonitor()
        if (stripchatStreamRecordingStore.isActive()) {
            val quotedReason = org.json.JSONObject.quote(reason)
            webView.evaluateJavascript(
                "if(window.__javAutoStopStripchatRecording) window.__javAutoStopStripchatRecording($quotedReason);",
                null,
            )
        }
        if (StripchatRecordingService.isRecording) {
            startService(
                Intent(this, StripchatRecordingService::class.java)
                    .setAction(StripchatRecordingService.ACTION_STOP)
                    .putExtra(StripchatRecordingService.EXTRA_STOP_REASON, reason),
            )
        }
    }

    private fun normalizeStripchatModelUrl(sourceUrl: String): String {
        val parsed = runCatching { Uri.parse(sourceUrl) }.getOrNull() ?: return sourceUrl
        return parsed.buildUpon().clearQuery().fragment(null).build().toString().trimEnd('/')
    }

    private fun startStripchatWatchRecordingIfReady(reusePlayingPage: Boolean = false) {
        if (!stripchatWatchSessionActive || stripchatWatchSessionRecording) return
        if (stripchatStreamRecordingStore.isActive() || StripchatRecordingService.isRecording) return
        if (stripchatWatchSessionStarting) return
        stripchatWatchSessionStarting = true
        stripchatWatchStartRequestedAt = System.currentTimeMillis()
        notifyStripchatWatchState()

        val currentUrl = webView.url ?: currentPageUrl
        val currentKey = stripchatModelKey(currentUrl)
        if (reusePlayingPage && currentKey == stripchatWatchSessionModelKey) {
            playInsideCurrentWebView(currentVideoUrl.orEmpty(), reusePageVideo = true)
            return
        }
        currentVideoUrl = null
        currentVideoReferer = originForUrl(stripchatWatchSessionUrl)
        if (currentKey == stripchatWatchSessionModelKey) {
            webView.reload()
        } else {
            webView.loadUrl(stripchatWatchSessionUrl)
        }
    }

    private fun maybeStartStripchatWatchRecording(videoUrl: String) {
        if (!stripchatWatchSessionActive || !stripchatWatchSessionStarting) return
        if (stripchatStreamRecordingStore.isActive() || StripchatRecordingService.isRecording) return
        val currentUrl = webView.url ?: currentPageUrl
        if (stripchatModelKey(currentUrl) != stripchatWatchSessionModelKey) return
        currentVideoReferer = originForUrl(stripchatWatchSessionUrl)
        playInsideCurrentWebView(videoUrl, reusePageVideo = true)
    }

    private fun stopStripchatWatchSession(manual: Boolean) {
        val wasActive = stripchatWatchSessionActive
        stripchatWatchSessionActive = false
        stripchatWatchSessionRecording = false
        stripchatWatchSessionStarting = false
        stripchatWatchStartRequestedAt = 0L
        stripchatWatchSessionUrl = ""
        stripchatWatchSessionModelKey = ""
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        stopStripchatRecordingStatusMonitor()
        if (stripchatStreamRecordingStore.isActive()) {
            val reason = org.json.JSONObject.quote("已手動停止監錄")
            webView.evaluateJavascript(
                "if(window.__javStopStripchatDirectRecording) window.__javStopStripchatDirectRecording($reason);",
                null,
            )
        }
        if (StripchatRecordingService.isRecording) {
            startService(
                Intent(this, StripchatRecordingService::class.java)
                    .setAction(StripchatRecordingService.ACTION_STOP)
                    .putExtra(StripchatRecordingService.EXTRA_STOP_REASON, "已手動停止監錄"),
            )
        }
        notifyStripchatWatchState()
        if (stripchatPrivacyDialog?.isShowing != true) {
            stopService(Intent(this, StripchatPrivacyKeepAliveService::class.java))
        }
        if (manual && wasActive) {
            Toast.makeText(this, "已停止目前主播的持續監錄", Toast.LENGTH_SHORT).show()
        }
    }

    private fun notifyStripchatWatchState() {
        if (!::webView.isInitialized) return
        val recording = stripchatWatchSessionRecording ||
            stripchatStreamRecordingStore.isActive() ||
            StripchatRecordingService.isRecording
        webView.evaluateJavascript(
            """
            (function() {
                try {
                    if (window.__javSetStripchatRecordingState) {
                        window.__javSetStripchatRecordingState(${if (recording) "true" else "false"});
                    }
                    if (window.__javRefreshStripchatWatchUi) window.__javRefreshStripchatWatchUi();
                } catch (e) {}
            })();
            """.trimIndent(),
            null,
        )
    }

    private fun handleStripchatAutoStopPrivacyState() {
        if (stripchatWatchSessionActive) return
        stripchatPrivacyDialog?.window?.clearFlags(
            android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
        )
        stopService(Intent(this, StripchatPrivacyKeepAliveService::class.java))
    }

    private fun runPlaybackPreflight(
        realUrl: String,
        referer: String,
        cookies: String,
        proxyMasterUrl: String,
        callback: (Boolean, String) -> Unit
    ) {
        kotlin.concurrent.thread {
            val report = StringBuilder()
            var ok = true

            fun appendStep(name: String, passed: Boolean, detail: String, blocking: Boolean = true) {
                if (!passed && blocking) ok = false
                report.append(if (passed) "✓ " else if (blocking) "✗ " else "！ ")
                    .append(name)
                    .append(": ")
                    .append(detail)
                    .append('\n')
            }

            val cdn = probeUrl(
                url = realUrl,
                referer = referer,
                cookies = "",
                range = null
            )
            appendStep(
                "CDN m3u8",
                cdn.isM3u8,
                "HTTP ${cdn.responseCode}, type=${cdn.contentType.ifEmpty { "-" }}, bytes=${cdn.snippet.length}",
                blocking = false
            )

            val proxy = probeUrl(
                url = proxyMasterUrl,
                referer = null,
                cookies = "",
                range = null
            )
            appendStep(
                "Proxy m3u8",
                proxy.isM3u8,
                "HTTP ${proxy.responseCode}, type=${proxy.contentType.ifEmpty { "-" }}, bytes=${proxy.snippet.length}"
            )

            val firstChildUrl = firstPlaylistUrl(proxy.snippet)
            if (firstChildUrl != null) {
                val child = probeUrl(
                    url = firstChildUrl,
                    referer = null,
                    cookies = "",
                    range = "bytes=0-1"
                )
                val childOk = child.responseCode == 200 || child.responseCode == 206 || child.isM3u8
                appendStep(
                    "Proxy first segment",
                    childOk,
                    "HTTP ${child.responseCode}, type=${child.contentType.ifEmpty { "-" }}, url=${redactUrlForDebug(firstChildUrl)}"
                )
            } else {
                appendStep("Proxy first segment", false, "playlist 裡找不到可播放子項目")
            }

            report.append('\n')
                .append("realUrl=").append(redactUrlForDebug(realUrl)).append('\n')
                .append("referer=").append(referer).append('\n')
                .append("cookieLen=").append(cookies.length).append('\n')
                .append("proxyUrl=").append(redactUrlForDebug(proxyMasterUrl)).append('\n')

            if (!ok) {
                report.append('\n').append("最後錯誤片段：").append('\n')
                val failedSnippet = listOf(cdn, proxy).firstOrNull { !it.isM3u8 }?.snippet
                if (!failedSnippet.isNullOrBlank()) report.append(failedSnippet.take(800))
            }

            runOnUiThread {
                if (!isFinishing && !isDestroyed) callback(ok, report.toString())
            }
        }
    }

    private data class ProbeResult(
        val responseCode: Int,
        val contentType: String,
        val snippet: String,
        val isM3u8: Boolean
    )

    private fun probeUrl(
        url: String,
        referer: String?,
        cookies: String,
        range: String?
    ): ProbeResult {
        var connection: java.net.HttpURLConnection? = null
        return try {
            connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            connection.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
            )
            if (!referer.isNullOrBlank()) connection.setRequestProperty("Referer", referer)
            if (cookies.isNotBlank()) connection.setRequestProperty("Cookie", cookies)
            if (!range.isNullOrBlank()) connection.setRequestProperty("Range", range)
            val responseCode = connection.responseCode
            val contentType = connection.contentType ?: ""
            val stream = if (responseCode >= 400) connection.errorStream else connection.inputStream
            val snippet = stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                val buffer = CharArray(4096)
                val count = reader.read(buffer)
                if (count > 0) String(buffer, 0, count) else ""
            } ?: ""
            ProbeResult(
                responseCode = responseCode,
                contentType = contentType,
                snippet = snippet,
                isM3u8 = responseCode in 200..299 &&
                    (contentType.lowercase().contains("mpegurl") || snippet.trimStart().startsWith("#EXTM3U"))
            )
        } catch (e: Exception) {
            ProbeResult(-1, "", e.javaClass.simpleName + ": " + (e.message ?: ""), false)
        } finally {
            connection?.disconnect()
        }
    }

    private fun firstPlaylistUrl(playlist: String): String? {
        return playlist.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
    }

    private fun redactUrlForDebug(url: String): String {
        return try {
            val uri = Uri.parse(url)
            val scheme = uri.scheme ?: return url.take(180)
            val host = uri.host ?: return url.take(180)
            val port = if (uri.port != -1) ":${uri.port}" else ""
            val path = uri.path ?: ""
            val queryMarker = if (uri.query != null) "?..." else ""
            "$scheme://$host$port$path$queryMarker"
        } catch (e: Exception) {
            url.take(180)
        }
    }

    private var playbackDebugDialog: androidx.appcompat.app.AlertDialog? = null

    private fun showPlaybackDebugDialog(report: String) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            runOnUiThread { showPlaybackDebugDialog(report) }
            return
        }
        if (!ActivityDialogGuard.canShow(this)) return
        playbackDebugDialog?.dismiss()
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("播放診斷")
            .setMessage(report.take(4000))
            .setPositiveButton("複製") { _, _ ->
                val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Playback Debug", report))
                Toast.makeText(this, "診斷內容已複製", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("關閉", null)
            .create()
        dialog.setOnDismissListener { if (playbackDebugDialog === dialog) playbackDebugDialog = null }
        if (ActivityDialogGuard.tryShow(this, dialog)) playbackDebugDialog = dialog
    }

    private fun startVideoProxyServer(): Boolean {
        return try {
            videoProxyServer?.stop()
            videoProxyServer = VideoProxyServer().also { proxy ->
                proxy.start()
                android.util.Log.d("VideoProxy", "Proxy started: ${proxy.healthUrl()}")
            }
            true
        } catch (e: Exception) {
            videoProxyServer = null
            android.util.Log.e("VideoProxy", "Failed to start proxy: ${e.message}", e)
            false
        }
    }

    private fun checkProxyHealth(proxy: VideoProxyServer): Boolean {
        val healthUrl = proxy.healthUrl()
        return try {
            val connection = java.net.URL(healthUrl).openConnection() as java.net.HttpURLConnection
            connection.connectTimeout = 1500
            connection.readTimeout = 1500
            val responseCode = connection.responseCode
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            connection.disconnect()
            responseCode == 200 && body == "OK"
        } catch (e: Exception) {
            android.util.Log.e("VideoProxy", "Proxy health check failed: $healthUrl", e)
            false
        }
    }

    private fun withHealthyProxy(onHealthy: (VideoProxyServer) -> Unit) {
        kotlin.concurrent.thread {
            var proxy = videoProxyServer
            var ok = proxy != null && checkProxyHealth(proxy)

            if (!ok) {
                android.util.Log.w("VideoProxy", "Proxy unhealthy, restarting before playback")
                startVideoProxyServer()
                proxy = videoProxyServer
                ok = proxy != null && checkProxyHealth(proxy)
            }

            runOnUiThread {
                val healthyProxy = proxy
                if (ok && healthyProxy != null) {
                    android.util.Log.d("VideoProxy", "Proxy health OK: ${healthyProxy.healthUrl()}")
                    onHealthy(healthyProxy)
                } else {
                    btnPlay.isEnabled = true
                    setPlayButtonPlayIcon()
                    Toast.makeText(this, "Proxy 重新啟動失敗，請完全關閉 APP 後再開啟", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun launchExternalPlayer(playUrl: String) {
        try {
            val mimeType = when {
                playUrl.contains(".mp4", ignoreCase = true) -> "video/mp4"
                playUrl.contains(".m3u8", ignoreCase = true) || playUrl.contains(".m3u", ignoreCase = true) -> "application/x-mpegURL"
                else -> "video/*"
            }
            val intent = Intent(Intent.ACTION_VIEW)
            intent.setDataAndType(Uri.parse(playUrl), mimeType)

            // streamhls.click 相容性問題：強制每次彈出選擇器，同時包含媒體播放器和瀏覽器
            val useChooser = playUrl.contains("streamhls.click")

            if (useChooser) {
                // 額外加一個無 MIME type 的 Intent，讓瀏覽器也出現在選擇器裡
                val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(playUrl))
                val chooser = Intent.createChooser(intent, "選擇播放器或瀏覽器")
                chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(browserIntent))
                startActivity(chooser)
            } else if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
            } else {
                intent.setDataAndType(Uri.parse(playUrl), "video/*")
                if (intent.resolveActivity(packageManager) != null) {
                    startActivity(intent)
                } else {
                    Toast.makeText(this, R.string.error_no_player, Toast.LENGTH_LONG).show()
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }
    
    override fun onBackPressed() {
        // 全螢幕模式中，返回鍵先退出全螢幕
        if (customView != null) {
            webView.webChromeClient?.onHideCustomView()
            return
        }
        if (shouldReturnDirectlyToLiveBoard()) {
            returnToStripchatLiveBoard = false
            finish()
            return
        }
        if (webView.canGoBack()) {
            // 返回上一頁前，把當前的 Y 軸位置直接寫進該網頁的 sessionStorage
            webView.evaluateJavascript(
                """
                (function() {
                    var sy = window.scrollY || window.pageYOffset || document.documentElement.scrollTop || 0;
                    var key = 'scrollPos__' + window.location.href;
                    sessionStorage.setItem(key, sy);
                    return sy;
                })();
                """.trimIndent()
            ) { sy ->
                android.util.Log.d("ScrollRestore", "Saved position to session: $sy")
                // 寫完後立刻執行返回
                webView.goBack()
            }
        } else if (intent.getBooleanExtra(BrowserNavigator.EXTRA_RETURN_TO_SEARCH, false) ||
            intent.getBooleanExtra(BrowserNavigator.EXTRA_RETURN_TO_HISTORY, false) ||
            intent.getBooleanExtra(BrowserNavigator.EXTRA_RETURN_TO_JAVDB, false)) {
            // 搜尋結果／播放紀錄／JavDB 榜單開啟的瀏覽頁已沒有上一頁，直接關閉返回原頁。
            finish()
        } else if (returnToSalesRanking) {
            // 排行頁仍在目前 task 下方；沒有網頁上一頁時回到原排行與捲動位置。
            returnToSalesRanking = false
            finish()
        } else if (returnToStripchatLiveBoard) {
            returnToStripchatLiveBoard = false
            finish()
        } else {
            if (backPressedTime + 2000 > System.currentTimeMillis()) {
                showExitConfirmationDialog()
            } else {
                Toast.makeText(this, "再按一次退出", Toast.LENGTH_SHORT).show()
                backPressedTime = System.currentTimeMillis()
            }
        }
    }

    private fun showExitConfirmationDialog() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("退出應用程式")
            .setMessage("確定要退出嗎？")
            .setPositiveButton("是") { _, _ ->
                finish()
            }
            .setNegativeButton("否", null)
            .show()
    }
    
    private fun shouldReturnDirectlyToLiveBoard(): Boolean {
        if (!returnToStripchatLiveBoard) return false
        if (!webView.canGoBack()) return true
        val history = webView.copyBackForwardList()
        val currentIndex = history.currentIndex
        if (currentIndex <= 0) return true
        val prevUrl = history.getItemAtIndex(currentIndex - 1)?.url.orEmpty()
        if (prevUrl.isBlank() ||
            prevUrl == "about:blank" ||
            prevUrl.startsWith("data:") ||
            prevUrl.startsWith("https://javbrowser.app/")
        ) {
            return true
        }
        val curKey = stripchatModelKey(webView.url.orEmpty())
        val prevKey = stripchatModelKey(prevUrl)
        return curKey != null && curKey == prevKey
    }

    private fun setupHomeButton() {
        updateHomeButtonForNavigationContext()
    }

    private fun updateHomeButtonForNavigationContext() {
        if (intent.getBooleanExtra(BrowserNavigator.EXTRA_RETURN_TO_HISTORY, false)) {
            setHomeButtonVisual(true)
            btnHome.contentDescription = LanguageManager.text(this, "關閉並返回播放紀錄", "Close and return to playback history")
            btnHome.setOnClickListener { finish() }
        } else if (intent.getBooleanExtra(BrowserNavigator.EXTRA_RETURN_TO_SEARCH, false)) {
            setHomeButtonVisual(true)
            btnHome.contentDescription = LanguageManager.text(
                this,
                "關閉並返回搜尋結果",
                "Close and return to search results"
            )
            btnHome.setOnClickListener { finish() }
        } else if (returnToSalesRanking) {
            setHomeButtonVisual(true)
            btnHome.contentDescription = LanguageManager.text(
                this,
                "關閉並返回銷售排行",
                "Close and return to sales ranking"
            )
            btnHome.setOnClickListener { finish() }
        } else if (returnToStripchatLiveBoard) {
            setHomeButtonVisual(true)
            btnHome.contentDescription = LanguageManager.text(
                this,
                "關閉並返回 Stripchat 即時榜",
                "Close and return to Stripchat live board"
            )
            btnHome.setOnClickListener { finish() }
        } else if (intent.getBooleanExtra(BrowserNavigator.EXTRA_RETURN_TO_JAVDB, false)) {
            setHomeButtonVisual(true)
            btnHome.contentDescription = LanguageManager.text(
                this,
                "關閉並返回 JavDB 榜單",
                "Close and return to JavDB browse"
            )
            btnHome.setOnClickListener { finish() }
        } else {
            setHomeButtonVisual(false)
            btnHome.contentDescription = LanguageManager.text(this, "首頁", "Home")
            btnHome.setOnClickListener { loadLandingPage() }
        }
    }
    
    private fun isOnLandingPage(): Boolean {
        val url = webView.url
        return url == null || url == "about:blank" || url.startsWith("data:") || url == "https://javbrowser.app/"
    }
    
    // ── JAV code bookmark helpers ─────────────────────────────────────────────

    private var pendingJavCodesFromShare: List<String> = emptyList()

    private fun extractJavCodesFromText(text: String): List<String> {
        val re = Regex(
            "(?:FC2(?:[-_\\s]?PPV)?[-_\\s]?\\d{5,10}|[A-Za-z]{2,8}-\\d{1,5}(?:-\\d{2,5})?)",
            RegexOption.IGNORE_CASE
        )
        return re.findAll(text).map { it.value.uppercase() }.distinct().toList()
    }

    private fun processJavCodeQueue(codes: List<String>, index: Int) {
        if (index >= codes.size) return
        val rawCode  = codes[index].trim().uppercase()          // 原始格式，給 JavTrailers 搜尋用
        val code     = JavDbScraper.normalizeJavCode(rawCode)  // 正規化，給 JavDB / 去重 / CrossSite 用
        if (code.startsWith("FC2-PPV-", ignoreCase = true)) {
            processFc2CodeQueue(codes, index, code)
            return
        }

        // Phase 1: use JavTrailers for title + cover + gallery (no JavDB, no CrossSiteChecker)
        // JavDB enrichment (actors / genres / rating) is deferred to user-triggered lazy load
        JavTrailersScraper(this).scrape(rawCode) { result ->   // 傳原始格式給 JavTrailers
            runOnUiThread {
                // 優先用 JavTrailers 頁面 URL；FC2 或找不到時 fallback 到 JavDB 搜尋
                val bookmarkUrl = result?.pageUrl?.takeIf { it.isNotEmpty() }
                    ?: "https://javdb.com/search?q=${java.net.URLEncoder.encode(code, "UTF-8")}&f=all"
                val displayTitle = result?.title?.takeIf { it.isNotEmpty() } ?: code
                val coverUrl     = result?.coverUrl?.takeIf { it.isNotEmpty() }

                // addFavorite returns false if code/url already exists → silently skip duplicate
                val added = favoritesManager.addFavorite(displayTitle, bookmarkUrl, coverUrl, javCode = code)
                // 儲存 gallery 圖片 + 預告片（只在成功新增時存入，避免覆蓋已有資料）
                if (added && result?.galleryImages?.isNotEmpty() == true) {
                    val trailerUrl = result.trailerUrl.takeIf { it.isNotEmpty() }
                    favoritesManager.updateGalleryImages(bookmarkUrl, result.galleryImages, trailerUrl)
                }

                // 跨站連結檢測（背景靜默完成）
                if (added) {
                    CrossSiteChecker.checkAll(this, code, bookmarkUrl) { found ->
                        if (found.isNotEmpty()) {
                            favoritesManager.updateRelatedUrls(bookmarkUrl, found)
                            androidx.localbroadcastmanager.content.LocalBroadcastManager
                                .getInstance(this)
                                .sendBroadcast(android.content.Intent(FavoritesActivity.ACTION_FAVORITE_ENRICHED))
                        }
                    }
                }

                val done = index + 1
                webView.evaluateJavascript("updateBatchProgress($done, ${codes.size})", null)
                if (done < codes.size) processJavCodeQueue(codes, done)
            }
        }
    }

    private fun processFc2CodeQueue(codes: List<String>, index: Int, code: String) {
        MissavScraper(this, domainConfig).scrapeByCode(code) { result ->
            runOnUiThread {
                val bookmarkUrl = result?.pageUrl?.takeIf { it.isNotEmpty() }
                    ?: domainConfig.getMissAvSearchUrl(code)
                val displayTitle = result?.title?.takeIf { it.isNotEmpty() } ?: code
                val coverUrl = result?.coverUrl?.takeIf { it.isNotEmpty() }

                val added = favoritesManager.addFavorite(displayTitle, bookmarkUrl, coverUrl, javCode = code)
                if (added && result != null) {
                    val detailTitle = result.title
                        .removePrefix(code)
                        .removePrefix(code.lowercase())
                        .trim()
                    val detail = JavVideoDetail(
                        code = code,
                        title = detailTitle,
                        coverUrl = result.coverUrl,
                        date = result.releaseDate,
                        duration = "",
                        maker = result.maker,
                        series = result.series,
                        rating = "",
                        genres = result.genres,
                        actors = result.actors,
                        detailUrl = bookmarkUrl
                    )
                    favoritesManager.updateFavoriteDetail(bookmarkUrl, detail)
                }

                if (added) {
                    CrossSiteChecker.checkAll(this, code, bookmarkUrl) { found ->
                        if (found.isNotEmpty()) {
                            favoritesManager.updateRelatedUrls(bookmarkUrl, found)
                            androidx.localbroadcastmanager.content.LocalBroadcastManager
                                .getInstance(this)
                                .sendBroadcast(android.content.Intent(FavoritesActivity.ACTION_FAVORITE_ENRICHED))
                        }
                    }
                }

                val done = index + 1
                webView.evaluateJavascript("updateBatchProgress($done, ${codes.size})", null)
                if (done < codes.size) processJavCodeQueue(codes, done)
            }
        }
    }

    /** FC2 一律向 MISSAV 取得選擇性補全；找不到時回傳 null，絕不改送 JavDB 猜結果。 */
    private fun enrichMetadataForCode(javCode: String, callback: (JavVideoDetail?) -> Unit) {
        val fc2Code = JavDbScraper.extractFc2Code(javCode)
        if (fc2Code == null) {
            JavDbScraper(this).enrichFavorite(javCode, callback)
            return
        }
        MissavScraper(this, domainConfig).scrapeByCode(fc2Code) { result ->
            callback(result?.let {
                JavVideoDetail(
                    code = fc2Code,
                    title = it.title.removePrefix(fc2Code).trim(),
                    coverUrl = it.coverUrl,
                    date = it.releaseDate,
                    duration = "",
                    maker = it.maker,
                    series = it.series,
                    rating = "",
                    genres = it.genres,
                    actors = it.actors,
                    detailUrl = it.pageUrl
                )
            })
        }
    }

    private fun loadLandingPage() {
        // Reload the landing page
        val english = LanguageManager.isEnglish(this)
        val searchPlaceholder = if (english) "Keywords or video code..." else "搜尋番號或關鍵字..."
        val searchBtnText = if (english) "Search" else "搜尋"
        val addBookmark = if (english) "Add Bookmark" else "存入書籤"
        val searchMissAvLabel = if (english) "Search MissAV" else "在 MissAV 搜尋"
        val searchJableLabel = if (english) "Search Jable.TV" else "在 Jable.TV 搜尋"
        val searchAvJoyLabel = if (english) "Search AvJoy" else "在 AvJoy 搜尋"
        val searchPigAvLabel = if (english) "Search PigAV" else "在 PigAV 搜尋"
        val searchAvTodayLabel = if (english) "Search AVToday" else "在 AVToday 搜尋"
        val searchJavHdLabel = if (english) "Search JavHDPorn" else "在 JavHDPorn 搜尋"
        val search7MmTvLabel = if (english) "Search 7MMTV" else "在 7MMTV 搜尋"
        val searchAvpleLabel = if (english) "Search Avple" else "在 Avple 搜尋"
        val searchWhosLabel = if (english) "Search Whos.tv" else "在 Whos.tv 搜尋"
        val bookmarkSinglePrefix = org.json.JSONObject.quote(if (english) "Add bookmark: " else "存入書籤：")
        val bookmarkBatchPrefix = org.json.JSONObject.quote(if (english) "Add bookmarks (" else "批量存入書籤 (")
        val bookmarkCountSuffix = org.json.JSONObject.quote(if (english) "): " else "個)：")
        val savingLabel = org.json.JSONObject.quote(if (english) "Saving... " else "存入中... ")
        val savedPrefix = org.json.JSONObject.quote(if (english) "✅ Saved " else "✅ 已存入 ")
        val savedSuffix = org.json.JSONObject.quote(if (english) " items" else " 個")
        val searchMissAvPrefix = org.json.JSONObject.quote("$searchMissAvLabel: ")
        val searchJablePrefix = org.json.JSONObject.quote("$searchJableLabel: ")
        val searchAvJoyPrefix = org.json.JSONObject.quote("$searchAvJoyLabel: ")
        val searchPigAvPrefix = org.json.JSONObject.quote("$searchPigAvLabel: ")
        val searchAvTodayPrefix = org.json.JSONObject.quote("$searchAvTodayLabel: ")
        val searchJavHdPrefix = org.json.JSONObject.quote("$searchJavHdLabel: ")
        val search7MmTvPrefix = org.json.JSONObject.quote("$search7MmTvLabel: ")
        val searchAvplePrefix = org.json.JSONObject.quote("$searchAvpleLabel: ")
        val searchWhosPrefix = org.json.JSONObject.quote("$searchWhosLabel: ")

        val sitesConfigJson = org.json.JSONArray().apply {
            fun addSite(id: String, name: String, url: String, cat: String, abbr: String, tone: String, defRank: Int) {
                put(org.json.JSONObject().apply {
                    put("id", id)
                    put("name", name)
                    put("url", url)
                    put("cat", cat)
                    put("abbr", abbr)
                    put("tone", tone)
                    put("defRank", defRank)
                })
            }
            addSite("missav", "MissAV", domainConfig.getMissAvBaseUrl(), "jp", "M", "rose", 1)
            addSite("jable", "Jable", "https://${domainConfig.getJableDomain()}/", "jp", "J", "pink", 2)
            addSite("javdb", "JavDB", "https://javdb.com/", "query", "DB", "plum", 3)
            addSite("rou", "Rou.Video", "https://${domainConfig.getRouVideoDomain()}/home", "cn", "R", "peach", 4)
            addSite("avtoday", "AVToday", "https://avtoday.io/cht/index.html", "cn", "AT", "coral", 5)
            addSite("7mmtv", "7MMTV", domainConfig.get7MmTvBaseUrl(), "jp", "7M", "berry", 6)
            addSite("avjoy", "AvJoy", "https://${domainConfig.getAvJoyDomain()}/", "cn", "AJ", "peach", 99)
            addSite("pigav", "PigAV", "https://pigav.ws/", "cn", "P", "rose", 99)
            addSite("javhd", "JavHDPorn", "https://www.javhdporn.net/", "jp", "JH", "plum", 99)
            addSite("avple", "Avple", domainConfig.getAvpleBaseUrl(), "jp", "AP", "pink", 99)
            addSite("whos", "Whos.tv", domainConfig.getWhosBaseUrl(), "cn", "W", "berry", 99)
            addSite("javday", "JAVDAY", "https://javday.app/", "cn", "JD", "coral", 99)
            addSite("supjav", "SUPJAV", "https://supjav.com/", "jp", "SJ", "rose", 99)
            addSite("javrate", "JavRate", "https://www.javrate.com/", "query", "JR", "plum", 99)
            addSite("javtrailers", "JavTrailers", "https://javtrailers.com/ja/videos", "query", "JT", "pink", 99)
            addSite("stripchat", "Stripchat", "https://zt.stripchat.com/", "global", "SC", "rose", 99)
            addSite("pornhub", "Pornhub CN", "https://cn.pornhub.com/", "global", "PH", "peach", 99)
            addSite("xvideos", "XVideos", "https://www.xvideos.com/", "global", "XV", "berry", 99)
        }.toString()

        val labelTabFreq = org.json.JSONObject.quote(if (english) "Frequent" else "常用")
        val labelTabJp = org.json.JSONObject.quote(if (english) "JP" else "日片")
        val labelTabCn = org.json.JSONObject.quote(if (english) "Asian" else "華語/綜合")
        val labelTabQuery = org.json.JSONObject.quote(if (english) "Index" else "查詢")
        val labelTabGlobal = org.json.JSONObject.quote(if (english) "Live/Global" else "歐美/直播")
        val labelTabAll = org.json.JSONObject.quote(if (english) "All" else "全部")
        val labelExpandAll = org.json.JSONObject.quote(if (english) "All 18 ▾" else "展開全部 ▾")
        val labelCollapse = org.json.JSONObject.quote(if (english) "Frequent ▴" else "收合常用 ▴")

        val landingHtml = """
            <!DOCTYPE html>
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <style>
                    * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
                    html { -webkit-text-size-adjust: 100%; }
                    body {
                        background: radial-gradient(circle at 85% 0%, rgba(244, 143, 177, 0.14) 0%, transparent 45%),
                                    linear-gradient(180deg, #1E151C 0%, #161015 100%);
                        color: #FFF5F8;
                        font-family: system-ui, -apple-system, "Segoe UI", sans-serif;
                        min-height: 100vh;
                        margin: 0;
                        padding: 14px 14px calc(28px + env(safe-area-inset-bottom, 0px));
                    }
                    .page {
                        width: 100%;
                        max-width: 760px;
                        margin: 0 auto;
                    }
                    a { text-decoration: none; }

                    /* 1. 極簡品牌頂列 */
                    .header-bar {
                        display: flex;
                        align-items: center;
                        justify-content: space-between;
                        margin: 0 2px 12px;
                    }
                    .brand-wrap {
                        display: flex;
                        align-items: baseline;
                        gap: 8px;
                    }
                    .brand-title {
                        margin: 0;
                        font-size: 22px;
                        font-weight: 800;
                        letter-spacing: .2px;
                        background: linear-gradient(90deg, #FFF5F8 0%, #F8BBD0 100%);
                        -webkit-background-clip: text;
                        -webkit-text-fill-color: transparent;
                    }
                    .brand-dot {
                        width: 7px;
                        height: 7px;
                        border-radius: 50%;
                        background: #F48FB1;
                        box-shadow: 0 0 8px rgba(244, 143, 177, 0.75);
                        display: inline-block;
                        transform: translateY(-2px);
                    }
                    .help-button {
                        width: 32px;
                        height: 32px;
                        border-radius: 50%;
                        background: rgba(255, 255, 255, 0.06);
                        color: #F8BBD0;
                        display: flex;
                        align-items: center;
                        justify-content: center;
                        font-weight: 700;
                        font-size: 14px;
                        cursor: pointer;
                        border: 1px solid rgba(244, 143, 177, 0.24);
                    }
                    .help-button:active { transform: scale(0.94); background: rgba(244, 143, 177, 0.2); }

                    /* 剪貼簿偵測卡片 */
                    #clipboard-link {
                        margin: 0 0 12px;
                        padding: 13px 14px;
                        border: 1px solid rgba(244, 143, 177, 0.55);
                        border-radius: 16px;
                        background: #2C1E29;
                        box-shadow: 0 6px 18px rgba(0, 0, 0, 0.25);
                    }
                    #clipboard-link[hidden] { display: none; }
                    #clipboard-link p { margin: 4px 0 10px; color: #F5DCE6; font-size: 13px; }
                    #clipboard-link-url { display: block; color: #CFAAB9; font-size: 12px; overflow-wrap: anywhere; margin-bottom: 10px; }
                    .clipboard-actions { display: flex; gap: 8px; }
                    .clipboard-actions button { min-height: 40px; padding: 8px 16px; border: 0; border-radius: 12px; font-weight: 700; font-size: 13px; }
                    #clipboard-link-open { background: linear-gradient(135deg, #F48FB1 0%, #D85A87 100%); color: #FFFFFF; }
                    #clipboard-link-dismiss { background: #463442; color: #FFEBF2; }

                    /* 2. 單行膠囊合體搜尋欄 */
                    .search-container {
                        width: 100%;
                        margin-bottom: 12px;
                    }
                    .search-pill {
                        display: flex;
                        align-items: center;
                        height: 50px;
                        padding: 5px 5px 5px 14px;
                        border-radius: 25px;
                        background: #281D25;
                        border: 1.5px solid rgba(244, 143, 177, 0.34);
                        box-shadow: 0 4px 14px rgba(0, 0, 0, 0.22);
                        transition: border-color .2s ease, box-shadow .2s ease;
                    }
                    .search-pill:focus-within {
                        border-color: #F48FB1;
                        box-shadow: 0 0 0 3px rgba(244, 143, 177, 0.20);
                    }
                    .search-icon {
                        width: 18px;
                        height: 18px;
                        flex-shrink: 0;
                        color: #F48FB1;
                        margin-right: 8px;
                        opacity: 0.9;
                    }
                    .search-box {
                        flex: 1;
                        min-width: 0;
                        height: 100%;
                        padding: 0 8px 0 0;
                        font-size: 15px;
                        border: 0;
                        background: transparent;
                        color: #FFF5F8;
                    }
                    .search-box::placeholder { color: #A68B98; }
                    .search-box:focus { outline: none; }
                    .search-go-btn {
                        height: 38px;
                        padding: 0 16px;
                        border: 0;
                        border-radius: 19px;
                        background: linear-gradient(135deg, #F48FB1 0%, #D85A87 100%);
                        color: #FFFFFF;
                        font-size: 13.5px;
                        font-weight: 800;
                        letter-spacing: .3px;
                        flex-shrink: 0;
                        box-shadow: 0 3px 10px rgba(216, 90, 135, 0.32);
                    }
                    .search-go-btn:active { transform: scale(0.96); }

                    #jav-hint { margin-top: 8px !important; }
                    #btn-save-jav {
                        display: block;
                        width: 100%;
                        min-height: 44px;
                        padding: 10px 14px !important;
                        border: 0;
                        border-radius: 14px !important;
                        background: linear-gradient(135deg, #F48FB1 0%, #D85A87 100%);
                        color: #FFFFFF;
                        font-size: 14px !important;
                        font-weight: 800;
                        text-align: center;
                        box-shadow: 0 4px 12px rgba(216, 90, 135, 0.28);
                    }

                    /* 備用原站搜尋摺疊卡 */
                    .search-results {
                        width: 100%;
                        display: none;
                        box-sizing: border-box;
                        margin-top: 10px;
                        padding: 10px 12px;
                        border-radius: 16px;
                        background: #251C23;
                        border: 1px solid #4A3644;
                    }
                    .search-results.show { display: block; }
                    .search-results > summary {
                        display: flex;
                        align-items: center;
                        justify-content: space-between;
                        gap: 10px;
                        min-height: 34px;
                        width: 100%;
                        cursor: pointer;
                        list-style: none;
                        font-size: 13px;
                        color: #F3DCE6;
                    }
                    .search-results > summary::-webkit-details-marker { display: none; }
                    .search-results > summary::after { content: '+'; color: #F48FB1; font-size: 20px; flex-shrink: 0; }
                    .search-results[open] > summary::after { content: '−'; }
                    .search-query-hint {
                        margin: 4px 0 10px;
                        font-size: 12px;
                        color: #BFA6B2;
                        overflow-wrap: anywhere;
                    }
                    .search-site-grid {
                        display: grid;
                        grid-template-columns: repeat(3, minmax(0, 1fr));
                        gap: 8px;
                    }
                    .search-results:not([open]) > .search-site-grid,
                    .search-results:not([open]) > .search-query-hint { display: none; }
                    .search-site-grid a {
                        display: flex;
                        min-height: 40px;
                        padding: 6px;
                        align-items: center;
                        justify-content: center;
                        background: rgba(244, 143, 177, 0.14);
                        border: 1px solid rgba(244, 143, 177, 0.30);
                        color: #FFEAF1;
                        border-radius: 11px;
                        font-size: 12.5px;
                        font-weight: 700;
                        text-align: center;
                        overflow-wrap: anywhere;
                    }
                    .search-site-grid a:active { background: rgba(244, 143, 177, 0.28); }

                    /* 3. Stripchat 直播專區 Hero 主卡片 */
                    .live-hero {
                        position: relative;
                        overflow: hidden;
                        margin-bottom: 12px;
                        padding: 15px 15px 13px;
                        border-radius: 20px;
                        background: radial-gradient(circle at 95% 10%, rgba(255, 224, 236, 0.25) 0%, transparent 45%),
                                    linear-gradient(135deg, #E86A92 0%, #B83D6B 58%, #882D54 100%);
                        box-shadow: 0 8px 22px rgba(216, 90, 135, 0.28);
                    }
                    .live-hero-main {
                        display: flex;
                        align-items: center;
                        justify-content: space-between;
                        gap: 12px;
                        color: #FFFFFF;
                    }
                    .live-hero-main:active { opacity: 0.9; }
                    .live-badge {
                        display: inline-flex;
                        align-items: center;
                        gap: 5px;
                        padding: 3px 9px;
                        border-radius: 999px;
                        background: rgba(255, 255, 255, 0.20);
                        font-size: 10.5px;
                        font-weight: 800;
                        letter-spacing: .5px;
                        margin-bottom: 6px;
                    }
                    .live-pulse {
                        width: 6px;
                        height: 6px;
                        border-radius: 50%;
                        background: #FFF;
                        box-shadow: 0 0 6px #FFF;
                        animation: pulse 1.8s infinite ease-in-out;
                    }
                    @keyframes pulse {
                        0%, 100% { opacity: 1; transform: scale(1); }
                        50% { opacity: .45; transform: scale(0.8); }
                    }
                    .live-title {
                        font-size: 18px;
                        font-weight: 800;
                        line-height: 1.2;
                        color: #FFFFFF;
                    }
                    .live-sub {
                        margin-top: 3px;
                        font-size: 12px;
                        color: rgba(255, 240, 246, 0.88);
                    }
                    .live-arrow {
                        width: 36px;
                        height: 36px;
                        border-radius: 50%;
                        background: rgba(255, 255, 255, 0.22);
                        display: flex;
                        align-items: center;
                        justify-content: center;
                        flex-shrink: 0;
                        color: #FFFFFF;
                    }
                    .live-sub-actions {
                        display: grid;
                        grid-template-columns: repeat(2, minmax(0, 1fr));
                        gap: 8px;
                        margin-top: 12px;
                    }
                    .live-pill-btn {
                        display: flex;
                        align-items: center;
                        justify-content: center;
                        gap: 6px;
                        height: 34px;
                        border-radius: 12px;
                        background: rgba(34, 15, 24, 0.28);
                        border: 1px solid rgba(255, 255, 255, 0.22);
                        color: #FFF5F8;
                        font-size: 12.5px;
                        font-weight: 700;
                    }
                    .live-pill-btn:active { background: rgba(255, 255, 255, 0.22); }

                    /* 4. 5 格 Bento 核心功能快選列 */
                    .bento-grid {
                        display: grid;
                        grid-template-columns: repeat(5, minmax(0, 1fr));
                        gap: 6px;
                        margin-bottom: 16px;
                    }
                    .bento-item {
                        display: flex;
                        flex-direction: column;
                        align-items: center;
                        justify-content: center;
                        padding: 11px 4px 10px;
                        border-radius: 16px;
                        background: #261C24;
                        border: 1px solid rgba(244, 143, 177, 0.16);
                        color: #FCECF2;
                        transition: transform .12s ease, background .15s ease;
                    }
                    .bento-item:active {
                        transform: scale(0.96);
                        background: #332430;
                    }
                    .bento-icon-box {
                        width: 34px;
                        height: 34px;
                        border-radius: 11px;
                        display: flex;
                        align-items: center;
                        justify-content: center;
                        margin-bottom: 6px;
                    }
                    .bento-icon-box svg { width: 18px; height: 18px; }
                    .bento-rose { background: rgba(244, 143, 177, 0.18); color: #F48FB1; }
                    .bento-peach { background: rgba(255, 171, 145, 0.18); color: #FFAB91; }
                    .bento-berry { background: rgba(206, 147, 216, 0.18); color: #E1BEE7; }
                    .bento-mint { background: rgba(128, 203, 196, 0.18); color: #80CBC4; }
                    .bento-label {
                        font-size: 11.5px;
                        font-weight: 700;
                        line-height: 1.2;
                        text-align: center;
                        white-space: nowrap;
                    }

                    /* 5. 精選站點分類頁籤 ＋ 3 欄卡片網格 */
                    .section-head {
                        display: flex;
                        align-items: center;
                        justify-content: space-between;
                        margin: 0 2px 9px;
                    }
                    .section-title {
                        font-size: 14px;
                        font-weight: 800;
                        color: #F5DCE6;
                        letter-spacing: .2px;
                    }
                    .expand-btn {
                        border: 1px solid rgba(244, 143, 177, 0.28);
                        background: rgba(244, 143, 177, 0.10);
                        color: #F8BBD0;
                        border-radius: 999px;
                        padding: 4px 11px;
                        font-size: 11.5px;
                        font-weight: 700;
                    }
                    .expand-btn:active { background: rgba(244, 143, 177, 0.24); }
                    .site-tabs {
                        display: flex;
                        gap: 6px;
                        overflow-x: auto;
                        padding-bottom: 8px;
                        margin-bottom: 4px;
                        scrollbar-width: none;
                    }
                    .site-tabs::-webkit-scrollbar { display: none; }
                    .site-tab {
                        flex: 0 0 auto;
                        border: 1px solid rgba(244, 143, 177, 0.18);
                        background: #251C23;
                        color: #C7AEBA;
                        border-radius: 999px;
                        padding: 5px 12px;
                        font-size: 12px;
                        font-weight: 700;
                    }
                    .site-tab.active {
                        background: #D85A87;
                        border-color: #D85A87;
                        color: #FFFFFF;
                    }
                    .site-grid {
                        display: grid;
                        grid-template-columns: repeat(3, minmax(0, 1fr));
                        gap: 8px;
                    }
                    .site-card {
                        display: flex;
                        flex-direction: column;
                        align-items: center;
                        justify-content: center;
                        gap: 6px;
                        min-height: 70px;
                        padding: 10px 6px;
                        border-radius: 16px;
                        background: #261C24;
                        border: 1px solid rgba(244, 143, 177, 0.16);
                        color: #FFEBF2;
                        transition: transform .12s ease, background .15s ease;
                    }
                    .site-card:active {
                        transform: scale(0.96);
                        background: #352531;
                    }
                    .site-avatar {
                        width: 28px;
                        height: 28px;
                        border-radius: 10px;
                        display: flex;
                        align-items: center;
                        justify-content: center;
                        font-size: 11px;
                        font-weight: 800;
                        letter-spacing: -.3px;
                    }
                    .tone-rose { background: rgba(244, 143, 177, 0.22); color: #F8BBD0; }
                    .tone-pink { background: rgba(232, 106, 146, 0.24); color: #FFCDD8; }
                    .tone-plum { background: rgba(181, 101, 148, 0.26); color: #F0BFE0; }
                    .tone-peach { background: rgba(224, 122, 104, 0.24); color: #FFCCBC; }
                    .tone-coral { background: rgba(224, 90, 109, 0.24); color: #FFC1CB; }
                    .tone-berry { background: rgba(171, 71, 188, 0.22); color: #E1BEE7; }
                    .site-name {
                        font-size: 12px;
                        font-weight: 700;
                        line-height: 1.15;
                        text-align: center;
                        white-space: nowrap;
                        overflow: hidden;
                        text-overflow: ellipsis;
                        max-width: 100%;
                    }


                    @media (min-width: 620px) {
                        .site-grid { grid-template-columns: repeat(4, minmax(0, 1fr)); }
                        .search-site-grid { grid-template-columns: repeat(4, minmax(0, 1fr)); }
                    }
                </style>
            </head>
            <body>
              <main class="page">
                <div class="header-bar">
                    <div class="brand-wrap">
                        <h1 class="brand-title">JAV Browser</h1>
                        <span class="brand-dot"></span>
                    </div>
                    <div class="help-button" onclick="showHelp()" aria-label="說明">?</div>
                </div>

                <section id="clipboard-link" hidden aria-live="polite">
                    <strong>${if (english) "Copied link from " else "剪貼簿網址："}<span id="clipboard-link-site"></span></strong>
                    <p>${if (english) "Open this page?" else "要前往這個頁面嗎？"}</p>
                    <span id="clipboard-link-url"></span>
                    <div class="clipboard-actions">
                        <button id="clipboard-link-open" onclick="Android.openClipboardLink()">${if (english) "Open page" else "前往此頁面"}</button>
                        <button id="clipboard-link-dismiss" onclick="document.getElementById('clipboard-link').hidden=true;Android.dismissClipboardLink()">${if (english) "Not now" else "暫時不要"}</button>
                    </div>
                </section>

                <div class="search-container">
                    <div class="search-pill">
                        <svg class="search-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
                            <circle cx="11" cy="11" r="7"></circle>
                            <path d="M20 20L16.2 16.2"></path>
                        </svg>
                        <input type="text" id="searchInput" class="search-box" placeholder="$searchPlaceholder" />
                        <button id="unifiedSearchButton" class="search-go-btn" onclick="Android.openUnifiedSearch(document.getElementById('searchInput').value)">$searchBtnText</button>
                    </div>
                    <div id="jav-hint" style="display:none; margin-top:10px;">
                        <button id="btn-save-jav" onclick="handleSaveJav()">📚 <span id="jav-detected-label">$addBookmark</span></button>
                    </div>
                    <details id="searchResults" class="search-results">
                        <summary>${if (english) "Fallback: search on an original site" else "備用：到個別原站搜尋"}</summary>
                        <p id="searchQueryHint" class="search-query-hint"></p>
                        <div class="search-site-grid">
                            <a href="#" id="searchMissAV">MissAV</a>
                            <a href="#" id="searchJable">Jable.TV</a>
                            <a href="#" id="searchAvJoy">AvJoy</a>
                            <a href="#" id="searchPigAV">PigAV</a>
                            <a href="#" id="searchAVToday">AVToday</a>
                            <a href="#" id="searchJavHD">JavHDPorn</a>
                            <a href="#" id="search7MMTV">7MMTV</a>
                            <a href="#" id="searchAvple">Avple</a>
                            <a href="#" id="searchWhos">Whos.tv</a>
                            <a href="#" id="searchJavday">JAVDAY</a>
                            <a href="#" id="searchRouVideos">${if (english) "ROU · Videos" else "ROU · 影片"}</a>
                            <a href="#" id="searchRouSeries">${if (english) "ROU · Series" else "ROU · 影集"}</a>
                        </div>
                    </details>
                </div>

                <!-- Stripchat 直播專區 Hero 主卡片 -->
                <section class="live-hero">
                    <a class="live-hero-main" href="javascript:Android.openStripchatLiveBoard()">
                        <div>
                            <div class="live-badge"><span class="live-pulse"></span> LIVE</div>
                            <div class="live-title">${if (english) "Stripchat Live Board" else "Stripchat 即時熱度榜"}</div>
                            <div class="live-sub">${if (english) "Hot live streams · Multi-view & lossless record" else "熱門開播排行 · 多畫面監看與無損直錄"}</div>
                        </div>
                        <div class="live-arrow">
                            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round">
                                <path d="M9 6L15 12L9 18"></path>
                            </svg>
                        </div>
                    </a>
                    <div class="live-sub-actions">
                        <a class="live-pill-btn" href="javascript:Android.openStripchatLiveBoardFavorites()">
                            <span>★</span><span>${if (english) "Favorites Live" else "已收藏開播"}</span>
                        </a>
                        <a class="live-pill-btn" href="javascript:Android.navigateToUrl('https://zt.stripchat.com/')">
                            <span>🌐</span><span>${if (english) "Official Site" else "Stripchat 官網"}</span>
                        </a>
                    </div>
                </section>

                <!-- 4 格 Bento 核心功能快選 -->
                <div class="bento-grid">
                    <a class="bento-item" href="javascript:Android.openTodayNew()">
                        <div class="bento-icon-box bento-rose">
                            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                                <rect x="3" y="4" width="18" height="17" rx="3"></rect>
                                <path d="M8 2V6M16 2V6M3 10H21"></path>
                            </svg>
                        </div>
                        <span class="bento-label">${if (english) "Recent" else "近3日新着"}</span>
                    </a>
                    <a class="bento-item" href="javascript:Android.openSalesRankings()">
                        <div class="bento-icon-box bento-peach">
                            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                                <path d="M4 20V14M10 20V8M16 20V11M22 20V4"></path>
                            </svg>
                        </div>
                        <span class="bento-label">${if (english) "Sales" else "銷售排行"}</span>
                    </a>
                    <a class="bento-item" href="javascript:Android.openJavDbRanking()">
                        <div class="bento-icon-box bento-rose">
                            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                                <polygon points="12 2 15.09 8.26 22 9.27 17 14.14 18.18 21.02 12 17.77 5.82 21.02 7 14.14 2 9.27 8.91 8.26 12 2"></polygon>
                            </svg>
                        </div>
                        <span class="bento-label">${if (english) "JavDB Top" else "JavDB榜"}</span>
                    </a>
                    <a class="bento-item" href="javascript:Android.openPlaybackHistory()">
                        <div class="bento-icon-box bento-berry">
                            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                                <circle cx="12" cy="12" r="9"></circle>
                                <path d="M12 7V12L15.5 14"></path>
                            </svg>
                        </div>
                        <span class="bento-label">${if (english) "History" else "播放紀錄"}</span>
                    </a>
                    <a class="bento-item" href="javascript:Android.openDownloads()">
                        <div class="bento-icon-box bento-mint">
                            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                                <rect x="3" y="4" width="18" height="16" rx="3"></rect>
                                <circle cx="8.5" cy="9.5" r="1.5"></circle>
                                <path d="M21 16L16 11L6 20"></path>
                            </svg>
                        </div>
                        <span class="bento-label">${if (english) "Album" else "下載相簿"}</span>
                    </a>
                </div>

                <!-- 精選站點分類與常用卡片網格 -->
                <section class="sites-section">
                    <div class="section-head">
                        <span class="section-title">${if (english) "Featured Sites" else "精選站點"}</span>
                        <button type="button" id="toggleAllSitesBtn" class="expand-btn" onclick="toggleAllSites()"></button>
                    </div>
                    <div class="site-tabs" id="siteTabs"></div>
                    <div class="site-grid" id="siteGrid"></div>
                </section>


                <script>
                    const searchInput = document.getElementById('searchInput');
                    const searchResults = document.getElementById('searchResults');
                    const searchMissAV = document.getElementById('searchMissAV');
                    const searchJable = document.getElementById('searchJable');
                    const searchAvJoy = document.getElementById('searchAvJoy');
                    const searchPigAV = document.getElementById('searchPigAV');
                    const searchAVToday = document.getElementById('searchAVToday');
                    const searchJavHD = document.getElementById('searchJavHD');
                    const search7MMTV = document.getElementById('search7MMTV');
                    const searchAvple = document.getElementById('searchAvple');
                    const searchWhos = document.getElementById('searchWhos');
                    const searchJavday = document.getElementById('searchJavday');
                    const searchRouVideos = document.getElementById('searchRouVideos');
                    const searchRouSeries = document.getElementById('searchRouSeries');

                    // ── Sites catalog & dynamic frequent ranking ────────────────
                    const SITE_CATALOG = $sitesConfigJson;
                    const TAB_DEFS = [
                        { id: 'freq', label: $labelTabFreq },
                        { id: 'jp', label: $labelTabJp },
                        { id: 'cn', label: $labelTabCn },
                        { id: 'query', label: $labelTabQuery },
                        { id: 'global', label: $labelTabGlobal },
                        { id: 'all', label: $labelTabAll }
                    ];
                    let currentSiteTab = 'freq';

                    function readSiteHits() {
                        try {
                            return JSON.parse(localStorage.getItem('landingSiteHits') || '{}') || {};
                        } catch (e) {
                            return {};
                        }
                    }

                    function recordSiteClick(siteId) {
                        try {
                            const hits = readSiteHits();
                            hits[siteId] = (hits[siteId] || 0) + 1;
                            localStorage.setItem('landingSiteHits', JSON.stringify(hits));
                        } catch (e) {}
                    }

                    function openCatalogSite(siteId, targetUrl) {
                        recordSiteClick(siteId);
                        renderSiteTabsAndGrid();
                        Android.navigateToUrl(targetUrl);
                    }

                    function getSitesForTab(tabId) {
                        if (tabId === 'all') return SITE_CATALOG;
                        if (tabId === 'freq') {
                            const hits = readSiteHits();
                            return SITE_CATALOG.slice().sort(function(a, b) {
                                const ha = hits[a.id] || 0;
                                const hb = hits[b.id] || 0;
                                if (hb !== ha) return hb - ha;
                                return a.defRank - b.defRank;
                            }).slice(0, 6);
                        }
                        return SITE_CATALOG.filter(function(item) { return item.cat === tabId; });
                    }

                    function renderSiteTabsAndGrid() {
                        const tabsEl = document.getElementById('siteTabs');
                        const gridEl = document.getElementById('siteGrid');
                        const toggleBtn = document.getElementById('toggleAllSitesBtn');
                        if (!tabsEl || !gridEl) return;

                        tabsEl.innerHTML = '';
                        TAB_DEFS.forEach(function(tab) {
                            const btn = document.createElement('button');
                            btn.type = 'button';
                            btn.className = 'site-tab' + (currentSiteTab === tab.id ? ' active' : '');
                            btn.textContent = tab.label;
                            btn.onclick = function() {
                                currentSiteTab = tab.id;
                                renderSiteTabsAndGrid();
                            };
                            tabsEl.appendChild(btn);
                        });

                        if (toggleBtn) {
                            toggleBtn.textContent = currentSiteTab === 'all' ? $labelCollapse : $labelExpandAll;
                        }

                        gridEl.innerHTML = '';
                        getSitesForTab(currentSiteTab).forEach(function(site) {
                            const card = document.createElement('a');
                            card.className = 'site-card';
                            card.href = 'javascript:void(0)';
                            card.onclick = function() { openCatalogSite(site.id, site.url); };

                            const avatar = document.createElement('span');
                            avatar.className = 'site-avatar tone-' + site.tone;
                            avatar.textContent = site.abbr;

                            const label = document.createElement('span');
                            label.className = 'site-name';
                            label.textContent = site.name;

                            card.appendChild(avatar);
                            card.appendChild(label);
                            gridEl.appendChild(card);
                        });
                    }

                    function toggleAllSites() {
                        currentSiteTab = currentSiteTab === 'all' ? 'freq' : 'all';
                        renderSiteTabsAndGrid();
                    }

                    // ── JAV code detection ──────────────────────────────────────
                    var _javCodes = [];
                    var _JAV_RE = /\b(FC2(?:[-_\s]?PPV)?[-_\s]?\d{5,10}|[A-Za-z]{2,8}-\d{1,5}(?:-\d{2,5})?)\b/gi;
                    function detectJavCodes(text) {
                        var m, codes = [];
                        _JAV_RE.lastIndex = 0;
                        while ((m = _JAV_RE.exec(text)) !== null) {
                            var c = m[1].toUpperCase();
                            if (codes.indexOf(c) === -1) codes.push(c);
                        }
                        return codes;
                    }
                    function updateJavHint(codes) {
                        var hint = document.getElementById('jav-hint');
                        var label = document.getElementById('jav-detected-label');
                        if (codes.length > 0) {
                            hint.style.display = 'block';
                            if (codes.length === 1) {
                                label.textContent = $bookmarkSinglePrefix + codes[0];
                            } else {
                                label.textContent = $bookmarkBatchPrefix + codes.length + $bookmarkCountSuffix +
                                    codes.slice(0, 3).join(', ') + (codes.length > 3 ? '…' : '');
                            }
                        } else {
                            hint.style.display = 'none';
                        }
                    }
                    function handleSaveJav() {
                        if (_javCodes.length === 0) return;
                        var btn = document.getElementById('btn-save-jav');
                        btn.disabled = true;
                        btn.style.cursor = 'not-allowed';
                        btn.style.background = 'linear-gradient(to right, #AD3E68 0%, #F48FB1 0%)';
                        document.getElementById('jav-detected-label').textContent = $savingLabel + '0 / ' + _javCodes.length;
                        Android.saveJavCodes(JSON.stringify(_javCodes));
                    }
                    function updateBatchProgress(done, total) {
                        var btn = document.getElementById('btn-save-jav');
                        var pct = Math.round(done / total * 100);
                        btn.style.background = 'linear-gradient(to right, #AD3E68 ' + pct + '%, #F48FB1 ' + pct + '%)';
                        document.getElementById('jav-detected-label').textContent = $savingLabel + done + ' / ' + total;
                        if (done >= total) {
                            btn.style.background = '#AD3E68';
                            document.getElementById('jav-detected-label').textContent = $savedPrefix + total + $savedSuffix;
                            setTimeout(function() {
                                btn.disabled = false;
                                btn.style.cursor = 'pointer';
                                btn.style.background = 'linear-gradient(135deg, #F48FB1 0%, #D85A87 100%)';
                                updateJavHint(_javCodes);
                            }, 1800);
                        }
                    }
                    // 剪貼簿回呼：直接填入搜尋框或顯示剪貼簿快開卡
                    function onClipboardResult(text, link) {
                        var card = document.getElementById('clipboard-link');
                        card.hidden = !link;
                        document.getElementById('clipboard-link-site').textContent = link ? link.site : '';
                        document.getElementById('clipboard-link-url').textContent = link ? link.url : '';
                        if (link) return;
                        var codes = detectJavCodes(text);
                        if (codes.length > 0) {
                            searchInput.value = codes.join(' ');
                            searchInput.dispatchEvent(new Event('input'));
                        }
                    }
                    function prefillJavCodes(codesJson) {
                        var codes = JSON.parse(codesJson);
                        if (codes.length > 0) {
                            searchInput.value = codes.join(' ');
                            searchInput.dispatchEvent(new Event('input'));
                        }
                    }
                    window.addEventListener('load', function() {
                        if (typeof Android !== 'undefined') Android.checkClipboard();
                    });
                    // ── Search input listener ────────────────────────────────────
                    searchInput.addEventListener('input', function() {
                        const keyword = this.value.trim();
                        _javCodes = detectJavCodes(keyword);
                        updateJavHint(_javCodes);
                        if (keyword.length > 0) {
                            searchResults.classList.add('show');
                            document.getElementById('searchQueryHint').textContent =
                                ${org.json.JSONObject.quote(if (english) "Search: " else "搜尋內容：")} + keyword;
                            document.querySelectorAll('.search-site-grid a').forEach(function(link) {
                                link.setAttribute('aria-label', link.textContent + ': ' + keyword);
                            });

                            // Update URLs
                            searchMissAV.href = 'https://${domainConfig.getMissAvDomain()}/search/' + encodeURIComponent(keyword);
                            searchJable.href = 'https://jable.tv/search/' + encodeURIComponent(keyword) + '/';
                            searchAvJoy.href = 'https://${domainConfig.getAvJoyDomain()}/search/videos/' + encodeURIComponent(keyword);
                            searchPigAV.href = 'https://pigav.ws/search?search=' + encodeURIComponent(keyword) + '&searchTarget=local';
                            searchAVToday.href = 'https://avtoday.io/search?s=' + encodeURIComponent(keyword);
                            searchJavHD.href = 'https://www.javhdporn.net/?s=' + encodeURIComponent(keyword);
                            search7MMTV.href = 'https://${domainConfig.get7MmTvDomain()}/zh/searchall_search/all/' + encodeURIComponent(keyword) + '/1.html';
                            searchAvple.href = 'https://${domainConfig.getAvpleDomain()}/search?key=' + encodeURIComponent(keyword);
                            searchWhos.href = 'https://${domainConfig.getWhosDomain()}/result?search=' + encodeURIComponent(keyword);
                            searchJavday.href = 'https://javday.app/search/?wd=' + encodeURIComponent(keyword);
                            searchRouVideos.href = 'https://${domainConfig.getRouVideoDomain()}/search?q=' + encodeURIComponent(keyword);
                            searchRouSeries.href = searchRouVideos.href + '&tab=series';
                        } else {
                            searchResults.classList.remove('show');
                        }
                    });

                    searchInput.addEventListener('keypress', function(e) {
                        if (e.key === 'Enter' && this.value.trim().length > 0) {
                            e.preventDefault();
                            Android.openUnifiedSearch(this.value.trim());
                        }
                    });

                    function showHelp() {
                        Android.showHelpDialog();
                    }
                    window.addEventListener('DOMContentLoaded', function() {
                        renderSiteTabsAndGrid();
                    });
                    window.addEventListener('pageshow', function() {
                        renderSiteTabsAndGrid();
                    });
                </script>
              </main>
            </body>
            </html>
        """.trimIndent()
        // A null history URL makes WebView.getUrl() report about:blank on some devices.
        // Keep the native home check consistent with the document's base URL.
        webView.loadDataWithBaseURL("https://javbrowser.app/", landingHtml, "text/html", "utf-8", "https://javbrowser.app/")
    }
    
    private fun downloadAndInstallApk(url: String) {
        val intent = Intent(Intent.ACTION_VIEW)
        intent.setData(android.net.Uri.parse(url))
        startActivity(intent)
    }

    private fun setupCrossSiteSearchButton() {
        btnCrossSiteSearch.setOnClickListener {
            showCrossSiteSearchSheet()
        }
    }

    private fun updateCrossSiteSearchButtonVisibility() {
        updateCopyPageUrlVisibility()
        val showCross = isCrossSiteSupportedPage(currentPageUrl) && !isStripchatOverlayActive && customView == null
        btnCrossSiteSearch.visibility = if (showCross) View.VISIBLE else View.GONE
        if (::btnJavDbReviews.isInitialized) {
            btnJavDbReviews.visibility = if (showCross && !crossSiteCode.isNullOrBlank()) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
        updateJavDbReviewBadgeUi()
    }

    private fun updateJavDbReviewBadgeUi() {
        if (!::tvJavDbReviewBadge.isInitialized || !::btnJavDbReviews.isInitialized) return
        val code = crossSiteCode
        val matched = javDbReviewCountForCode
        if (btnJavDbReviews.visibility == View.VISIBLE &&
            !code.isNullOrBlank() &&
            matched != null &&
            matched.first.equals(code, ignoreCase = true)
        ) {
            tvJavDbReviewBadge.text = matched.second
            tvJavDbReviewBadge.visibility = View.VISIBLE
        } else {
            tvJavDbReviewBadge.visibility = View.GONE
        }
    }

    private fun prefetchJavDbReviewCount(code: String) {
        val normalized = JavDbScraper.normalizeJavCode(code).uppercase(Locale.ROOT)
        // 若記憶體快取已存在直接秒顯示，零等待
        JavDbNativeClient.getCachedReviewBadgeByCode(normalized)?.let { cachedBadge ->
            javDbReviewCountForCode = code to cachedBadge
            updateJavDbReviewBadgeUi()
            return
        }
        val gen = ++javDbPrefetchGen
        javDbReviewCountForCode = null
        updateJavDbReviewBadgeUi()
        javDbPrefetchExecutor.execute {
            val bundle = runCatching {
                javDbPrefetchClient.fetchDetailAndReviewsByCode(normalized, forceRefresh = false)
            }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed || gen != javDbPrefetchGen) return@runOnUiThread
                if (!crossSiteCode.equals(code, ignoreCase = true)) return@runOnUiThread
                if (bundle?.detail != null) {
                    javDbReviewCountForCode = code to bundle.reviewBadgeText()
                    updateJavDbReviewBadgeUi()
                }
            }
        }
    }

    private fun isCrossSiteSupportedPage(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host.orEmpty().lowercase(Locale.ROOT) }
            .getOrDefault("")
        return host == "javdb.com" || host.endsWith(".javdb.com") ||
            host == "javtrailers.com" || host.endsWith(".javtrailers.com") ||
            host == "javhdporn.net" || host.endsWith(".javhdporn.net") ||
            host.contains("missav.") || host == "jable.tv" || host.endsWith(".jable.tv") ||
            host == "avjoy.me" || host.endsWith(".avjoy.me") ||
            host == "pigav.ws" || host.endsWith(".pigav.ws") ||
            host == "avtoday.io" || host.endsWith(".avtoday.io") ||
            host == "7mmtv.sx" || host.endsWith(".7mmtv.sx") ||
            host.matches(Regex("7tv\\d*\\.com")) || host.endsWith(".7tv.com") ||
            host == "avple.tv" || host.endsWith(".avple.tv") ||
            host == "whos.tv" || host.endsWith(".whos.tv") || AdditionalSiteMedia.isPage(url)
    }

    private fun updateCopyPageUrlVisibility() {
        if (!::btnCopyPageUrl.isInitialized || !::webView.isInitialized) return
        btnCopyPageUrl.visibility = if (customView == null && !isStripchatOverlayActive &&
            PageUrlClipboard.copyableUrl(webView.url) != null) View.VISIBLE else View.GONE
    }

    private fun copyCurrentPageUrl() {
        // Query WebView on click so redirects and client-side history are reflected immediately.
        val url = PageUrlClipboard.copyableUrl(webView.url)
        if (url == null) {
            Toast.makeText(this, LanguageManager.text(this, "目前沒有可複製的網頁網址", "No page URL to copy"), Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("URL", url))
        Toast.makeText(this, LanguageManager.text(this, "已複製網址", "URL copied"), Toast.LENGTH_SHORT).show()
    }

    private fun updateCrossSiteCode(rawCode: String?) {
        val normalized = rawCode.orEmpty().trim().uppercase(Locale.ROOT)
        val valid = normalized.matches(Regex("[A-Z0-9]{2,10}(?:-[A-Z0-9]{1,10})+")) &&
            normalized.length <= 40 && isCrossSiteSupportedPage(currentPageUrl)
        if (!valid) {
            crossSiteCode = null
            javDbPrefetchGen++
            javDbReviewCountForCode = null
            btnCrossSiteSearch.contentDescription = "統一跨站搜尋"
            updateCrossSiteSearchButtonVisibility()
            return
        }

        val changed = !crossSiteCode.equals(normalized, ignoreCase = true)
        crossSiteCode = normalized
        btnCrossSiteSearch.contentDescription = "跨站搜尋 $normalized"
        updateCrossSiteSearchButtonVisibility()
        if (changed) {
            prefetchJavDbReviewCount(normalized)
        }
    }

    private fun clearCrossSiteCode() {
        crossSiteCode = null
        javDbPrefetchGen++
        javDbReviewCountForCode = null
        updateCrossSiteSearchButtonVisibility()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)


    /** 將舊的九個按鈕入口改為統一抓取結果頁。 */
    private fun showCrossSiteSearchSheet() {
        val code = crossSiteCode.orEmpty()
        startActivity(Intent(this, UnifiedSearchActivity::class.java).apply {
            putExtra(UnifiedSearchActivity.EXTRA_QUERY, code)
            putExtra(UnifiedSearchActivity.EXTRA_FORCE_CODE, code.isNotBlank())
        })
    }
    
    private fun setupSettingsButton() {
        btnSettings.setOnClickListener {
            val intent = Intent(this, SettingsActivity::class.java)
            startActivity(intent)
        }
    }

    private fun setupDownloadsButton() {
        btnDownloads.setOnClickListener {
            startActivity(Intent(this, DownloadsActivity::class.java))
        }
    }

    private fun startLoadTimeout() {
        // Cancel any existing timeout
        cancelLoadTimeout()
        val generation = timeoutGeneration
        
        // Initialize handler if needed
        if (timeoutHandler == null) {
            timeoutHandler = android.os.Handler(android.os.Looper.getMainLooper())
        }
        
        // Create and schedule timeout runnable
        timeoutRunnable = Runnable {
            if (generation != timeoutGeneration || !LifecycleDialog.canShow(this)) return@Runnable
            LocalErrorDiagnostics.record("page_load_timeout")
            android.util.Log.w("JAVBrowser", "[TIMEOUT] Page load timeout after ${TIMEOUT_DURATION}ms")
            
            runOnUiThread {
                progressBar.visibility = View.GONE
                
                val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Connection Timeout")
                    .setMessage("Page load took too long.\n\nSuggestions:\n• Check your internet connection\n• Switch between WiFi/4G\n• Tap Retry")
                    .setPositiveButton("Retry") { _, _ ->
                        webView.reload()
                    }
                    .setNegativeButton("Go Home") { _, _ ->
                        loadLandingPage()
                    }
                    .setNeutralButton("Cancel", null)
                    .create()
                val session = LifecycleDialog(this, dialog)
                loadTimeoutDialog = session
                session.show()
            }
        }
        
        timeoutHandler?.postDelayed(timeoutRunnable!!, TIMEOUT_DURATION)
    }
    
    private fun cancelLoadTimeout() {
        timeoutGeneration++
        loadTimeoutDialog?.close(false)
        loadTimeoutDialog = null
        timeoutRunnable?.let {
            timeoutHandler?.removeCallbacks(it)
            timeoutRunnable = null
        }
    }
    
    private fun getErrorPageHtml(errorDescription: String, failingUrl: String): String {
        return """
            <!DOCTYPE html>
            <html>
            <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <style>
                    body {
                        background-color: #1A1419;
                        color: #FFF5F8;
                        font-family: Arial, sans-serif;
                        text-align: center;
                        padding: 40px 20px;
                        margin: 0;
                    }
                    .error-icon {
                        font-size: 80px;
                        margin-bottom: 20px;
                    }
                    h1 {
                        color: #FF8A9B;
                        margin-bottom: 15px;
                    }
                    p {
                        color: #E2CCD5;
                        line-height: 1.6;
                        margin-bottom: 10px;
                    }
                    .url {
                        background-color: #251C23;
                        padding: 10px;
                        border-radius: 10px;
                        word-break: break-all;
                        margin: 20px 0;
                        font-size: 14px;
                        color: #BFA6B2;
                    }
                    .button {
                        display: inline-block;
                        background-color: #F48FB1;
                        color: #2B1420;
                        padding: 12px 30px;
                        margin: 10px 5px;
                        border-radius: 12px;
                        text-decoration: none;
                        font-weight: bold;
                    }
                    .button:active {
                        background-color: #F8BBD0;
                    }
                    .suggestions {
                        text-align: left;
                        max-width: 400px;
                        margin: 30px auto;
                        background-color: #251C23;
                        padding: 20px;
                        border-radius: 14px;
                    }
                    .suggestions h3 {
                        color: #F48FB1;
                        margin-top: 0;
                    }
                    .suggestions li {
                        margin: 10px 0;
                        color: #E2CCD5;
                    }
                </style>
            </head>
            <body>
                <div class="error-icon">⚠️</div>
                <h1>無法載入頁面</h1>
                <p>$errorDescription</p>
                <div class="url">$failingUrl</div>
                
                <div class="suggestions">
                    <h3>💡 建議解決方式：</h3>
                    <ul>
                        <li>檢查網路連線是否正常</li>
                        <li>嘗試切換 WiFi 和行動數據</li>
                        <li>重新整理頁面</li>
                        <li>稍後再試</li>
                    </ul>
                </div>

                <a href="javascript:location.reload();" class="button">🔄 重新載入</a>
                <br><br>
                <a href="javascript:Android.loadLandingPage();" class="button" style="background-color: #333; color: white; border: 1px solid #555;">🏠 返回首頁</a>
                
                <script>
                    // Ensure Android interface exists for the back button
                    if (typeof Android === 'undefined') {
                        Android = {
                            loadLandingPage: function() { window.history.back(); }
                        };
                    }
                </script>
            </body>
            </html>
        """.trimIndent()
    }
    
    private fun showHelpDialog() {
        val message = """
        
            JAV Browser - Video Player & Downloader
            
            🎬 Features:
            • Auto-detect m3u8 video streams
            • Play externally (VLC, MX Player)
            • Download support
            • Ad blocking
            • Favorites system
            
            📱 Recommended Players:
            • VLC Media Player
            • MX Player
            • KM Player
            
            💾 Recommended Downloader:
            Lj Video Downloader (m3u8, mp4, mpd)
            
            💡 Tip:
            Ad-free MOD versions of Lj Downloader are available online.
        """.trimIndent()
        
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("❓ Help")
            .setMessage(message)
            .setPositiveButton("Close", null)
            .show()
    }

    override fun onDestroy() {
        playbackDebugDialog?.dismiss()
        playbackDebugDialog = null
        cancelPendingFileChooser()
        supjavMediaResolver.close()
        clearBlockedPopupViews()
        // 取消註冊書籤頁 URL 廣播接收器
        androidx.localbroadcastmanager.content.LocalBroadcastManager.getInstance(this)
            .unregisterReceiver(favUrlReceiver)
        runCatching { unregisterReceiver(stripchatRecordingReceiver) }
        cancelLoadTimeout()
        videoProxyServer?.stop()
        videoProxyServer = null
        dismissStripchatPrivacyShield()
        stopStripchatRecordingStatusMonitor()
        stripchatRecordingStatusExecutor.shutdownNow()
        runCatching { javDbPrefetchExecutor.shutdownNow() }
        stopService(Intent(this, StripchatPrivacyKeepAliveService::class.java))
        super.onDestroy()
    }
}
