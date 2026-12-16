package com.example.javbrowser

import java.util.Locale

internal enum class StripchatWatchState {
    INACTIVE, RECORDING, STARTING, LIVE_RETRY, WAITING, CHECKING, UNKNOWN;

    companion object {
        fun resolve(active: Boolean, recording: Boolean, starting: Boolean, live: Boolean?, checked: Boolean) = when {
            !active -> INACTIVE
            recording -> RECORDING
            starting -> STARTING
            live == true -> LIVE_RETRY
            live == false -> WAITING
            !checked -> CHECKING
            else -> UNKNOWN
        }
    }
}

/**
 * 單房間與多播共用的 Stripchat 偵測與續錄政策常數。
 */
internal object StripchatBroadcastPolicy {
    const val LOW_RES_PRIVATE_MAX_SHORT_SIDE = 200
    const val API_POLL_RECORDING_MS = 4_000L
    const val API_POLL_RECORDING_MANY_SLOTS_MS = 5_000L
    const val API_POLL_CONFIRMING_MS = 1_500L
    const val API_POLL_WAITING_MS = 8_000L
    const val API_POLL_WAITING_MANY_SLOTS_MS = 10_000L
    const val API_POLL_RETRY_MS = 8_000L
    const val CONFIRM_INTERVAL_MS = 1_500L
    const val STREAM_IDLE_MIN_RECORD_AGE_MS = 10_000L
    const val STREAM_IDLE_STOP_MS = 12_000L
    const val POST_STOP_RESUME_COOLDOWN_MS = 4_000L
    const val AUTO_RELOAD_COOLDOWN_MS = 22_000L

    /** 判斷自動停錄後是否已度過防碎片冷卻期，可重新啟動續錄。 */
    fun canResumeAfterAutoStop(lastAutoStopAtMs: Long, nowMs: Long): Boolean =
        lastAutoStopAtMs <= 0L || (nowMs - lastAutoStopAtMs) >= POST_STOP_RESUME_COOLDOWN_MS
}

/**
 * 嚴格判定 Stripchat 房間目前是否處於「公開免費直播」狀態。
 * 採用白名單制：只要 status 非 public、或進入任何私密／團體／購票／付費秀模式、
 * 或攝影機標記為不可用，即判定為非公開直播（回傳 isPublicLive = false）。
 */
internal object StripchatRoomBroadcastEvaluator {
    data class Evaluation(
        val isPublicLive: Boolean?,
        val stopReason: String = "",
        val viewersCount: Int? = null,
        val shortLabel: String = "",
    )

    private val freeModes = setOf("", "public", "free")

    private val offlineStatuses = setOf(
        "off",
        "offline",
        "away",
        "idle",
        "dnd",
        "donotdisturb",
        "do_not_disturb",
        "paused",
        "break",
        "disabled",
        "banned",
    )

    fun evaluate(
        roomStatusRaw: String?,
        showModeRaw: String?,
        showTypeRaw: String?,
        isPaidShow: Boolean,
        isCamAvailable: Boolean,
        isCamActive: Boolean,
        hasIsLive: Boolean,
        isLive: Boolean,
        isOnline: Boolean,
        viewersCount: Int? = null,
    ): Evaluation {
        val roomStatus = roomStatusRaw.orEmpty().trim().lowercase(Locale.US)
        val showMode = showModeRaw.orEmpty().trim().lowercase(Locale.US)
        val showType = showTypeRaw.orEmpty().trim().lowercase(Locale.US)

        if (isPaidShow) {
            return Evaluation(false, "主播已進入付費秀，自動停止錄製", viewersCount, "付費")
        }
        if (showMode !in freeModes) {
            return Evaluation(false, "主播已進入私密／付費秀（$showMode），自動停止錄製", viewersCount, "私密")
        }
        if (showType !in freeModes) {
            return Evaluation(false, "主播已進入私密／付費秀（$showType），自動停止錄製", viewersCount, "私密")
        }
        if (roomStatus.isNotEmpty() && roomStatus != "public") {
            val (reason, shortLabel) = when {
                roomStatus in offlineStatuses ->
                    "主播已下播（$roomStatus），自動停止錄製" to "離線"
                roomStatus == "p2p" || roomStatus == "p2pvoice" ->
                    "主播已進入一對一／私密秀（$roomStatus），自動停止錄製" to "一對一"
                else ->
                    "主播已進入私密／付費秀（$roomStatus），自動停止錄製" to "私密"
            }
            return Evaluation(false, reason, viewersCount, shortLabel)
        }
        if (!isCamAvailable || !isCamActive) {
            return Evaluation(false, "公開直播畫面已結束（私密秀或下播），自動停止錄製", viewersCount, "非公開")
        }
        if (hasIsLive && !isLive) {
            return Evaluation(false, "主播已下播，自動停止錄製", viewersCount, "離線")
        }
        if (roomStatus == "public" || isLive || isOnline) {
            return Evaluation(true, "", viewersCount, "公開")
        }
        return Evaluation(null, "", viewersCount, "")
    }

