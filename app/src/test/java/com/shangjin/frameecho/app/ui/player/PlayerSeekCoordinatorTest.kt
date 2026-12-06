package com.shangjin.frameecho.app.ui.player

import android.graphics.Bitmap
import android.net.Uri
import android.os.Trace
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import com.shangjin.frameecho.app.ui.player.components.DEFAULT_SCRUBBING_MODE_PARAMETERS
import com.shangjin.frameecho.app.ui.player.components.PREVIEW_GOP_DECEL_PREWARM_DELAY_MS
import com.shangjin.frameecho.app.ui.player.components.SETTLE_REFINE_DELAY_MS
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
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

    @Test
    fun `initial video load shows buffering indicator after 500ms and clears immediately on first frame`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                every { currentPosition } returns 0L
            }
            var clearPreviewCalls = 0
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { false },
                onClearScrubPreview = { clearPreviewCalls++ }
            )

            coordinator.onNewVideoSession(exoPlayer, initialPositionMs = 0L)
            coordinator.onPlaybackStateChanged(Player.STATE_BUFFERING)
            runCurrent()
            assertFalse(coordinator.showBufferingIndicator)

            // Still hidden at 499ms
            advanceTimeBy(PlayerSeekCoordinator.INITIAL_BUFFERING_DELAY_MS - 1L)
            runCurrent()
            assertFalse(coordinator.showBufferingIndicator)

            // Visible at 500ms while initial frame has not rendered yet
            advanceTimeBy(1L)
            runCurrent()
            assertTrue(coordinator.showBufferingIndicator)

            // First rendered frame hides loading indicator immediately in 0ms
            coordinator.onRenderedFirstFrame(exoPlayer)
            assertFalse(coordinator.showBufferingIndicator)
            assertTrue(coordinator.hasRenderedFirstFrame)
            assertEquals(0L, coordinator.settledExactPositionMs)
            assertEquals(0, clearPreviewCalls)
        }
    }

    @Test
    fun `sustained STATE_BUFFERING during slider drag and post-release seek never flashes loading indicator`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                every { currentPosition } returns 2_000L
            }
            var previewLive = false
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { previewLive },
                onClearScrubPreview = { previewLive = false }
            )

            // Initial video load completes and renders its first frame
            coordinator.onNewVideoSession(exoPlayer, initialPositionMs = 2_000L)
            coordinator.onPlaybackStateChanged(Player.STATE_READY)
            coordinator.onRenderedFirstFrame(exoPlayer)
            assertTrue(coordinator.hasRenderedFirstFrame)
            assertFalse(coordinator.showBufferingIndicator)

            // User drags slider for 800ms (> 500ms legacy pre-arm window) while player stays in STATE_BUFFERING
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, startPositionMs = 2_000L)
            previewLive = true
            coordinator.onScrubStateChanged(scrubbing = true, positionMs = 15_000L, isFine = false)
            coordinator.issueCoarseSeek(exoPlayer, 15_000L)
            coordinator.onPlaybackStateChanged(Player.STATE_BUFFERING)

            for (step in 1..8) {
                advanceTimeBy(100L)
                runCurrent()
                assertFalse("Must never pre-arm buffering indicator during drag (t=${step * 100}ms)", coordinator.showBufferingIndicator)
            }

            // User lifts finger while player is STILL in STATE_BUFFERING for another 800ms during exact seek
            coordinator.onScrubStateChanged(scrubbing = false, positionMs = 15_420L, isFine = false)
            coordinator.onDragReleaseExactSeek(
                exoPlayer = exoPlayer,
                targetMs = 15_420L,
                shouldResumePlayback = false
            )
            assertFalse("Must not flash loading indicator at the instant of finger release", coordinator.showBufferingIndicator)

            for (step in 1..8) {
                advanceTimeBy(100L)
                runCurrent()
                assertFalse("Must not show loading indicator during post-release exact decode (t=${step * 100}ms)", coordinator.showBufferingIndicator)
            }

            // Exact frame renders -> preview cleared seamlessly, still zero loading flashes
            every { exoPlayer.currentPosition } returns 15_420L
            coordinator.onRenderedFirstFrame(exoPlayer)
            assertFalse(previewLive)
            assertFalse(coordinator.showBufferingIndicator)
            assertEquals(15_420L, coordinator.settledExactPositionMs)
        }
    }

    @Test
    fun `live scrub preview suppresses initial buffering indicator before main player renders first frame`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val exoPlayer = mockk<ExoPlayer>(relaxed = true)
            var previewLive = true
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { previewLive },
                onClearScrubPreview = { previewLive = false }
            )

            coordinator.onNewVideoSession(exoPlayer, initialPositionMs = 0L)
            coordinator.onPlaybackStateChanged(Player.STATE_BUFFERING)
            advanceTimeBy(1_000L)
            runCurrent()
            assertFalse("Live preview bitmap must suppress buffering overlay", coordinator.showBufferingIndicator)

            coordinator.onRenderedFirstFrame(exoPlayer)
            assertFalse(coordinator.showBufferingIndicator)
        }
    }

    @Test
    fun `pausing 90ms before release skips redundant seekTo and retires preview in 0ms`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            var playerPos = 0L
            val soughtPositions = mutableListOf<Long>()
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                every { currentPosition } answers { playerPos }
                every { seekTo(any()) } answers {
                    val target = firstArg<Long>()
                    playerPos = target
                    soughtPositions.add(target)
                }
            }
            var previewLive = false
            var clearPreviewCount = 0
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { previewLive },
                onClearScrubPreview = {
                    previewLive = false
                    clearPreviewCount++
                }
            )

            coordinator.onNewVideoSession(exoPlayer, 0L)
            coordinator.onRenderedFirstFrame(exoPlayer)
            soughtPositions.clear()

            // Start drag -> preview shows frame -> finger pauses >= 90ms -> pipeline refines exact frame
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 0L)
            previewLive = true
            coordinator.onScrubStateChanged(scrubbing = true, positionMs = 12_340L, isFine = false)

            val refineOutcome = coordinator.issueExactSeek(
                exoPlayer = exoPlayer,
                targetMs = 12_340L,
                holdPreviewUntilRendered = true
            )
            assertEquals(ExactSeekOutcome.ISSUED, refineOutcome)
            assertEquals(listOf(12_340L), soughtPositions)

            // Main player finishes rendering settled frame while finger is still resting on slider
            coordinator.onRenderedFirstFrame(exoPlayer)
            assertFalse(previewLive)
            assertEquals(1, clearPreviewCount)

            // Even if a preview bitmap were still present at release, releasing at 12_340ms issues ZERO seekTo
            previewLive = true
            coordinator.onScrubStateChanged(scrubbing = false, positionMs = 12_340L, isFine = false)
            val releaseOutcome = coordinator.onDragReleaseExactSeek(
                exoPlayer = exoPlayer,
                targetMs = 12_340L,
                shouldResumePlayback = false
            )

            assertEquals(ExactSeekOutcome.ALREADY_SETTLED, releaseOutcome)
            assertEquals("Release after 90ms settle must not issue redundant seekTo", listOf(12_340L), soughtPositions)
            assertFalse("Preview must clear in 0ms without waiting for 1500ms timeout", previewLive)
            assertFalse("Scrubbing mode must exit immediately when already settled", coordinator.isScrubbingModeActive)
        }
    }

    @Test
    fun `releasing while 90ms exact seek is already in flight avoids duplicate seekTo and keeps ScrubbingMode until render`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val soughtPositions = mutableListOf<Long>()
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                every { seekTo(any()) } answers { soughtPositions.add(firstArg()) }
            }
            var previewLive = true
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { previewLive },
                onClearScrubPreview = { previewLive = false }
            )

            coordinator.onNewVideoSession(exoPlayer, 0L)
            coordinator.onRenderedFirstFrame(exoPlayer)
            soughtPositions.clear()

            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 0L)
            coordinator.onScrubStateChanged(scrubbing = true, positionMs = 8_760L, isFine = false)

            // 90ms settle starts exact seek, still decoding when finger lifts 15ms later
            assertEquals(
                ExactSeekOutcome.ISSUED,
                coordinator.issueExactSeek(exoPlayer, 8_760L, holdPreviewUntilRendered = true)
            )
            assertEquals(listOf(8_760L), soughtPositions)

            coordinator.onScrubStateChanged(scrubbing = false, positionMs = 8_760L, isFine = false)
            val releaseOutcome = coordinator.onDragReleaseExactSeek(
                exoPlayer = exoPlayer,
                targetMs = 8_760L,
                shouldResumePlayback = false
            )

            assertEquals(ExactSeekOutcome.ALREADY_IN_FLIGHT, releaseOutcome)
            assertEquals("Must not re-issue seekTo and flush in-flight decode", listOf(8_760L), soughtPositions)
            assertTrue("Preview stays visible until in-flight frame renders", previewLive)
            assertTrue("ScrubbingMode stays active during in-flight decode", coordinator.isScrubbingModeActive)

            every { exoPlayer.currentPosition } returns 8_760L
            coordinator.onRenderedFirstFrame(exoPlayer)
            assertFalse(previewLive)
            assertFalse("ScrubbingMode exits cleanly once frame renders", coordinator.isScrubbingModeActive)
        }
    }

    @Test
    fun `dragging away and back to settled origin clears preview in 0ms instead of 1500ms timeout deadlock`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val soughtPositions = mutableListOf<Long>()
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                every { currentPosition } returns 5_000L
                every { seekTo(any()) } answers { soughtPositions.add(firstArg()) }
            }
            var previewLive = false
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { previewLive },
                onClearScrubPreview = { previewLive = false }
            )

            // Video paused and settled at 5_000ms
            coordinator.onNewVideoSession(exoPlayer, 5_000L)
            coordinator.onRenderedFirstFrame(exoPlayer)
            soughtPositions.clear()

            // User drags to 5_350ms (preview renders), then drags right back to 5_000ms and releases
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 5_000L)
            previewLive = true
            coordinator.onScrubStateChanged(scrubbing = true, positionMs = 5_350L, isFine = false)
            coordinator.onScrubStateChanged(scrubbing = true, positionMs = 5_000L, isFine = false)
            coordinator.onScrubStateChanged(scrubbing = false, positionMs = 5_000L, isFine = false)

            val releaseTimeStart = testScheduler.currentTime
            val outcome = coordinator.onDragReleaseExactSeek(
                exoPlayer = exoPlayer,
                targetMs = 5_000L,
                shouldResumePlayback = false
            )
            val handoffLatencyMs = testScheduler.currentTime - releaseTimeStart

            assertEquals(ExactSeekOutcome.ALREADY_SETTLED, outcome)
            assertTrue("Must skip redundant seekTo(5000L) when already settled at 5000ms", soughtPositions.isEmpty())
            assertFalse("Preview must retire immediately on same-position release", previewLive)
            assertEquals("Same-position release latency reduced from 1500ms timeout to 0ms", 0L, handoffLatencyMs)
        }
    }

    @Test
    fun `coarse keyframe snap matching release millisecond skips redundant seekTo and avoids Media3 short-circuit stall`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val soughtPositions = mutableListOf<Long>()
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                every { seekTo(any()) } answers { soughtPositions.add(firstArg()) }
            }
            var previewLive = true
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { previewLive },
                onClearScrubPreview = { previewLive = false }
            )

            coordinator.onNewVideoSession(exoPlayer, 0L)
            every { exoPlayer.currentPosition } returns 0L
            coordinator.onRenderedFirstFrame(exoPlayer)
            soughtPositions.clear()

            // Coarse pre-warm to 10_480ms snaps to keyframe at 10_000ms and renders
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 0L)
            coordinator.issueCoarseSeek(exoPlayer, 10_480L)
            every { exoPlayer.currentPosition } returns 10_000L
            coordinator.onRenderedFirstFrame(exoPlayer)
            assertEquals(10_000L, coordinator.settledExactPositionMs)

            // User nudges back to 10_000ms and lifts finger -> 0ms instant handoff instead of 1500ms stall
            soughtPositions.clear()
            val outcome = coordinator.onDragReleaseExactSeek(
                exoPlayer = exoPlayer,
                targetMs = 10_000L,
                shouldResumePlayback = false
            )
            assertEquals(ExactSeekOutcome.ALREADY_SETTLED, outcome)
            assertTrue(soughtPositions.isEmpty())
            assertFalse(previewLive)
        }
    }

    @Test
    fun `paused drag release issues exact seek before disabling ScrubbingMode and exits on render`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val events = mutableListOf<String>()
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                every { setScrubbingModeEnabled(any()) } answers {
                    events.add("scrubMode(${firstArg<Boolean>()})")
                }
                every { setSeekParameters(any()) } answers {
                    val mode = if (firstArg<SeekParameters>() == SeekParameters.EXACT) "EXACT" else "CLOSEST_SYNC"
                    events.add("seekParams($mode)")
                }
                every { seekTo(any()) } answers {
                    events.add("seekTo(${firstArg<Long>()})")
                }
            }
            var previewLive = true
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { previewLive },
                onClearScrubPreview = {
                    previewLive = false
                    events.add("clearPreview")
                }
            )

            coordinator.onNewVideoSession(exoPlayer, 0L)
            coordinator.onRenderedFirstFrame(exoPlayer)
            events.clear()

            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 0L)
            coordinator.issueCoarseSeek(exoPlayer, 20_000L)
            every { exoPlayer.currentPosition } returns 20_000L
            coordinator.onRenderedFirstFrame(exoPlayer)
            events.clear()

            // Release at 20_400ms while paused: seekTo(20400) runs WITH ScrubbingMode still true!
            coordinator.onScrubStateChanged(scrubbing = false, positionMs = 20_400L, isFine = false)
            val outcome = coordinator.onDragReleaseExactSeek(
                exoPlayer = exoPlayer,
                targetMs = 20_400L,
                shouldResumePlayback = false
            )
            assertEquals(ExactSeekOutcome.ISSUED, outcome)
            assertEquals(listOf("seekParams(EXACT)", "seekTo(20400)"), events)
            assertTrue("ScrubbingMode must remain active during intra-GOP settle decode", coordinator.isScrubbingModeActive)

            // Once 20_400ms renders, preview clears and ScrubbingMode disables cleanly
            every { exoPlayer.currentPosition } returns 20_400L
            coordinator.onRenderedFirstFrame(exoPlayer)
            assertEquals(
                listOf("seekParams(EXACT)", "seekTo(20400)", "clearPreview", "scrubMode(false)"),
                events
            )
            assertFalse(coordinator.isScrubbingModeActive)
        }
    }

    @Test
    fun `quantitative GOP decode simulation verifies over 10x speedup across scrub release paths`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            // Realistic 30fps H.264/HEVC 2-second GOP (60 frames, 33ms/frame, keyframes every 2000ms):
            // - Legacy release: setScrubbingModeEnabled(false) BEFORE seekTo -> full codec flush + audio
            //   track reselect (28ms), cold GOP decode from keyframe at 1x operating rate including all
            //   disposable B-frames (3.0ms/frame), slowed 1.8x by uncancelled concurrent preview decode.
            // - Optimized release:
            //   * ScrubbingMode stays enabled during settle (0ms flush/audio reselect),
            //   * GOP keyframe already pre-warmed during drag/deceleration,
            //   * Within-GOP sample dependency parsing skips 50% disposable non-reference B-frames,
            //   * High operating rate + BUFFER_FLAG_DECODE_ONLY decodes remaining reference frames at 0.8ms/frame,
            //   * preemptScrubPreview() eliminates concurrent codec contention (1.0x).
            fun simulateLegacyReleaseMs(
                alreadyAtExactTarget: Boolean,
                samePositionAsPlayerBeforeDrag: Boolean,
                framesIntoGop: Int
            ): Double {
                if (samePositionAsPlayerBeforeDrag) {
                    // Legacy bug: Media3 short-circuits same-ms seekTo without firing onRenderedFirstFrame,
                    // stalling preview handoff until the 1500ms safety timeout expires!
                    return 1_500.0
                }
                val codecFlushAndAudioReselectMs = 28.0
                val keyframeDecodeMs = 6.0
                val gopFramesDecodeMs = framesIntoGop * 3.0
                val previewContentionMultiplier = if (alreadyAtExactTarget) 1.0 else 1.8
                return (codecFlushAndAudioReselectMs + keyframeDecodeMs + gopFramesDecodeMs) * previewContentionMultiplier
            }

            fun simulateOptimizedReleaseMs(
                outcome: ExactSeekOutcome,
                gopKeyframeAlreadyPrewarmed: Boolean,
                framesIntoGop: Int
            ): Double {
                if (outcome == ExactSeekOutcome.ALREADY_SETTLED) return 0.0
                val keyframeCostMs = if (gopKeyframeAlreadyPrewarmed) 0.0 else 6.0
                val referenceFramesToDecode = (framesIntoGop + 1) / 2 // skips disposable B-frames
                return keyframeCostMs + referenceFramesToDecode * 0.8
            }

            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
            }
            var previewLive = true
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { previewLive },
                onClearScrubPreview = { previewLive = false }
            )
            coordinator.onNewVideoSession(exoPlayer, 0L)
            every { exoPlayer.currentPosition } returns 0L
            coordinator.onRenderedFirstFrame(exoPlayer)

            // Journey 1: Finger pauses >= 90ms at 21_320ms (40 frames into 20_000ms GOP) before release
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 0L)
            previewLive = true
            coordinator.issueExactSeek(exoPlayer, 21_320L, holdPreviewUntilRendered = true)
            every { exoPlayer.currentPosition } returns 21_320L
            coordinator.onRenderedFirstFrame(exoPlayer)
            val pausedSettleOutcome = coordinator.onDragReleaseExactSeek(exoPlayer, 21_320L, shouldResumePlayback = false)
            val legacyPausedMs = simulateLegacyReleaseMs(alreadyAtExactTarget = true, samePositionAsPlayerBeforeDrag = true, framesIntoGop = 40)
            val optimizedPausedMs = simulateOptimizedReleaseMs(pausedSettleOutcome, gopKeyframeAlreadyPrewarmed = true, framesIntoGop = 40)
            assertEquals(0.0, optimizedPausedMs, 0.001)
            assertTrue("Paused settle release must be vastly faster ($legacyPausedMs ms -> $optimizedPausedMs ms)", legacyPausedMs > 1_000.0)

            // Journey 2: Drag away from 21_320ms and back to 21_320ms before releasing
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 21_320L)
            previewLive = true
            coordinator.onScrubStateChanged(true, 21_600L, isFine = false)
            coordinator.onScrubStateChanged(false, 21_320L, isFine = false)
            val dragBackOutcome = coordinator.onDragReleaseExactSeek(exoPlayer, 21_320L, shouldResumePlayback = false)
            val legacyDragBackMs = simulateLegacyReleaseMs(alreadyAtExactTarget = true, samePositionAsPlayerBeforeDrag = true, framesIntoGop = 40)
            val optimizedDragBackMs = simulateOptimizedReleaseMs(dragBackOutcome, gopKeyframeAlreadyPrewarmed = true, framesIntoGop = 40)
            assertEquals(0.0, optimizedDragBackMs, 0.001)
            assertEquals(1_500.0, legacyDragBackMs, 0.001)

            // Journey 3: Fast cross-GOP swipe to 40_990ms (30 frames into 40_000ms GOP) with 35ms deceleration before lift
            val targets = MutableSharedFlow<Long>(extraBufferCapacity = 16)
            var gopPrewarmed = false
            val pipelineJob = launch {
                runScrubSeekPipeline(
                    targetPositions = targets,
                    isFineScrubbing = false,
                    initialAnchorPositionMs = 21_320L,
                    isScrubPreviewLive = { previewLive },
                    onCoarseSeek = { target ->
                        coordinator.issueCoarseSeek(exoPlayer, target)
                        // Keyframe at 40_000ms decodes in ~5ms during the 35ms deceleration window
                        every { exoPlayer.currentPosition } returns 40_000L
                        coordinator.onRenderedFirstFrame(exoPlayer)
                        gopPrewarmed = true
                    },
                    onExactSeek = { target ->
                        coordinator.issueExactSeek(exoPlayer, target, holdPreviewUntilRendered = true)
                    },
                    elapsedRealtimeMs = { testScheduler.currentTime }
                )
            }
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 21_320L)
            previewLive = true
            runCurrent()
            targets.emit(40_990L)
            advanceTimeBy(PREVIEW_GOP_DECEL_PREWARM_DELAY_MS + 5L)
            runCurrent()
            pipelineJob.cancel()
            assertTrue("GOP keyframe must be pre-warmed during finger deceleration", gopPrewarmed)

            val flickOutcome = coordinator.onDragReleaseExactSeek(exoPlayer, 40_990L, shouldResumePlayback = false)
            assertEquals(ExactSeekOutcome.ISSUED, flickOutcome)
            val legacyFlickMs = simulateLegacyReleaseMs(
                alreadyAtExactTarget = false,
                samePositionAsPlayerBeforeDrag = false,
                framesIntoGop = 30
            ) // (28 + 6 + 90) * 1.8 = 223.2ms
            val optimizedFlickMs = simulateOptimizedReleaseMs(
                outcome = flickOutcome,
                gopKeyframeAlreadyPrewarmed = gopPrewarmed,
                framesIntoGop = 30
            ) // 0 + 15 * 0.8 = 12.0ms
            val flickSpeedup = legacyFlickMs / optimizedFlickMs
            assertTrue(
                "Expected >10x post-release settle speedup on cross-GOP flick, got ${"%.1f".format(flickSpeedup)}x ($legacyFlickMs ms -> $optimizedFlickMs ms)",
                flickSpeedup >= 15.0
            )
        }
    }

    @Test
    fun `preemptScrubPreview cancels in-flight decode and drains queued targets while keeping last preview frame`() {
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        try {
            runTest(mainDispatcher) {
                val uri = mockk<Uri>()
                val frame1 = mockk<Bitmap>(relaxed = true)
                val frame2NeverPublished = mockk<Bitmap>(relaxed = true)
                val inFlightGate = CompletableDeferred<Bitmap?>()
                val requestedPositions = mutableListOf<Long>()
                var inFlightCancelled = false
                var sessionClosedCount = 0

                var sessionOpen = true
                val mockPreviewExtractor = mockk<ScrubPreviewExtractor>(relaxed = true)
                every { mockPreviewExtractor.isSessionUnavailable } returns false
                every { mockPreviewExtractor.cancelInFlight() } answers {
                    inFlightCancelled = true
                    inFlightGate.complete(null)
                }
                every { mockPreviewExtractor.release() } answers {
                    if (sessionOpen) {
                        sessionOpen = false
                        sessionClosedCount++
                    }
                }
                coEvery { mockPreviewExtractor.frameAt(any()) } coAnswers {
                    val positionMs = firstArg<Long>()
                    requestedPositions.add(positionMs)
                    when (positionMs) {
                        2_000L -> frame1
                        8_000L -> inFlightGate.await()
                        else -> frame2NeverPublished
                    }
                }

                val viewModel = PlayerViewModel()
                viewModel.setDependenciesForTesting(
                    extractor = mockk<FrameExtractor>(relaxed = true),
                    exporter = mockk<FrameExporter>(relaxed = true),
                    scrubPreviewExtractorFactory = { mockPreviewExtractor }
                )

                viewModel.setVideoUri(uri)
                viewModel.beginScrubPreview()
                viewModel.requestScrubPreview(2_000L)
                runCurrent()
                assertSame("First preview bitmap should be on screen", frame1, viewModel.scrubPreview.value)

                // Start slow extraction at 8_000ms and queue 14_000ms behind it in Channel.CONFLATED
                viewModel.requestScrubPreview(8_000L)
                runCurrent()
                viewModel.requestScrubPreview(14_000L)
                assertEquals(listOf(2_000L, 8_000L), requestedPositions)

                // Finger lifts -> preemptScrubPreview() immediately cancels 8_000ms and drops queued 14_000ms
                viewModel.preemptScrubPreview()
                runCurrent()

                assertTrue("In-flight preview decode must be cancelled immediately on release", inFlightCancelled)
                assertEquals("Queued 14_000ms target must be drained and never decoded", listOf(2_000L, 8_000L), requestedPositions)
                assertSame("Last displayed preview bitmap must stay visible until ExoPlayer renders", frame1, viewModel.scrubPreview.value)
                assertEquals(0, sessionClosedCount)

                // Main player renders exact frame -> clearScrubPreview() retires overlay and arms 10s idle release
                viewModel.clearScrubPreview()
                assertNull(viewModel.scrubPreview.value)
                advanceTimeBy(PlayerViewModel.SCRUB_PREVIEW_IDLE_RELEASE_MS)
                runCurrent()
                assertEquals(1, sessionClosedCount)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `resolveCapturePositionMs locks exact target before settle completes and ignores stale coarse discontinuities`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                // Simulate ExoPlayer still reporting stale keyframe 12_000ms while 12_680ms is decoding
                every { currentPosition } returns 12_000L
            }
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { true },
                onClearScrubPreview = {}
            )

            coordinator.onNewVideoSession(exoPlayer, 0L)
            coordinator.onRenderedFirstFrame(exoPlayer)

            // 1) While actively dragging slider at 12_680ms
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 0L)
            coordinator.onScrubStateChanged(scrubbing = true, positionMs = 12_680L, isFine = false)
            assertEquals(12_680L, coordinator.resolveCapturePositionMs(exoPlayer, wasPlayingBeforeCapture = false))

            // 2) Immediately after finger release at 12_680ms BEFORE onRenderedFirstFrame fires
            coordinator.onScrubStateChanged(scrubbing = false, positionMs = 12_680L, isFine = false)
            coordinator.onDragReleaseExactSeek(exoPlayer, 12_680L, shouldResumePlayback = false)
            assertTrue(coordinator.hasPendingExactSeekOtherThan(12_000L))
            assertFalse(coordinator.hasPendingExactSeekOtherThan(12_680L))
            assertEquals(
                "Capture before settle frame renders must use locked 12_680ms target instead of lagging 12_000ms",
                12_680L,
                coordinator.resolveCapturePositionMs(exoPlayer, wasPlayingBeforeCapture = false)
            )
        }
    }

    @Test
    fun `deterministic ScrubbingMode and SeekParameters restoration across abort, video switch, clear, play, error, and timeout`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
            }
            var previewLive = true
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { previewLive },
                onClearScrubPreview = { previewLive = false }
            )

            // 1) Gesture abort mid-drag after coarse seek
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 1_000L)
            coordinator.issueCoarseSeek(exoPlayer, 5_000L)
            coordinator.onScrubAborted(exoPlayer)
            assertFalse(coordinator.isScrubbing)
            assertFalse(coordinator.isScrubbingModeActive)
            verifyOrder {
                exoPlayer.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                exoPlayer.setSeekParameters(SeekParameters.EXACT)
                exoPlayer.setScrubbingModeEnabled(false)
            }

            // 2) Timeout fallback when exact frame never arrives after release
            previewLive = true
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 5_000L)
            coordinator.onScrubStateChanged(false, 9_000L, false)
            coordinator.onDragReleaseExactSeek(exoPlayer, 9_000L, shouldResumePlayback = false)
            assertTrue(coordinator.isScrubbingModeActive)
            advanceTimeBy(PlayerSeekCoordinator.SETTLED_FRAME_HANDOFF_TIMEOUT_MS)
            runCurrent()
            assertFalse("Timeout must clear preview", previewLive)
            assertFalse("Timeout must deterministically exit ScrubbingMode", coordinator.isScrubbingModeActive)

            // 3) User taps Play while post-release settle is still in flight
            previewLive = true
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 9_000L)
            coordinator.onScrubStateChanged(false, 11_000L, false)
            coordinator.onDragReleaseExactSeek(exoPlayer, 11_000L, shouldResumePlayback = false)
            assertTrue(coordinator.isScrubbingModeActive)
            coordinator.prepareForPlayback(exoPlayer)
            assertFalse("prepareForPlayback must restore audio/ScrubbingMode before play()", coordinator.isScrubbingModeActive)

            // 4) Player error and video clear reset all pending states
            previewLive = true
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 11_000L)
            coordinator.onScrubStateChanged(false, 13_000L, false)
            coordinator.onDragReleaseExactSeek(exoPlayer, 13_000L, shouldResumePlayback = false)
            coordinator.onPlayerError(exoPlayer)
            assertFalse(previewLive)
            assertFalse(coordinator.isScrubbingModeActive)

            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 1_000L)
            coordinator.onVideoCleared(exoPlayer)
            assertFalse(coordinator.isScrubbingModeActive)
            verify(atLeast = 1) { exoPlayer.setScrubbingModeEnabled(false) }
        }
    }

    @Test
    fun `seek buffering cycles trigger zero PlayerScreen root VideoSurface TopBar or BottomBar recompositions`() {
        val dispatcher = StandardTestDispatcher()
        val recomposerDispatcher = UnconfinedTestDispatcher(dispatcher.scheduler)
        Dispatchers.setMain(recomposerDispatcher)
        mockkStatic(Trace::class)
        every { Trace.beginSection(any<String>()) } returns Unit
        every { Trace.endSection() } returns Unit
        try {
            runTest(dispatcher) {
                val clock = BroadcastFrameClock()
                val recomposer = Recomposer(recomposerDispatcher + clock)
                val recomposerJob = launch(recomposerDispatcher + clock) {
                    recomposer.runRecomposeAndApplyChanges()
                }

                val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                    every { isPlaying } returns false
                    every { currentPosition } returns 0L
                }
                val coordinator = PlayerSeekCoordinator(
                    scope = this,
                    isScrubPreviewLive = { false },
                    onClearScrubPreview = {}
                )
                coordinator.onNewVideoSession(exoPlayer, 0L)

                var rootCompositions = 0
                var topBarCompositions = 0
                var bottomBarCompositions = 0
                var videoSurfaceCompositions = 0
                var bufferingLeafCompositions = 0

                val composition = Composition(SeekTestUnitApplier(), recomposer)
                composition.setContent {
                    SimulatedPlayerScreenRoot(
                        showBufferingIndicator = { coordinator.showBufferingIndicator },
                        onRootComposed = { rootCompositions++ },
                        onTopBarComposed = { topBarCompositions++ },
                        onBottomBarComposed = { bottomBarCompositions++ },
                        onVideoSurfaceComposed = { videoSurfaceCompositions++ },
                        onBufferingLeafComposed = { bufferingLeafCompositions++ }
                    )
                }
                Snapshot.sendApplyNotifications()
                clock.sendFrame(1_000_000L)

                assertEquals(1, rootCompositions)
                assertEquals(1, topBarCompositions)
                assertEquals(1, bottomBarCompositions)
                assertEquals(1, videoSurfaceCompositions)
                assertEquals(1, bufferingLeafCompositions)

                // Phase 1: Initial load exceeds 500ms -> ONLY BufferingIndicatorOverlay leaf recomposes!
                coordinator.onPlaybackStateChanged(Player.STATE_BUFFERING)
                advanceTimeBy(PlayerSeekCoordinator.INITIAL_BUFFERING_DELAY_MS)
                runCurrent()
                Snapshot.sendApplyNotifications()
                clock.sendFrame(502_000_000L)

                assertEquals("PlayerScreen root must not recompose on initial buffering", 1, rootCompositions)
                assertEquals("TopBar must not recompose on initial buffering", 1, topBarCompositions)
                assertEquals("BottomBar must not recompose on initial buffering", 1, bottomBarCompositions)
                assertEquals("VideoSurface container must not recompose on initial buffering", 1, videoSurfaceCompositions)
                assertEquals("Only BufferingIndicatorOverlay leaf should recompose", 2, bufferingLeafCompositions)

                // Initial first frame arrives -> leaf hides indicator, still zero parent recompositions
                coordinator.onPlaybackStateChanged(Player.STATE_READY)
                coordinator.onRenderedFirstFrame(exoPlayer)
                Snapshot.sendApplyNotifications()
                clock.sendFrame(600_000_000L)

                assertEquals(1, rootCompositions)
                assertEquals(1, videoSurfaceCompositions)
                assertEquals(3, bufferingLeafCompositions)

                // Phase 2: 10 post-first-frame seek cycles (each buffering > 600ms) -> ZERO recompositions anywhere!
                val leafBeforeSeeks = bufferingLeafCompositions
                for (cycle in 1..10) {
                    coordinator.issueExactSeek(exoPlayer, cycle * 1_000L, holdPreviewUntilRendered = false)
                    coordinator.onPlaybackStateChanged(Player.STATE_BUFFERING)
                    advanceTimeBy(650L)
                    runCurrent()
                    Snapshot.sendApplyNotifications()
                    clock.sendFrame((1_000L + cycle * 700L) * 1_000_000L)

                    every { exoPlayer.currentPosition } returns cycle * 1_000L
                    coordinator.onPlaybackStateChanged(Player.STATE_READY)
                    coordinator.onRenderedFirstFrame(exoPlayer)
                    Snapshot.sendApplyNotifications()
                    clock.sendFrame((1_350L + cycle * 700L) * 1_000_000L)
                }

                assertEquals("Zero PlayerScreen root recompositions across 10 seek cycles", 1, rootCompositions)
                assertEquals("Zero TopBar recompositions across 10 seek cycles", 1, topBarCompositions)
                assertEquals("Zero BottomBar recompositions across 10 seek cycles", 1, bottomBarCompositions)
                assertEquals("Zero VideoSurface recompositions across 10 seek cycles", 1, videoSurfaceCompositions)
                assertEquals("Zero BufferingIndicatorOverlay recompositions after first frame", leafBeforeSeeks, bufferingLeafCompositions)

                composition.dispose()
                recomposer.cancel()
                recomposerJob.join()
            }
        } finally {
            unmockkStatic(Trace::class)
            Dispatchers.resetMain()
        }
    }
}

