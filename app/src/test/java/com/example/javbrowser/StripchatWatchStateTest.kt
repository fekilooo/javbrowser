package com.example.javbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StripchatWatchStateTest {
    @Test fun denseStageFitsAllTilesAndCentersIncompleteRows() {
        for (landscape in listOf(true, false)) {
            val width = if (landscape) 2800 else 1260
            val height = if (landscape) 1260 else 2800
            val columns = if (landscape) 2 else 3
            for (count in 6..9) {
                val rects = MultiMonitorLayoutCalculator.computeStageLayout(width, height, landscape, count)
                assertEquals(count, rects.size)
                val main = rects.first()
                val areaLeft = if (landscape) main.width else 0
                val areaTop = if (landscape) 0 else main.height
                val rows = rects.drop(1).groupBy { it.top }.values.toList()
                assertEquals((count - 2) / columns + 1, rows.size)
                assertEquals(areaTop, rows.first().first().top)
                assertEquals(height, rows.last().first().let { it.top + it.height })
                for (row in rows) {
                    val leftGap = row.first().left - areaLeft
                    val rightGap = width - (row.last().left + row.last().width)
                    assertTrue(leftGap >= 0 && rightGap >= 0)
                    assertTrue(kotlin.math.abs(rightGap - leftGap) <= 1)
                    row.forEach { assertTrue(kotlin.math.abs(it.width - (width - areaLeft) / columns) <= 1) }
                }
            }
        }
    }

    @Test fun manualZoomPansOnlyAcrossVisibleOverflow() {
        fun pan(zoom: Float) = MultiMonitorLayoutCalculator.computeCoverPanPosition(
            50f, 50f, 100f, -100f, 400, 400, 1600, 800, manualZoom = zoom
        )
        assertEquals(50f, pan(1f).xPct, 0.01f)
        assertEquals(25f, pan(2f).xPct, 0.01f)
        assertEquals(50f, pan(2f).yPct, 0.01f)
        assertEquals(100f, pan(3f).yPct, 0.01f)
        assertEquals(75f, pan(4f).yPct, 0.01f)
    }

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

    @Test fun evaluatorProducesExpectedShortLabels() {
        val p2p = StripchatRoomBroadcastEvaluator.evaluate(
            roomStatusRaw = "p2p",
            showModeRaw = "",
            showTypeRaw = "",
            isPaidShow = false,
            isCamAvailable = true,
            isCamActive = true,
            hasIsLive = true,
            isLive = true,
            isOnline = true,
        )
        assertEquals("一對一", p2p.shortLabel)

        val privateRoom = StripchatRoomBroadcastEvaluator.evaluate(
            roomStatusRaw = "private",
            showModeRaw = "",
            showTypeRaw = "",
            isPaidShow = false,
            isCamAvailable = true,
            isCamActive = true,
            hasIsLive = true,
            isLive = true,
            isOnline = true,
        )
        assertEquals("私密", privateRoom.shortLabel)

        val paid = StripchatRoomBroadcastEvaluator.evaluate(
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
        assertEquals("付費", paid.shortLabel)

        val offline = StripchatRoomBroadcastEvaluator.evaluate(
            roomStatusRaw = "off",
            showModeRaw = "",
            showTypeRaw = "",
            isPaidShow = false,
            isCamAvailable = true,
            isCamActive = true,
            hasIsLive = true,
            isLive = false,
            isOnline = false,
        )
        assertEquals("離線", offline.shortLabel)
    }

    @Test fun stopTrackerConfirmsSameSourceAfterIntervalAndCrossSourceImmediately() {
        val tracker = StripchatStopConfirmationTracker(minSameSourceIntervalMs = 1_500L)
        assertFalse(tracker.recordNonPublic("native-api", "私密", "私密", 1_000L))
        // 同來源未達 1.5s 不得提前觸發
        assertFalse(tracker.recordNonPublic("native-api", "私密", "私密", 2_000L))
        // 同來源滿 1.5s 後第 2 次確認觸發
        assertTrue(tracker.recordNonPublic("native-api", "私密", "私密", 2_500L))

        tracker.reset()
        assertEquals(0, tracker.count)
        assertFalse(tracker.recordNonPublic("native-api", "私密", "私密", 10_000L))
        // 跨管道（native-api + video-lowres）即使 0ms 差也立刻成立
        assertTrue(tracker.recordNonPublic("video-lowres", "降質預覽", "私密", 10_100L))
        assertEquals("降質預覽", tracker.lastReason)
        assertEquals("私密", tracker.lastShortLabel)
    }

    @Test fun resumeCooldownBlocksPrematureRestartAndAllowsAfterCooldown() {
        val stopAt = 10_000L
        assertTrue(StripchatBroadcastPolicy.canResumeAfterAutoStop(0L, stopAt))
        assertFalse(StripchatBroadcastPolicy.canResumeAfterAutoStop(stopAt, 13_999L))
        assertTrue(StripchatBroadcastPolicy.canResumeAfterAutoStop(stopAt, 14_000L))
    }

    @Test fun m3u8QualityFilterLocksSingleVariantPerMode() {
        val master = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-STREAM-INF:BANDWIDTH=600000,RESOLUTION=426x240,NAME="240p"
            stream_240p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=854x480,NAME="480p"
            stream_480p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720,NAME="720p"
            stream_720p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080,NAME="1080p"
            stream_1080p.m3u8
        """.trimIndent()

        val highest = StripchatM3u8QualityFilter.filterMasterPlaylist(master, PrivacySettings.MULTI_QUALITY_HIGHEST)
        assertEquals(1, highest.lines().count { it.startsWith("#EXT-X-STREAM-INF") })
        assertTrue(highest.contains("stream_1080p.m3u8"))
        assertFalse(highest.contains("stream_720p.m3u8"))
        assertFalse(highest.contains("stream_480p.m3u8"))

        val locked720 = StripchatM3u8QualityFilter.filterMasterPlaylist(master, PrivacySettings.MULTI_QUALITY_720P)
        assertEquals(1, locked720.lines().count { it.startsWith("#EXT-X-STREAM-INF") })
        assertTrue(locked720.contains("stream_720p.m3u8"))
        assertFalse(locked720.contains("stream_1080p.m3u8"))
        assertFalse(locked720.contains("stream_240p.m3u8"))

        val auto = StripchatM3u8QualityFilter.filterMasterPlaylist(master, PrivacySettings.MULTI_QUALITY_AUTO)
        assertEquals(master, auto)

        val sdOnly = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=500000,RESOLUTION=426x240,NAME="240p"
            stream_240p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=854x480,NAME="480p"
            stream_480p.m3u8
        """.trimIndent()
        val fallbackHighest = StripchatM3u8QualityFilter.filterMasterPlaylist(sdOnly, PrivacySettings.MULTI_QUALITY_HIGHEST)
        val fallback720 = StripchatM3u8QualityFilter.filterMasterPlaylist(sdOnly, PrivacySettings.MULTI_QUALITY_720P)
        assertEquals(1, fallbackHighest.lines().count { it.startsWith("#EXT-X-STREAM-INF") })
        assertTrue(fallbackHighest.contains("stream_480p.m3u8"))
        assertEquals(1, fallback720.lines().count { it.startsWith("#EXT-X-STREAM-INF") })
        assertTrue(fallback720.contains("stream_480p.m3u8"))
    }

    @Test fun hotBoardParserFiltersPublicModelsAndSortsByViewers() {
        assertEquals(
            "https://go.rmhfrtnd.com/api/models?limit=120&offset=0&",
            StripchatChannelPickerDialog.HotBoardParser.buildApiUrl("")
        )
        assertEquals(
            "https://go.rmhfrtnd.com/api/models?limit=120&offset=0&modelsCountry=tw&strict=1",
            StripchatChannelPickerDialog.HotBoardParser.buildApiUrl("modelsCountry=tw&strict=1")
        )

        val entries = listOf(
            StripchatChannelPickerDialog.HotBoardParser.RawModelEntry(
                id = 1L,
                username = " Alice ",
                status = "public",
                viewersCount = 250,
                broadcastGender = "Female",
                isNew = false,
                languages = listOf(" ZH ", "", "EN"),
                broadcastHD = true,
                previewUrlThumbBig = "https://img.example/alice_big.jpg",
                snapshotUrl = "https://img.example/alice_snap.jpg",
            ),
            StripchatChannelPickerDialog.HotBoardParser.RawModelEntry(
                id = 2L,
                username = "PrivateBob",
                status = "private",
                viewersCount = 9999,
                broadcastGender = "male",
                isNew = false,
                languages = emptyList(),
                broadcastHD = true,
                previewUrlThumbBig = "https://img.example/priv.jpg",
            ),
            StripchatChannelPickerDialog.HotBoardParser.RawModelEntry(
                id = 3L,
                username = "OfflineCarol",
                status = "off",
                viewersCount = 500,
                broadcastGender = "female",
                isNew = false,
                languages = emptyList(),
                broadcastHD = false,
            ),
            StripchatChannelPickerDialog.HotBoardParser.RawModelEntry(
                id = 4L,
                username = "TopModel",
                status = "PUBLIC",
                viewersCount = 1400,
                broadcastGender = "COUPLE",
                isNew = true,
                languages = listOf("JA"),
                broadcastHD = false,
                avatarUrl = "https://img.example/top_avatar.jpg",
            ),
        )

        val fixedNowMs = 1_797_263_912_000L
        val models = StripchatChannelPickerDialog.HotBoardParser.normalizeAndSort(entries, fixedNowMs)
        assertEquals(2, models.size)
        assertEquals("TopModel", models[0].username)
        assertEquals(1400, models[0].viewersCount)
        assertEquals("couple", models[0].broadcastGender)
        assertEquals("https://img.doppiocdn.org/thumbs/1797263880/4", models[0].thumbnailUrl)
        assertEquals("https://img.example/top_avatar.jpg", models[0].fallbackThumbUrl)
        assertEquals(listOf("ja"), models[0].languages)
        assertTrue(models[0].isNew)

        assertEquals("Alice", models[1].username)
        assertEquals("female", models[1].broadcastGender)
        assertEquals(listOf("zh", "en"), models[1].languages)
        assertEquals("https://img.doppiocdn.org/thumbs/1797263880/1", models[1].thumbnailUrl)
        assertEquals("https://img.example/alice_big.jpg", models[1].fallbackThumbUrl)
        assertTrue(models[1].broadcastHD)
    }

    @Test fun liveThumbnailResolverBuildsMinuteUrlAndFallbacks() {
        val nowMs = 1_797_263_912_000L
        assertEquals(1_797_263_880L, StripchatLiveThumbnailResolver.currentMinuteBucketSec(nowMs))

        val withSnap = StripchatLiveThumbnailResolver.resolveLive(
            modelId = 232208681L,
            snapshotUrl = "https://img.doppiocdn.com/thumbs/1797263850/232208681",
            previewUrlThumbBig = "https://static-proxy.strpst.com/previews/big.webp",
            avatarUrl = "https://static-proxy.strpst.com/avatars/a.webp",
            nowMs = nowMs,
            preferDynamicMinute = true,
        )
        assertEquals("https://img.doppiocdn.org/thumbs/1797263880/232208681", withSnap.primaryUrl)
        assertEquals("https://img.doppiocdn.com/thumbs/1797263850/232208681", withSnap.fallbackUrl)
        assertEquals("https://static-proxy.strpst.com/previews/big.webp", withSnap.staticFallbackUrl)

        val noId = StripchatLiveThumbnailResolver.resolveLive(
            modelId = 0L,
            snapshotUrl = "https://img.doppiocdn.com/thumbs/1797263850/999",
            previewUrlThumbBig = "https://static-proxy.strpst.com/previews/big.webp",
            avatarUrl = "https://static-proxy.strpst.com/avatars/a.webp",
            nowMs = nowMs,
            preferDynamicMinute = true,
        )
        assertEquals("https://img.doppiocdn.com/thumbs/1797263850/999", noId.primaryUrl)
        assertEquals("https://static-proxy.strpst.com/previews/big.webp", noId.fallbackUrl)

        val noIdNoSnap = StripchatLiveThumbnailResolver.resolveLive(
            modelId = 0L,
            snapshotUrl = "",
            previewUrlThumbBig = "",
            avatarUrl = "https://static-proxy.strpst.com/avatars/a.webp",
            nowMs = nowMs,
            preferDynamicMinute = true,
        )
        assertEquals("https://static-proxy.strpst.com/avatars/a.webp", noIdNoSnap.primaryUrl)
        assertEquals("", noIdNoSnap.fallbackUrl)

        assertTrue(StripchatLiveThumbnailResolver.isLiveSnapshotUrl("https://img.doppiocdn.org/thumbs/1797263880/1"))
        assertTrue(StripchatLiveThumbnailResolver.isLiveSnapshotUrl("https://img.doppiocdn.com/thumbs/1797263880/1"))
        assertFalse(StripchatLiveThumbnailResolver.isLiveSnapshotUrl("https://static-proxy.strpst.com/previews/big.webp"))
    }

    @Test fun recoveryHelperValidatesMp4HeaderAndGroupsLegacyCacheFiles() {
        fun headerFor(box: String): ByteArray =
            byteArrayOf(0, 0, 0, 24) + box.toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0, 0, 0)

        assertTrue(StripchatRecordingRecoveryHelper.hasValidMp4Header(headerFor("ftyp")))
        assertTrue(StripchatRecordingRecoveryHelper.hasValidMp4Header(headerFor("styp")))
        assertTrue(StripchatRecordingRecoveryHelper.hasValidMp4Header(headerFor("moov")))
        assertFalse(StripchatRecordingRecoveryHelper.hasValidMp4Header(ByteArray(0)))
        assertFalse(StripchatRecordingRecoveryHelper.hasValidMp4Header(byteArrayOf(0, 0, 0, 8, 'f'.code.toByte())))
        assertFalse(StripchatRecordingRecoveryHelper.hasValidMp4Header(ByteArray(12)))
        assertFalse(StripchatRecordingRecoveryHelper.hasValidMp4Header(headerFor("webm")))

        val groups = StripchatRecordingRecoveryHelper.groupLegacyCacheFileNames(
            listOf(
                "stripchat-mse-muxed-2000-2.mp4",
                "stripchat-remux-12345.mp4",
                "stripchat-mse-audio-1000-1.mp4",
                "stripchat-mse-video-1000-1.mp4",
                "other-file.tmp",
            )
        )
        assertEquals(2, groups.size)
        assertEquals("1000-1", groups[0].key)
        assertEquals(1000L, groups[0].timestampMs)
        assertEquals("stripchat-mse-video-1000-1.mp4", groups[0].videoName)
        assertEquals("stripchat-mse-audio-1000-1.mp4", groups[0].audioName)
        assertEquals(null, groups[0].muxedName)

        assertEquals("2000-2", groups[1].key)
        assertEquals(2000L, groups[1].timestampMs)
        assertEquals("stripchat-mse-muxed-2000-2.mp4", groups[1].muxedName)
    }

    @Test fun playbackResumePolicyHandlesShortCompletedAndNormalization() {
        assertFalse(PlaybackResumePolicy.shouldSave(4.9, 120.0))
        assertFalse(PlaybackResumePolicy.shouldSave(10.0, 20.0))
        assertTrue(PlaybackResumePolicy.shouldSave(12.0, 120.0))
        assertFalse(PlaybackResumePolicy.shouldSave(109.0, 120.0))
        assertFalse(PlaybackResumePolicy.shouldSave(970.0, 1000.0))
        assertTrue(PlaybackResumePolicy.isCompleted(970.0, 1000.0))
        assertTrue(PlaybackResumePolicy.isCompleted(110.0, 120.0))

        assertEquals(
            "https://missav.ai/dm18/abc-123",
            PlaybackResumePolicy.normalizeKey("https://missav.ai/dm18/abc-123#top", "https://cdn.example/123.m3u8?token=xyz")
        )
        assertEquals(
            "content://media/external/video/media/42",
            PlaybackResumePolicy.normalizeKey("http://127.0.0.1:8888/local.mp4", "content://media/external/video/media/42")
        )
        assertEquals(
            "https://cdn.example/video/master.m3u8",
            PlaybackResumePolicy.normalizeKey("", "https://cdn.example/video/master.m3u8?exp=12345&sig=abc")
        )
    }

    @Test fun multiMonitorLayoutCalculatorComputesStageAndGridWithoutOverlap() {
        fun assertNoOverlapWithinBounds(rects: List<MultiMonitorLayoutCalculator.SlotRect>, totalW: Int, totalH: Int) {
            rects.forEach { r ->
                assertTrue(r.left >= 0 && r.top >= 0)
                assertTrue(r.width > 0 && r.height > 0)
                assertTrue(r.left + r.width <= totalW)
                assertTrue(r.top + r.height <= totalH)
            }
            for (i in rects.indices) {
                for (j in i + 1 until rects.size) {
                    val a = rects[i]
                    val b = rects[j]
                    val overlapX = minOf(a.left + a.width, b.left + b.width) - maxOf(a.left, b.left)
                    val overlapY = minOf(a.top + a.height, b.top + b.height) - maxOf(a.top, b.top)
                    assertFalse("Rects $i and $j overlapped", overlapX > 0 && overlapY > 0)
                }
            }
        }

        // 橫屏主從 (2, 4, 5)：16:9 主畫面貼合 78%，9:16 手機直播自動收窄至 42%
        listOf(2, 4, 5).forEach { count ->
            val rects169 = MultiMonitorLayoutCalculator.computeStageLayout(
                1920, 1080, isLandscape = true, visibleCount = count,
                mainVideoWidth = 1920, mainVideoHeight = 1080
            )
            assertEquals(count, rects169.size)
            assertNoOverlapWithinBounds(rects169, 1920, 1080)
            assertEquals(1497, rects169[0].width)
            assertEquals(1080, rects169[0].height)
            for (i in 1 until count) {
                assertEquals(1497, rects169[i].left)
                assertEquals(423, rects169[i].width)
                if (i > 1) assertTrue(rects169[i].top >= rects169[i - 1].top + rects169[i - 1].height)
            }

            val rects916 = MultiMonitorLayoutCalculator.computeStageLayout(
                1920, 1080, isLandscape = true, visibleCount = count,
                mainVideoWidth = 720, mainVideoHeight = 1280
            )
            assertEquals(count, rects916.size)
            assertNoOverlapWithinBounds(rects916, 1920, 1080)
            assertEquals(806, rects916[0].width)
            assertEquals(1080, rects916[0].height)
        }

        // 直放主從 (2, 4, 5)：上主下從（上方主畫面全寬，下方從頁橫排或 2x2），16:9 主高 32%（768）、9:16 主高 66%（1584）
        listOf(2, 4, 5).forEach { count ->
            val rects169 = MultiMonitorLayoutCalculator.computeStageLayout(
                1080, 2400, isLandscape = false, visibleCount = count,
                mainVideoWidth = 1920, mainVideoHeight = 1080
            )
            assertEquals(count, rects169.size)
            assertNoOverlapWithinBounds(rects169, 1080, 2400)
            assertEquals(0, rects169[0].left)
            assertEquals(0, rects169[0].top)
            assertEquals(1080, rects169[0].width)
            assertEquals(768, rects169[0].height)
            for (i in 1 until count) {
                assertTrue(rects169[i].top >= 768)
            }

            val rects916 = MultiMonitorLayoutCalculator.computeStageLayout(
                1080, 2400, isLandscape = false, visibleCount = count,
                mainVideoWidth = 720, mainVideoHeight = 1280
            )
            assertEquals(count, rects916.size)
            assertNoOverlapWithinBounds(rects916, 1080, 2400)
            assertEquals(0, rects916[0].left)
            assertEquals(0, rects916[0].top)
            assertEquals(1080, rects916[0].width)
            assertEquals(1584, rects916[0].height)
            for (i in 1 until count) {
                assertTrue(rects916[i].top >= 1584)
            }
        }

        // 手動自訂分屏比例：橫放控制左右寬度、直放控制上下高度（極端 0.05 / 0.99 安全夾限在 25% ~ 85%）
        val customLand = MultiMonitorLayoutCalculator.computeStageLayout(
            1920, 1080, isLandscape = true, visibleCount = 4, customStageRatio = 0.55f
        )
        assertNoOverlapWithinBounds(customLand, 1920, 1080)
        assertEquals(1056, customLand[0].width)
        assertEquals(1056, customLand[1].left)
        assertEquals(864, customLand[1].width)

        val customPort = MultiMonitorLayoutCalculator.computeStageLayout(
            1080, 2400, isLandscape = false, visibleCount = 4, customStageRatio = 0.55f
        )
        assertNoOverlapWithinBounds(customPort, 1080, 2400)
        assertEquals(1080, customPort[0].width)
        assertEquals(1320, customPort[0].height)
        assertEquals(1320, customPort[1].top)
        assertEquals(1080, customPort[1].height)

        val clampedMin = MultiMonitorLayoutCalculator.computeStageLayout(
            1000, 2000, isLandscape = false, visibleCount = 3, customStageRatio = 0.05f
        )
        assertNoOverlapWithinBounds(clampedMin, 1000, 2000)
        assertEquals(500, clampedMin[0].height)
        assertEquals(1500, clampedMin[1].height)

        val clampedMax = MultiMonitorLayoutCalculator.computeStageLayout(
            1000, 2000, isLandscape = false, visibleCount = 3, customStageRatio = 0.99f
        )
        assertNoOverlapWithinBounds(clampedMax, 1000, 2000)
        assertEquals(1700, clampedMax[0].height)
        assertEquals(300, clampedMax[1].height)

        // 智慧滿版 / 全部滿版 / 全部完整 解析規則
        assertEquals(
            "contain",
            MultiMonitorLayoutCalculator.resolveObjectFitForSlot(
                MultiMonitorLayoutCalculator.VideoFitMode.SMART_FILL, true, -1, 0, 4, isLandscape = true
            )
        )
        assertEquals(
            "contain",
            MultiMonitorLayoutCalculator.resolveObjectFitForSlot(
                MultiMonitorLayoutCalculator.VideoFitMode.SMART_FILL, true, -1, 0, 4, isLandscape = false
            )
        )
        assertEquals(
            "cover",
            MultiMonitorLayoutCalculator.resolveObjectFitForSlot(
                MultiMonitorLayoutCalculator.VideoFitMode.SMART_FILL, true, -1, 1, 4, isLandscape = true
            )
        )
        assertEquals(
            "cover",
            MultiMonitorLayoutCalculator.resolveObjectFitForSlot(
                MultiMonitorLayoutCalculator.VideoFitMode.SMART_FILL, true, -1, 1, 4, isLandscape = false
            )
        )
        assertEquals(
            "cover",
            MultiMonitorLayoutCalculator.resolveObjectFitForSlot(
                MultiMonitorLayoutCalculator.VideoFitMode.SMART_FILL, false, -1, 0, 4
            )
        )
        assertEquals(
            "contain",
            MultiMonitorLayoutCalculator.resolveObjectFitForSlot(
                MultiMonitorLayoutCalculator.VideoFitMode.SMART_FILL, false, 2, 2, 4
            )
        )
        assertEquals(
            "cover",
            MultiMonitorLayoutCalculator.resolveObjectFitForSlot(
                MultiMonitorLayoutCalculator.VideoFitMode.COVER_ALL, true, -1, 0, 4
            )
        )
        assertEquals(
            "contain",
            MultiMonitorLayoutCalculator.resolveObjectFitForSlot(
                MultiMonitorLayoutCalculator.VideoFitMode.CONTAIN_ALL, true, -1, 1, 4
            )
        )

        // 聊天顯示規則：主從模式僅主畫面(0)顯示，其餘從頁不顯示
        assertTrue(MultiMonitorLayoutCalculator.shouldShowChatForSlot(true, true, -1, 0, 4))
        assertFalse(MultiMonitorLayoutCalculator.shouldShowChatForSlot(true, true, -1, 1, 4))
        assertFalse(MultiMonitorLayoutCalculator.shouldShowChatForSlot(true, true, -1, 2, 4))
        assertFalse(MultiMonitorLayoutCalculator.shouldShowChatForSlot(false, true, -1, 0, 4))
        assertTrue(MultiMonitorLayoutCalculator.shouldShowChatForSlot(true, false, -1, 2, 4))
        assertFalse(MultiMonitorLayoutCalculator.shouldShowChatForSlot(true, false, 2, 0, 4))
        assertTrue(MultiMonitorLayoutCalculator.shouldShowChatForSlot(true, false, 2, 2, 4))

        // 均分 4 格與 9 格
        val grid4 = MultiMonitorLayoutCalculator.computeGridLayout(1080, 1920, cols = 2, rows = 2, visibleCount = 4)
        assertEquals(4, grid4.size)
        assertNoOverlapWithinBounds(grid4, 1080, 1920)

        val grid9 = MultiMonitorLayoutCalculator.computeGridLayout(1920, 1080, cols = 3, rows = 3, visibleCount = 9)
        assertEquals(9, grid9.size)
        assertNoOverlapWithinBounds(grid9, 1920, 1080)
    }

    @Test fun storageFormatHelperFormatsSizesAndFlagsLowSpace() {
        assertEquals("512K", StorageFormatHelper.formatCompactBytes(512L * 1024L))
        assertEquals("12.5M", StorageFormatHelper.formatCompactBytes((12.5 * 1024.0 * 1024.0).toLong()))
        assertEquals("285M", StorageFormatHelper.formatCompactBytes(285L * 1024L * 1024L))
        assertEquals("1.50G", StorageFormatHelper.formatCompactBytes((1.5 * 1024.0 * 1024.0 * 1024.0).toLong()))

        assertEquals("18.4GB", StorageFormatHelper.formatStorageGb((18.4 * 1024.0 * 1024.0 * 1024.0).toLong()))
        assertEquals("1.50GB", StorageFormatHelper.formatStorageGb((1.5 * 1024.0 * 1024.0 * 1024.0).toLong()))

        assertFalse(StorageFormatHelper.isLowStorageWarning(3L * 1024L * 1024L * 1024L))
        assertTrue(StorageFormatHelper.isLowStorageWarning(1500L * 1024L * 1024L))
        assertFalse(StorageFormatHelper.isCriticalStorage(1500L * 1024L * 1024L))
        assertTrue(StorageFormatHelper.isCriticalStorage(800L * 1024L * 1024L))
    }

    @Test fun coverPanPositionMovesNaturallyWithOverflowAndSnapsCenter() {
        // 直拍影片 720x1280 放進 400x400 正方格：scale = 400/720 = 0.5556 -> overflowY ≈ 311.11px，overflowX = 0px
        val panY = MultiMonitorLayoutCalculator.computeCoverPanPosition(
            startXPct = 50f,
            startYPct = 50f,
            dxPx = 30f,
            dyPx = -155.555f,
            slotW = 400,
            slotH = 400,
            videoW = 720,
            videoH = 1280,
        )
        assertEquals(50f, panY.xPct, 0.01f)
        assertEquals(100f, panY.yPct, 0.5f)

        // 橫拍影片 1920x1080 放進 400x800 直條格：僅 X 軸溢出，往左拖 (dx < 0) 使 xPct 增加、yPct 維持 50%
        val panX = MultiMonitorLayoutCalculator.computeCoverPanPosition(
            startXPct = 50f,
            startYPct = 50f,
            dxPx = -120f,
            dyPx = 40f,
            slotW = 400,
            slotH = 800,
            videoW = 1920,
            videoH = 1080,
        )
        assertTrue(panX.xPct > 50f)
        assertEquals(50f, panX.yPct, 0.01f)

        assertEquals(50f, MultiMonitorLayoutCalculator.snapPanToCenterIfNear(48.0f), 0.01f)
        assertEquals(50f, MultiMonitorLayoutCalculator.snapPanToCenterIfNear(52.0f), 0.01f)
        assertEquals(45.0f, MultiMonitorLayoutCalculator.snapPanToCenterIfNear(45.0f), 0.01f)
    }

    @Test fun favoriteLiveParserResolvesLiveOfflineAndFreshThumbnails() {
        val nowMs = 1_797_300_000_000L
        val snapTs = (nowMs / 1000L) - 30L
        val liveRes = StripchatChannelPickerDialog.FavoriteLiveParser.parseRawFields(
            fields = StripchatChannelPickerDialog.FavoriteLiveParser.RawStatusFields(
                roomStatus = "public",
                hasIsLive = true,
                isLive = true,
                modelId = 987654L,
                snapshotTimestamp = snapTs,
                viewersCount = 432,
                previewUrlThumbBig = "https://img.example/big.jpg",
                avatarUrlThumb = "https://img.example/avatar.jpg",
                languages = listOf(" ZH ", "EN"),
                topic = "Welcome",
            ),
            nowMs = nowMs,
        )
        assertEquals("LIVE", liveRes.status)
        assertEquals("public", liveRes.roomStatus)
        assertEquals(432, liveRes.viewersCount)
        assertEquals("https://img.doppiocdn.org/thumbs/$snapTs/987654", liveRes.thumbnailUrl)
        assertEquals(listOf("zh", "en"), liveRes.languages)

        val offRes = StripchatChannelPickerDialog.FavoriteLiveParser.parseRawFields(
            fields = StripchatChannelPickerDialog.FavoriteLiveParser.RawStatusFields(
                roomStatus = "off",
                hasIsLive = true,
                isLive = false,
                modelId = 987654L,
                previewUrlThumbBig = "https://img.example/big.jpg",
                avatarUrlThumb = "https://img.example/avatar.jpg",
            ),
            nowMs = nowMs,
        )
        assertEquals("OFFLINE", offRes.status)
        assertFalse(StripchatLiveThumbnailResolver.isLiveSnapshotUrl(offRes.thumbnailUrl))
        assertEquals("https://img.example/avatar.jpg", offRes.thumbnailUrl)

        val privRes = StripchatChannelPickerDialog.FavoriteLiveParser.parseRawFields(
            fields = StripchatChannelPickerDialog.FavoriteLiveParser.RawStatusFields(
                roomStatus = "private",
                hasIsLive = true,
                isLive = true,
                modelId = 987654L,
            ),
            nowMs = nowMs,
        )
        assertEquals("LIVE", privRes.status)
        assertEquals("private", privRes.roomStatus)
    }
}