    /**
     * Stripchat 進入私人／團體／付費秀時，會將免費觀眾看到的串流降級為 160p（如 284x160）模糊預覽。
     * 只要短邊解析度 <= LOW_RES_PRIVATE_MAX_SHORT_SIDE，即判定為私人秀降質預覽，不應繼續錄影或視為公開直播。
     */
    fun isLowResolutionPrivatePreview(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val shortSide = minOf(width, height)
        return shortSide <= StripchatBroadcastPolicy.LOW_RES_PRIVATE_MAX_SHORT_SIDE
    }

    /** 由 /cam 回傳 JSON 解析即時觀看人數，單房間與多播共用。 */
    fun extractViewerCount(root: org.json.JSONObject): Int? {
        val cam = root.optJSONObject("cam")
        val user = root.optJSONObject("user")?.optJSONObject("user")
        val directCandidates = listOf(
            cam?.optInt("viewersCount", -1),
            user?.optInt("viewersCount", -1),
            root.optInt("viewersCount", -1),
            cam?.optInt("viewers", -1),
        )
        directCandidates.firstOrNull { it != null && it >= 0 }?.let { return it }
        val viewersObj = cam?.optJSONObject("viewers") ?: root.optJSONObject("viewers")
        if (viewersObj != null) {
            val total = viewersObj.optInt("total", -1)
            if (total >= 0) return total
            val all = viewersObj.optInt("all", -1)
            if (all >= 0) return all
            val guests = viewersObj.optInt("guests", -1)
            val members = viewersObj.optInt("members", -1)
            if (guests >= 0 || members >= 0) {
                return guests.coerceAtLeast(0) + members.coerceAtLeast(0)
            }
        }
        return null
    }

    fun evaluateJson(root: org.json.JSONObject, viewersCount: Int? = null): Evaluation {
        val resolvedViewers = viewersCount ?: extractViewerCount(root)
        val user = root.optJSONObject("user")?.optJSONObject("user")
        val cam = root.optJSONObject("cam")
        val show = cam?.optJSONObject("show")
        if (user == null && cam == null) return Evaluation(null, "", resolvedViewers)
        val isPaidShow = (show?.optBoolean("isPaid", false) == true) ||
            ((show?.optInt("price", 0) ?: 0) > 0)
        val isCamAvailable = if (cam != null && cam.has("isCamAvailable")) {
            cam.optBoolean("isCamAvailable", true)
        } else {
            true
        }
        val isCamActive = if (cam != null && cam.has("isCamActive")) {
            cam.optBoolean("isCamActive", true)
        } else {
            true
        }
        return evaluate(
            roomStatusRaw = user?.optString("status"),
            showModeRaw = show?.optString("mode"),
            showTypeRaw = show?.optString("type"),
            isPaidShow = isPaidShow,
            isCamAvailable = isCamAvailable,
            isCamActive = isCamActive,
            hasIsLive = user?.has("isLive") == true,
            isLive = user?.optBoolean("isLive", false) == true,
            isOnline = user?.optBoolean("isOnline", false) == true,
            viewersCount = resolvedViewers,
        )
    }
}

/**
 * 跨管道停錄確認器（單房間與多播共用）：
 * - 單一管道需間隔 minSameSourceIntervalMs 以上再次確認才成立，避免瞬時閃斷誤判。
 * - 不同管道（例如 native-api ＋ video-lowres 或 js-state）彼此交叉確認時立即成立，零延遲停錄。
 */