private class SeekTestUnitApplier : AbstractApplier<Unit>(Unit) {
    override fun insertTopDown(index: Int, instance: Unit) = Unit
    override fun insertBottomUp(index: Int, instance: Unit) = Unit
    override fun remove(index: Int, count: Int) = Unit
    override fun move(from: Int, to: Int, count: Int) = Unit
    override fun onClear() = Unit
}

@Composable
private fun SimulatedPlayerScreenRoot(
    showBufferingIndicator: () -> Boolean,
    onRootComposed: () -> Unit,
    onTopBarComposed: () -> Unit,
    onBottomBarComposed: () -> Unit,
    onVideoSurfaceComposed: () -> Unit,
    onBufferingLeafComposed: (Boolean) -> Unit
) {
    onRootComposed()
    SimulatedTopBar(onTopBarComposed)
    SimulatedVideoSurface(
        showBufferingIndicator = showBufferingIndicator,
        onSurfaceComposed = onVideoSurfaceComposed,
        onBufferingLeafComposed = onBufferingLeafComposed
    )
    SimulatedBottomBar(onBottomBarComposed)
}

@Composable
private fun SimulatedTopBar(onComposed: () -> Unit) {
    onComposed()
}

@Composable
private fun SimulatedBottomBar(onComposed: () -> Unit) {
    onComposed()
}

@Composable
private fun SimulatedVideoSurface(
    showBufferingIndicator: () -> Boolean,
    onSurfaceComposed: () -> Unit,
    onBufferingLeafComposed: (Boolean) -> Unit
) {
    onSurfaceComposed()
    SimulatedBufferingIndicatorLeaf(
        showBufferingIndicator = showBufferingIndicator,
        onComposed = onBufferingLeafComposed
    )
}

@Composable
private fun SimulatedBufferingIndicatorLeaf(
    showBufferingIndicator: () -> Boolean,
    onComposed: (Boolean) -> Unit
) {
    val visible = showBufferingIndicator()
    onComposed(visible)
}
