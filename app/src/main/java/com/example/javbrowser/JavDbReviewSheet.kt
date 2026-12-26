package com.example.javbrowser

import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.bumptech.glide.Glide
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 暖霧粉原生「JavDB 番號詳情 ＋ 觀眾短評 ＋ 女優追片」浮動面板。
 * 可從逛網頁偵測到的番號、JavDB 熱榜、女優作品頁或書籤頁一鍵呼叫。
 */
object JavDbReviewSheet {

    fun showForCode(
        activity: AppCompatActivity,
        javCode: String,
        onReviewsLoaded: ((String) -> Unit)? = null,
        onOpenUrlInBrowser: ((String) -> Unit)? = null,
        onFavoriteChanged: (() -> Unit)? = null,
    ) {
        val normalized = JavDbScraper.normalizeJavCode(javCode)
        showInternal(
            activity = activity,
            displayCode = normalized,
            videoId = null,
            onReviewsLoaded = onReviewsLoaded,
            onOpenUrlInBrowser = onOpenUrlInBrowser,
            onFavoriteChanged = onFavoriteChanged,
        )
    }

    fun showForVideoId(
        activity: AppCompatActivity,
        videoId: String,
        displayCode: String = "",
        onReviewsLoaded: ((String) -> Unit)? = null,
        onOpenUrlInBrowser: ((String) -> Unit)? = null,
        onFavoriteChanged: (() -> Unit)? = null,
    ) {
        showInternal(
            activity = activity,
            displayCode = displayCode.ifBlank { videoId },
            videoId = videoId,
            onReviewsLoaded = onReviewsLoaded,
            onOpenUrlInBrowser = onOpenUrlInBrowser,
            onFavoriteChanged = onFavoriteChanged,
        )
    }

    private fun showInternal(
        activity: AppCompatActivity,
        displayCode: String,
        videoId: String?,
        onReviewsLoaded: ((String) -> Unit)?,
        onOpenUrlInBrowser: ((String) -> Unit)?,
        onFavoriteChanged: (() -> Unit)?,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val dm = activity.resources.displayMetrics
        val density = dm.density
        fun dp(v: Float): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, dm).toInt()

        val dialogWidthPx = (dm.widthPixels * 0.94f).toInt().coerceAtMost(dp(640f))
        val dialogHeightPx = (dm.heightPixels * 0.86f).toInt()

        val mainHandler = Handler(Looper.getMainLooper())
        val executor = Executors.newSingleThreadExecutor()
        val apiClient = JavDbNativeClient(activity)
        val favoritesManager = FavoritesManager(activity)