internal class StripchatStopConfirmationTracker(
    private val minSameSourceIntervalMs: Long = StripchatBroadcastPolicy.CONFIRM_INTERVAL_MS,
) {
    var count: Int = 0
        private set
    var lastAtMs: Long = 0L
        private set
    var lastSource: String = ""
        private set
    var lastReason: String = ""
        private set
    var lastShortLabel: String = ""
        private set

    fun reset() {
        count = 0
        lastAtMs = 0L
        lastSource = ""
        lastReason = ""
        lastShortLabel = ""
    }

    fun recordNonPublic(
        source: String,
        reason: String,
        shortLabel: String,
        nowMs: Long,
    ): Boolean {
        if (reason.isNotBlank()) lastReason = reason
        if (shortLabel.isNotBlank()) lastShortLabel = shortLabel

        if (count == 0) {
            count = 1
            lastAtMs = nowMs
            lastSource = source
            return false
        }
        if (source.isNotBlank() && lastSource.isNotBlank() && source != lastSource) {
            count = 2
            lastAtMs = nowMs
            lastSource = source
            return true
        }
        if (nowMs - lastAtMs >= minSameSourceIntervalMs) {
            count++
            lastAtMs = nowMs
            lastSource = source
        }
        return count >= 2
    }
}

/**
 * 多播 Master .m3u8 單變體畫質過濾器：
 * 鎖定單一變體以避免播放器依視窗大小在 720p / 1080p 間自動切換，造成 MSE 直錄封裝異常。
 */
internal object StripchatM3u8QualityFilter {
    data class Variant(
        val extLine: String,
        val uriLine: String,
        val shortSide: Int,
        val bandwidth: Long,
        val originalOrder: Int,
    )

