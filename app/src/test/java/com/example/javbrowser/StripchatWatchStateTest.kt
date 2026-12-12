package com.example.javbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StripchatWatchStateTest {
    @Test fun failedStatusLookupIsNeverDisplayedAsWaitingForBroadcast() {
        assertEquals(StripchatWatchState.CHECKING, StripchatWatchState.resolve(true, false, false, null, false))
        assertEquals(StripchatWatchState.UNKNOWN, StripchatWatchState.resolve(true, false, false, null, true))
        assertEquals(StripchatWatchState.WAITING, StripchatWatchState.resolve(true, false, false, false, true))
    }

    @Test fun distinguishesLiveButNotRecordingFromOfflineAndPreservesActualRecording() {
        assertEquals(StripchatWatchState.LIVE_RETRY, StripchatWatchState.resolve(true, false, false, true, true))
        assertEquals(StripchatWatchState.STARTING, StripchatWatchState.resolve(true, false, true, true, true))
        assertEquals(StripchatWatchState.RECORDING, StripchatWatchState.resolve(true, true, false, null, true))
        assertEquals(StripchatWatchState.INACTIVE, StripchatWatchState.resolve(false, false, false, true, true))
    }

    @Test fun privateAndPaidShowsAreNeverTreatedAsPublicLiveEvenWhenIsLiveTrue() {
        val nonPublicStatuses = listOf(
            "private",
            "p2p",
            "p2pVoice",
            "groupShow",
            "ticketShow",
            "virtualPrivate",
            "exclusive",
            "fanClub",
            "vip",
            "spy",
        )
        nonPublicStatuses.forEach { status ->
            val result = StripchatRoomBroadcastEvaluator.evaluate(
                roomStatusRaw = status,
                showModeRaw = "",
                showTypeRaw = "",
                isPaidShow = false,
                isCamAvailable = true,
                isCamActive = true,
                hasIsLive = true,
                isLive = true,
                isOnline = true,
            )
            assertEquals("Expected status=$status to stop recording", false, result.isPublicLive)
            assertTrue(result.stopReason.contains("私密") || result.stopReason.contains("付費"))
        }
    }

    @Test fun paidShowModeOrUnavailableCamStopsRecordingImmediately() {
        val byShowMode = StripchatRoomBroadcastEvaluator.evaluate(
            roomStatusRaw = "public",
            showModeRaw = "ticket",
            showTypeRaw = "",
            isPaidShow = false,
            isCamAvailable = true,
            isCamActive = true,
            hasIsLive = true,
            isLive = true,
            isOnline = true,
        )
        assertEquals(false, byShowMode.isPublicLive)

        val byPaidFlag = StripchatRoomBroadcastEvaluator.evaluate(
            roomStatusRaw = "public",
            showModeRaw = "",
            showTypeRaw = "",
            isPaidShow = true,
            isCamAvailable = true,
            isCamActive = true,
            hasIsLive = true,
            isLive = true,
            isOnline = true,
        )
        assertEquals(false, byPaidFlag.isPublicLive)

        val byCamUnavailable = StripchatRoomBroadcastEvaluator.evaluate(
            roomStatusRaw = "public",
            showModeRaw = "",
            showTypeRaw = "",
            isPaidShow = false,
            isCamAvailable = false,
            isCamActive = true,
            hasIsLive = true,
            isLive = true,
            isOnline = true,
        )
        assertEquals(false, byCamUnavailable.isPublicLive)
    }

    @Test fun publicFreeBroadcastRemainsLive() {
        val result = StripchatRoomBroadcastEvaluator.evaluate(
            roomStatusRaw = "public",
            showModeRaw = "",
            showTypeRaw = "",
            isPaidShow = false,
            isCamAvailable = true,
            isCamActive = true,
            hasIsLive = true,
            isLive = true,
            isOnline = true,
            viewersCount = 321,
        )
        assertEquals(true, result.isPublicLive)
        assertEquals(321, result.viewersCount)
    }

    @Test fun detects160pPrivatePreviewResolutionDrop() {
        assertTrue(StripchatRoomBroadcastEvaluator.isLowResolutionPrivatePreview(284, 160))
        assertTrue(StripchatRoomBroadcastEvaluator.isLowResolutionPrivatePreview(160, 284))
        assertTrue(StripchatRoomBroadcastEvaluator.isLowResolutionPrivatePreview(214, 160))
        assertTrue(StripchatRoomBroadcastEvaluator.isLowResolutionPrivatePreview(320, 180))
        assertEquals(false, StripchatRoomBroadcastEvaluator.isLowResolutionPrivatePreview(640, 360))
        assertEquals(false, StripchatRoomBroadcastEvaluator.isLowResolutionPrivatePreview(854, 480))
        assertEquals(false, StripchatRoomBroadcastEvaluator.isLowResolutionPrivatePreview(1280, 720))
        assertEquals(false, StripchatRoomBroadcastEvaluator.isLowResolutionPrivatePreview(1920, 1080))
        assertEquals(false, StripchatRoomBroadcastEvaluator.isLowResolutionPrivatePreview(0, 0))
    }
}
