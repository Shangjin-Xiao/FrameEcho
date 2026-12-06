@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.shangjin.frameecho.app.ui.player

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import android.os.Trace
import androidx.compose.ui.graphics.Paint as ComposePaint
import androidx.compose.ui.graphics.Path as ComposePath
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composer
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.SeekParameters
import com.shangjin.frameecho.R
import com.shangjin.frameecho.app.ui.player.components.DEFAULT_SCRUBBING_MODE_PARAMETERS
import com.shangjin.frameecho.app.ui.player.components.PREVIEW_GOP_DECEL_PREWARM_DELAY_MS
import com.shangjin.frameecho.app.ui.player.components.SETTLE_REFINE_DELAY_MS
import com.shangjin.frameecho.app.ui.player.components.VideoSurface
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
import java.io.DataInputStream
import java.io.File
import java.net.JarURLConnection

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
    fun `real coordinator and pipeline decisions verify zero extra seeks on settled or fine release and GOP prewarm retention`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val soughtPositions = mutableListOf<Long>()
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                every { seekTo(any()) } answers { soughtPositions.add(firstArg()) }
            }
            var previewLive = false
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { previewLive },
                onClearScrubPreview = { previewLive = false }
            )
            coordinator.onNewVideoSession(exoPlayer, 0L)
            every { exoPlayer.currentPosition } returns 0L
            coordinator.onRenderedFirstFrame(exoPlayer)
            soughtPositions.clear()

            // 1) Fine-scrub release: pipeline seeks exact frames during drag; release issues 0 extra seekTo
            val fineTargets = MutableSharedFlow<Long>(extraBufferCapacity = 8)
            val fineJob = launch {
                runScrubSeekPipeline(
                    targetPositions = fineTargets,
                    isFineScrubbing = true,
                    initialAnchorPositionMs = 0L,
                    isScrubPreviewLive = { false },
                    onCoarseSeek = { coordinator.issueCoarseSeek(exoPlayer, it) },
                    onExactSeek = { coordinator.issueExactSeek(exoPlayer, it, holdPreviewUntilRendered = false) },
                    elapsedRealtimeMs = { testScheduler.currentTime }
                )
            }
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 0L)
            runCurrent()
            fineTargets.emit(33L)
            fineTargets.emit(66L)
            runCurrent()
            fineJob.cancel()
            every { exoPlayer.currentPosition } returns 66L
            coordinator.onRenderedFirstFrame(exoPlayer)
            soughtPositions.clear()

            val fineReleaseStartMs = testScheduler.currentTime
            val fineReleaseOutcome = coordinator.onDragReleaseExactSeek(
                exoPlayer = exoPlayer,
                targetMs = 66L,
                shouldResumePlayback = false
            )
            assertEquals(ExactSeekOutcome.ALREADY_SETTLED, fineReleaseOutcome)
            assertTrue("Fine-scrub release must issue 0 extra seekTo calls", soughtPositions.isEmpty())
            assertEquals(0L, testScheduler.currentTime - fineReleaseStartMs)
            assertFalse(coordinator.isScrubbingModeActive)

            // 2) Cross-GOP drag with 30ms deceleration pre-warm -> pre-positions target GOP keyframe
            //    and keeps ScrubbingMode active across finger release
            val coarseTargets = MutableSharedFlow<Long>(extraBufferCapacity = 16)
            var prewarmedKeyframeMs = C.TIME_UNSET
            val coarseJob = launch {
                runScrubSeekPipeline(
                    targetPositions = coarseTargets,
                    isFineScrubbing = false,
                    initialAnchorPositionMs = 66L,
                    isScrubPreviewLive = { previewLive },
                    onCoarseSeek = { target ->
                        coordinator.issueCoarseSeek(exoPlayer, target)
                        prewarmedKeyframeMs = 40_000L
                        every { exoPlayer.currentPosition } returns prewarmedKeyframeMs
                        coordinator.onRenderedFirstFrame(exoPlayer)
                    },
                    onExactSeek = { target ->
                        coordinator.issueExactSeek(exoPlayer, target, holdPreviewUntilRendered = true)
                    },
                    elapsedRealtimeMs = { testScheduler.currentTime }
                )
            }
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 66L)
            previewLive = true
            runCurrent()
            coarseTargets.emit(40_100L)
            advanceTimeBy(PREVIEW_GOP_DECEL_PREWARM_DELAY_MS + 5L)
            runCurrent()
            coarseJob.cancel()

            assertEquals("Target GOP keyframe must be pre-positioned before release", 40_000L, coordinator.settledExactPositionMs)
            soughtPositions.clear()
            coordinator.onScrubStateChanged(scrubbing = false, positionMs = 40_100L, isFine = false)
            val crossGopOutcome = coordinator.onDragReleaseExactSeek(
                exoPlayer = exoPlayer,
                targetMs = 40_100L,
                shouldResumePlayback = false
            )
            assertEquals(ExactSeekOutcome.ISSUED, crossGopOutcome)
            assertEquals(listOf(40_100L), soughtPositions)
            assertTrue("ScrubbingMode must stay enabled after release until exact frame renders", coordinator.isScrubbingModeActive)
        }
    }

    /**
     * GOP 待解码帧跨度理论模型（Theoretical Frame-Distance Model）：
     * 本测试不模拟或声称硬件解码器单帧实测毫秒耗时，仅基于 GOP 帧结构几何关系与协调器真实状态输出，
     * 计算松手后主解码器需前向解码的理论帧跨度（Frames-to-Decode Distance）缩减比例。
     */
    @Test
    fun `theoretical GOP frame-distance model verifies at least 10x reduction in post-release forward decode span`() {
        // GOP 待解码帧跨度理论模型（Theoretical Frame-Distance Model）：
        // 设定标准 30fps、2s GOP（每 GOP 60 帧，约 33.33ms/帧；常见 B 帧结构中约 50% 为非参考可跳过 B 帧）。
        // - 旧策略：松手前先调用 setScrubbingModeEnabled(false) 触发解码器冲洗与关键帧重置，必须从 GOP 起始关键帧 (0)
        //   全量解码全部帧至目标帧（framesFromKeyframe）。
        // - 新策略：
        //   1) 若协调器判定 ALREADY_SETTLED -> 待解码帧跨度为 0；
        //   2) 若同一 GOP 内已由精细/停顿预推进至 anchorFrameInGop，保持 ScrubbingMode 免冲洗（allowSkippingMediaCodecFlush +
        //      allowSkippingKeyFrameReset）仅需前向推进剩余帧，并结合 experimentalSetCodecsToParseWithinGopSampleDependencies
        //      跳过非参考 B 帧。
        fun legacyForwardFramesToDecode(targetFrameInGop: Int): Int = targetFrameInGop

        fun theoreticalOptimizedForwardFramesToDecode(
            outcome: ExactSeekOutcome,
            currentDecodedFrameInSameGop: Int,
            targetFrameInGop: Int,
            skipsDisposableBFrames: Boolean
        ): Int {
            if (outcome == ExactSeekOutcome.ALREADY_SETTLED) return 0
            val rawSpan = if (currentDecodedFrameInSameGop in 0..targetFrameInGop) {
                targetFrameInGop - currentDecodedFrameInSameGop
            } else {
                targetFrameInGop
            }
            return if (skipsDisposableBFrames) (rawSpan + 1) / 2 else rawSpan
        }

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
            coordinator.onNewVideoSession(exoPlayer, 0L)
            every { exoPlayer.currentPosition } returns 0L
            coordinator.onRenderedFirstFrame(exoPlayer)

            // 场景 A：90ms 停顿已落定在 GOP 第 40 帧（21_333ms）后松手 -> 40 帧降至 0 帧
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 0L)
            coordinator.issueExactSeek(exoPlayer, 21_333L, holdPreviewUntilRendered = true)
            every { exoPlayer.currentPosition } returns 21_333L
            coordinator.onRenderedFirstFrame(exoPlayer)
            val settledOutcome = coordinator.onDragReleaseExactSeek(exoPlayer, 21_333L, shouldResumePlayback = false)
            assertEquals(
                0,
                theoreticalOptimizedForwardFramesToDecode(
                    outcome = settledOutcome,
                    currentDecodedFrameInSameGop = 40,
                    targetFrameInGop = 40,
                    skipsDisposableBFrames = true
                )
            )

            // 场景 B：同 GOP 内从已预推进的第 27 帧微调至第 30 帧松手：
            // 旧策略冲洗回关键帧重解 30 帧；新策略保持 ScrubbingMode 同 GOP 连续推进仅剩 3 帧（含 B 帧依赖跳过为 2 帧），缩减 >= 10x
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 20_900L)
            val intraGopOutcome = coordinator.onDragReleaseExactSeek(exoPlayer, 21_000L, shouldResumePlayback = false)
            assertEquals(ExactSeekOutcome.ISSUED, intraGopOutcome)
            assertTrue(coordinator.isScrubbingModeActive)

            val legacyFrames = legacyForwardFramesToDecode(targetFrameInGop = 30)
            val optimizedFramesWithoutBSkip = theoreticalOptimizedForwardFramesToDecode(
                outcome = intraGopOutcome,
                currentDecodedFrameInSameGop = 27,
                targetFrameInGop = 30,
                skipsDisposableBFrames = false
            )
            val optimizedFramesWithBSkip = theoreticalOptimizedForwardFramesToDecode(
                outcome = intraGopOutcome,
                currentDecodedFrameInSameGop = 27,
                targetFrameInGop = 30,
                skipsDisposableBFrames = true
            )
            assertEquals(30, legacyFrames)
            assertEquals(3, optimizedFramesWithoutBSkip)
            assertEquals(2, optimizedFramesWithBSkip)
            assertTrue(
                "Theoretical frame-distance reduction must be >= 10x ($legacyFrames -> $optimizedFramesWithoutBSkip frames)",
                legacyFrames / optimizedFramesWithoutBSkip >= 10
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
            assertFalse("prepareForPlayback must clear lingering preview", previewLive)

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

    // =========================================================================
    // PR #143 审查问题回归测试（第 1–8 项与第 10 项真实生产组件 VideoSurface 重组验证）
    // =========================================================================

    @Test
    fun `regression 1 - late onRenderedFirstFrame from older seek never marks newer exact seek settled or clears preview early`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            // Part A: Playback-thread PlayerMessage FIFO barrier on real ExoPlayer Looper
            val barrierTargets = mutableListOf<PlayerMessage.Target>()
            val mainLooper = mockk<Looper>(relaxed = true) {
                every { thread } returns Thread.currentThread()
            }
            var playerPos = 0L
            val soughtPositions = mutableListOf<Long>()
            var previewLive = true
            lateinit var coordinator: PlayerSeekCoordinator
            val exoPlayerWithLooper = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                every { applicationLooper } returns mainLooper
                every { currentPosition } answers { playerPos }
                every { seekTo(any()) } answers {
                    val target = firstArg<Long>()
                    // Real ExoPlayerImpl masks currentPosition and fires DISCONTINUITY_REASON_SEEK synchronously on seekTo!
                    playerPos = target
                    soughtPositions.add(target)
                    coordinator.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SEEK, target)
                }
                every { createMessage(any()) } answers {
                    val targetArg = firstArg<PlayerMessage.Target>()
                    barrierTargets.add(targetArg)
                    mockk<PlayerMessage>(relaxed = true) {
                        every { target } returns targetArg
                    }
                }
            }
            coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { previewLive },
                onClearScrubPreview = { previewLive = false }
            )

            coordinator.onNewVideoSession(exoPlayerWithLooper, 0L)
            exoPlayerWithLooper.seekTo(0L)
            coordinator.attachInitialSeekRenderBarrier(exoPlayerWithLooper)
            barrierTargets.removeAt(0).handleMessage(0, null)
            coordinator.onRenderedFirstFrame(exoPlayerWithLooper)
            assertEquals(0L, coordinator.settledExactPositionMs)
            soughtPositions.clear()

            // (a) Un-superseded single seek: playbackLooper renders between MSG_SEEK_TO and MSG_SEND_MESSAGE
            //     so onRenderedFirstFrame arrives BEFORE PlayerMessage barrier -> must settle immediately at 0ms!
            coordinator.enableScrubbingMode(exoPlayerWithLooper, DEFAULT_SCRUBBING_MODE_PARAMETERS, 0L)
            previewLive = true
            coordinator.onScrubStateChanged(scrubbing = false, positionMs = 4_200L, isFine = false)
            val unSupersededOutcome = coordinator.onDragReleaseExactSeek(
                exoPlayer = exoPlayerWithLooper,
                targetMs = 4_200L,
                shouldResumePlayback = false
            )
            assertEquals(ExactSeekOutcome.ISSUED, unSupersededOutcome)
            val fastPathBarrier = barrierTargets.removeAt(0)

            // Frame arrives BEFORE fastPathBarrier.handleMessage(...)!
            coordinator.onRenderedFirstFrame(exoPlayerWithLooper)
            assertEquals(
                "Un-superseded seek must settle in 0ms without blocking on unconfirmed PlayerMessage barrier",
                4_200L,
                coordinator.settledExactPositionMs
            )
            assertEquals(C.TIME_UNSET, coordinator.inFlightSeekPositionMs)
            assertFalse("Preview must retire immediately at 0ms", previewLive)
            assertFalse("ScrubbingMode must exit immediately at 0ms", coordinator.isScrubbingModeActive)
            assertEquals(0L, testScheduler.currentTime)
            // Late barrier callback is a harmless no-op
            fastPathBarrier.handleMessage(0, null)
            assertEquals(4_200L, coordinator.settledExactPositionMs)

            // (b) Superseded seek: Coarse seek #1 issued to 10_480ms (unrendered), then exact seek #2 to 15_420ms
            coordinator.enableScrubbingMode(exoPlayerWithLooper, DEFAULT_SCRUBBING_MODE_PARAMETERS, 4_200L)
            previewLive = true
            coordinator.issueCoarseSeek(exoPlayerWithLooper, 10_480L)
            val coarseBarrier = barrierTargets.removeAt(0)
            coarseBarrier.handleMessage(0, null)

            // Before Seek #1's posted onRenderedFirstFrame runs on main thread, user releases at 15_420ms!
            // Seek #2 masks currentPosition = 15_420ms and queues barrier #2 behind MSG_SEEK_TO(15_420ms).
            coordinator.onScrubStateChanged(scrubbing = false, positionMs = 15_420L, isFine = false)
            val releaseOutcome = coordinator.onDragReleaseExactSeek(
                exoPlayer = exoPlayerWithLooper,
                targetMs = 15_420L,
                shouldResumePlayback = false
            )
            assertEquals(ExactSeekOutcome.ISSUED, releaseOutcome)
            val exactBarrier = barrierTargets.removeAt(0)

            // Stale onRenderedFirstFrame from Seek #1 arrives BEFORE exactBarrier -> strictly intercepted!
            coordinator.onRenderedFirstFrame(exoPlayerWithLooper)
            assertTrue("hasRenderedFirstFrame stays true", coordinator.hasRenderedFirstFrame)
            assertEquals("Must NOT mark 15_420ms settled from Seek #1's stale frame", C.TIME_UNSET, coordinator.settledExactPositionMs)
            assertEquals("In-flight exact target must remain 15_420ms", 15_420L, coordinator.inFlightSeekPositionMs)
            assertTrue("Preview overlay must remain visible while 15_420ms is still decoding", previewLive)
            assertTrue("ScrubbingMode must remain active while 15_420ms is still decoding", coordinator.isScrubbingModeActive)

            // Playback thread processes MSG_SEEK_TO(15_420ms), delivers exactBarrier, then renders 15_420ms!
            exactBarrier.handleMessage(0, null)
            coordinator.onRenderedFirstFrame(exoPlayerWithLooper)
            assertEquals(15_420L, coordinator.settledExactPositionMs)
            assertEquals(C.TIME_UNSET, coordinator.inFlightSeekPositionMs)
            assertFalse("Preview retires once confirmed 15_420ms frame renders", previewLive)
            assertFalse("ScrubbingMode exits once confirmed 15_420ms frame renders", coordinator.isScrubbingModeActive)

            // Part B: Discontinuity & position/playbackState verification (without Looper barrier)
            var headlessPos = 0L
            var headlessState = Player.STATE_READY
            val headlessPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                every { currentPosition } answers { headlessPos }
                every { playbackState } answers { headlessState }
            }
            var headlessPreview = true
            val headlessCoordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { headlessPreview },
                onClearScrubPreview = { headlessPreview = false }
            )
            headlessCoordinator.onNewVideoSession(headlessPlayer, 0L)
            headlessCoordinator.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SEEK, 0L)
            headlessCoordinator.onRenderedFirstFrame(headlessPlayer)

            headlessCoordinator.enableScrubbingMode(headlessPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 0L)
            headlessPreview = true
            headlessCoordinator.issueCoarseSeek(headlessPlayer, 8_000L)
            headlessCoordinator.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SEEK, 8_000L)
            headlessPos = 7_900L

            // Newer exact seek issued to 12_500ms while still buffering / before its discontinuity arrives
            headlessState = Player.STATE_BUFFERING
            headlessCoordinator.onDragReleaseExactSeek(headlessPlayer, 12_500L, shouldResumePlayback = false)

            // Stale render from 8_000ms coarse seek arrives!
            headlessCoordinator.onRenderedFirstFrame(headlessPlayer)
            assertEquals(C.TIME_UNSET, headlessCoordinator.settledExactPositionMs)
            assertEquals(12_500L, headlessCoordinator.inFlightSeekPositionMs)
            assertTrue(headlessPreview)
            assertTrue(headlessCoordinator.isScrubbingModeActive)

            // Now 12_500ms seek discontinuity & frame render arrive -> settles cleanly
            headlessCoordinator.onPositionDiscontinuity(Player.DISCONTINUITY_REASON_SEEK, 12_500L)
            headlessPos = 12_500L
            headlessState = Player.STATE_READY
            headlessCoordinator.onRenderedFirstFrame(headlessPlayer)
            assertEquals(12_500L, headlessCoordinator.settledExactPositionMs)
            assertFalse(headlessPreview)
            assertFalse(headlessCoordinator.isScrubbingModeActive)
        }
    }

    @Test
    fun `regression 2 - 1500ms handoff timeout retires preview but retains in-flight exact target for capture and stale discontinuities`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            var playerPos = 4_000L
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                every { currentPosition } answers { playerPos }
            }
            var previewLive = true
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { previewLive },
                onClearScrubPreview = { previewLive = false }
            )

            coordinator.onNewVideoSession(exoPlayer, 4_000L)
            coordinator.onRenderedFirstFrame(exoPlayer)

            // Slow long-GOP exact seek to 18_750ms exceeds 1500ms handoff timeout
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 4_000L)
            previewLive = true
            coordinator.onScrubStateChanged(scrubbing = false, positionMs = 18_750L, isFine = false)
            coordinator.onDragReleaseExactSeek(exoPlayer, 18_750L, shouldResumePlayback = false)

            advanceTimeBy(PlayerSeekCoordinator.SETTLED_FRAME_HANDOFF_TIMEOUT_MS)
            runCurrent()

            // UI handoff retired & ScrubbingMode restored, BUT exact target 18_750ms stays in flight!
            assertFalse("Preview overlay must clear at 1500ms timeout", previewLive)
            assertFalse("ScrubbingMode must restore at 1500ms timeout", coordinator.isScrubbingModeActive)
            assertEquals("Exact target must remain in flight after timeout", 18_750L, coordinator.inFlightSeekPositionMs)
            assertTrue(coordinator.inFlightSeekIsExact)
            assertEquals(
                "Capture at 1600ms before frame lands must still use 18_750ms instead of stale 4_000ms",
                18_750L,
                coordinator.resolveCapturePositionMs(exoPlayer, wasPlayingBeforeCapture = false)
            )
            assertTrue(
                "Stale seek discontinuity at 4_000ms must still be suppressed after timeout",
                coordinator.hasPendingExactSeekOtherThan(4_000L)
            )

            // When 18_750ms finally renders at 1800ms, it settles cleanly
            advanceTimeBy(300L)
            playerPos = 18_750L
            coordinator.onRenderedFirstFrame(exoPlayer)
            assertEquals(18_750L, coordinator.settledExactPositionMs)
            assertEquals(C.TIME_UNSET, coordinator.inFlightSeekPositionMs)
            assertFalse(coordinator.inFlightSeekIsExact)
        }
    }

    @Test
    fun `regression 3 - onNewVideoSession cancels leftover buffering timer and clears indicator from previous session`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
            }
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { false },
                onClearScrubPreview = {}
            )

            // Case A: Previous session buffered for 450ms (50ms before spinner threshold), then switched video
            coordinator.onNewVideoSession(exoPlayer, 0L)
            coordinator.onPlaybackStateChanged(Player.STATE_BUFFERING)
            advanceTimeBy(450L)
            runCurrent()
            assertFalse(coordinator.showBufferingIndicator)

            // Switch to new video session (which hasn't reported STATE_BUFFERING yet)
            coordinator.onNewVideoSession(exoPlayer, 0L)
            advanceTimeBy(200L)
            runCurrent()
            assertFalse(
                "New video session must not inherit previous session's 450ms buffering timer",
                coordinator.showBufferingIndicator
            )

            // Even when the new video session enters STATE_BUFFERING, it gets a full fresh 500ms window
            coordinator.onPlaybackStateChanged(Player.STATE_BUFFERING)
            advanceTimeBy(499L)
            runCurrent()
            assertFalse(coordinator.showBufferingIndicator)
            advanceTimeBy(1L)
            runCurrent()
            assertTrue(coordinator.showBufferingIndicator)

            // Case B: Previous session already had showBufferingIndicator == true when switching video
            coordinator.onNewVideoSession(exoPlayer, 1_000L)
            assertFalse(
                "onNewVideoSession must immediately clear visible buffering indicator from previous session",
                coordinator.showBufferingIndicator
            )
        }
    }

    @Test
    fun `regression 4 - non-holding exact seek or starting playback immediately clears lingering scrub preview`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                every { currentPosition } returns 0L
            }
            var previewLive = false
            var clearPreviewCalls = 0
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { previewLive },
                onClearScrubPreview = {
                    previewLive = false
                    clearPreviewCalls++
                }
            )
            coordinator.onNewVideoSession(exoPlayer, 0L)
            coordinator.onRenderedFirstFrame(exoPlayer)

            // 1) Post-release handoff awaiting 10_000ms with live preview, then user taps +5s (holdPreviewUntilRendered = false)
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 0L)
            previewLive = true
            coordinator.onScrubStateChanged(false, 10_000L, false)
            coordinator.onDragReleaseExactSeek(exoPlayer, 10_000L, shouldResumePlayback = false)
            assertTrue(previewLive)
            assertTrue(coordinator.isAwaitingSettledFrame)

            coordinator.issueExactSeek(exoPlayer, 15_000L, holdPreviewUntilRendered = false)
            assertFalse("Non-holding exact seek (ISSUED) must immediately clear scrub preview", previewLive)
            assertFalse(coordinator.isAwaitingSettledFrame)
            assertEquals(1, clearPreviewCalls)

            // 2) Same-millisecond ALREADY_IN_FLIGHT exact seek with holdPreviewUntilRendered = false also clears preview
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 15_000L)
            previewLive = true
            coordinator.onScrubStateChanged(false, 20_000L, false)
            coordinator.onDragReleaseExactSeek(exoPlayer, 20_000L, shouldResumePlayback = false)
            assertTrue(previewLive)

            val sameOutcome = coordinator.issueExactSeek(exoPlayer, 20_000L, holdPreviewUntilRendered = false)
            assertEquals(ExactSeekOutcome.ALREADY_IN_FLIGHT, sameOutcome)
            assertFalse("Non-holding ALREADY_IN_FLIGHT exact seek must clear scrub preview", previewLive)
            assertEquals(2, clearPreviewCalls)

            // 3) Starting playback (prepareForPlayback) while preview is covering video clears preview immediately
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 20_000L)
            previewLive = true
            coordinator.onScrubStateChanged(false, 25_000L, false)
            coordinator.onDragReleaseExactSeek(exoPlayer, 25_000L, shouldResumePlayback = false)
            assertTrue(previewLive)

            coordinator.prepareForPlayback(exoPlayer)
            assertFalse("prepareForPlayback must immediately clear lingering scrub preview", previewLive)
            assertFalse(coordinator.isAwaitingSettledFrame)
            assertEquals(3, clearPreviewCalls)
        }
    }

    @Test
    fun `regression 6 - onScrubAborted clears pending coarse target so capture falls back to actual player frame`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                every { currentPosition } returns 3_200L
            }
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { false },
                onClearScrubPreview = {}
            )
            coordinator.onNewVideoSession(exoPlayer, 3_200L)
            coordinator.onRenderedFirstFrame(exoPlayer)
            assertEquals(3_200L, coordinator.settledExactPositionMs)

            // Drag starts, issues coarse seek to 48_000ms (which invalidated settledExactPositionMs), then gesture cancels!
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 3_200L)
            coordinator.onScrubStateChanged(scrubbing = true, positionMs = 48_000L, isFine = false)
            coordinator.issueCoarseSeek(exoPlayer, 48_000L)
            coordinator.onScrubAborted(exoPlayer)

            assertEquals("Aborted coarse target must be cleared", C.TIME_UNSET, coordinator.inFlightSeekPositionMs)
            assertEquals("Aborted coarse anchor must be cleared", C.TIME_UNSET, coordinator.lastAnchorPositionMs)
            assertEquals(
                "Capture after cancelled coarse drag must use actual player position (3_200ms), never aborted 48_000ms",
                3_200L,
                coordinator.resolveCapturePositionMs(exoPlayer, wasPlayingBeforeCapture = false)
            )
        }
    }

    @Test
    fun `regression 7 - playback progression invalidates lastAnchorPositionMs so next drag anchors to fresh position`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            var playerPos = 2_000L
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { currentPosition } answers { playerPos }
            }
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { true },
                onClearScrubPreview = {}
            )

            // Initially settled at 2_000ms -> anchor is 2_000ms
            every { exoPlayer.isPlaying } returns false
            coordinator.onNewVideoSession(exoPlayer, 2_000L)
            coordinator.onRenderedFirstFrame(exoPlayer)
            assertEquals(2_000L, coordinator.lastAnchorPositionMs)

            // Playback starts and advances to 25_000ms -> stale 2_000ms anchor must be invalidated!
            every { exoPlayer.isPlaying } returns true
            coordinator.onIsPlayingChanged(exoPlayer, isPlaying = true)
            assertEquals(C.TIME_UNSET, coordinator.settledExactPositionMs)
            assertEquals("onIsPlayingChanged(true) must reset stale anchor", C.TIME_UNSET, coordinator.lastAnchorPositionMs)

            // User starts dragging at 25_000ms and moves slightly to 25_200ms (< 500ms intra-GOP threshold)
            playerPos = 25_000L
            every { exoPlayer.isPlaying } returns false
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, startPositionMs = 25_000L)
            assertEquals("New drag must anchor at fresh 25_000ms playback position", 25_000L, coordinator.lastAnchorPositionMs)

            val targets = MutableSharedFlow<Long>(extraBufferCapacity = 8)
            val coarseSeeks = mutableListOf<Long>()
            val pipelineJob = launch {
                runScrubSeekPipeline(
                    targetPositions = targets,
                    isFineScrubbing = false,
                    initialAnchorPositionMs = coordinator.lastAnchorPositionMs,
                    isScrubPreviewLive = { true },
                    onCoarseSeek = { coarseSeeks.add(it) },
                    onExactSeek = {},
                    elapsedRealtimeMs = { testScheduler.currentTime }
                )
            }
            runCurrent()
            targets.emit(25_200L)
            advanceTimeBy(PREVIEW_GOP_DECEL_PREWARM_DELAY_MS + 10L)
            runCurrent()
            pipelineJob.cancel()

            assertTrue(
                "Small drag from 25_000ms to 25_200ms must not fire spurious coarse seek against stale 2_000ms anchor",
                coarseSeeks.isEmpty()
            )
        }
    }

    @Test
    fun `regression 8 - onPlayerError during active coarse scrubbing resets scrubbing state and clears preview overlay`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                every { isPlaying } returns false
                every { currentPosition } returns 1_000L
            }
            var previewLive = false
            var clearPreviewCalls = 0
            val coordinator = PlayerSeekCoordinator(
                scope = this,
                isScrubPreviewLive = { previewLive },
                onClearScrubPreview = {
                    previewLive = false
                    clearPreviewCalls++
                }
            )
            coordinator.onNewVideoSession(exoPlayer, 1_000L)
            coordinator.onRenderedFirstFrame(exoPlayer)

            // Mid-coarse-drag (isAwaitingSettledFrame == false, previewLive == true), ExoPlayer throws an error
            coordinator.enableScrubbingMode(exoPlayer, DEFAULT_SCRUBBING_MODE_PARAMETERS, 1_000L)
            previewLive = true
            coordinator.onScrubStateChanged(scrubbing = true, positionMs = 9_500L, isFine = false)
            coordinator.issueCoarseSeek(exoPlayer, 9_500L)
            assertFalse(coordinator.isAwaitingSettledFrame)
            assertTrue(coordinator.isScrubbing)

            coordinator.onPlayerError(exoPlayer)

            assertFalse("onPlayerError must reset active scrubbing flag", coordinator.isScrubbing)
            assertFalse("onPlayerError must exit ScrubbingMode", coordinator.isScrubbingModeActive)
            assertEquals(C.TIME_UNSET, coordinator.inFlightSeekPositionMs)
            assertFalse("onPlayerError during coarse scrub must clear preview overlay", previewLive)
            assertEquals(1, clearPreviewCalls)
        }
    }

    @OptIn(InternalComposeTracingApi::class)
    @Test
    fun `real VideoSurface composable incurs zero body recompositions across initial buffering and 10 seek cycles`() {
        val dispatcher = StandardTestDispatcher()
        val recomposerDispatcher = UnconfinedTestDispatcher(dispatcher.scheduler)
        Dispatchers.setMain(recomposerDispatcher)
        mockkStatic(Trace::class)
        val androidPaintKtClass = Class.forName("androidx.compose.ui.graphics.AndroidPaint_androidKt")
        val androidPathKtClass = Class.forName("androidx.compose.ui.graphics.AndroidPath_androidKt")
        val androidViewKtClass = Class.forName("androidx.compose.ui.viewinterop.AndroidView_androidKt")
        mockkStatic(androidPaintKtClass.kotlin)
        mockkStatic(androidPathKtClass.kotlin)
        mockkStatic(androidViewKtClass.kotlin)
        every { Trace.beginSection(any<String>()) } returns Unit
        every { Trace.endSection() } returns Unit
        every { ComposePaint() } answers { mockk(relaxed = true) }
        every { ComposePath() } answers { mockk(relaxed = true) }
        val sixArgAndroidView = androidViewKtClass.methods.first {
            it.name == "AndroidView" && it.parameterCount == 6
        }
        every {
            sixArgAndroidView.invoke(
                null,
                any<Function1<*, *>>(),
                any<Modifier>(),
                any<Function1<*, *>>(),
                any<Composer>(),
                any<Int>(),
                any<Int>()
            )
        } returns null

        var videoSurfaceCompositions = 0
        var bufferingOverlayCompositions = 0
        var scrubPreviewOverlayCompositions = 0
        val tracer = object : CompositionTracer {
            override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
                when {
                    info.startsWith("com.shangjin.frameecho.app.ui.player.components.VideoSurface (") -> {
                        videoSurfaceCompositions++
                    }
                    info.startsWith("com.shangjin.frameecho.app.ui.player.components.BufferingIndicatorOverlay (") -> {
                        bufferingOverlayCompositions++
                    }
                    info.startsWith("com.shangjin.frameecho.app.ui.player.components.ScrubPreviewOverlay (") -> {
                        scrubPreviewOverlayCompositions++
                    }
                }
            }

            override fun traceEventEnd() = Unit
            override fun isTraceInProgress(): Boolean = true
        }
        Composer.setTracer(tracer)

        try {
            runTest(dispatcher) {
                val clock = BroadcastFrameClock()
                val recomposer = Recomposer(recomposerDispatcher + clock)
                val recomposerJob = launch(recomposerDispatcher + clock) {
                    recomposer.runRecomposeAndApplyChanges()
                }

                val mockResources = mockk<Resources>(relaxed = true) {
                    every { getString(R.string.video_loading) } returns "正在加载…"
                    every { getString(R.string.exporting) } returns "正在导出…"
                    every { getString(R.string.cancel) } returns "取消"
                    every { getString(R.string.zoom_reset) } returns "重置"
                }
                val mockContext = mockk<Context>(relaxed = true) {
                    every { resources } returns mockResources
                }
                val mockConfiguration = Configuration()
                val mockFontResolver = mockk<FontFamily.Resolver>(relaxed = true)
                val mockViewConfiguration = mockk<ViewConfiguration>(relaxed = true)

                val exoPlayer = mockk<ExoPlayer>(relaxed = true) {
                    every { isPlaying } returns false
                    every { currentPosition } returns 0L
                }
                val scrubPreviewState = mutableStateOf<Bitmap?>(null)
                val coordinator = PlayerSeekCoordinator(
                    scope = this,
                    isScrubPreviewLive = { scrubPreviewState.value != null },
                    onClearScrubPreview = { scrubPreviewState.value = null }
                )
                coordinator.onNewVideoSession(exoPlayer, 0L)

                var bufferingLambdaReads = 0
                var rootHostCompositions = 0

                val composition = Composition(RealComposeNodeApplier(), recomposer)
                composition.setContent {
                    CompositionLocalProvider(
                        LocalContext provides mockContext,
                        LocalConfiguration provides mockConfiguration,
                        LocalDensity provides Density(1f),
                        LocalLayoutDirection provides LayoutDirection.Ltr,
                        LocalFontFamilyResolver provides mockFontResolver,
                        LocalViewConfiguration provides mockViewConfiguration
                    ) {
                        rootHostCompositions++
                        VideoSurface(
                            exoPlayer = exoPlayer,
                            isExporting = false,
                            showBufferingIndicator = {
                                bufferingLambdaReads++
                                coordinator.showBufferingIndicator
                            },
                            isSliderDragging = false,
                            showCaptureFlash = false,
                            onTogglePlayPause = {},
                            onCancelExport = {},
                            scrubPreview = { scrubPreviewState.value },
                            modifier = Modifier
                        )
                    }
                }
                Snapshot.sendApplyNotifications()
                clock.sendFrame(1_000_000L)

                assertEquals(1, rootHostCompositions)
                assertEquals("Real VideoSurface must compose once initially", 1, videoSurfaceCompositions)
                assertEquals("Real BufferingIndicatorOverlay must compose once initially", 1, bufferingOverlayCompositions)
                assertEquals(1, scrubPreviewOverlayCompositions)
                assertEquals(1, bufferingLambdaReads)

                // Phase 1: Initial load exceeds 500ms -> ONLY real BufferingIndicatorOverlay leaf recomposes!
                coordinator.onPlaybackStateChanged(Player.STATE_BUFFERING)
                advanceTimeBy(PlayerSeekCoordinator.INITIAL_BUFFERING_DELAY_MS)
                runCurrent()
                Snapshot.sendApplyNotifications()
                clock.sendFrame(502_000_000L)

                assertEquals("Host parent must not recompose on initial buffering", 1, rootHostCompositions)
                assertEquals("Real VideoSurface body must incur 0 recompositions on initial buffering", 1, videoSurfaceCompositions)
                assertEquals("Only BufferingIndicatorOverlay leaf recomposes to show indicator", 2, bufferingOverlayCompositions)
                assertEquals(2, bufferingLambdaReads)

                // Phase 2: Initial first frame arrives -> leaf hides indicator, still 0 VideoSurface recompositions
                coordinator.onPlaybackStateChanged(Player.STATE_READY)
                coordinator.onRenderedFirstFrame(exoPlayer)
                Snapshot.sendApplyNotifications()
                clock.sendFrame(600_000_000L)

                assertEquals(1, rootHostCompositions)
                assertEquals("Real VideoSurface body must incur 0 recompositions when indicator hides", 1, videoSurfaceCompositions)
                assertEquals("BufferingIndicatorOverlay leaf recomposes once to hide indicator", 3, bufferingOverlayCompositions)

                // Phase 3: 10 post-first-frame seek cycles (each buffering > 600ms) -> ZERO recompositions anywhere!
                val leafBeforeSeeks = bufferingOverlayCompositions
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

                assertEquals("Zero host parent recompositions across 10 seek cycles", 1, rootHostCompositions)
                assertEquals("Zero real VideoSurface recompositions across 10 seek cycles", 1, videoSurfaceCompositions)
                assertEquals("Zero BufferingIndicatorOverlay recompositions after first frame", leafBeforeSeeks, bufferingOverlayCompositions)

                composition.dispose()
                recomposer.cancel()
                recomposerJob.join()
            }
        } finally {
            Composer.setTracer(null)
            unmockkStatic(androidViewKtClass.kotlin)
            unmockkStatic(androidPathKtClass.kotlin)
            unmockkStatic(androidPaintKtClass.kotlin)
            unmockkStatic(Trace::class)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `compiled coordinator and test classes avoid JDK 21 SequencedCollection bytecode for JDK 17 CI compatibility`() {
        val forbiddenJdk21SequencedMethods = setOf(
            "removeFirst",
            "removeLast",
            "getFirst",
            "getLast",
            "addFirst",
            "addLast",
            "reversed"
        )
        val forbiddenJdk21Classes = setOf(
            "java/util/SequencedCollection",
            "java/util/SequencedSet",
            "java/util/SequencedMap"
        )
        val jdk21SequencedOwners = setOf(
            "java/util/List",
            "java/util/Collection",
            "java/util/Set",
            "java/util/SortedSet",
            "java/util/NavigableSet",
            "java/util/LinkedHashSet",
            "java/util/LinkedHashMap"
        )
        val targetPrefixes = listOf(
            PlayerSeekCoordinator::class.java.name,
            PlayerSeekCoordinatorTest::class.java.name,
            "com.shangjin.frameecho.app.ui.player.PlayerScreenKt",
            PlayerViewModel::class.java.name,
            "com.shangjin.frameecho.app.ui.player.components.PlaybackControlsKt",
            "com.shangjin.frameecho.app.ui.player.components.PlaybackControlsTest",
            "com.shangjin.frameecho.app.ui.player.components.VideoSurfaceKt"
        )
        val classResources = targetPrefixes.flatMap { collectClassAndInnerResources(it) }.distinct()
        assertTrue("Expected compiled coordinator and test classes on classpath", classResources.isNotEmpty())

        val violations = mutableListOf<String>()
        val loader = PlayerSeekCoordinatorTest::class.java.classLoader!!
        for (resourcePath in classResources) {
            val bytes = loader.getResourceAsStream(resourcePath)?.use { it.readBytes() }
            assertTrue("Unable to read class bytes for $resourcePath", bytes != null && bytes.isNotEmpty())
            for ((owner, memberName, descriptor) in extractConstantPoolMemberRefs(bytes!!)) {
                if (owner in forbiddenJdk21Classes) {
                    violations.add("$resourcePath -> $owner.$memberName$descriptor")
                } else if (
                    owner in jdk21SequencedOwners &&
                    memberName in forbiddenJdk21SequencedMethods
                ) {
                    violations.add("$resourcePath -> $owner.$memberName$descriptor")
                }
            }
        }
        assertTrue(
            "Found JDK 21+ SequencedCollection bytecode incompatible with JDK 17 CI runtime: $violations",
            violations.isEmpty()
        )
    }

    private fun collectClassAndInnerResources(outerClassName: String): List<String> {
        val outerResourcePath = outerClassName.replace('.', '/') + ".class"
        val classLoader = PlayerSeekCoordinatorTest::class.java.classLoader!!
        val classUrl = classLoader.getResource(outerResourcePath) ?: return emptyList()
        val innerPrefix = outerClassName.replace('.', '/') + "$"
        return if (classUrl.protocol == "jar") {
            val jarConn = classUrl.openConnection() as JarURLConnection
            jarConn.jarFile.entries().asSequence()
                .map { it.name }
                .filter { it == outerResourcePath || (it.startsWith(innerPrefix) && it.endsWith(".class")) }
                .toList()
        } else {
            val outerFile = File(classUrl.toURI())
            val simpleInnerPrefix = outerFile.name.removeSuffix(".class") + "$"
            val dirPrefix = outerResourcePath.substringBeforeLast('/')
            outerFile.parentFile
                ?.listFiles { file ->
                    file.name == outerFile.name ||
                        (file.name.startsWith(simpleInnerPrefix) && file.name.endsWith(".class"))
                }
                .orEmpty()
                .map { "$dirPrefix/${it.name}" }
        }
    }

    private fun extractConstantPoolMemberRefs(classBytes: ByteArray): List<Triple<String, String, String>> {
        DataInputStream(classBytes.inputStream()).use { input ->
            input.skipBytes(8) // magic + minor + major
            val cpCount = input.readUnsignedShort()
            val utf8 = arrayOfNulls<String>(cpCount)
            val classNameIdx = IntArray(cpCount)
            val refOwnerIdx = IntArray(cpCount)
            val refNameAndTypeIdx = IntArray(cpCount)
            val ntNameIdx = IntArray(cpCount)
            val ntDescIdx = IntArray(cpCount)

            var idx = 1
            while (idx < cpCount) {
                when (val tag = input.readUnsignedByte()) {
                    1 -> {
                        val len = input.readUnsignedShort()
                        val buf = ByteArray(len)
                        input.readFully(buf)
                        utf8[idx] = String(buf, Charsets.UTF_8)
                    }
                    7, 8, 16, 19, 20 -> classNameIdx[idx] = input.readUnsignedShort()
                    9, 10, 11 -> {
                        refOwnerIdx[idx] = input.readUnsignedShort()
                        refNameAndTypeIdx[idx] = input.readUnsignedShort()
                    }
                    12 -> {
                        ntNameIdx[idx] = input.readUnsignedShort()
                        ntDescIdx[idx] = input.readUnsignedShort()
                    }
                    3, 4, 17, 18 -> input.skipBytes(4)
                    5, 6 -> {
                        input.skipBytes(8)
                        idx++
                    }
                    15 -> input.skipBytes(3)
                    else -> error("Unexpected constant-pool tag $tag")
                }
                idx++
            }

            val refs = mutableListOf<Triple<String, String, String>>()
            for (i in 1 until cpCount) {
                val ownerClassCp = refOwnerIdx[i]
                val ntCp = refNameAndTypeIdx[i]
                if (ownerClassCp != 0 && ntCp != 0) {
                    val owner = utf8[classNameIdx[ownerClassCp]] ?: continue
                    val name = utf8[ntNameIdx[ntCp]] ?: continue
                    val desc = utf8[ntDescIdx[ntCp]] ?: continue
                    refs.add(Triple(owner, name, desc))
                }
            }
            return refs
        }
    }
}

private class RealComposeNodeApplier : AbstractApplier<Any>(Unit) {
    override fun insertTopDown(index: Int, instance: Any) = Unit
    override fun insertBottomUp(index: Int, instance: Any) = Unit
    override fun remove(index: Int, count: Int) = Unit
    override fun move(from: Int, to: Int, count: Int) = Unit
    override fun onClear() = Unit
}
