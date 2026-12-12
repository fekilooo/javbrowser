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
 * 嚴格判定 Stripchat 房間目前是否處於「公開免費直播」狀態。
 * 採用白名單制：只要 status 非 public、或進入任何私密／團體／購票／付費秀模式、
 * 或攝影機標記為不可用，即判定為非公開直播（回傳 isPublicLive = false）。
 */
internal object StripchatRoomBroadcastEvaluator {
    data class Evaluation(
        val isPublicLive: Boolean?,
        val stopReason: String = "",
        val viewersCount: Int? = null,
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
            return Evaluation(false, "主播已進入付費秀，自動停止錄製", viewersCount)
        }
        if (showMode !in freeModes) {
            return Evaluation(false, "主播已進入私密／付費秀（$showMode），自動停止錄製", viewersCount)
        }
        if (showType !in freeModes) {
            return Evaluation(false, "主播已進入私密／付費秀（$showType），自動停止錄製", viewersCount)
        }
        if (roomStatus.isNotEmpty() && roomStatus != "public") {
            val reason = if (roomStatus in offlineStatuses) {
                "主播已下播（$roomStatus），自動停止錄製"
            } else {
                "主播已進入私密／付費秀（$roomStatus），自動停止錄製"
            }
            return Evaluation(false, reason, viewersCount)
        }
        if (!isCamAvailable || !isCamActive) {
            return Evaluation(false, "公開直播畫面已結束（私密秀或下播），自動停止錄製", viewersCount)
        }
        if (hasIsLive && !isLive) {
            return Evaluation(false, "主播已下播，自動停止錄製", viewersCount)
        }
        if (roomStatus == "public" || isLive || isOnline) {
            return Evaluation(true, "", viewersCount)
        }
        return Evaluation(null, "", viewersCount)
    }

    /**
     * Stripchat 進入私人／團體／付費秀時，會將免費觀眾看到的串流降級為 160p（如 284x160）模糊預覽。
     * 只要短邊解析度 <= 200px，即判定為私人秀降質預覽，不應繼續錄影或視為公開直播。
     */
    fun isLowResolutionPrivatePreview(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val shortSide = minOf(width, height)
        return shortSide <= 200
    }

    fun evaluateJson(root: org.json.JSONObject, viewersCount: Int? = null): Evaluation {
        val user = root.optJSONObject("user")?.optJSONObject("user")
        val cam = root.optJSONObject("cam")
        val show = cam?.optJSONObject("show")
        if (user == null && cam == null) return Evaluation(null, "", viewersCount)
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
            viewersCount = viewersCount,
        )
    }
}