    private val resolutionRegex = Regex("""RESOLUTION\s*=\s*(\d+)\s*x\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val nameResRegex = Regex("""NAME\s*=\s*"?(\d{3,4})p""", RegexOption.IGNORE_CASE)
    private val uriResRegex = Regex("""[_/-](\d{3,4})p(?:\D|$)""", RegexOption.IGNORE_CASE)
    private val bandwidthRegex = Regex("""(?:AVERAGE-)?BANDWIDTH\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)

    fun filterMasterPlaylist(rawText: String, mode: String): String {
        if (mode == PrivacySettings.MULTI_QUALITY_AUTO || !rawText.contains("#EXT-X-STREAM-INF")) {
            return rawText
        }
        val lines = rawText.split(Regex("\r?\n"))
        val headerLines = mutableListOf<String>()
        val variants = mutableListOf<Variant>()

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
                        Variant(
                            extLine = line,
                            uriLine = uriLine,
                            shortSide = parseShortSide(line, uriLine),
                            bandwidth = parseBandwidth(line),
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

        val chosen = when (mode) {
            PrivacySettings.MULTI_QUALITY_720P -> {
                val atLeast720 = variants.filter { it.shortSide >= 720 }
                if (atLeast720.isNotEmpty()) {
                    atLeast720.minWithOrNull(
                        compareBy<Variant> { it.shortSide }
                            .thenByDescending { it.bandwidth }
                            .thenBy { it.originalOrder }
                    )!!
                } else {
                    pickHighest(variants)
                }
            }
            else -> pickHighest(variants)
        }

        val out = ArrayList<String>(headerLines.size + 2)
        out.addAll(headerLines)
        out.add(chosen.extLine)
        out.add(chosen.uriLine)
        return out.joinToString("\n")
    }

    private fun pickHighest(variants: List<Variant>): Variant =
        variants.maxWithOrNull(
            compareBy<Variant> { it.shortSide }
                .thenBy { it.bandwidth }
                .thenByDescending { it.originalOrder }
        )!!

    private fun parseShortSide(extLine: String, uriLine: String): Int {
        val resMatch = resolutionRegex.find(extLine)
        if (resMatch != null) {
            val w = resMatch.groupValues[1].toIntOrNull() ?: 0
            val h = resMatch.groupValues[2].toIntOrNull() ?: 0
            if (w > 0 && h > 0) return minOf(w, h)
        }
        val nameMatch = nameResRegex.find(extLine)
        if (nameMatch != null) {
            nameMatch.groupValues[1].toIntOrNull()?.let { return it }
        }
        val uriMatch = uriResRegex.find(uriLine)
        if (uriMatch != null) {
            uriMatch.groupValues[1].toIntOrNull()?.let { return it }
        }
        return 0
    }

    private fun parseBandwidth(extLine: String): Long =
        bandwidthRegex.find(extLine)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
}

/**
 * Stripchat 異常中斷錄影的純 Kotlin 復原輔助工具（定期落盤週期、標頭驗證、舊版暫存分組）。
 */
internal object StripchatRecordingRecoveryHelper {
    const val PERIODIC_FLUSH_INTERVAL_MS = 5_000L
    const val MIN_RECOVERABLE_BYTES = 8L * 1024L

    data class LegacyOrphanGroup(
        val key: String,
        val timestampMs: Long,
        val muxedName: String? = null,
        val videoName: String? = null,
        val audioName: String? = null,
    )

    private val legacyNameRegex = Regex("""^stripchat-mse-(muxed|video|audio)-(\d+)-(\d+)\.mp4$""")
    private val validBoxes = setOf("ftyp", "styp", "moov")

    /**
     * 檢查前 8 bytes 是否具備合法的 ISO BMFF / fMP4 容器盒（ftyp / styp / moov）。
     */
    fun hasValidMp4Header(headerBytes: ByteArray): Boolean {
        if (headerBytes.size < 8) return false
        val fourCc = String(headerBytes, 4, 4, Charsets.US_ASCII)
        return fourCc in validBoxes
    }

    /**
     * 將遺留在 cacheDir 的舊版 `stripchat-mse-{track}-{stamp}-{sid}.mp4` 暫存檔依同一工作階段配對並按時間排序。
     */
    fun groupLegacyCacheFileNames(names: List<String>): List<LegacyOrphanGroup> {
        val grouped = LinkedHashMap<String, LegacyOrphanGroup>()
        names.forEach { name ->
            val m = legacyNameRegex.matchEntire(name) ?: return@forEach
            val track = m.groupValues[1]
            val stamp = m.groupValues[2].toLongOrNull() ?: return@forEach
            val sid = m.groupValues[3]
            val key = "$stamp-$sid"
            val prev = grouped[key] ?: LegacyOrphanGroup(key = key, timestampMs = stamp)
            grouped[key] = when (track) {
                "muxed" -> prev.copy(muxedName = name)
                "video" -> prev.copy(videoName = name)
                "audio" -> prev.copy(audioName = name)
                else -> prev
            }
        }
        return grouped.values.sortedWith(
            compareBy<LegacyOrphanGroup> { it.timestampMs }.thenBy { it.key }
        )
    }
}

/**
 * Stripchat 即時縮圖解析器：
 * 統一產生每分鐘整點時間戳的 `img.doppiocdn.org/thumbs/<minuteSec>/<modelId>` 即時預覽圖，
 * 並整理靜態備援網址鏈，確保即時縮圖失效時可平滑退回原預覽／頭像。
 */
internal object StripchatLiveThumbnailResolver {
    data class ResolvedThumbnails(
        val primaryUrl: String,
        val fallbackUrl: String,
        val staticFallbackUrl: String,
    )

    fun currentMinuteBucketSec(nowMs: Long = System.currentTimeMillis()): Long =
        ((nowMs / 1000L).coerceAtLeast(0L) / 60L) * 60L

    fun buildLiveThumbUrl(modelId: Long, nowMs: Long = System.currentTimeMillis()): String {
        if (modelId <= 0L) return ""
        return "https://img.doppiocdn.org/thumbs/${currentMinuteBucketSec(nowMs)}/$modelId"
    }

    fun isLiveSnapshotUrl(url: String): Boolean =
        url.contains("doppiocdn.", ignoreCase = true) &&
            url.contains("/thumbs/", ignoreCase = true)

    fun resolveLive(
        modelId: Long,
        snapshotUrl: String = "",
        previewUrlThumbBig: String = "",
        previewUrlThumbSmall: String = "",
        previewUrl: String = "",
        avatarUrl: String = "",
        savedThumbUrl: String = "",
        nowMs: Long = System.currentTimeMillis(),
        preferDynamicMinute: Boolean = true,
    ): ResolvedThumbnails {
        val dynamicUrl = buildLiveThumbUrl(modelId, nowMs)
        val cleanSnap = snapshotUrl.trim()
        val staticCandidates = listOf(
            previewUrlThumbBig,
            previewUrlThumbSmall,
            previewUrl,
            avatarUrl,
            savedThumbUrl,
        ).map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val staticFallbackUrl = staticCandidates.firstOrNull().orEmpty()

        val primaryUrl = when {
            preferDynamicMinute && dynamicUrl.isNotEmpty() -> dynamicUrl
            cleanSnap.isNotEmpty() -> cleanSnap
            dynamicUrl.isNotEmpty() -> dynamicUrl
            else -> staticFallbackUrl
        }

        val fallbackUrl = (listOf(cleanSnap, dynamicUrl) + staticCandidates)
            .firstOrNull { it.isNotEmpty() && it != primaryUrl }
            .orEmpty()

        return ResolvedThumbnails(
            primaryUrl = primaryUrl,
            fallbackUrl = fallbackUrl,
            staticFallbackUrl = staticFallbackUrl,
        )
    }
}

/**
 * Stripchat 多播分割視窗座標計算器（支援「1 大 + N 小」主從佈局與均分網格，純 Kotlin 供測試驗證）。
 */
internal object MultiMonitorLayoutCalculator {
    const val MIN_STAGE_RATIO = 0.25f
    const val MAX_STAGE_RATIO = 0.85f

    fun clampStageRatio(ratio: Float): Float =
        if (ratio.isFinite()) ratio.coerceIn(MIN_STAGE_RATIO, MAX_STAGE_RATIO) else 0.68f

    enum class VideoFitMode {
        SMART_FILL,
        COVER_ALL,
        CONTAIN_ALL,
    }

    data class SlotRect(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
    )

    fun computeStageLayout(
        totalW: Int,
        totalH: Int,
        isLandscape: Boolean,
        visibleCount: Int,
        mainVideoWidth: Int = 0,
        mainVideoHeight: Int = 0,
        customStageRatio: Float? = null,
    ): List<SlotRect> {
        if (visibleCount <= 0) return emptyList()
        if (totalW <= 0 || totalH <= 0) {
            return List(visibleCount) { SlotRect(0, 0, 1, 1) }
        }
        if (visibleCount == 1) {
            return listOf(SlotRect(0, 0, totalW, totalH))
        }

        val result = ArrayList<SlotRect>(visibleCount)
        val subCount = visibleCount - 1
        val useCompactStage = visibleCount >= 6
        val aspect = if (mainVideoWidth > 0 && mainVideoHeight > 0) {
            (mainVideoWidth.toDouble() / mainVideoHeight.toDouble()).coerceIn(0.45, 2.2)
        } else {
            16.0 / 9.0
        }

        if (isLandscape) {
            // 橫放主從：左主右從，較多從畫面時分兩欄。
            val stageW = if (customStageRatio != null && customStageRatio.isFinite()) {
                val clamped = clampStageRatio(customStageRatio)
                (totalW * clamped).toInt().coerceIn(1, (totalW - 1).coerceAtLeast(1))
            } else {
                val minStageW = (totalW * (if (useCompactStage) 50 else 42) / 100).coerceAtLeast(1)
                val maxStageW = (totalW * (if (useCompactStage) 60 else 78) / 100)
                    .coerceAtMost((totalW - 1).coerceAtLeast(1)).coerceAtLeast(minStageW)
                val idealW = (totalH * aspect).toInt()
                idealW.coerceIn(minStageW, maxStageW)
            }
            val subW = (totalW - stageW).coerceAtLeast(1)
            result.add(SlotRect(left = 0, top = 0, width = stageW, height = totalH))
            if (useCompactStage) {
                appendCenteredStageTiles(result, stageW, 0, subW, totalH, subCount, columns = 2)
                return result
            }
            for (i in 0 until subCount) {
                val y0 = (i * totalH) / subCount
                val y1 = ((i + 1) * totalH) / subCount
                result.add(
                    SlotRect(
                        left = stageW,
                        top = y0,
                        width = subW,
                        height = (y1 - y0).coerceAtLeast(1),
                    )
                )
            }
        } else {
            // 直放主從：上主下從（上方主畫面佔全寬，下方從頁並排或 2x2）
            val stageH = if (customStageRatio != null && customStageRatio.isFinite()) {
                val clamped = clampStageRatio(customStageRatio)
                (totalH * clamped).toInt().coerceIn(1, (totalH - 1).coerceAtLeast(1))
            } else {
                val minStageH = (totalH * (if (useCompactStage) 35 else 32) / 100).coerceAtLeast(1)
                val maxStageH = (totalH * (if (useCompactStage) 45 else 66) / 100)
                    .coerceAtMost((totalH - 1).coerceAtLeast(1)).coerceAtLeast(minStageH)
                val idealH = (totalW / aspect).toInt()
                idealH.coerceIn(minStageH, maxStageH)
            }
            val subAreaH = (totalH - stageH).coerceAtLeast(1)
            result.add(SlotRect(left = 0, top = 0, width = totalW, height = stageH))
            if (useCompactStage) {
                appendCenteredStageTiles(result, 0, stageH, totalW, subAreaH, subCount, columns = 3)
                return result
            }
            val rows = if (subCount <= 3) 1 else 2
            val cols = if (rows == 1) subCount else (subCount + 1) / 2
            for (i in 0 until subCount) {
                val r = i / cols
                val c = i % cols
                val x0 = (c * totalW) / cols
                val x1 = ((c + 1) * totalW) / cols
                val y0 = stageH + (r * subAreaH) / rows
                val y1 = stageH + ((r + 1) * subAreaH) / rows
                result.add(
                    SlotRect(
                        left = x0,
                        top = y0,
                        width = (x1 - x0).coerceAtLeast(1),
                        height = (y1 - y0).coerceAtLeast(1),
                    )
                )
            }
        }
        return result
    }

    private fun appendCenteredStageTiles(
        result: MutableList<SlotRect>,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        count: Int,
        columns: Int,
    ) {
        val rows = (count + columns - 1) / columns
        for (row in 0 until rows) {
            val itemsInRow = minOf(columns, count - row * columns)
            val offset = (width - itemsInRow * width / columns) / 2
            val rowTop = row * height / rows
            val rowBottom = (row + 1) * height / rows
            for (column in 0 until itemsInRow) {
                val x = column * width / columns
                val right = (column + 1) * width / columns
                result.add(SlotRect(left + offset + x, top + rowTop, right - x, rowBottom - rowTop))
            }
        }
    }

    /**
     * 決定指定工位的影片縮放模式（"cover" 零黑邊滿版 / "contain" 完整保留畫面）。
     */
    fun resolveObjectFitForSlot(
        fitMode: VideoFitMode,
        stageMode: Boolean,
        focusedSlotIndex: Int,
        slotIndex: Int,
        totalSlots: Int,
        isLandscape: Boolean = true,
    ): String {
        return when (fitMode) {
            VideoFitMode.COVER_ALL -> "cover"
            VideoFitMode.CONTAIN_ALL -> "contain"
            VideoFitMode.SMART_FILL -> {
                when {
                    focusedSlotIndex in 0 until totalSlots ->
                        if (slotIndex == focusedSlotIndex) "contain" else "cover"
                    stageMode && totalSlots >= 2 ->
                        if (slotIndex == 0) "contain" else "cover"
                    else -> "cover"
                }
            }
        }
    }

    /**
     * 決定指定工位是否應顯示透明聊天疊層：
     * - 主從模式下僅主畫面（index == 0）顯示聊天，其餘從頁一律隱藏。
     * - 單格全螢幕放大時僅聚焦格顯示聊天。
     */
    fun shouldShowChatForSlot(
        chatOverlayEnabled: Boolean,
        stageMode: Boolean,
        focusedSlotIndex: Int,
        slotIndex: Int,
        totalSlots: Int,
    ): Boolean {
        if (!chatOverlayEnabled) return false
        if (focusedSlotIndex in 0 until totalSlots) {
            return slotIndex == focusedSlotIndex
        }
        if (stageMode && totalSlots >= 2) {
            return slotIndex == 0
        }
        return true
    }

    fun computeGridLayout(
        totalW: Int,
        totalH: Int,
        cols: Int,
        rows: Int,
        visibleCount: Int,
    ): List<SlotRect> {
        if (visibleCount <= 0) return emptyList()
        if (totalW <= 0 || totalH <= 0) {
            return List(visibleCount) { SlotRect(0, 0, 1, 1) }
        }
        val safeCols = cols.coerceAtLeast(1)
        val safeRows = rows.coerceAtLeast(1)
        val result = ArrayList<SlotRect>(visibleCount)
        for (idx in 0 until visibleCount) {
            val r = (idx / safeCols).coerceAtMost(safeRows - 1)
            val c = idx % safeCols
            val x0 = (c * totalW) / safeCols
            val x1 = ((c + 1) * totalW) / safeCols
            val y0 = (r * totalH) / safeRows
            val y1 = ((r + 1) * totalH) / safeRows
            result.add(
                SlotRect(
                    left = x0,
                    top = y0,
                    width = (x1 - x0).coerceAtLeast(1),
                    height = (y1 - y0).coerceAtLeast(1),
                )
            )
        }
        return result
    }

    data class PanPosition(
        val xPct: Float,
        val yPct: Float,
    )

    /**
     * 計算 object-fit: cover 模式下，手指拖曳 (dxPx, dyPx) 後的新 object-position 百分比（0f..100f）。
     * - 手指往上拖 (dyPx < 0) 想看下方畫面 -> yPct 增加（朝 100% 移動）。
     * - 已知影片原始寬高時，依實際 cover 溢出像素 1:1 跟手計算；僅溢出單軸時另一軸保持不動。
     */
    fun computeCoverPanPosition(
        startXPct: Float,
        startYPct: Float,
        dxPx: Float,
        dyPx: Float,
        slotW: Int,
        slotH: Int,
        videoW: Int,
        videoH: Int,
        manualZoom: Float = 0f,
    ): PanPosition {
        val sx = startXPct.coerceIn(0f, 100f)
        val sy = startYPct.coerceIn(0f, 100f)
        if (slotW <= 0 || slotH <= 0) return PanPosition(sx, sy)

        if (videoW > 0 && videoH > 0) {
            val widthScale = slotW.toFloat() / videoW
            val heightScale = slotH.toFloat() / videoH
            val scale = if (manualZoom > 0f) minOf(widthScale, heightScale) * manualZoom else maxOf(widthScale, heightScale)
            val overflowX = (videoW * scale - slotW).coerceAtLeast(0f)
            val overflowY = (videoH * scale - slotH).coerceAtLeast(0f)
            val nextX = if (overflowX > 4f) (sx - (dxPx / overflowX) * 100f).coerceIn(0f, 100f) else sx
            val nextY = if (overflowY > 4f) (sy - (dyPx / overflowY) * 100f).coerceIn(0f, 100f) else sy
            return PanPosition(nextX, nextY)
        }

        val fallbackSpanX = (slotW * 0.6f).coerceAtLeast(1f)
        val fallbackSpanY = (slotH * 0.6f).coerceAtLeast(1f)
        return PanPosition(
            xPct = (sx - (dxPx / fallbackSpanX) * 100f).coerceIn(0f, 100f),
            yPct = (sy - (dyPx / fallbackSpanY) * 100f).coerceIn(0f, 100f),
        )
    }

    fun snapPanToCenterIfNear(pct: Float, threshold: Float = 2.5f): Float =
        if (kotlin.math.abs(pct - 50f) <= threshold) 50f else pct.coerceIn(0f, 100f)
}

/**
 * 錄影流量與裝置剩餘空間格式化工具（含低空間閾值警示判斷）。
 */
internal object StorageFormatHelper {
    const val LOW_STORAGE_WARN_BYTES = 2L * 1024L * 1024L * 1024L
    const val LOW_STORAGE_CRITICAL_BYTES = 1L * 1024L * 1024L * 1024L

    fun formatCompactBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        val kb = safe / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(java.util.Locale.US, "%.2fG", gb)
            mb >= 100.0 -> String.format(java.util.Locale.US, "%.0fM", mb)
            mb >= 1.0 -> String.format(java.util.Locale.US, "%.1fM", mb)
            else -> String.format(java.util.Locale.US, "%dK", kb.toLong().coerceAtLeast(0L))
        }
    }

    fun formatStorageGb(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        val gb = safe / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 10.0) {
            String.format(java.util.Locale.US, "%.1fGB", gb)
        } else {
            String.format(java.util.Locale.US, "%.2fGB", gb)
        }
    }

    fun isLowStorageWarning(availableBytes: Long): Boolean =
        availableBytes in 0L until LOW_STORAGE_WARN_BYTES

    fun isCriticalStorage(availableBytes: Long): Boolean =
        availableBytes in 0L until LOW_STORAGE_CRITICAL_BYTES
}
