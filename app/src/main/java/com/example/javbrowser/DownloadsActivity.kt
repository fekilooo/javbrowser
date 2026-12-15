package com.example.javbrowser

import android.Manifest
import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.bumptech.glide.signature.ObjectKey
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.IntentSenderRequest
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class DownloadsActivity : LocalizedActivity() {

    companion object {
        private const val PREFS_UI = "downloads_ui_prefs"
        private const val KEY_IS_GALLERY_MODE = "is_gallery_mode"
        private const val KEY_SHOW_GALLERY_CAPTIONS = "show_gallery_captions"
        private const val VIEW_TYPE_GALLERY = 1
        private const val VIEW_TYPE_LIST = 2
    }

    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: DownloadsAdapter
    private lateinit var storageHeaderAdapter: StorageHeaderAdapter
    private lateinit var emptyView: TextView
    private lateinit var tvTitle: TextView
    private lateinit var btnToggleCaptions: Button
    private lateinit var btnSelectMode: com.google.android.material.button.MaterialButton
    private lateinit var btnToggleViewMode: com.google.android.material.button.MaterialButton
    private lateinit var llSelectionBar: LinearLayout
    private lateinit var btnSelectCancel: Button
    private lateinit var btnSelectAll: Button
    private lateinit var btnDeleteSelected: Button
    private var isGalleryMode: Boolean = true
    private var showGalleryCaptions: Boolean = true
    private var isSelectionMode: Boolean = false
    private val selectedIds = linkedSetOf<String>()
    private var currentRecords: List<VideoDownloadRecord> = emptyList()
    private val scanExecutor = Executors.newSingleThreadExecutor()
    private val isScanning = AtomicBoolean(false)
    private var pendingMediaDelete: Pair<VideoDownloadRecord, Uri>? = null
    private var pendingBatchMediaDelete: List<Pair<VideoDownloadRecord, Uri>> = emptyList()

    private val changeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refresh()
        }
    }

    private val chooseFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            val folderName = DocumentFile.fromTreeUri(this, uri)?.name ?: uri.lastPathSegment ?: "自訂資料夾"
            DownloadRepository.setStorageTree(this, uri, "自訂：$folderName")
            refresh()
            scanLocalFiles()
            Toast.makeText(this, LanguageManager.text(this, "下載位置已更新", "Download location updated"), Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(this, LanguageManager.text(this, "無法取得資料夾寫入權限", "Unable to access the selected folder"), Toast.LENGTH_LONG).show()
        }
    }

    private val importVideos = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        importVideoUris(uris, persistPermission = true)
    }

    private val requestVideoPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        scanLocalFiles(showToast = true)
        if (!LocalVideoRepository.hasVideoLibraryAccess(this)) {
            Toast.makeText(
                this,
                LanguageManager.text(
                    this,
                    "未取得影片權限，只能顯示 App 自己建立或手動匯入的影片",
                    "Video access was not granted; only app-created or manually imported videos are available"
                ),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val requestMediaDelete = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val pending = pendingMediaDelete ?: return@registerForActivityResult
        pendingMediaDelete = null
        if (result.resultCode == Activity.RESULT_OK) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                finishDeleteRecord(pending.first)
            } else {
                // Android 10 grants permission; the app must retry the actual deletion.
                deleteContentUri(pending.first, pending.second)
            }
        } else {
            showDeleteFailure(
                "未取得系統刪除授權，影片和紀錄都保留。",
                "System deletion was not approved; the video and its record were kept."
            )
        }
    }

    private val requestBatchMediaDelete = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val pending = pendingBatchMediaDelete
        pendingBatchMediaDelete = emptyList()
        if (pending.isEmpty()) return@registerForActivityResult
        if (result.resultCode == Activity.RESULT_OK) {
            var deletedCount = 0
            pending.forEach { (record, uri) ->
                val removed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    true
                } else {
                    tryDeleteUriSilently(uri)
                }
                if (removed) {
                    DownloadRepository.remove(this, record.id)
                    deletedCount++
                }
            }
            if (isSelectionMode) exitSelectionMode()
            refresh()
            if (deletedCount > 0) {
                Toast.makeText(
                    this,
                    LanguageManager.text(this, "已刪除 $deletedCount 個項目", "Deleted $deletedCount items"),
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                showDeleteFailure(
                    "部分檔案無法刪除，紀錄已保留。",
                    "Some files could not be deleted; records were kept."
                )
            }
        } else {
            refresh()
            showDeleteFailure(
                "未取得系統刪除授權，剩餘影片與紀錄已保留。",
                "System deletion was not approved; remaining videos and records were kept."
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (PrivacySettings(this).isScreenSecure) {
            window.setFlags(
                android.view.WindowManager.LayoutParams.FLAG_SECURE,
                android.view.WindowManager.LayoutParams.FLAG_SECURE
            )
        }
        setContentView(R.layout.activity_downloads)

        val uiPrefs = getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
        isGalleryMode = uiPrefs.getBoolean(KEY_IS_GALLERY_MODE, true)
        showGalleryCaptions = uiPrefs.getBoolean(KEY_SHOW_GALLERY_CAPTIONS, true)

        emptyView = findViewById(R.id.tv_downloads_empty)
        tvTitle = findViewById(R.id.tv_downloads_title)
        btnToggleCaptions = findViewById(R.id.btn_toggle_captions)
        btnSelectMode = findViewById(R.id.btn_downloads_select)
        btnToggleViewMode = findViewById(R.id.btn_toggle_view_mode)
        recyclerView = findViewById(R.id.rv_downloads)
        llSelectionBar = findViewById(R.id.ll_downloads_selection_bar)
        btnSelectCancel = findViewById(R.id.btn_dl_select_cancel)
        btnSelectAll = findViewById(R.id.btn_dl_select_all)
        btnDeleteSelected = findViewById(R.id.btn_dl_delete_selected)

        storageHeaderAdapter = StorageHeaderAdapter(
            onChooseFolder = {
                chooseFolder.launch(DownloadRepository.storageTreeUri(this))
            },
            onImportFiles = {
                importVideos.launch(arrayOf("video/*"))
            },
            onResetFolder = {
                DownloadRepository.setStorageTree(this, null, null)
                refresh()
                scanLocalFiles()
                Toast.makeText(
                    this,
                    LanguageManager.text(this, "已恢復系統下載資料夾", "Default download folder restored"),
                    Toast.LENGTH_SHORT
                ).show()
            },
            onOpenPcLibrary = {
                startActivity(Intent(this@DownloadsActivity, PcRecordingLibraryActivity::class.java))
            },
            onRebuildThumbnails = {
                rebuildAllThumbnails()
            }
        )
        adapter = DownloadsAdapter(
            onOpen = ::openDownload,
            onCancel = ::cancelDownload,
            onRetry = ::retryDownload,
            onDelete = ::confirmDelete,
            onShowItemMenu = ::showItemActionDialog,
            onToggleSelect = ::toggleSelection
        ).apply {
            isGalleryMode = this@DownloadsActivity.isGalleryMode
            showGalleryCaptions = this@DownloadsActivity.showGalleryCaptions
            isSelectionMode = this@DownloadsActivity.isSelectionMode
            selectedIds = this@DownloadsActivity.selectedIds
        }
        recyclerView.adapter = ConcatAdapter(storageHeaderAdapter, adapter)
        applyDisplayMode()

        findViewById<Button>(R.id.btn_downloads_back).setOnClickListener {
            if (isSelectionMode) exitSelectionMode() else finish()
        }
        findViewById<android.widget.ImageButton>(R.id.btn_download_player_settings).apply {
            contentDescription = LanguageManager.text(this@DownloadsActivity, "播放器設定", "Player settings")
            androidx.appcompat.widget.TooltipCompat.setTooltipText(this, contentDescription)
            setOnClickListener { LocalVideoPlayback.showPlayerSettings(this@DownloadsActivity) }
        }
        btnToggleCaptions.setOnClickListener {
            showGalleryCaptions = !showGalleryCaptions
            uiPrefs.edit().putBoolean(KEY_SHOW_GALLERY_CAPTIONS, showGalleryCaptions).apply()
            adapter.showGalleryCaptions = showGalleryCaptions
            adapter.notifyDataSetChanged()
            updateModeToolbarButtons()
        }
        btnSelectMode.setOnClickListener {
            if (isSelectionMode) exitSelectionMode() else enterSelectionMode()
        }
        btnSelectCancel.setOnClickListener { exitSelectionMode() }
        btnSelectAll.setOnClickListener {
            if (currentRecords.isNotEmpty() && selectedIds.size == currentRecords.size) {
                selectedIds.clear()
            } else {
                selectedIds.clear()
                currentRecords.forEach { selectedIds.add(it.id) }
            }
            adapter.notifyDataSetChanged()
            updateSelectionBar()
        }
        btnDeleteSelected.setOnClickListener { confirmDeleteSelected() }
        btnToggleViewMode.setOnClickListener {
            isGalleryMode = !isGalleryMode
            uiPrefs.edit().putBoolean(KEY_IS_GALLERY_MODE, isGalleryMode).apply()
            adapter.isGalleryMode = isGalleryMode
            applyDisplayMode()
        }
        findViewById<Button>(R.id.btn_clear_download_records).setOnClickListener {
            requestVideoAccessAndScan(showToast = true)
        }
        applyEnglishCompactLayout()
        refresh()
        requestVideoAccessAndScan()
        handleIncomingVideoIntent(intent)
    }

    private fun applyDisplayMode() {
        if (isGalleryMode) {
            val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val spanCount = if (isLandscape) 5 else 3
            val grid = GridLayoutManager(this, spanCount)
            grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int = if (position == 0) spanCount else 1
            }
            recyclerView.layoutManager = grid
        } else {
            recyclerView.layoutManager = LinearLayoutManager(this)
        }
        adapter.notifyDataSetChanged()
        updateModeToolbarButtons()
    }

    private fun updateModeToolbarButtons() {
        tvTitle.text = if (isGalleryMode) {
            LanguageManager.text(this, "下載相簿", "Album")
        } else {
            LanguageManager.text(this, "下載管理", "Downloads")
        }
        btnToggleViewMode.text = ""
        btnToggleViewMode.setIconResource(
            if (isGalleryMode) R.drawable.ic_nav_list else R.drawable.ic_nav_multi_grid
        )
        btnToggleCaptions.visibility = if (isGalleryMode) View.VISIBLE else View.GONE
        btnSelectMode.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (isSelectionMode) "#E05A6D" else "#332631")
        )
        if (showGalleryCaptions) {
            btnToggleCaptions.text = LanguageManager.text(this, "🏷 標題", "🏷 Titles")
            btnToggleCaptions.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#D85A87"))
        } else {
            btnToggleCaptions.text = LanguageManager.text(this, "純圖", "Clean")
            btnToggleCaptions.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#4A3846"))
        }
    }

    private fun enterSelectionMode(initialId: String? = null) {
        isSelectionMode = true
        selectedIds.clear()
        if (!initialId.isNullOrBlank()) {
            selectedIds.add(initialId)
        }
        adapter.isSelectionMode = true
        llSelectionBar.visibility = View.VISIBLE
        updateModeToolbarButtons()
        updateSelectionBar()
        adapter.notifyDataSetChanged()
    }

    private fun exitSelectionMode() {
        isSelectionMode = false
        selectedIds.clear()
        adapter.isSelectionMode = false
        llSelectionBar.visibility = View.GONE
        updateModeToolbarButtons()
        adapter.notifyDataSetChanged()
    }

    private fun toggleSelection(record: VideoDownloadRecord) {
        if (!isSelectionMode) return
        if (!selectedIds.add(record.id)) {
            selectedIds.remove(record.id)
        }
        updateSelectionBar()
        adapter.notifyDataSetChanged()
    }

    private fun updateSelectionBar() {
        val total = currentRecords.size
        btnSelectAll.text = if (total > 0 && selectedIds.size == total) {
            LanguageManager.text(this, "取消全選", "Unselect all")
        } else {
            LanguageManager.text(this, "全選", "Select all")
        }
        btnDeleteSelected.text = LanguageManager.text(
            this,
            "🗑 刪除(${selectedIds.size})",
            "🗑 Delete(${selectedIds.size})"
        )
        btnSelectCancel.text = LanguageManager.text(this, "取消", "Cancel")
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (isSelectionMode) {
            exitSelectionMode()
            return
        }
        super.onBackPressed()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingVideoIntent(intent)
    }

    private fun applyEnglishCompactLayout() {
        if (!LanguageManager.isEnglish(this)) return
        tvTitle.textSize = 15f
        listOf(
            R.id.btn_downloads_back,
            R.id.btn_toggle_captions,
            R.id.btn_downloads_select,
            R.id.btn_toggle_view_mode,
            R.id.btn_clear_download_records
        ).forEach { id -> compactButton(findViewById(id), 11f) }
    }

    private fun compactButton(button: Button, textSize: Float) {
        val horizontal = (10 * resources.displayMetrics.density).toInt()
        val height = (40 * resources.displayMetrics.density).toInt()
        button.isAllCaps = false
        button.textSize = textSize
        button.minWidth = 0
        button.minimumWidth = 0
        button.minHeight = 0
        button.minimumHeight = 0
        button.layoutParams = button.layoutParams.apply { this.height = height }
        button.setPadding(horizontal, 0, horizontal, 0)
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            changeReceiver,
            IntentFilter(DownloadRepository.ACTION_DOWNLOADS_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        refresh()
    }

    override fun onStop() {
        runCatching { unregisterReceiver(changeReceiver) }
        super.onStop()
    }

    override fun onDestroy() {
        scanExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun refresh() {
        val records = DownloadRepository.list(this)
        currentRecords = records
        val validIds = records.mapTo(HashSet(records.size)) { it.id }
        selectedIds.retainAll(validIds)
        adapter.submit(records, FavoritesManager(this).getFavorites())
        emptyView.visibility = if (records.isEmpty()) View.VISIBLE else View.GONE
        if (isSelectionMode) {
            updateSelectionBar()
        }
        updateStorageSummary(records)
    }

    private fun updateStorageSummary(records: List<VideoDownloadRecord>) {
        val localFiles = records
            .filter { it.fileSizeBytes > 0L || !it.fileUri.isNullOrBlank() }
            .distinctBy { it.fileUri ?: it.fileName ?: it.id }
        val filesBytes = localFiles.sumOf { record ->
            record.fileSizeBytes.takeIf { it > 0L }
                ?: record.fileUri?.let { uri ->
                    runCatching { LocalVideoRepository.querySize(this, Uri.parse(uri)) }.getOrDefault(0L)
                }
                ?: 0L
        }
        val storage = StatFs(Environment.getExternalStorageDirectory().absolutePath)
        val totalBytes = storage.totalBytes.coerceAtLeast(0L)
        val availableBytes = storage.availableBytes.coerceAtLeast(0L)
        val usagePercent = if (totalBytes > 0L) filesBytes * 100.0 / totalBytes else 0.0

        val percentLabel = String.format(Locale.US, "%.2f%%", usagePercent)
        storageHeaderAdapter.submit(
            StorageHeaderUi(
                location = LanguageManager.storageLocation(
                    this,
                    DownloadRepository.storageDisplayName(this)
                ),
                files = LanguageManager.text(
                    this,
                    "${localFiles.size} 部 · ${formatStorageSize(filesBytes)} · 剩餘 ${formatStorageSize(availableBytes)}",
                    "${localFiles.size} videos · ${formatStorageSize(filesBytes)} · Free ${formatStorageSize(availableBytes)}"
                ),
                phoneFree = LanguageManager.text(
                    this,
                    "手機總容量 ${formatStorageSize(totalBytes)} · 剩餘 ${formatStorageSize(availableBytes)} · 刪除可釋放 ${formatStorageSize(filesBytes)}",
                    "Phone ${formatStorageSize(totalBytes)} · Free ${formatStorageSize(availableBytes)} · Delete to free ${formatStorageSize(filesBytes)}"
                ),
                usageProgress = (usagePercent * 10.0).toInt().coerceIn(0, 1000)
            )
        )
    }

    private fun formatStorageSize(bytes: Long): String {
        val safeBytes = bytes.coerceAtLeast(0L)
        val gib = safeBytes / (1024.0 * 1024.0 * 1024.0)
        return if (safeBytes >= 1024L * 1024L * 1024L) {
            String.format(Locale.US, "%.2f GB", gib)
        } else {
            String.format(Locale.US, "%.1f MB", safeBytes / (1024.0 * 1024.0))
        }
    }

    private fun scanLocalFiles(showToast: Boolean = false) {
        if (!isScanning.compareAndSet(false, true)) return
        scanExecutor.execute {
            try {
                val files = LocalVideoRepository.scan(this)
                DownloadRepository.syncLocalFiles(
                    this,
                    files,
                    markMissing = true,
                    pruneUnmanaged = true
                )
                if (!isDestroyed) {
                    runOnUiThread {
                        refresh()
                        if (showToast) {
                            Toast.makeText(this, LanguageManager.text(this, "已找到 ${files.size} 個本地影片", "Found ${files.size} local videos"), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } finally {
                isScanning.set(false)
            }
        }
    }

    private fun requestVideoAccessAndScan(showToast: Boolean = false) {
        if (LocalVideoRepository.hasVideoLibraryAccess(this) || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            scanLocalFiles(showToast)
            return
        }
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        requestVideoPermission.launch(permission)
    }

    @Suppress("DEPRECATION")
    private fun handleIncomingVideoIntent(incoming: Intent?) {
        if (incoming == null) return
        val uris = when (incoming.action) {
            Intent.ACTION_VIEW -> listOfNotNull(incoming.data)
            Intent.ACTION_SEND -> listOfNotNull(incoming.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
            Intent.ACTION_SEND_MULTIPLE -> incoming
                .getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                .orEmpty()
            else -> emptyList()
        }
        if (uris.isEmpty()) return
        importVideoUris(
            uris,
            persistPermission = incoming.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0
        )
        incoming.action = null
    }

    private fun importVideoUris(uris: Collection<Uri>, persistPermission: Boolean) {
        val uniqueUris = uris.distinctBy(Uri::toString)
        if (uniqueUris.isEmpty()) return
        if (persistPermission) {
            uniqueUris.forEach { uri ->
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
        }
        scanExecutor.execute {
            val files = LocalVideoRepository.importUris(this, uniqueUris)
            if (files.isNotEmpty()) DownloadRepository.syncLocalFiles(this, files)
            if (!isDestroyed) {
                runOnUiThread {
                    refresh()
                    val message = if (files.isNotEmpty()) {
                        LanguageManager.text(
                            this,
                            "已匯入 ${files.size} 個影片",
                            "Imported ${files.size} videos"
                        )
                    } else {
                        LanguageManager.text(
                            this,
                            "無法讀取影片；超級保密櫃內的檔案無法匯入",
                            "Unable to read the videos; files in Super Vault cannot be imported"
                        )
                    }
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun openDownload(record: VideoDownloadRecord) {
        val uri = record.fileUri?.let(Uri::parse) ?: return
        LocalVideoPlayback.openDownload(this, uri, record.fileName ?: record.title)
    }

    private fun cancelDownload(record: VideoDownloadRecord) {
        val intent = Intent(this, VideoDownloadService::class.java).apply {
            action = VideoDownloadService.ACTION_CANCEL
            putExtra(VideoDownloadService.EXTRA_DOWNLOAD_ID, record.id)
        }
        startService(intent)
    }

    private fun retryDownload(record: VideoDownloadRecord) {
        if (DownloadRepository.canRepairSubtitles(record)) {
            val intent = Intent(this, VideoDownloadService::class.java).apply {
                action = VideoDownloadService.ACTION_EMBED_SUBTITLES
                putExtra(VideoDownloadService.EXTRA_URL, record.sourceUrl)
                putExtra(VideoDownloadService.EXTRA_DOWNLOAD_ID, record.id)
                putExtra(VideoDownloadService.EXTRA_SUBTITLE_SOURCES, record.subtitleSources)
            }
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, LanguageManager.text(this, "已加入字幕補入佇列", "Subtitle embedding queued"), Toast.LENGTH_SHORT).show()
            return
        }
        if (record.status == DownloadRepository.STATUS_DOWNLOADING ||
            record.status == DownloadRepository.STATUS_PENDING
        ) {
            cancelDownload(record)
        }
        val cookieManager = android.webkit.CookieManager.getInstance()
        val cookieCandidates = listOf(record.cookieSourceUrl, record.sourceUrl, record.referer)
            .filter { it.isNotBlank() }
            .distinct()
        val cookieMatch = cookieCandidates.firstNotNullOfOrNull { url ->
            cookieManager.getCookie(url)?.takeIf { it.isNotBlank() }?.let { url to it }
        }
        val cookieSourceUrl = cookieMatch?.first ?: record.cookieSourceUrl
        val cookies = cookieMatch?.second.orEmpty()
        val retryRecord = DownloadRepository.create(
            this,
            record.title,
            record.sourceUrl,
            record.referer,
            cookieSourceUrl
        )
        DownloadRepository.remove(this, record.id)
        val intent = Intent(this, VideoDownloadService::class.java).apply {
            action = VideoDownloadService.ACTION_START
            putExtra(VideoDownloadService.EXTRA_URL, record.sourceUrl)
            putExtra(VideoDownloadService.EXTRA_REFERER, record.referer)
            putExtra(VideoDownloadService.EXTRA_COOKIES, cookies)
            putExtra(VideoDownloadService.EXTRA_COOKIE_SOURCE_URL, cookieSourceUrl)
            putExtra(VideoDownloadService.EXTRA_FILE_NAME, record.title)
            putExtra(VideoDownloadService.EXTRA_DOWNLOAD_ID, retryRecord.id)
            putExtra(VideoDownloadService.EXTRA_SUBTITLE_SOURCES, record.subtitleSources)
        }
        ContextCompat.startForegroundService(this, intent)
        Toast.makeText(this, LanguageManager.text(this, "已重新加入下載", "Added to download queue again"), Toast.LENGTH_SHORT).show()
    }

    private fun showItemActionDialog(record: VideoDownloadRecord) {
        val displayName = (record.fileName ?: record.title).substringBeforeLast('.')
        val canOpen = record.status == DownloadRepository.STATUS_COMPLETED && !record.fileUri.isNullOrBlank()
        val canCancel = record.status == DownloadRepository.STATUS_PENDING ||
            record.status == DownloadRepository.STATUS_DOWNLOADING
        val canRetry = DownloadRepository.canRepairSubtitles(record) || (
            record.sourceUrl.isNotBlank() && (
                record.status == DownloadRepository.STATUS_FAILED ||
                    record.status == DownloadRepository.STATUS_CANCELED ||
                    record.status == DownloadRepository.STATUS_DOWNLOADING
                )
            )
        val retryLabel = when {
            DownloadRepository.canRepairSubtitles(record) && record.message == "下載完成（已內嵌字幕）" ->
                LanguageManager.text(this, "🔧 修復封裝", "🔧 Repair packaging")
            DownloadRepository.canRepairSubtitles(record) ->
                LanguageManager.text(this, "💬 補字幕", "💬 Add subtitles")
            record.status == DownloadRepository.STATUS_DOWNLOADING ->
                LanguageManager.text(this, "↻ 重連下載", "↻ Reconnect")
            else ->
                LanguageManager.text(this, "↻ 接續下載", "↻ Resume")
        }
        val deleteLabel = when {
            canCancel -> LanguageManager.text(this, "🗑 中止並刪除", "🗑 Abort & delete")
            record.status == DownloadRepository.STATUS_COMPLETED && record.fileUri != null ->
                LanguageManager.text(this, "🗑 刪除影片檔案", "🗑 Delete video")
            else -> LanguageManager.text(this, "🗑 刪除紀錄", "🗑 Delete record")
        }

        val options = mutableListOf<RoseDialogHelper.RoseAction>()
        if (canOpen) {
            options.add(
                RoseDialogHelper.RoseAction(
                    label = LanguageManager.text(this, "▶ 播放影片", "▶ Play video"),
                    isPrimary = true
                ) { openDownload(record) }
            )
            options.add(
                RoseDialogHelper.RoseAction(
                    label = LanguageManager.text(this, "🖼 重新擷取縮圖", "🖼 Rebuild thumbnail")
                ) { forceRebuildThumbnail(record) }
            )
        }
        if (canCancel) {
            options.add(
                RoseDialogHelper.RoseAction(
                    label = LanguageManager.text(this, "⏹ 取消下載", "⏹ Cancel download")
                ) { cancelDownload(record) }
            )
        }
        if (canRetry) {
            options.add(
                RoseDialogHelper.RoseAction(
                    label = retryLabel,
                    isPrimary = !canOpen
                ) { retryDownload(record) }
            )
        }
        options.add(
            RoseDialogHelper.RoseAction(
                label = LanguageManager.text(this, "☑ 批量選取刪除", "☑ Batch select")
            ) { enterSelectionMode(record.id) }
        )
        options.add(
            RoseDialogHelper.RoseAction(
                label = deleteLabel,
                isDestructive = true
            ) { confirmDelete(record) }
        )
        options.add(
            RoseDialogHelper.RoseAction(
                label = LanguageManager.text(this, "ℹ 詳細資訊", "ℹ Details")
            ) { showItemDetailsDialog(record) }
        )

        val sizeBytes = record.fileSizeBytes.takeIf { it > 0L } ?: 0L
        val statusMsg = LanguageManager.downloadMessage(this, record.message)
        val subtitle = listOfNotNull(
            if (sizeBytes > 0L) formatStorageSize(sizeBytes) else null,
            statusMsg.takeIf { it.isNotBlank() }
        ).joinToString(" · ").takeIf { it.isNotBlank() }

        RoseDialogHelper.showActionMenu(
            context = this,
            title = displayName.ifBlank { record.title },
            subtitle = subtitle,
            actions = options,
            cancelText = LanguageManager.text(this, "關閉", "Close")
        )
    }

    private fun showItemDetailsDialog(record: VideoDownloadRecord) {
        val displayedSize = record.fileSizeBytes.takeIf { it > 0L }
            ?: record.fileUri?.let { uri ->
                runCatching { LocalVideoRepository.querySize(this, Uri.parse(uri)) }.getOrDefault(0L)
            }
            ?: 0L
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(record.createdAt))
        val sizeStr = if (displayedSize > 0L) formatStorageSize(displayedSize) else "未知"
        val message = buildString {
            appendLine("檔名：${record.fileName ?: record.title}")
            appendLine("大小：$sizeStr")
            appendLine("時間：$time")
            appendLine("位置：${LanguageManager.storageLocation(this@DownloadsActivity, record.storageLocation)}")
            if (record.message.isNotBlank()) {
                append("狀態：${LanguageManager.downloadMessage(this@DownloadsActivity, record.message)}")
            }
        }.trim()
        val dialog = AlertDialog.Builder(this)
            .setTitle(LanguageManager.text(this, "影片詳情", "Video Details"))
            .setMessage(message)
            .setPositiveButton(LanguageManager.text(this, "確定", "OK"), null)
            .create()
        dialog.show()
        RoseDialogHelper.styleAlertDialog(dialog)
    }

    private fun rebuildAllThumbnails() {
        LocalVideoThumbnailCache.clearAll(this)
        Glide.get(this).clearMemory()
        adapter.notifyDataSetChanged()
        Toast.makeText(
            this,
            LanguageManager.text(this, "正在背景補救與重建影片縮圖…", "Rebuilding video thumbnails in background..."),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun forceRebuildThumbnail(record: VideoDownloadRecord) {
        val uri = record.fileUri?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return
        val size = record.fileSizeBytes.takeIf { it > 0L }
            ?: runCatching { LocalVideoRepository.querySize(this, uri) }.getOrDefault(0L)
        Toast.makeText(
            this,
            LanguageManager.text(this, "正在重新擷取縮圖…", "Rebuilding thumbnail..."),
            Toast.LENGTH_SHORT
        ).show()
        LocalVideoThumbnailCache.extractAsync(this, uri, size, force = true) { file ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (file != null) {
                    Glide.get(this).clearMemory()
                    adapter.notifyDataSetChanged()
                    Toast.makeText(
                        this,
                        LanguageManager.text(this, "縮圖已更新", "Thumbnail updated"),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(
                        this,
                        LanguageManager.text(this, "無法從此影片擷取畫面", "Unable to extract video frame"),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun confirmDelete(record: VideoDownloadRecord) {
        val isInProgress = record.status == DownloadRepository.STATUS_PENDING ||
            record.status == DownloadRepository.STATUS_DOWNLOADING
        if (isInProgress) {
            RoseDialogHelper.showConfirm(
                context = this,
                title = LanguageManager.text(this, "中止並刪除任務", "Abort & Delete"),
                message = LanguageManager.text(
                    this,
                    "將中止目前的錄影／背景封裝／下載任務，並清理相關檔案與紀錄。",
                    "Abort the active recording/packaging/download task and remove its files and record?"
                ),
                positiveText = LanguageManager.text(this, "刪除", "Delete"),
                negativeText = LanguageManager.text(this, "取消", "Cancel"),
                isDestructive = true
            ) {
                deleteRecordsBatch(listOf(record))
            }
            return
        }
        val deleteFile = record.status == DownloadRepository.STATUS_COMPLETED && record.fileUri != null
        RoseDialogHelper.showConfirm(
            context = this,
            title = LanguageManager.text(this, if (deleteFile) "刪除影片" else "刪除紀錄", if (deleteFile) "Delete Video" else "Delete Record"),
            message = LanguageManager.text(
                this,
                if (deleteFile) "將刪除已下載的影片檔案與紀錄。" else "將移除此下載紀錄。",
                if (deleteFile) "Delete the video file and its record?" else "Remove this download record?"
            ),
            positiveText = LanguageManager.text(this, "刪除", "Delete"),
            negativeText = LanguageManager.text(this, "取消", "Cancel"),
            isDestructive = true
        ) {
            deleteRecord(record, deleteFile)
        }
    }

    private fun confirmDeleteSelected() {
        val targets = currentRecords.filter { selectedIds.contains(it.id) }
        if (targets.isEmpty()) {
            Toast.makeText(this, LanguageManager.text(this, "請先勾選項目", "Please select items first"), Toast.LENGTH_SHORT).show()
            return
        }
        val inProgressCount = targets.count {
            it.status == DownloadRepository.STATUS_PENDING || it.status == DownloadRepository.STATUS_DOWNLOADING
        }
        val msg = if (inProgressCount > 0) {
            LanguageManager.text(
                this,
                "確定要刪除已選的 ${targets.size} 個項目？其中包含 $inProgressCount 個錄影／封裝／下載中任務，將一併中止並清理。",
                "Delete ${targets.size} selected items? $inProgressCount active/packaging tasks will be aborted and removed."
            )
        } else {
            LanguageManager.text(
                this,
                "確定要永久刪除已選取的 ${targets.size} 個項目與影片檔案？",
                "Permanently delete ${targets.size} selected items and their video files?"
            )
        }
        RoseDialogHelper.showConfirm(
            context = this,
            title = LanguageManager.text(this, "批量刪除確認", "Confirm Batch Delete"),
            message = msg,
            positiveText = LanguageManager.text(this, "刪除", "Delete"),
            negativeText = LanguageManager.text(this, "取消", "Cancel"),
            isDestructive = true
        ) {
            deleteRecordsBatch(targets)
        }
    }

    private fun deleteRecordsBatch(targets: List<VideoDownloadRecord>) {
        if (targets.isEmpty()) return
        val needConsentList = mutableListOf<Pair<VideoDownloadRecord, Uri>>()
        var deletedNow = 0

        targets.forEach { record ->
            val isInProgress = record.status == DownloadRepository.STATUS_PENDING ||
                record.status == DownloadRepository.STATUS_DOWNLOADING
            if (isInProgress) {
                val isStripchatRec = record.sourceUrl.startsWith("stream-recording:") ||
                    record.message.contains("封裝") ||
                    record.message.contains("直錄") ||
                    record.message.contains("錄製")
                if (isStripchatRec) {
                    StripchatStreamRecordingStore.getInstance(applicationContext).cancelRecordById(record.id)
                } else {
                    cancelDownload(record)
                }
                record.fileUri?.let { uriStr ->
                    runCatching { tryDeleteUriSilently(Uri.parse(uriStr)) }
                }
                DownloadRepository.remove(this, record.id)
                deletedNow++
                return@forEach
            }

            if (record.status == DownloadRepository.STATUS_COMPLETED && !record.fileUri.isNullOrBlank()) {
                val uri = runCatching { Uri.parse(record.fileUri) }.getOrNull()
                if (uri == null || tryDeleteUriSilently(uri)) {
                    DownloadRepository.remove(this, record.id)
                    deletedNow++
                } else if (uri.scheme == "content" && isMediaStoreUri(uri)) {
                    needConsentList.add(record to uri)
                } else {
                    DownloadRepository.remove(this, record.id)
                    deletedNow++
                }
            } else {
                record.fileUri?.let { uriStr ->
                    runCatching { tryDeleteUriSilently(Uri.parse(uriStr)) }
                }
                DownloadRepository.remove(this, record.id)
                deletedNow++
            }
        }

        if (needConsentList.isNotEmpty()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val intentSender = runCatching {
                    MediaStore.createDeleteRequest(
                        contentResolver,
                        needConsentList.map { it.second }
                    ).intentSender
                }.getOrNull()
                if (intentSender != null) {
                    pendingBatchMediaDelete = needConsentList
                    requestBatchMediaDelete.launch(IntentSenderRequest.Builder(intentSender).build())
                    refresh()
                    return
                }
            }
            // Android 10 以下：若無法批量取得授權，退回第一筆授權刪除
            refresh()
            val first = needConsentList.first()
            if (!launchMediaDeleteConsent(first.first, first.second)) {
                showDeleteFailure(
                    "部分受保護影片無法刪除，已刪除 $deletedNow 個項目。",
                    "Some protected videos could not be deleted; removed $deletedNow items."
                )
            }
            return
        }

        if (isSelectionMode) exitSelectionMode()
        refresh()
        Toast.makeText(
            this,
            LanguageManager.text(this, "已刪除 $deletedNow 個項目", "Deleted $deletedNow items"),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun tryDeleteUriSilently(uri: Uri): Boolean {
        return when (uri.scheme) {
            "file" -> {
                val file = uri.path?.let { java.io.File(it) }
                file != null && (!file.exists() || file.delete())
            }
            "content" -> {
                if (DocumentsContract.isDocumentUri(this, uri)) {
                    val document = DocumentFile.fromSingleUri(this, uri)
                    val exists = runCatching { document?.exists() }.getOrNull()
                    if (exists == false || runCatching { document?.delete() == true }.getOrDefault(false)) {
                        return true
                    }
                }
                runCatching {
                    contentResolver.delete(uri, null, null) > 0 || contentUriExists(uri) == false
                }.getOrDefault(false)
            }
            else -> false
        }
    }

    private fun deleteRecord(record: VideoDownloadRecord, deleteFile: Boolean) {
        if (!deleteFile) {
            DownloadRepository.remove(this, record.id)
            refresh()
            return
        }

        val uri = record.fileUri?.let(Uri::parse)
        if (uri == null) {
            showDeleteFailure("找不到影片檔案位置，紀錄已保留。", "The video location is missing; its record was kept.")
            return
        }

        when (uri.scheme) {
            "file" -> {
                val file = uri.path?.let { java.io.File(it) }
                if (file != null && (!file.exists() || file.delete())) {
                    finishDeleteRecord(record)
                } else {
                    showDeleteFailure("無法刪除影片檔案，紀錄已保留。", "Unable to delete the video; its record was kept.")
                }
            }
            "content" -> deleteContentUri(record, uri)
            else -> showDeleteFailure("不支援此影片位置，紀錄已保留。", "This video location cannot be deleted; its record was kept.")
        }
    }

    private fun deleteContentUri(record: VideoDownloadRecord, uri: Uri) {
        if (DocumentsContract.isDocumentUri(this, uri)) {
            val document = DocumentFile.fromSingleUri(this, uri)
            val exists = runCatching { document?.exists() }.getOrNull()
            if (exists == false || runCatching { document?.delete() == true }.getOrDefault(false)) {
                finishDeleteRecord(record)
                return
            }
        }

        try {
            if (contentResolver.delete(uri, null, null) > 0 || contentUriExists(uri) == false) {
                finishDeleteRecord(record)
                return
            }
            if (isMediaStoreUri(uri) && launchMediaDeleteConsent(record, uri)) return
            showDeleteFailure("無法刪除影片檔案，紀錄已保留。", "Unable to delete the video; its record was kept.")
        } catch (error: SecurityException) {
            val recoverable = error as? RecoverableSecurityException
            if (isMediaStoreUri(uri) && launchMediaDeleteConsent(record, uri, recoverable)) return
            showDeleteFailure("沒有刪除此影片的權限，紀錄已保留。", "Permission to delete this video was denied; its record was kept.")
        } catch (_: Exception) {
            showDeleteFailure("刪除影片失敗，紀錄已保留。", "Video deletion failed; its record was kept.")
        }
    }

    private fun launchMediaDeleteConsent(
        record: VideoDownloadRecord,
        uri: Uri,
        recoverable: RecoverableSecurityException? = null
    ): Boolean {
        val intentSender: IntentSender = recoverable?.userAction?.actionIntent?.intentSender
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    MediaStore.createDeleteRequest(contentResolver, listOf(uri)).intentSender
                }.getOrNull()
            } else {
                null
            }
            ?: return false

        pendingMediaDelete = record to uri
        requestMediaDelete.launch(IntentSenderRequest.Builder(intentSender).build())
        return true
    }

    private fun isMediaStoreUri(uri: Uri): Boolean = uri.authority == "media"

    private fun contentUriExists(uri: Uri): Boolean? = runCatching {
        val column = if (isMediaStoreUri(uri)) MediaStore.MediaColumns._ID else OpenableColumns.DISPLAY_NAME
        contentResolver.query(uri, arrayOf(column), null, null, null)?.use { it.moveToFirst() }
    }.getOrNull()

    private fun finishDeleteRecord(record: VideoDownloadRecord) {
        DownloadRepository.remove(this, record.id)
        refresh()
        Toast.makeText(
            this,
            LanguageManager.text(this, "影片與紀錄已刪除", "Video and record deleted"),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showDeleteFailure(chinese: String, english: String) {
        Toast.makeText(this, LanguageManager.text(this, chinese, english), Toast.LENGTH_LONG).show()
    }

    private data class StorageHeaderUi(
        val location: String,
        val files: String,
        val phoneFree: String,
        val usageProgress: Int
    )

    private class StorageHeaderAdapter(
        private val onChooseFolder: () -> Unit,
        private val onImportFiles: () -> Unit,
        private val onResetFolder: () -> Unit,
        private val onOpenPcLibrary: () -> Unit,
        private val onRebuildThumbnails: () -> Unit
    ) : RecyclerView.Adapter<StorageHeaderAdapter.ViewHolder>() {
        private var item = StorageHeaderUi("", "", "", 0)
        private var expanded = false

        fun submit(value: StorageHeaderUi) {
            item = value
            notifyItemChanged(0)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_download_storage_header, parent, false)
            return ViewHolder(view)
        }

        override fun getItemCount(): Int = 1

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(item)
        }

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val summaryRow: View = view.findViewById(R.id.ll_storage_summary_row)
            private val expandToggle: TextView = view.findViewById(R.id.tv_storage_expand_toggle)
            private val detailsContainer: View = view.findViewById(R.id.ll_storage_details)
            private val location: TextView = view.findViewById(R.id.tv_download_storage_location)
            private val files: TextView = view.findViewById(R.id.tv_download_files_total)
            private val usage: ProgressBar = view.findViewById(R.id.progress_download_storage_usage)
            private val phoneFree: TextView = view.findViewById(R.id.tv_download_phone_free)
            private val chooseFolder: Button = view.findViewById(R.id.btn_choose_download_folder)
            private val importFiles: Button = view.findViewById(R.id.btn_import_download_files)
            private val resetFolder: Button = view.findViewById(R.id.btn_reset_download_folder)
            private val pcLibrary: Button = view.findViewById(R.id.btn_pc_recording_library)
            private val rebuildThumbs: Button = view.findViewById(R.id.btn_rebuild_download_thumbs)

            init {
                chooseFolder.text = LanguageManager.text(view.context, "資料夾", "Folder")
                importFiles.text = LanguageManager.text(view.context, "匯入", "Import")
                resetFolder.text = LanguageManager.text(view.context, "預設", "Default")
                pcLibrary.text = LanguageManager.text(
                    view.context,
                    "PC 錄影庫  ·  掃描與播放電腦錄影",
                    "PC recording library  ·  Scan and play PC recordings"
                )
                rebuildThumbs.text = LanguageManager.text(
                    view.context,
                    "🖼 補救／重建縮圖",
                    "🖼 Rebuild failed thumbnails"
                )
                chooseFolder.isAllCaps = false
                importFiles.isAllCaps = false
                resetFolder.isAllCaps = false
                pcLibrary.isAllCaps = false
                rebuildThumbs.isAllCaps = false
                chooseFolder.setOnClickListener { onChooseFolder() }
                importFiles.setOnClickListener { onImportFiles() }
                resetFolder.setOnClickListener { onResetFolder() }
                pcLibrary.setOnClickListener { onOpenPcLibrary() }
                rebuildThumbs.setOnClickListener { onRebuildThumbnails() }
                summaryRow.setOnClickListener {
                    expanded = !expanded
                    syncExpandedUi()
                }
            }

            fun bind(value: StorageHeaderUi) {
                location.text = value.location
                files.text = value.files
                usage.progress = value.usageProgress
                phoneFree.text = value.phoneFree
                syncExpandedUi()
            }

            private fun syncExpandedUi() {
                detailsContainer.visibility = if (expanded) View.VISIBLE else View.GONE
                expandToggle.text = if (expanded) {
                    LanguageManager.text(itemView.context, "收合 ▴", "Hide ▴")
                } else {
                    LanguageManager.text(itemView.context, "管理 ▾", "Manage ▾")
                }
            }
        }
    }

    private class DownloadsAdapter(
        private val onOpen: (VideoDownloadRecord) -> Unit,
        private val onCancel: (VideoDownloadRecord) -> Unit,
        private val onRetry: (VideoDownloadRecord) -> Unit,
        private val onDelete: (VideoDownloadRecord) -> Unit,
        private val onShowItemMenu: (VideoDownloadRecord) -> Unit,
        private val onToggleSelect: (VideoDownloadRecord) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var items: List<VideoDownloadRecord> = emptyList()
        private var favoritesByCode: Map<String, FavoriteItem> = emptyMap()
        private var favoritesByStripchatUser: Map<String, FavoriteItem> = emptyMap()
        var isGalleryMode: Boolean = true
        var showGalleryCaptions: Boolean = true
        var isSelectionMode: Boolean = false
        var selectedIds: Set<String> = emptySet()

        fun submit(records: List<VideoDownloadRecord>, favorites: List<FavoriteItem>) {
            items = records
            favoritesByCode = favorites.mapNotNull { favorite ->
                val code = LocalVideoRepository.normalizeCode(favorite.javCode)
                    ?: LocalVideoRepository.extractJavCode(favorite.title)
                code?.let { it to favorite }
            }.toMap()
            favoritesByStripchatUser = favorites.mapNotNull { favorite ->
                if (!favorite.url.contains("stripchat.com", ignoreCase = true)) return@mapNotNull null
                val user = extractStripchatUsername(favorite.url)?.lowercase(Locale.US) ?: return@mapNotNull null
                user to favorite
            }.toMap()
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int =
            if (isGalleryMode) VIEW_TYPE_GALLERY else VIEW_TYPE_LIST

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == VIEW_TYPE_GALLERY) {
                val view = inflater.inflate(R.layout.item_download_gallery, parent, false)
                GalleryViewHolder(view)
            } else {
                val view = inflater.inflate(R.layout.item_download, parent, false).also {
                    LanguageManager.translateViewTree(parent.context, it)
                }
                ListViewHolder(view)
            }
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val record = items[position]
            when (holder) {
                is GalleryViewHolder -> holder.bind(record)
                is ListViewHolder -> holder.bind(record)
            }
        }

        private fun resolveFavorite(record: VideoDownloadRecord): Pair<String?, FavoriteItem?> {
            val code = LocalVideoRepository.normalizeCode(record.javCode)
                ?: LocalVideoRepository.extractJavCode(record.fileName ?: record.title)
            val byCode = code?.let(favoritesByCode::get)
            if (byCode != null) return code to byCode

            val urlCandidate = record.referer.ifBlank {
                record.sourceUrl.removePrefix("stream-recording:")
            }
            val scUser = if (urlCandidate.contains("stripchat.com", ignoreCase = true)) {
                extractStripchatUsername(urlCandidate)?.lowercase(Locale.US)
            } else {
                null
            }
            val byStripchat = scUser?.let(favoritesByStripchatUser::get)
            return code to byStripchat
        }

        private fun extractStripchatUsername(url: String): String? = try {
            java.net.URI(url).path.orEmpty().trim('/').substringBefore('/').takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }

        private fun bindCoverImage(record: VideoDownloadRecord, favorite: FavoriteItem?, cover: ImageView) {
            val isCompleted = record.status == DownloadRepository.STATUS_COMPLETED && !record.fileUri.isNullOrBlank()
            val isStripchat = record.sourceUrl.contains("stripchat.com", ignoreCase = true) ||
                record.referer.contains("stripchat.com", ignoreCase = true) ||
                (favorite?.url?.contains("stripchat.com", ignoreCase = true) == true)
            val bindKey = "${record.id}|${record.fileUri.orEmpty()}|${favorite?.thumbnailUrl.orEmpty()}"
            cover.setTag(R.id.iv_download_cover, bindKey)

            val cachedFavoriteFile = if (!isStripchat && favorite != null) {
                FavoriteCoverCache(cover.context).cachedFile(favorite.url)
            } else {
                null
            }

            if (cachedFavoriteFile != null) {
                Glide.with(cover)
                    .load(cachedFavoriteFile)
                    .signature(ObjectKey(cachedFavoriteFile.lastModified()))
                    .centerCrop()
                    .placeholder(android.R.drawable.ic_menu_gallery)
                    .error(R.drawable.ic_launcher_file)
                    .into(cover)
                return
            }

            if (!isStripchat && !favorite?.thumbnailUrl.isNullOrBlank()) {
                val thumbUrl = favorite!!.thumbnailUrl
                Glide.with(cover)
                    .asBitmap()
                    .load(thumbUrl)
                    .centerCrop()
                    .placeholder(android.R.drawable.ic_menu_gallery)
                    .listener(object : RequestListener<android.graphics.Bitmap> {
                        override fun onLoadFailed(
                            e: GlideException?,
                            model: Any?,
                            target: Target<android.graphics.Bitmap>,
                            isFirstResource: Boolean
                        ): Boolean {
                            if (isCompleted) {
                                cover.post {
                                    if (cover.getTag(R.id.iv_download_cover) == bindKey) {
                                        loadOrExtractLocalVideoThumb(cover, record, null, bindKey)
                                    }
                                }
                            }
                            return false
                        }

                        override fun onResourceReady(
                            resource: android.graphics.Bitmap,
                            model: Any,
                            target: Target<android.graphics.Bitmap>?,
                            dataSource: DataSource,
                            isFirstResource: Boolean
                        ): Boolean = false
                    })
                    .error(R.drawable.ic_launcher_file)
                    .into(cover)
                return
            }

            if (isCompleted) {
                loadOrExtractLocalVideoThumb(cover, record, favorite?.thumbnailUrl, bindKey)
            } else if (!favorite?.thumbnailUrl.isNullOrBlank()) {
                Glide.with(cover)
                    .load(favorite?.thumbnailUrl)
                    .centerCrop()
                    .placeholder(android.R.drawable.ic_menu_gallery)
                    .error(R.drawable.ic_launcher_file)
                    .into(cover)
            } else {
                Glide.with(cover).clear(cover)
                cover.setImageResource(R.drawable.ic_launcher_file)
            }
        }

        private fun loadOrExtractLocalVideoThumb(
            cover: ImageView,
            record: VideoDownloadRecord,
            fallbackUrl: String?,
            bindKey: String
        ) {
            val context = cover.context
            val uri = record.fileUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
            if (uri == null) {
                Glide.with(cover).clear(cover)
                cover.setImageResource(R.drawable.ic_launcher_file)
                return
            }
            val fileSize = record.fileSizeBytes
            val cachedThumb = LocalVideoThumbnailCache.cachedFile(context, uri, fileSize)
            if (cachedThumb != null) {
                Glide.with(cover)
                    .load(cachedThumb)
                    .signature(ObjectKey(cachedThumb.lastModified()))
                    .centerCrop()
                    .placeholder(android.R.drawable.ic_menu_gallery)
                    .error(R.drawable.ic_launcher_file)
                    .into(cover)
                return
            }

            if (!fallbackUrl.isNullOrBlank()) {
                Glide.with(cover)
                    .load(fallbackUrl)
                    .centerCrop()
                    .placeholder(android.R.drawable.ic_menu_gallery)
                    .error(R.drawable.ic_launcher_file)
                    .into(cover)
            } else {
                Glide.with(cover).clear(cover)
                cover.setImageResource(R.drawable.ic_launcher_file)
            }

            LocalVideoThumbnailCache.extractAsync(context, uri, fileSize) { extractedFile ->
                if (extractedFile == null) return@extractAsync
                cover.post {
                    if (cover.getTag(R.id.iv_download_cover) != bindKey) return@post
                    Glide.with(cover)
                        .load(extractedFile)
                        .signature(ObjectKey(extractedFile.lastModified()))
                        .centerCrop()
                        .placeholder(android.R.drawable.ic_menu_gallery)
                        .error(R.drawable.ic_launcher_file)
                        .into(cover)
                }
            }
        }

        private fun queryDisplayFileSize(context: Context, record: VideoDownloadRecord): Long {
            return record.fileSizeBytes.takeIf { it > 0L }
                ?: record.fileUri?.let { uri ->
                    runCatching { LocalVideoRepository.querySize(context, Uri.parse(uri)) }.getOrDefault(0L)
                }
                ?: 0L
        }

        private fun formatFileSize(bytes: Long): String = when {
            bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        }

        private fun formatSpeed(bytesPerSecond: Long): String = when {
            bytesPerSecond >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB/s", bytesPerSecond / (1024.0 * 1024.0))
            bytesPerSecond >= 1024L -> String.format(Locale.US, "%.1f KB/s", bytesPerSecond / 1024.0)
            else -> "$bytesPerSecond B/s"
        }

        inner class GalleryViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val cover: ImageView = view.findViewById(R.id.iv_gallery_cover)
            private val captionContainer: LinearLayout = view.findViewById(R.id.ll_gallery_caption)
            private val title: TextView = view.findViewById(R.id.tv_gallery_title)
            private val sub: TextView = view.findViewById(R.id.tv_gallery_sub)
            private val badge: TextView = view.findViewById(R.id.tv_gallery_badge)
            private val progress: ProgressBar = view.findViewById(R.id.progress_gallery)
            private val selectedMask: View = view.findViewById(R.id.view_gallery_selected_mask)
            private val checkBadge: TextView = view.findViewById(R.id.tv_gallery_check)

            init {
                captionContainer.background = GradientDrawable(
                    GradientDrawable.Orientation.BOTTOM_TOP,
                    intArrayOf(0xE0000000.toInt(), 0x70000000, 0x00000000)
                )
            }

            fun bind(record: VideoDownloadRecord) {
                val (code, favorite) = resolveFavorite(record)
                bindCoverImage(record, favorite, cover)

                val isCompleted = record.status == DownloadRepository.STATUS_COMPLETED && !record.fileUri.isNullOrBlank()
                val rawName = (record.fileName ?: record.title).substringBeforeLast('.')
                val isStripchat = favorite?.url?.contains("stripchat.com", ignoreCase = true) == true ||
                    record.sourceUrl.contains("stripchat.com", ignoreCase = true)

                captionContainer.visibility = if (showGalleryCaptions) View.VISIBLE else View.GONE
                if (showGalleryCaptions) {
                    val cleanTitle = when {
                        isStripchat -> rawName
                        !favorite?.title.isNullOrBlank() -> favorite!!.title
                        !code.isNullOrBlank() -> code
                        else -> rawName
                    }
                    title.text = cleanTitle

                    val displayedSize = queryDisplayFileSize(itemView.context, record)
                    val dateStr = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(record.createdAt))
                    sub.text = when (record.status) {
                        DownloadRepository.STATUS_DOWNLOADING ->
                            if (record.speedBytesPerSecond > 0L) "${record.progress}% · ${formatSpeed(record.speedBytesPerSecond)}"
                            else LanguageManager.downloadMessage(itemView.context, record.message)
                        DownloadRepository.STATUS_COMPLETED ->
                            if (displayedSize > 0L) "${formatFileSize(displayedSize)} · $dateStr" else dateStr
                        else ->
                            LanguageManager.downloadMessage(itemView.context, record.message).ifBlank { dateStr }
                    }
                }

                when (record.status) {
                    DownloadRepository.STATUS_COMPLETED -> {
                        badge.visibility = View.GONE
                        progress.visibility = View.GONE
                    }
                    DownloadRepository.STATUS_DOWNLOADING -> {
                        badge.visibility = View.VISIBLE
                        badge.text = if (record.progress >= 95 && record.message.contains("封裝")) "封裝" else "${record.progress}%"
                        badge.background = GradientDrawable().apply {
                            setColor(0xCC6200EA.toInt())
                            cornerRadius = 4f * itemView.resources.displayMetrics.density
                        }
                        progress.visibility = View.VISIBLE
                        progress.progress = record.progress
                    }
                    DownloadRepository.STATUS_PENDING -> {
                        badge.visibility = View.VISIBLE
                        badge.text = LanguageManager.text(itemView.context, "等待", "Wait")
                        badge.background = GradientDrawable().apply {
                            setColor(0xCC455A64.toInt())
                            cornerRadius = 4f * itemView.resources.displayMetrics.density
                        }
                        progress.visibility = View.VISIBLE
                        progress.progress = record.progress
                    }
                    DownloadRepository.STATUS_CANCELED -> {
                        badge.visibility = View.VISIBLE
                        badge.text = LanguageManager.text(itemView.context, "取消", "Canceled")
                        badge.background = GradientDrawable().apply {
                            setColor(0xCC616161.toInt())
                            cornerRadius = 4f * itemView.resources.displayMetrics.density
                        }
                        progress.visibility = View.GONE
                    }
                    else -> {
                        badge.visibility = View.VISIBLE
                        badge.text = LanguageManager.text(itemView.context, "失敗", "Failed")
                        badge.background = GradientDrawable().apply {
                            setColor(0xCCB71C1C.toInt())
                            cornerRadius = 4f * itemView.resources.displayMetrics.density
                        }
                        progress.visibility = View.GONE
                    }
                }

                val isSelected = isSelectionMode && selectedIds.contains(record.id)
                if (isSelectionMode) {
                    checkBadge.visibility = View.VISIBLE
                    if (isSelected) {
                        checkBadge.text = "✓"
                        checkBadge.background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(0xFFE53935.toInt())
                            setStroke((1.5f * itemView.resources.displayMetrics.density).toInt(), Color.WHITE)
                        }
                        selectedMask.visibility = View.VISIBLE
                        selectedMask.background = GradientDrawable().apply {
                            setColor(0x44000000)
                            setStroke((2.5f * itemView.resources.displayMetrics.density).toInt(), 0xFFE53935.toInt())
                        }
                    } else {
                        checkBadge.text = ""
                        checkBadge.background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(0x77000000)
                            setStroke((1.5f * itemView.resources.displayMetrics.density).toInt(), Color.WHITE)
                        }
                        selectedMask.visibility = View.GONE
                    }
                } else {
                    checkBadge.visibility = View.GONE
                    selectedMask.visibility = View.GONE
                }

                itemView.setOnClickListener {
                    when {
                        isSelectionMode -> onToggleSelect(record)
                        isCompleted -> onOpen(record)
                        else -> onShowItemMenu(record)
                    }
                }
                itemView.setOnLongClickListener {
                    if (isSelectionMode) {
                        onToggleSelect(record)
                    } else {
                        onShowItemMenu(record)
                    }
                    true
                }
            }
        }

        inner class ListViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val title: TextView = view.findViewById(R.id.tv_download_title)
            private val cover: ImageView = view.findViewById(R.id.iv_download_cover)
            private val info: TextView = view.findViewById(R.id.tv_download_info)
            private val status: TextView = view.findViewById(R.id.tv_download_status)
            private val progress: ProgressBar = view.findViewById(R.id.progress_download)
            private val fileInfo: TextView = view.findViewById(R.id.tv_download_file_info)
            private val location: TextView = view.findViewById(R.id.tv_download_location)
            private val open: Button = view.findViewById(R.id.btn_download_open)
            private val cancel: Button = view.findViewById(R.id.btn_download_cancel)
            private val retry: Button = view.findViewById(R.id.btn_download_retry)
            private val delete: Button = view.findViewById(R.id.btn_download_delete)

            init {
                if (LanguageManager.isEnglish(view.context)) {
                    title.textSize = 14f
                    info.textSize = 11f
                    status.textSize = 11f
                    fileInfo.textSize = 10f
                    location.textSize = 10f
                    listOf(open, cancel, retry, delete).forEach { button ->
                        val horizontal = (9 * view.resources.displayMetrics.density).toInt()
                        val height = (40 * view.resources.displayMetrics.density).toInt()
                        button.isAllCaps = false
                        button.textSize = 11f
                        button.minWidth = 0
                        button.minimumWidth = 0
                        button.minHeight = 0
                        button.minimumHeight = 0
                        button.layoutParams = button.layoutParams.apply { this.height = height }
                        button.setPadding(horizontal, 0, horizontal, 0)
                    }
                }
            }

            fun bind(record: VideoDownloadRecord) {
                val (code, favorite) = resolveFavorite(record)
                title.text = favorite?.title ?: record.fileName ?: record.title
                bindCoverImage(record, favorite, cover)

                val details = buildList {
                    code?.let { add(it) }
                    favorite?.actors?.takeIf { it.isNotEmpty() }?.let {
                        add(LanguageManager.text(
                            itemView.context,
                            "演員：${it.take(3).joinToString("、")}",
                            "Cast: ${it.take(3).joinToString(", ")}"
                        ))
                    }
                    favorite?.genres?.takeIf { it.isNotEmpty() }?.let {
                        add(it.take(4).joinToString(", ") { genre ->
                            LanguageManager.genre(itemView.context, genre)
                        })
                    }
                }
                info.text = details.joinToString("\n").ifBlank {
                    LanguageManager.text(itemView.context, "尚未與書籤資料關聯", "Not linked to bookmark metadata")
                }
                val statusLabel = when (record.status) {
                    DownloadRepository.STATUS_PENDING -> LanguageManager.text(itemView.context, "等待中", "Waiting")
                    DownloadRepository.STATUS_DOWNLOADING -> LanguageManager.text(itemView.context, "下載中 ${record.progress}%", "Downloading ${record.progress}%")
                    DownloadRepository.STATUS_COMPLETED -> LanguageManager.text(itemView.context, "已完成", "Completed")
                    DownloadRepository.STATUS_MISSING -> LanguageManager.text(itemView.context, "無法存取", "Unavailable")
                    DownloadRepository.STATUS_CANCELED -> LanguageManager.text(itemView.context, "已取消", "Canceled")
                    else -> LanguageManager.text(itemView.context, "失敗", "Failed")
                }
                val speedLabel = if (
                    record.status == DownloadRepository.STATUS_DOWNLOADING &&
                    record.speedBytesPerSecond > 0L
                ) {
                    " · ${formatSpeed(record.speedBytesPerSecond)}"
                } else {
                    ""
                }
                status.text = "$statusLabel · ${LanguageManager.downloadMessage(itemView.context, record.message)}$speedLabel"
                progress.progress = record.progress
                progress.visibility = if (
                    record.status == DownloadRepository.STATUS_PENDING ||
                    record.status == DownloadRepository.STATUS_DOWNLOADING
                ) View.VISIBLE else View.GONE
                val displayedFileSize = queryDisplayFileSize(itemView.context, record)
                fileInfo.text = buildString {
                    if (displayedFileSize > 0L) append("${formatFileSize(displayedFileSize)} · ")
                    append(record.fileName ?: LanguageManager.text(itemView.context, "尚未建立檔案", "File not created yet"))
                }
                val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                    .format(Date(record.createdAt))
                location.text = "$time · ${LanguageManager.storageLocation(itemView.context, record.storageLocation)}"
                open.visibility = if (record.status == DownloadRepository.STATUS_COMPLETED) View.VISIBLE else View.GONE
                cancel.visibility = if (
                    record.status == DownloadRepository.STATUS_PENDING ||
                    record.status == DownloadRepository.STATUS_DOWNLOADING
                ) View.VISIBLE else View.GONE
                retry.visibility = if (
                    DownloadRepository.canRepairSubtitles(record) || record.sourceUrl.isNotBlank() && (
                        record.status == DownloadRepository.STATUS_FAILED ||
                        record.status == DownloadRepository.STATUS_CANCELED ||
                        record.status == DownloadRepository.STATUS_DOWNLOADING
                    )
                ) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
                retry.text = if (DownloadRepository.canRepairSubtitles(record)) {
                    if (record.message == "下載完成（已內嵌字幕）")
                        LanguageManager.text(itemView.context, "修復封裝", "Repair packaging")
                    else LanguageManager.text(itemView.context, "補字幕", "Add subtitles")
                } else if (record.status == DownloadRepository.STATUS_DOWNLOADING) {
                    LanguageManager.text(itemView.context, "重連", "Reconnect")
                } else {
                    LanguageManager.text(itemView.context, "接續", "Resume")
                }
                delete.visibility = if (cancel.visibility == View.GONE) View.VISIBLE else View.GONE
                val isSelected = isSelectionMode && selectedIds.contains(record.id)
                (itemView as? androidx.cardview.widget.CardView)?.setCardBackgroundColor(
                    if (isSelected) Color.parseColor("#472638") else Color.parseColor("#251C23")
                )
                itemView.setOnClickListener {
                    if (isSelectionMode) onToggleSelect(record)
                }
                open.setOnClickListener {
                    if (isSelectionMode) onToggleSelect(record) else onOpen(record)
                }
                cancel.setOnClickListener {
                    if (isSelectionMode) onToggleSelect(record) else onCancel(record)
                }
                retry.setOnClickListener {
                    if (isSelectionMode) onToggleSelect(record) else onRetry(record)
                }
                delete.setOnClickListener {
                    if (isSelectionMode) onToggleSelect(record) else onDelete(record)
                }
            }
        }
    }
}