        var currentBundle: JavDbDetailBundle? = null

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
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
            text = "💬 JavDB 短評 · $displayCode"
            setTextColor(Color.parseColor("#FFF5F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnRefresh = TextView(activity).apply {
            text = "↻"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#F8BBD0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#332631"))
                cornerRadius = 15f * density
                setStroke(dp(1f), Color.parseColor("#5A4052"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(30f), dp(30f)).apply { marginEnd = dp(6f) }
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
        headerRow.addView(btnRefresh)
        headerRow.addView(btnClose)
        root.addView(headerRow)

        // 2. 內容區（支援捲動＋載入中指示）
        val bodyFrame = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = dp(10f)
            }
        }
        val scrollView = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val contentCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        scrollView.addView(contentCol)

        val loadingBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val progressBar = ProgressBar(activity).apply {
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#F48FB1"))
        }
        val tvLoadingHint = TextView(activity).apply {
            text = "正在查詢 JavDB 評分、女優與觀眾短評…"
            setTextColor(Color.parseColor("#D7BFC9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(10f), 0, 0)
        }
        loadingBox.addView(progressBar)
        loadingBox.addView(tvLoadingHint)

        bodyFrame.addView(scrollView)
        bodyFrame.addView(loadingBox)
        root.addView(bodyFrame)

        // 3. 底部快捷操作列
        val footerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10f), 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        fun makeFooterBtn(label: String, bgHex: String, strokeHex: String, weight: Float): Button =
            Button(activity).apply {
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
                setPadding(dp(8f), 0, dp(8f), 0)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bgHex))
                    cornerRadius = 16f * density
                    setStroke(dp(1f), Color.parseColor(strokeHex))
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(34f), weight)
            }

        val btnCrossSearch = makeFooterBtn("🔍 跨站搜片源", "#D85A87", "#F8BBD0", 1.25f)
        val btnOpenJavDb = makeFooterBtn("🌐 JavDB 原頁", "#332631", "#5A4052", 1f).apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(6f)
        }
        val btnSaveFav = makeFooterBtn("♡ 收藏", "#332631", "#8A5A70", 0.9f).apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(6f)
        }
        footerRow.addView(btnCrossSearch)
        footerRow.addView(btnOpenJavDb)
        footerRow.addView(btnSaveFav)
        root.addView(footerRow)

        fun resolveCurrentCodeAndUrl(): Pair<String, String> {
            val detail = currentBundle?.detail
            val code = detail?.code?.ifBlank { displayCode } ?: displayCode
            val url = detail?.detailUrl?.ifBlank {
                if (!videoId.isNullOrBlank()) JavDbUrlBuilder.videoUrl(videoId) else JavDbUrlBuilder.searchUrl(code)
            } ?: if (!videoId.isNullOrBlank()) JavDbUrlBuilder.videoUrl(videoId) else JavDbUrlBuilder.searchUrl(code)
            return code to url
        }

        fun updateSaveFavVisual() {
            val (code, url) = resolveCurrentCodeAndUrl()
            val isSaved = favoritesManager.findFavoriteByCodeOrUrl(code = code, url = url) != null
            if (isSaved) {
                btnSaveFav.text = "♥ 已收藏"
                btnSaveFav.setTextColor(Color.WHITE)
                btnSaveFav.background = GradientDrawable().apply {
                    setColor(Color.parseColor("#E05387"))
                    cornerRadius = 16f * density
                    setStroke(dp(1f), Color.parseColor("#FFD1E3"))
                }
            } else {
                btnSaveFav.text = "♡ 收藏"
                btnSaveFav.setTextColor(Color.parseColor("#F8BBD0"))
                btnSaveFav.background = GradientDrawable().apply {
                    setColor(Color.parseColor("#332631"))
                    cornerRadius = 16f * density
                    setStroke(dp(1f), Color.parseColor("#8A5A70"))
                }
            }
        }
        updateSaveFavVisual()

        fun openUrlInMainBrowser(url: String) {
            dialog.dismiss()
            if (onOpenUrlInBrowser != null) {
                onOpenUrlInBrowser(url)
            } else {
                BrowserNavigator.openFromJavDb(activity, url)
            }
        }

        btnCrossSearch.setOnClickListener {
            val codeToSearch = currentBundle?.detail?.code?.ifBlank { displayCode } ?: displayCode
            dialog.dismiss()
            activity.startActivity(Intent(activity, UnifiedSearchActivity::class.java).apply {
                putExtra(UnifiedSearchActivity.EXTRA_QUERY, codeToSearch)
                putExtra(UnifiedSearchActivity.EXTRA_FORCE_CODE, true)
            })
        }

        btnOpenJavDb.setOnClickListener {
            val url = currentBundle?.detail?.detailUrl?.ifBlank { currentBundle?.fallbackUrl.orEmpty() }
                ?.ifBlank { JavDbUrlBuilder.searchUrl(displayCode) }
                ?: JavDbUrlBuilder.searchUrl(displayCode)
            openUrlInMainBrowser(url)
        }

        btnSaveFav.setOnClickListener {
            val detail = currentBundle?.detail
            val (code, url) = resolveCurrentCodeAndUrl()
            val existing = favoritesManager.findFavoriteByCodeOrUrl(code = code, url = url)
            if (existing != null) {
                favoritesManager.removeFavorite(existing.url)
                updateSaveFavVisual()
                onFavoriteChanged?.invoke()
                LocalBroadcastManager.getInstance(activity)
                    .sendBroadcast(Intent(FavoritesActivity.ACTION_FAVORITE_ENRICHED))
                Toast.makeText(activity, "已從書籤移除：$code", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val title = if (detail != null) "$code ${detail.title}".trim() else code
            val added = favoritesManager.addFavorite(
                title = title,
                url = url,
                thumbnailUrl = detail?.coverUrl?.takeIf { it.isNotBlank() },
                javCode = code,
            )
            if (added) {
                if (detail != null) {
                    favoritesManager.updateFavoriteDetail(url, detail.toJavVideoDetail(code))
                } else if (code.isNotBlank()) {
                    JavDbScraper(activity).enrichFavorite(code) { fetched ->
                        if (fetched != null) {
                            favoritesManager.updateFavoriteDetail(url, fetched)
                            LocalBroadcastManager.getInstance(activity)
                                .sendBroadcast(Intent(FavoritesActivity.ACTION_FAVORITE_ENRICHED))
                        }
                    }
                }
                if (code.isNotBlank()) {
                    CrossSiteChecker.checkAll(activity, code, url) { found ->
                        if (found.isNotEmpty()) {
                            favoritesManager.updateRelatedUrls(url, found)
                            LocalBroadcastManager.getInstance(activity)
                                .sendBroadcast(Intent(FavoritesActivity.ACTION_FAVORITE_ENRICHED))
                        }
                    }
                }
            }
            updateSaveFavVisual()
            onFavoriteChanged?.invoke()
            LocalBroadcastManager.getInstance(activity)
                .sendBroadcast(Intent(FavoritesActivity.ACTION_FAVORITE_ENRICHED))
            Toast.makeText(activity, "已加入書籤：$code", Toast.LENGTH_SHORT).show()
        }

        fun renderBundle(bundle: JavDbDetailBundle) {
            contentCol.removeAllViews()
            val detail = bundle.detail
            if (detail == null) {
                val errBox = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(12f), dp(28f), dp(12f), dp(28f))
                }
                val tvErr = TextView(activity).apply {
                    text = when {
                        bundle.isChallenge -> "JavDB 觸發了 Cloudflare 人機驗證\n請點下方「🌐 開啟 JavDB 通過驗證」，驗證完成後返回再按 ↻ 重新整理即可！"
                        bundle.isLoginRequired -> "此頁面需先登入 JavDB 帳號\n請點下方按鈕於內建瀏覽器登入後，再返回按 ↻ 重試。"
                        else -> bundle.errorMessage.ifBlank { "查無此番號的 JavDB 資料" }
                    }
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#FFD1DC"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                }
                val btnGoVerify = Button(activity).apply {
                    text = if (bundle.isChallenge) "🌐 開啟 JavDB 通過驗證" else "🌐 前往 JavDB 查看"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.DEFAULT_BOLD
                    isAllCaps = false
                    backgroundTintList = null
                    setPadding(dp(18f), dp(6f), dp(18f), dp(6f))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#D85A87"))
                        cornerRadius = 18f * density
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        dp(38f)
                    ).apply { topMargin = dp(14f) }
                    setOnClickListener {
                        openUrlInMainBrowser(bundle.fallbackUrl.ifBlank { JavDbUrlBuilder.searchUrl(displayCode) })
                    }
                }
                errBox.addView(tvErr)
                errBox.addView(btnGoVerify)
                contentCol.addView(errBox)
                return
            }

            tvTitle.text = "💬 ${detail.code.ifBlank { displayCode }}"

            // A. 作品資訊卡（封面 + 標題 + 評分 + 發行/片商）
            val infoCard = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1A1419"))
                    cornerRadius = 14f * density
                    setStroke(dp(1f), Color.parseColor("#3E2D39"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            if (detail.coverUrl.isNotBlank()) {
                val ivCover = ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = LinearLayout.LayoutParams(dp(120f), dp(82f)).apply {
                        marginEnd = dp(10f)
                    }
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#181116"))
                        cornerRadius = 8f * density
                    }
                    clipToOutline = true
                }
                if (!activity.isFinishing && !activity.isDestroyed) {
                    Glide.with(activity).load(detail.coverUrl).fitCenter().into(ivCover)
                }
                infoCard.addView(ivCover)
            }
            val metaCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            metaCol.addView(TextView(activity).apply {
                text = detail.title
                setTextColor(Color.parseColor("#FFF5F8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            val scoreBadgeText = if (detail.scoreValue != null) {
                val cntStr = if (detail.scoreCount > 0) " (${detail.scoreCount}人)" else ""
                "★ ${String.format(Locale.US, "%.2f", detail.scoreValue)}$cntStr"
            } else {
                "尚無評分"
            }
            val metaLine = buildList {
                add(scoreBadgeText)
                if (detail.date.isNotBlank()) add(detail.date)
                if (detail.duration.isNotBlank()) add(detail.duration)
            }.joinToString(" · ")
            metaCol.addView(TextView(activity).apply {
                text = metaLine
                setTextColor(Color.parseColor("#FFD180"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(4f), 0, 0)
            })
            val extraParts = buildList {
                if (detail.wantCount > 0) add("${detail.wantCount}想看")
                if (detail.watchedCount > 0) add("${detail.watchedCount}看過")
            }
            if (extraParts.isNotEmpty()) {
                metaCol.addView(TextView(activity).apply {
                    text = extraParts.joinToString(" · ")
                    setTextColor(Color.parseColor("#D7BFC9"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(3f), 0, 0)
                })
            }
            val makerRef = detail.maker
            if (makerRef != null && makerRef.name.isNotBlank()) {
                val makerChip = TextView(activity).apply {
                    text = if (makerRef.id.isNotBlank()) "🏢 ${makerRef.name} ›" else "🏢 ${makerRef.name}"
                    setTextColor(Color.parseColor("#F8BBD0"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(8f), dp(2f), dp(8f), dp(2f))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#332631"))
                        cornerRadius = 10f * density
                        setStroke(dp(1f), Color.parseColor("#6A4B5F"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(4f) }
                    if (makerRef.id.isNotBlank()) {
                        setOnClickListener {
                            dialog.dismiss()
                            JavDbBrowseActivity.startMaker(activity, makerRef.id, makerRef.name)
                        }
                    }
                }
                metaCol.addView(makerChip)
            }
            infoCard.addView(metaCol)
            contentCol.addView(infoCard)

            // B. 可點擊女優列（點女優名直接開女優作品＋篩選頁！）
            if (detail.actors.isNotEmpty()) {
                val actorHeader = TextView(activity).apply {
                    text = "演員（點擊直接看女優作品與中字篩選）"
                    setTextColor(Color.parseColor("#D7BFC9"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setPadding(dp(2f), dp(10f), 0, dp(5f))
                }
                contentCol.addView(actorHeader)

                val actorScroll = HorizontalScrollView(activity).apply {
                    isHorizontalScrollBarEnabled = false
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                val actorRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                detail.actors.forEachIndexed { idx, actor ->
                    val isFemale = actor.gender != "male"
                    val prefix = when (actor.gender) {
                        "female" -> "♀ "
                        "male" -> "♂ "
                        else -> ""
                    }
                    val chip = TextView(activity).apply {
                        text = "$prefix${actor.name} ›"
                        setTextColor(Color.parseColor(if (isFemale) "#FFF5F8" else "#D7BFC9"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(11f), dp(5f), dp(11f), dp(5f))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(if (isFemale) "#7A3453" else "#332631"))
                            cornerRadius = 15f * density
                            setStroke(dp(1f), Color.parseColor(if (isFemale) "#F48FB1" else "#5A4052"))
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            if (idx > 0) marginStart = dp(6f)
                        }
                        setOnClickListener {
                            dialog.dismiss()
                            JavDbBrowseActivity.startActor(activity, actor.id, actor.name)
                        }
                    }
                    actorRow.addView(chip)
                }
                actorScroll.addView(actorRow)
                contentCol.addView(actorScroll)
            }

            // C. 標籤預覽（最多顯示 8 個）
            if (detail.genres.isNotEmpty()) {
                val tagScroll = HorizontalScrollView(activity).apply {
                    isHorizontalScrollBarEnabled = false
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8f) }
                }
                val tagRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                detail.genres.take(10).forEachIndexed { idx, tag ->
                    tagRow.addView(TextView(activity).apply {
                        text = "#$tag"
                        setTextColor(Color.parseColor("#D7BFC9"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#2E222B"))
                            cornerRadius = 10f * density
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            if (idx > 0) marginStart = dp(5f)
                        }
                    })
                }
                tagScroll.addView(tagRow)
                contentCol.addView(tagScroll)
            }

            // D. 觀眾短評標題列（已移除磁力按鈕）＋ 支援多頁載入
            val loadedReviews = ArrayList(bundle.reviews)
            var currentReviewsPage = bundle.reviewsPage
            var hasMoreReviews = bundle.reviewsHasNext
            var totalReviewsCount = bundle.reviewsTotalCount
            var isLoadingMoreReviews = false

            val reviewHeader = TextView(activity).apply {
                setTextColor(Color.parseColor("#FFF5F8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(2f), dp(12f), dp(2f), dp(4f))
            }
            fun updateReviewHeaderText() {
                val total = totalReviewsCount
                reviewHeader.text = when {
                    hasMoreReviews && total != null && total > loadedReviews.size ->
                        "💬 觀眾短評 (已載 ${loadedReviews.size} / 共 $total 則)"
                    hasMoreReviews ->
                        "💬 觀眾短評 (${loadedReviews.size}+)"
                    else ->
                        "💬 觀眾短評 (${loadedReviews.size})"
                }
            }
            updateReviewHeaderText()
            contentCol.addView(reviewHeader)

            // E. 短評內容列表（獨立容器，載入下一頁時直接追加不跳動）
            val reviewsListCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            contentCol.addView(reviewsListCol)

            fun addReviewCard(rev: JavDbReview) {
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#1D161C"))
                        cornerRadius = 12f * density
                        setStroke(dp(1f), Color.parseColor("#382834"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8f) }
                }
                val topLine = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val starsStr = rev.score?.let { s ->
                    val filled = s.coerceIn(0, 5)
                    "★".repeat(filled) + "☆".repeat(5 - filled)
                }.orEmpty()
                topLine.addView(TextView(activity).apply {
                    text = buildString {
                        if (starsStr.isNotEmpty()) append("$starsStr  ")
                        append(rev.author.ifBlank { "匿名觀眾" })
                    }
                    setTextColor(Color.parseColor("#FFD180"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                val rightMeta = buildList {
                    if (rev.likes > 0) add("👍 ${rev.likes}")
                    if (rev.date.isNotBlank()) add(rev.date)
                }.joinToString(" · ")
                if (rightMeta.isNotEmpty()) {
                    topLine.addView(TextView(activity).apply {
                        text = rightMeta
                        setTextColor(Color.parseColor("#9F8691"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    })
                }
                card.addView(topLine)
                card.addView(TextView(activity).apply {
                    text = rev.content
                    setTextColor(Color.parseColor("#FFF5F8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setLineSpacing(dp(2f).toFloat(), 1f)
                    setPadding(0, dp(5f), 0, 0)
                })
                reviewsListCol.addView(card)
            }

            if (loadedReviews.isEmpty()) {
                reviewsListCol.addView(TextView(activity).apply {
                    text = bundle.reviewsError.ifBlank { "目前這部作品還沒有觀眾短評" }
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#B9A2AD"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(dp(8f), dp(22f), dp(8f), dp(22f))
                })
            } else {
                loadedReviews.forEach { addReviewCard(it) }
            }

            // F. 分頁載入更多短評按鈕（超過第 1 頁 10 則時顯示）
            val btnLoadMoreReviews = Button(activity).apply {
                setTextColor(Color.parseColor("#FFF5F8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                minHeight = 0
                minimumHeight = 0
                backgroundTintList = null
                setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#4A3443"))
                    cornerRadius = 16f * density
                    setStroke(dp(1f), Color.parseColor("#8A5A70"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(36f)
                ).apply { topMargin = dp(10f) }
            }
            val tvReviewsEndHint = TextView(activity).apply {
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#9F8691"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(dp(8f), dp(10f), dp(8f), dp(6f))
            }

            fun updatePaginationFooter() {
                if (hasMoreReviews) {
                    btnLoadMoreReviews.visibility = View.VISIBLE
                    btnLoadMoreReviews.isEnabled = !isLoadingMoreReviews
                    btnLoadMoreReviews.text = if (isLoadingMoreReviews) {
                        "正在載入第 ${currentReviewsPage + 1} 頁短評…"
                    } else {
                        "載入更多短評（第 ${currentReviewsPage + 1} 頁）"
                    }
                    tvReviewsEndHint.visibility = View.GONE
                } else {
                    btnLoadMoreReviews.visibility = View.GONE
                    if (loadedReviews.size > 10) {
                        tvReviewsEndHint.text = "已顯示全部 ${loadedReviews.size} 則短評"
                        tvReviewsEndHint.visibility = View.VISIBLE
                    } else {
                        tvReviewsEndHint.visibility = View.GONE
                    }
                }
            }

            fun triggerLoadMoreReviews() {
                if (isLoadingMoreReviews || !hasMoreReviews) return
                val targetVid = detail.videoId.ifBlank { videoId.orEmpty() }
                if (targetVid.isBlank()) return
                val nextPage = currentReviewsPage + 1
                isLoadingMoreReviews = true
                updatePaginationFooter()
                executor.execute {
                    val more = apiClient.fetchMoreReviews(targetVid, nextPage)
                    mainHandler.post {
                        if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                        isLoadingMoreReviews = false
                        if (more.isChallenge || more.isLoginRequired) {
                            Toast.makeText(
                                activity,
                                more.errorMessage.ifBlank { "需要驗證或登入才能載入下一頁短評" },
                                Toast.LENGTH_SHORT
                            ).show()
                            updatePaginationFooter()
                            return@post
                        }
                        val existingKeys = loadedReviews.map {
                            it.id.ifBlank { "${it.author}|${it.date}|${it.content}" }
                        }.toHashSet()
                        more.reviews.forEach { rev ->
                            val key = rev.id.ifBlank { "${rev.author}|${rev.date}|${rev.content}" }
                            if (existingKeys.add(key)) {
                                loadedReviews.add(rev)
                                addReviewCard(rev)
                            }
                        }
                        currentReviewsPage = more.page
                        hasMoreReviews = more.hasNext
                        if (more.totalCount != null) totalReviewsCount = more.totalCount
                        val updatedBundle = currentBundle?.copy(
                            reviews = loadedReviews.toList(),
                            reviewsHasNext = hasMoreReviews,
                            reviewsPage = currentReviewsPage,
                            reviewsTotalCount = totalReviewsCount,
                        )
                        currentBundle = updatedBundle
                        updateReviewHeaderText()
                        updatePaginationFooter()
                        updatedBundle?.let { onReviewsLoaded?.invoke(it.reviewBadgeText()) }
                    }
                }
            }

            btnLoadMoreReviews.setOnClickListener { triggerLoadMoreReviews() }

            // 捲動到底部自動載入下一頁短評，免手動一直按
            scrollView.setOnScrollChangeListener { v, _, scrollY, _, _ ->
                if (!hasMoreReviews || isLoadingMoreReviews) return@setOnScrollChangeListener
                val child = (v as? ScrollView)?.getChildAt(0) ?: return@setOnScrollChangeListener
                val distanceToBottom = child.bottom - (scrollY + v.height)
                if (distanceToBottom <= dp(140f)) {
                    triggerLoadMoreReviews()
                }
            }

            updatePaginationFooter()
            contentCol.addView(btnLoadMoreReviews)
            contentCol.addView(tvReviewsEndHint)
        }

        fun loadData(forceRefresh: Boolean) {
            loadingBox.visibility = View.VISIBLE
            scrollView.visibility = View.GONE
            executor.execute {
                val bundle = if (!videoId.isNullOrBlank()) {
                    apiClient.fetchDetailAndReviewsById(videoId, forceRefresh)
                } else {
                    apiClient.fetchDetailAndReviewsByCode(displayCode, forceRefresh)
                }
                mainHandler.post {
                    if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                    currentBundle = bundle
                    if (bundle.detail != null) {
                        onReviewsLoaded?.invoke(bundle.reviewBadgeText())
                    }
                    updateSaveFavVisual()
                    loadingBox.visibility = View.GONE
                    scrollView.visibility = View.VISIBLE
                    renderBundle(bundle)
                }
            }
        }

        btnRefresh.setOnClickListener { loadData(forceRefresh = true) }

        dialog.setContentView(root)
        dialog.window?.apply {
            setLayout(dialogWidthPx, dialogHeightPx)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        dialog.setOnDismissListener {
            mainHandler.removeCallbacksAndMessages(null)
            executor.shutdownNow()
        }
        dialog.show()
        loadData(forceRefresh = false)
    }
}
