@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.shangjin.frameecho.app.ui.player

import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.SeekParameters
import com.shangjin.frameecho.app.ui.player.components.DEFAULT_SCRUBBING_MODE_PARAMETERS
import com.shangjin.frameecho.app.ui.player.components.PREVIEW_GOP_DECEL_PREWARM_DELAY_MS
import com.shangjin.frameecho.app.ui.player.components.runScrubSeekPipeline
import com.shangjin.frameecho.core.media.export.FrameExporter
import com.shangjin.frameecho.core.media.extraction.FrameExtractor
import com.shangjin.frameecho.core.media.extraction.ScrubPreviewExtractor
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerSeekCoordinatorTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun initMedia3HostJvmStubs() {
            mockkStatic(Util::class)
            every { Util.isRunningOnEmulator() } returns false
        }

        @JvmStatic
        @AfterClass
        fun tearDownMedia3HostJvmStubs() {
            unmockkStatic(Util::class)
        }
    }

    private class Harness(
        scope: CoroutineScope,
        initialPosMs: Long = 0L,
        initialPreviewLive: Boolean = false,
        withLooperBarrier: Boolean = false,
        syncDiscontinuityOnSeek: Boolean = false,
        updatePosOnSeek: Boolean = false,
    ) {
        var pos = initialPosMs
        var state = Player.STATE_READY
        var playing = false
        var previewLive = initialPreviewLive
        var clearCalls = 0
        var emitDiscontinuityOnSeek = syncDiscontinuityOnSeek
        val sought = mutableListOf<Long>()
        val events = mutableListOf<String>()
        val barriers = mutableListOf<PlayerMessage.Target>()
        lateinit var coord: PlayerSeekCoordinator

        val player: ExoPlayer =
            mockk(relaxed = true) {
                every { isPlaying } answers { playing }
                every { playbackState } answers { state }
                every { currentPosition } answers { pos }
                if (withLooperBarrier) {
                    val mainLooper =
                        mockk<Looper>(relaxed = true) {
                            every { thread } returns Thread.currentThread()
                        }
                    every { applicationLooper } returns mainLooper
                    every { createMessage(any()) } answers {
                        val t = firstArg<PlayerMessage.Target>()
                        barriers.add(t)
                        mockk<PlayerMessage>(relaxed = true) { every { target } returns t }
                    }
                }
                every { setScrubbingModeEnabled(any()) } answers { events.add("scrubMode(${firstArg<Boolean>()})") }
                every { setSeekParameters(any()) } answers {
                    events.add("seekParams(${if (firstArg<SeekParameters>() == SeekParameters.EXACT) "EXACT" else "CLOSEST_SYNC"})")
                }
                every { seekTo(any()) } answers {
                    val t = firstArg<Long>()
                    if (updatePosOnSeek) pos = t
                    sought.add(t)
                    events.add("seekTo($t)")
                    if (emitDiscontinuityOnSeek) coord.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SEEK, t)
                }
            }

        init {
            coord =
                PlayerSeekCoordinator(
                    scope = scope,
                    isScrubPreviewLive = { previewLive },
                    onClearScrubPreview = {
                        previewLive = false
                        clearCalls++
                        events.add("clearPreview")
                    },
                )
        }

        fun settle(posMs: Long = pos) {
            pos = posMs
            coord.onNewVideoSession(player, posMs)
            coord.onRenderedFirstFrame(player)
            sought.clear()
            events.clear()
        }

        fun startScrub(
            startMs: Long = pos,
            live: Boolean = previewLive,
        ) {
            coord.enableScrubbingMode(player, DEFAULT_SCRUBBING_MODE_PARAMETERS, startMs)
            previewLive = live
        }

        fun release(
            targetMs: Long,
            resume: Boolean = false,
        ): ExactSeekOutcome {
            coord.onScrubStateChanged(false, targetMs, false)
            return coord.onDragReleaseExactSeek(player, targetMs, resume)
        }

        fun renderAt(posMs: Long) {
            pos = posMs
            coord.onRenderedFirstFrame(player)
        }
    }

    @Test
    fun `initial video load shows buffering indicator after 500ms and clears immediately on first frame`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this)
            h.coord.onNewVideoSession(h.player, 0L)
            h.coord.onPlaybackStateChanged(Player.STATE_BUFFERING)
            runCurrent()
            assertFalse(h.coord.showBufferingIndicator)

            advanceTimeBy(PlayerSeekCoordinator.INITIAL_BUFFERING_DELAY_MS - 1L)
            runCurrent()
            assertFalse(h.coord.showBufferingIndicator)

            advanceTimeBy(1L)
            runCurrent()
            assertTrue(h.coord.showBufferingIndicator)

            h.coord.onRenderedFirstFrame(h.player)
            assertFalse(h.coord.showBufferingIndicator)
            assertTrue(h.coord.hasRenderedFirstFrame)
            assertEquals(0L, h.coord.settledExactPositionMs)
            assertEquals(0, h.clearCalls)
        }

    @Test
    fun `sustained STATE_BUFFERING during slider drag and post-release seek never flashes loading indicator`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPosMs = 2_000L)
            h.coord.onNewVideoSession(h.player, 2_000L)
            h.coord.onPlaybackStateChanged(Player.STATE_READY)
            h.coord.onRenderedFirstFrame(h.player)
            assertTrue(h.coord.hasRenderedFirstFrame)
            assertFalse(h.coord.showBufferingIndicator)

            h.startScrub(2_000L, live = true)
            h.coord.onScrubStateChanged(true, 15_000L, false)
            h.coord.issueCoarseSeek(h.player, 15_000L)
            h.coord.onPlaybackStateChanged(Player.STATE_BUFFERING)

            repeat(8) {
                advanceTimeBy(100L)
                runCurrent()
                assertFalse(h.coord.showBufferingIndicator)
            }

            h.release(15_420L)
            assertFalse(h.coord.showBufferingIndicator)
            repeat(8) {
                advanceTimeBy(100L)
                runCurrent()
                assertFalse(h.coord.showBufferingIndicator)
            }

            h.renderAt(15_420L)
            assertFalse(h.previewLive)
            assertFalse(h.coord.showBufferingIndicator)
            assertEquals(15_420L, h.coord.settledExactPositionMs)
        }

    @Test
    fun `live scrub preview suppresses initial buffering indicator before main player renders first frame`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPreviewLive = true)
            h.coord.onNewVideoSession(h.player, 0L)
            h.coord.onPlaybackStateChanged(Player.STATE_BUFFERING)
            advanceTimeBy(1_000L)
            runCurrent()
            assertFalse(h.coord.showBufferingIndicator)

            h.coord.onRenderedFirstFrame(h.player)
            assertFalse(h.coord.showBufferingIndicator)
        }

    @Test
    fun `pausing 90ms before release skips redundant seekTo and retires preview in 0ms`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, updatePosOnSeek = true)
            h.settle(0L)

            h.startScrub(0L, live = true)
            h.coord.onScrubStateChanged(true, 12_340L, false)
            assertEquals(ExactSeekOutcome.ISSUED, h.coord.issueExactSeek(h.player, 12_340L, true))
            assertEquals(listOf(12_340L), h.sought)

            h.coord.onRenderedFirstFrame(h.player)
            assertFalse(h.previewLive)
            assertEquals(1, h.clearCalls)

            h.previewLive = true
            assertEquals(ExactSeekOutcome.ALREADY_SETTLED, h.release(12_340L))
            assertEquals(listOf(12_340L), h.sought)
            assertFalse(h.previewLive)
            assertFalse(h.coord.isScrubbingModeActive)
        }

    @Test
    fun `releasing while 90ms exact seek is already in flight avoids duplicate seekTo and keeps ScrubbingMode until render`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPreviewLive = true)
            h.settle(0L)

            h.startScrub(0L)
            h.coord.onScrubStateChanged(true, 8_760L, false)
            assertEquals(ExactSeekOutcome.ISSUED, h.coord.issueExactSeek(h.player, 8_760L, true))
            assertEquals(listOf(8_760L), h.sought)

            assertEquals(ExactSeekOutcome.ALREADY_IN_FLIGHT, h.release(8_760L))
            assertEquals(listOf(8_760L), h.sought)
            assertTrue(h.previewLive)
            assertTrue(h.coord.isScrubbingModeActive)

            h.renderAt(8_760L)
            assertFalse(h.previewLive)
            assertFalse(h.coord.isScrubbingModeActive)
        }

    @Test
    fun `dragging away and back to settled origin clears preview in 0ms instead of 1500ms timeout deadlock`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPosMs = 5_000L)
            h.settle(5_000L)

            h.startScrub(5_000L, live = true)
            h.coord.onScrubStateChanged(true, 5_350L, false)
            h.coord.onScrubStateChanged(true, 5_000L, false)

            val startMs = testScheduler.currentTime
            assertEquals(ExactSeekOutcome.ALREADY_SETTLED, h.release(5_000L))
            assertTrue(h.sought.isEmpty())
            assertFalse(h.previewLive)
            assertEquals(0L, testScheduler.currentTime - startMs)
        }

    @Test
    fun `coarse keyframe snap matching release millisecond skips redundant seekTo and avoids Media3 short-circuit stall`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPreviewLive = true)
            h.settle(0L)

            h.startScrub(0L)
            h.coord.issueCoarseSeek(h.player, 10_480L)
            h.renderAt(10_000L)
            assertEquals(10_000L, h.coord.settledExactPositionMs)

            h.sought.clear()
            assertEquals(ExactSeekOutcome.ALREADY_SETTLED, h.coord.onDragReleaseExactSeek(h.player, 10_000L, false))
            assertTrue(h.sought.isEmpty())
            assertFalse(h.previewLive)
        }

    @Test
    fun `paused drag release issues exact seek before disabling ScrubbingMode and exits on render`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPreviewLive = true)
            h.settle(0L)

            h.startScrub(0L)
            h.coord.issueCoarseSeek(h.player, 20_000L)
            h.renderAt(20_000L)
            h.events.clear()

            assertEquals(ExactSeekOutcome.ISSUED, h.release(20_400L))
            assertEquals(listOf("seekParams(EXACT)", "seekTo(20400)"), h.events)
            assertTrue(h.coord.isScrubbingModeActive)

            h.renderAt(20_400L)
            assertEquals(listOf("seekParams(EXACT)", "seekTo(20400)", "clearPreview", "scrubMode(false)"), h.events)
            assertFalse(h.coord.isScrubbingModeActive)
        }

    @Test
    fun `real coordinator and pipeline decisions verify zero extra seeks on settled or fine release and GOP prewarm retention`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this)
            h.settle(0L)

            val fineTargets = MutableSharedFlow<Long>(extraBufferCapacity = 8)
            val fineJob =
                launch {
                    runScrubSeekPipeline(
                        targetPositions = fineTargets,
                        isFineScrubbing = true,
                        initialAnchorPositionMs = 0L,
                        isScrubPreviewLive = { false },
                        onCoarseSeek = { h.coord.issueCoarseSeek(h.player, it) },
                        onExactSeek = { h.coord.issueExactSeek(h.player, it, false) },
                        elapsedRealtimeMs = { testScheduler.currentTime },
                    )
                }
            h.startScrub(0L)
            runCurrent()
            fineTargets.emit(33L)
            fineTargets.emit(66L)
            runCurrent()
            fineJob.cancel()
            h.renderAt(66L)
            h.sought.clear()

            val startMs = testScheduler.currentTime
            assertEquals(ExactSeekOutcome.ALREADY_SETTLED, h.coord.onDragReleaseExactSeek(h.player, 66L, false))
            assertTrue(h.sought.isEmpty())
            assertEquals(0L, testScheduler.currentTime - startMs)
            assertFalse(h.coord.isScrubbingModeActive)

            val coarseTargets = MutableSharedFlow<Long>(extraBufferCapacity = 16)
            val coarseJob =
                launch {
                    runScrubSeekPipeline(
                        targetPositions = coarseTargets,
                        isFineScrubbing = false,
                        initialAnchorPositionMs = 66L,
                        isScrubPreviewLive = { h.previewLive },
                        onCoarseSeek = { target ->
                            h.coord.issueCoarseSeek(h.player, target)
                            h.renderAt(40_000L)
                        },
                        onExactSeek = { h.coord.issueExactSeek(h.player, it, true) },
                        elapsedRealtimeMs = { testScheduler.currentTime },
                    )
                }
            h.startScrub(66L, live = true)
            runCurrent()
            coarseTargets.emit(40_100L)
            advanceTimeBy(PREVIEW_GOP_DECEL_PREWARM_DELAY_MS + 5L)
            runCurrent()
            coarseJob.cancel()

            assertEquals(40_000L, h.coord.settledExactPositionMs)
            h.sought.clear()
            assertEquals(ExactSeekOutcome.ISSUED, h.release(40_100L))
            assertEquals(listOf(40_100L), h.sought)
            assertTrue(h.coord.isScrubbingModeActive)
        }

    @Test
    fun `preemptScrubPreview cancels in-flight decode and drains queued targets while keeping last preview frame`() {
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        try {
            runTest(mainDispatcher) {
                val frame1 = mockk<Bitmap>(relaxed = true)
                val frame2 = mockk<Bitmap>(relaxed = true)
                val inFlightGate = CompletableDeferred<Bitmap?>()
                val requested = mutableListOf<Long>()
                var cancelled = false
                var closedCount = 0
                var open = true

                val extractor = mockk<ScrubPreviewExtractor>(relaxed = true)
                every { extractor.isSessionUnavailable } returns false
                every { extractor.cancelInFlight() } answers {
                    cancelled = true
                    inFlightGate.complete(null)
                }
                every { extractor.release() } answers {
                    if (open) {
                        open = false
                        closedCount++
                    }
                }
                coEvery { extractor.frameAt(any()) } coAnswers {
                    val pos = firstArg<Long>()
                    requested.add(pos)
                    when (pos) {
                        2_000L -> frame1
                        8_000L -> inFlightGate.await()
                        else -> frame2
                    }
                }

                val vm = PlayerViewModel()
                vm.setDependenciesForTesting(
                    extractor = mockk<FrameExtractor>(relaxed = true),
                    exporter = mockk<FrameExporter>(relaxed = true),
                    scrubPreviewExtractorFactory = { extractor },
                )

                vm.setVideoUri(mockk<Uri>())
                vm.beginScrubPreview()
                vm.requestScrubPreview(2_000L)
                runCurrent()
                assertSame(frame1, vm.scrubPreview.value)

                vm.requestScrubPreview(8_000L)
                runCurrent()
                vm.requestScrubPreview(14_000L)
                assertEquals(listOf(2_000L, 8_000L), requested)

                vm.preemptScrubPreview()
                runCurrent()
                assertTrue(cancelled)
                assertEquals(listOf(2_000L, 8_000L), requested)
                assertSame(frame1, vm.scrubPreview.value)
                assertEquals(0, closedCount)

                vm.clearScrubPreview()
                assertNull(vm.scrubPreview.value)
                advanceTimeBy(PlayerViewModel.SCRUB_PREVIEW_IDLE_RELEASE_MS)
                runCurrent()
                assertEquals(1, closedCount)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `resolveCapturePositionMs locks exact target before settle completes and ignores stale coarse discontinuities`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPosMs = 12_000L, initialPreviewLive = true)
            h.coord.onNewVideoSession(h.player, 0L)
            h.coord.onRenderedFirstFrame(h.player)

            h.startScrub(0L)
            h.coord.onScrubStateChanged(true, 12_680L, false)
            assertEquals(12_680L, h.coord.resolveCapturePositionMs(h.player, false))

            h.release(12_680L)
            assertTrue(h.coord.hasPendingExactSeekOtherThan(12_000L))
            assertFalse(h.coord.hasPendingExactSeekOtherThan(12_680L))
            assertEquals(12_680L, h.coord.resolveCapturePositionMs(h.player, false))
        }

    @Test
    fun `deterministic ScrubbingMode and SeekParameters restoration across abort, video switch, clear, play, error, and timeout`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPreviewLive = true)

            h.startScrub(1_000L)
            h.coord.issueCoarseSeek(h.player, 5_000L)
            h.coord.onScrubAborted(h.player)
            assertFalse(h.coord.isScrubbing)
            assertFalse(h.coord.isScrubbingModeActive)
            verifyOrder {
                h.player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                h.player.setSeekParameters(SeekParameters.EXACT)
                h.player.setScrubbingModeEnabled(false)
            }

            h.startScrub(5_000L, live = true)
            h.release(9_000L)
            assertTrue(h.coord.isScrubbingModeActive)
            advanceTimeBy(PlayerSeekCoordinator.SETTLED_FRAME_HANDOFF_TIMEOUT_MS)
            runCurrent()
            assertFalse(h.previewLive)
            assertFalse(h.coord.isScrubbingModeActive)

            h.startScrub(9_000L, live = true)
            h.release(11_000L)
            assertTrue(h.coord.isScrubbingModeActive)
            h.coord.prepareForPlayback(h.player)
            assertFalse(h.coord.isScrubbingModeActive)
            assertFalse(h.previewLive)

            h.startScrub(11_000L, live = true)
            h.release(13_000L)
            h.coord.onPlayerError(h.player)
            assertFalse(h.previewLive)
            assertFalse(h.coord.isScrubbingModeActive)

            h.startScrub(1_000L)
            h.coord.onVideoCleared(h.player)
            assertFalse(h.coord.isScrubbingModeActive)
            verify(atLeast = 1) { h.player.setScrubbingModeEnabled(false) }
        }

    @Test
    fun `regression 1 - late onRenderedFirstFrame from older seek never marks newer exact seek settled or clears preview early`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPreviewLive = true, withLooperBarrier = true, syncDiscontinuityOnSeek = true, updatePosOnSeek = true)
            h.coord.onNewVideoSession(h.player, 0L)
            h.player.seekTo(0L)
            h.coord.attachInitialSeekRenderBarrier(h.player)
            h.barriers.removeAt(0).handleMessage(0, null)
            h.coord.onRenderedFirstFrame(h.player)
            assertEquals(0L, h.coord.settledExactPositionMs)
            h.sought.clear()

            h.startScrub(0L, live = true)
            assertEquals(ExactSeekOutcome.ISSUED, h.release(4_200L))
            val fastBarrier = h.barriers.removeAt(0)

            h.coord.onRenderedFirstFrame(h.player)
            assertEquals(4_200L, h.coord.settledExactPositionMs)
            assertEquals(C.TIME_UNSET, h.coord.inFlightSeekPositionMs)
            assertFalse(h.previewLive)
            assertFalse(h.coord.isScrubbingModeActive)
            assertEquals(0L, testScheduler.currentTime)
            fastBarrier.handleMessage(0, null)
            assertEquals(4_200L, h.coord.settledExactPositionMs)

            h.startScrub(4_200L, live = true)
            h.coord.issueCoarseSeek(h.player, 10_480L)
            h.barriers.removeAt(0).handleMessage(0, null)

            assertEquals(ExactSeekOutcome.ISSUED, h.release(15_420L))
            val exactBarrier = h.barriers.removeAt(0)

            h.coord.onRenderedFirstFrame(h.player)
            assertTrue(h.coord.hasRenderedFirstFrame)
            assertEquals(C.TIME_UNSET, h.coord.settledExactPositionMs)
            assertEquals(15_420L, h.coord.inFlightSeekPositionMs)
            assertTrue(h.previewLive)
            assertTrue(h.coord.isScrubbingModeActive)

            exactBarrier.handleMessage(0, null)
            h.coord.onRenderedFirstFrame(h.player)
            assertEquals(15_420L, h.coord.settledExactPositionMs)
            assertEquals(C.TIME_UNSET, h.coord.inFlightSeekPositionMs)
            assertFalse(h.previewLive)
            assertFalse(h.coord.isScrubbingModeActive)

            val headless = Harness(this, initialPreviewLive = true)
            headless.coord.onNewVideoSession(headless.player, 0L)
            headless.coord.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SEEK, 0L)
            headless.coord.onRenderedFirstFrame(headless.player)

            headless.startScrub(0L, live = true)
            headless.coord.issueCoarseSeek(headless.player, 8_000L)
            headless.coord.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SEEK, 8_000L)
            headless.pos = 7_900L

            headless.state = Player.STATE_BUFFERING
            headless.coord.onDragReleaseExactSeek(headless.player, 12_500L, false)

            headless.coord.onRenderedFirstFrame(headless.player)
            assertEquals(C.TIME_UNSET, headless.coord.settledExactPositionMs)
            assertEquals(12_500L, headless.coord.inFlightSeekPositionMs)
            assertTrue(headless.previewLive)
            assertTrue(headless.coord.isScrubbingModeActive)

            headless.coord.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SEEK, 12_500L)
            headless.state = Player.STATE_READY
            headless.renderAt(12_500L)
            assertEquals(12_500L, headless.coord.settledExactPositionMs)
            assertFalse(headless.previewLive)
            assertFalse(headless.coord.isScrubbingModeActive)
        }

    @Test
    fun `regression 2 - 1500ms handoff timeout retires preview but retains in-flight exact target for capture and stale discontinuities`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPosMs = 4_000L, initialPreviewLive = true)
            h.settle(4_000L)

            h.startScrub(4_000L, live = true)
            h.release(18_750L)

            advanceTimeBy(PlayerSeekCoordinator.SETTLED_FRAME_HANDOFF_TIMEOUT_MS)
            runCurrent()

            assertFalse(h.previewLive)
            assertFalse(h.coord.isScrubbingModeActive)
            assertEquals(18_750L, h.coord.inFlightSeekPositionMs)
            assertTrue(h.coord.inFlightSeekIsExact)
            assertEquals(18_750L, h.coord.resolveCapturePositionMs(h.player, false))
            assertTrue(h.coord.hasPendingExactSeekOtherThan(4_000L))

            advanceTimeBy(300L)
            h.renderAt(18_750L)
            assertEquals(18_750L, h.coord.settledExactPositionMs)
            assertEquals(C.TIME_UNSET, h.coord.inFlightSeekPositionMs)
            assertFalse(h.coord.inFlightSeekIsExact)
        }

    @Test
    fun `regression 3 - onNewVideoSession cancels leftover buffering timer and clears indicator from previous session`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this)

            h.coord.onNewVideoSession(h.player, 0L)
            h.coord.onPlaybackStateChanged(Player.STATE_BUFFERING)
            advanceTimeBy(450L)
            runCurrent()
            assertFalse(h.coord.showBufferingIndicator)

            h.coord.onNewVideoSession(h.player, 0L)
            advanceTimeBy(200L)
            runCurrent()
            assertFalse(h.coord.showBufferingIndicator)

            h.coord.onPlaybackStateChanged(Player.STATE_BUFFERING)
            advanceTimeBy(499L)
            runCurrent()
            assertFalse(h.coord.showBufferingIndicator)
            advanceTimeBy(1L)
            runCurrent()
            assertTrue(h.coord.showBufferingIndicator)

            h.coord.onNewVideoSession(h.player, 1_000L)
            assertFalse(h.coord.showBufferingIndicator)
        }

    @Test
    fun `regression 4 - non-holding exact seek or starting playback immediately clears lingering scrub preview`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this)
            h.settle(0L)

            h.startScrub(0L, live = true)
            h.release(10_000L)
            assertTrue(h.previewLive)
            assertTrue(h.coord.isAwaitingSettledFrame)

            h.coord.issueExactSeek(h.player, 15_000L, holdPreviewUntilRendered = false)
            assertFalse(h.previewLive)
            assertFalse(h.coord.isAwaitingSettledFrame)
            assertEquals(1, h.clearCalls)

            h.startScrub(15_000L, live = true)
            h.release(20_000L)
            assertEquals(ExactSeekOutcome.ALREADY_IN_FLIGHT, h.coord.issueExactSeek(h.player, 20_000L, false))
            assertFalse(h.previewLive)
            assertEquals(2, h.clearCalls)

            h.startScrub(20_000L, live = true)
            h.release(25_000L)
            h.coord.prepareForPlayback(h.player)
            assertFalse(h.previewLive)
            assertFalse(h.coord.isAwaitingSettledFrame)
            assertEquals(3, h.clearCalls)
        }

    @Test
    fun `regression 6 - onScrubAborted clears pending coarse target so capture falls back to actual player frame`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPosMs = 3_200L)
            h.settle(3_200L)
            assertEquals(3_200L, h.coord.settledExactPositionMs)

            h.startScrub(3_200L)
            h.coord.onScrubStateChanged(true, 48_000L, false)
            h.coord.issueCoarseSeek(h.player, 48_000L)
            // Reflect coarse seek moving player to nearest keyframe (47_500ms)
            h.pos = 47_500L
            h.coord.onScrubAborted(h.player)

            assertEquals(C.TIME_UNSET, h.coord.inFlightSeekPositionMs)
            assertEquals(C.TIME_UNSET, h.coord.lastAnchorPositionMs)
            assertEquals(47_500L, h.coord.resolveCapturePositionMs(h.player, false))
        }

    @Test
    fun `regression 9 - gesture cancellation abort restores drag start position when coarse seek moved player`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPosMs = 3_200L, initialPreviewLive = true)
            h.settle(3_200L)

            h.startScrub(3_200L, live = true)
            h.coord.issueCoarseSeek(h.player, 48_000L)
            h.pos = 47_500L
            h.sought.clear()

            h.coord.onScrubAborted(h.player, restoreStartPosition = true)
            assertEquals(listOf(3_200L), h.sought)
            assertTrue(h.coord.inFlightSeekIsExact)
            assertEquals(3_200L, h.coord.inFlightSeekPositionMs)
            assertEquals(3_200L, h.coord.resolveCapturePositionMs(h.player, false))
        }

    @Test
    fun `regression 10 - onIsPlayingChanged preserves preview until pending exact seek renders`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPosMs = 1_000L, initialPreviewLive = true)
            h.settle(1_000L)
            h.startScrub(1_000L, live = true)

            assertEquals(ExactSeekOutcome.ISSUED, h.release(9_500L, resume = true))
            assertTrue(h.previewLive)
            assertTrue(h.coord.isAwaitingSettledFrame)

            h.playing = true
            h.coord.onIsPlayingChanged(h.player, true)
            assertTrue("Preview must stay visible until target frame renders", h.previewLive)
            assertTrue(h.coord.isAwaitingSettledFrame)
            assertEquals(9_500L, h.coord.inFlightSeekPositionMs)

            h.renderAt(9_500L)
            assertFalse(h.previewLive)
            assertFalse(h.coord.isAwaitingSettledFrame)
            assertEquals(C.TIME_UNSET, h.coord.settledExactPositionMs)
        }

    @Test
    fun `regression 11 - stale frame on session switch is rejected before marking rendered and barrier settles deferred paused render`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPosMs = 1_000L, initialPreviewLive = true, withLooperBarrier = true, syncDiscontinuityOnSeek = true, updatePosOnSeek = true)
            h.coord.onNewVideoSession(h.player, 1_000L)
            h.player.seekTo(1_000L)
            h.coord.attachInitialSeekRenderBarrier(h.player)
            h.barriers.removeAt(0).handleMessage(0, null)
            h.coord.onRenderedFirstFrame(h.player)
            assertTrue(h.coord.hasRenderedFirstFrame)

            // Switch to new session while old session could deliver a late frame
            h.coord.onNewVideoSession(h.player, 0L)
            h.coord.onPlaybackStateChanged(Player.STATE_BUFFERING)
            h.player.seekTo(0L)
            h.coord.attachInitialSeekRenderBarrier(h.player)
            val session2Barrier = h.barriers.removeAt(0)

            // Late frame before barrier returns must NOT mark hasRenderedFirstFrame = true
            h.coord.onRenderedFirstFrame(h.player)
            assertFalse(h.coord.hasRenderedFirstFrame)

            // When barrier confirms, deferred render is settled automatically
            session2Barrier.handleMessage(0, null)
            assertTrue(h.coord.hasRenderedFirstFrame)
            assertEquals(0L, h.coord.settledExactPositionMs)

            // Superseded seek whose discontinuity was elided/coalesced is unblocked by barrier confirmation
            h.startScrub(0L, live = true)
            h.coord.issueCoarseSeek(h.player, 8_000L)
            h.barriers.removeAt(0).handleMessage(0, null)
            // Simulate Media3 eliding the duplicate exact seek's DISCONTINUITY_REASON_SEEK
            h.emitDiscontinuityOnSeek = false
            h.coord.onDragReleaseExactSeek(h.player, 8_000L, false)
            val coalesceBarrier = h.barriers.removeAt(0)
            coalesceBarrier.handleMessage(0, null)
            h.renderAt(8_000L)
            assertFalse(h.previewLive)
            assertEquals(8_000L, h.coord.settledExactPositionMs)
        }

    @Test
    fun `regression 7 - playback progression invalidates lastAnchorPositionMs so next drag anchors to fresh position`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPosMs = 2_000L, initialPreviewLive = true)
            h.settle(2_000L)
            assertEquals(2_000L, h.coord.lastAnchorPositionMs)

            h.playing = true
            h.coord.onIsPlayingChanged(h.player, true)
            assertEquals(C.TIME_UNSET, h.coord.settledExactPositionMs)
            assertEquals(C.TIME_UNSET, h.coord.lastAnchorPositionMs)

            h.pos = 25_000L
            h.playing = false
            h.startScrub(25_000L)
            assertEquals(25_000L, h.coord.lastAnchorPositionMs)

            val targets = MutableSharedFlow<Long>(extraBufferCapacity = 8)
            val coarseSeeks = mutableListOf<Long>()
            val pipelineJob =
                launch {
                    runScrubSeekPipeline(
                        targetPositions = targets,
                        isFineScrubbing = false,
                        initialAnchorPositionMs = h.coord.lastAnchorPositionMs,
                        isScrubPreviewLive = { true },
                        onCoarseSeek = { coarseSeeks.add(it) },
                        onExactSeek = {},
                        elapsedRealtimeMs = { testScheduler.currentTime },
                    )
                }
            runCurrent()
            targets.emit(25_200L)
            advanceTimeBy(PREVIEW_GOP_DECEL_PREWARM_DELAY_MS + 10L)
            runCurrent()
            pipelineJob.cancel()

            assertTrue(coarseSeeks.isEmpty())
        }

    @Test
    fun `regression 8 - onPlayerError during active coarse scrubbing resets scrubbing state and clears preview overlay`() =
        runTest(StandardTestDispatcher()) {
            val h = Harness(this, initialPosMs = 1_000L)
            h.settle(1_000L)

            h.startScrub(1_000L, live = true)
            h.coord.onScrubStateChanged(true, 9_500L, false)
            h.coord.issueCoarseSeek(h.player, 9_500L)
            assertFalse(h.coord.isAwaitingSettledFrame)
            assertTrue(h.coord.isScrubbing)

            h.coord.onPlayerError(h.player)

            assertFalse(h.coord.isScrubbing)
            assertFalse(h.coord.isScrubbingModeActive)
            assertEquals(C.TIME_UNSET, h.coord.inFlightSeekPositionMs)
            assertFalse(h.previewLive)
            assertEquals(1, h.clearCalls)
        }
}
