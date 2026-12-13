package com.shangjin.frameecho.app.ui.player.components

import android.net.Uri
import android.os.Trace
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LongState
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.media3.common.util.Util
import com.shangjin.frameecho.app.ui.player.PlayerViewModel
import com.shangjin.frameecho.core.common.FileUtils
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.startCoroutine
import kotlin.math.roundToInt

class PlaybackControlsTest {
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
    fun testCalculateScrubPosition_normalScrubbing() {
        val position =
            calculateScrubPosition(
                isFineScrubbing = false,
                clampedFraction = 0.5f,
                sliderDragStartFraction = 0.0f,
                durationMs = 10000L,
                fineScrubSensitivity = 0.1f,
                frameDurationMs = 33L,
                sliderDragStartPositionMs = 0L,
            )
        assertEquals(5000L, position)
    }

    @Test
    fun testCalculateScrubPosition_fineScrubbingWithFrames() {
        val position =
            calculateScrubPosition(
                isFineScrubbing = true,
                clampedFraction = 0.6f,
                sliderDragStartFraction = 0.5f,
                durationMs = 10000L,
                fineScrubSensitivity = 0.1f,
                frameDurationMs = 33L,
                sliderDragStartPositionMs = 5000L,
            )
        // rawDeltaMs = 0.1 * 10000 * 0.1 = 100ms.
        // snappedDeltaMs = (100 / 33) * 33 = 3 * 33 = 99ms.
        // position = 5000 + 99 = 5099ms.
        assertEquals(5099L, position)
    }

    @Test
    fun testCalculateScrubPosition_fineScrubbingWithoutFrames() {
        val position =
            calculateScrubPosition(
                isFineScrubbing = true,
                clampedFraction = 0.6f,
                sliderDragStartFraction = 0.5f,
                durationMs = 10000L,
                fineScrubSensitivity = 0.1f,
                frameDurationMs = 0L,
                sliderDragStartPositionMs = 5000L,
            )
        // rawDeltaMs = 0.1 * 10000 * 0.1 = 100ms.
        // position = 5000 + 100 = 5100ms.
        assertEquals(5100L, position)
    }

    @Test
    fun testCalculateScrubPosition_nonPositiveDurationClampsToZero() {
        for (nonPositiveDuration in listOf(0L, NO_SCRUB_TARGET_MS, Long.MIN_VALUE + 1)) {
            assertEquals(
                0L,
                calculateScrubPosition(
                    isFineScrubbing = false,
                    clampedFraction = 0.75f,
                    sliderDragStartFraction = 0.25f,
                    durationMs = nonPositiveDuration,
                    fineScrubSensitivity = 0.1f,
                    frameDurationMs = 33L,
                    sliderDragStartPositionMs = 5_000L,
                ),
            )
            assertEquals(
                0L,
                calculateScrubPosition(
                    isFineScrubbing = true,
                    clampedFraction = 0.75f,
                    sliderDragStartFraction = 0.25f,
                    durationMs = nonPositiveDuration,
                    fineScrubSensitivity = 0.1f,
                    frameDurationMs = 33L,
                    sliderDragStartPositionMs = 5_000L,
                ),
            )
            assertEquals(
                0L,
                calculateScrubPosition(
                    isFineScrubbing = true,
                    clampedFraction = 0.25f,
                    sliderDragStartFraction = 0.75f,
                    durationMs = nonPositiveDuration,
                    fineScrubSensitivity = 0.1f,
                    frameDurationMs = 0L,
                    sliderDragStartPositionMs = 0L,
                ),
            )
        }
    }

    @Test
    fun testCalculateSliderDisplayFraction_lazyPositionReadModes() {
        var providerInvocations = 0
        var targetStateReads = 0
        var localFractionStateReads = 0
        var backingTargetMs = NO_SCRUB_TARGET_MS
        var backingLocalFraction = 0.8f

        val positionProvider = {
            providerInvocations++
            2_500L
        }
        val countingTargetState =
            object : LongState {
                override val longValue: Long
                    get() {
                        targetStateReads++
                        return backingTargetMs
                    }
            }
        val countingFractionState =
            object : FloatState {
                override val floatValue: Float
                    get() {
                        localFractionStateReads++
                        return backingLocalFraction
                    }
            }

        // Normal playback reads position provider only; never reads target or local fraction state
        val playbackFraction =
            calculateSliderDisplayFraction(
                currentPositionMs = positionProvider,
                durationMs = 10_000L,
                isSliderDragging = false,
                isFineScrubbing = false,
                sliderTargetPositionMs = countingTargetState,
                localSliderFraction = countingFractionState,
            )
        assertEquals(0.25f, playbackFraction, 1e-5f)
        assertEquals(1, providerInvocations)
        assertEquals(0, targetStateReads)
        assertEquals(0, localFractionStateReads)

        // Coarse dragging reads localSliderFraction only; never reads target state or position provider
        backingTargetMs = 7_000L
        backingLocalFraction = 0.72f
        val coarseFraction =
            calculateSliderDisplayFraction(
                currentPositionMs = positionProvider,
                durationMs = 10_000L,
                isSliderDragging = true,
                isFineScrubbing = false,
                sliderTargetPositionMs = countingTargetState,
                localSliderFraction = countingFractionState,
            )
        assertEquals(0.72f, coarseFraction, 1e-5f)
        assertEquals(1, providerInvocations)
        assertEquals(0, targetStateReads)
        assertEquals(1, localFractionStateReads)

        // Fine scrubbing with active target reads sliderTargetPositionMs only; never reads localSliderFraction or provider
        backingTargetMs = 5_000L
        val fineFraction =
            calculateSliderDisplayFraction(
                currentPositionMs = positionProvider,
                durationMs = 10_000L,
                isSliderDragging = true,
                isFineScrubbing = true,
                sliderTargetPositionMs = countingTargetState,
                localSliderFraction = countingFractionState,
            )
        assertEquals(0.5f, fineFraction, 1e-5f)
        assertEquals(1, providerInvocations)
        assertEquals(1, targetStateReads)
        assertEquals(1, localFractionStateReads)

        // Fine scrubbing before first target falls back to position provider without reading localSliderFraction
        backingTargetMs = NO_SCRUB_TARGET_MS
        val fallbackFineFraction =
            calculateSliderDisplayFraction(
                currentPositionMs = positionProvider,
                durationMs = 10_000L,
                isSliderDragging = true,
                isFineScrubbing = true,
                sliderTargetPositionMs = countingTargetState,
                localSliderFraction = countingFractionState,
            )
        assertEquals(0.25f, fallbackFineFraction, 1e-5f)
        assertEquals(2, providerInvocations)
        assertEquals(2, targetStateReads)
        assertEquals(1, localFractionStateReads)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testScrubSliderPointerGestures_resetsGateAfterTapAndCancelledGestureWithoutManualReset() =
        runTest {
            val gate = AtomicBoolean(false)
            var exporting = true
            var sliderDragging = false
            var fineScrubbing = false
            var pressWarmUpCalls = 0
            var confirmedDragStartCalls = 0
            val pointerScope = FakePointerInputScope()

            val gestureJob =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    pointerScope.detectScrubSliderPointerGestures(
                        pressWarmUpNotified = gate,
                        fineScrubThresholdPx = 24f,
                        isExporting = { exporting },
                        isSliderDragging = { sliderDragging },
                        isFineScrubbing = { fineScrubbing },
                        onSliderPressStarted = { pressWarmUpCalls += 1 },
                        onEnterFineScrub = { fineScrubbing = true },
                        onExitFineScrub = { fineScrubbing = false },
                        onResetFineScrubOnGestureEnd = { fineScrubbing = false },
                    )
                }

            // 1. Export in progress suppresses pointer-down warm-up and leaves gate unlatched
            pointerScope.sendChange(uptimeMillis = 10L, x = 100f, y = 24f, pressed = true, prevPressed = false)
            assertEquals(0, pressWarmUpCalls)
            assertEquals(0, confirmedDragStartCalls)
            assertFalse(gate.get())
            pointerScope.sendChange(uptimeMillis = 20L, x = 100f, y = 24f, pressed = false, prevPressed = true)
            assertFalse(gate.get())

            // 2. Tap gesture without slider drag: pointer-down warms up once, does NOT trigger onDragStarted,
            // and pointer-up cleanup automatically resets gate without any manual gate.set(false)
            exporting = false
            pointerScope.sendChange(uptimeMillis = 30L, x = 120f, y = 24f, pressed = true, prevPressed = false)
            assertEquals(1, pressWarmUpCalls)
            assertEquals(0, confirmedDragStartCalls)
            assertTrue(gate.get())

            // Sub-slop pointer move within the same gesture does not re-trigger press warm-up
            pointerScope.sendChange(uptimeMillis = 40L, x = 122f, y = 24f, pressed = true, prevPressed = true)
            assertEquals(1, pressWarmUpCalls)

            // Finger lifts without ever entering slider drag -> production finally block clears gate
            pointerScope.sendChange(uptimeMillis = 50L, x = 122f, y = 24f, pressed = false, prevPressed = true)
            assertFalse(gate.get())
            assertEquals(0, confirmedDragStartCalls)

            // 3. Subsequent touch gesture immediately triggers warm-up again without manual gate reset
            pointerScope.sendChange(uptimeMillis = 60L, x = 140f, y = 24f, pressed = true, prevPressed = false)
            assertEquals(2, pressWarmUpCalls)
            assertTrue(gate.get())

            // 4. Cancelled gesture also resets gate via production finally cleanup so next press works
            pointerScope.cancelCurrentGesture()
            assertFalse(gate.get())

            pointerScope.sendChange(uptimeMillis = 70L, x = 160f, y = 24f, pressed = true, prevPressed = false)
            assertEquals(3, pressWarmUpCalls)
            assertTrue(gate.get())

            // Active slider drag suppresses redundant press warm-up
            sliderDragging = true
            assertFalse(tryAcquireScrubPressWarmUp(gate, isExporting = false, isSliderDragging = true))

            gestureJob.cancel()
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testComposeRecompositionIsolationDuring250msPositionPolling() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            mockkStatic(Trace::class)
            every { Trace.beginSection(any()) } just Runs
            every { Trace.endSection() } just Runs
            try {
                val viewModel = PlayerViewModel()
                viewModel.setVideoUri(mockk<Uri>(relaxed = true))
                viewModel.updateDuration(60_000L)
                viewModel.updateVideoFrameRate(30f)
                viewModel.setPlaying(true)

                var rootCompositions = 0
                var topBarCompositions = 0
                var bottomBarCompositions = 0
                var videoSurfaceCompositions = 0
                var playbackControlsRootCompositions = 0
                var timelineWrapperCompositions = 0
                var frameInfoCardCompositions = 0
                val buttonCompositions = IntArray(5)
                var durationFormatInvocations = 0

                var sliderLeafCompositions = 0
                var currentTimeLeafCompositions = 0
                var timelineStripCompositions = 0
                var latestSliderFraction = -1f
                var latestFormattedPosition = ""
                var latestSelectedThumbnail = -1

                val clock = BroadcastFrameClock()
                val recomposer = Recomposer(dispatcher + clock)
                val recomposerJob =
                    launch(dispatcher + clock) {
                        recomposer.runRecomposeAndApplyChanges()
                    }
                val composition = Composition(UnitApplier(), recomposer)

                composition.setContent {
                    rootCompositions++
                    val uiState by viewModel.uiState.collectAsState()
                    val playbackPositionState = viewModel.playbackPositionMs.collectAsState()

                    IsolatedTopBarScope(hasVideo = uiState.videoUri != null) {
                        topBarCompositions++
                    }
                    IsolatedBottomBarScope(
                        isMuted = uiState.isMuted,
                        isExporting = uiState.isExporting,
                    ) {
                        bottomBarCompositions++
                    }
                    IsolatedVideoSurfaceScope(isExporting = uiState.isExporting) {
                        videoSurfaceCompositions++
                    }
                    IsolatedPlaybackControlsScope(
                        currentPositionMs = { playbackPositionState.value },
                        durationMs = uiState.durationMs,
                        isPlaying = uiState.isPlaying,
                        seekIntervalMs = uiState.seekIntervalMs,
                        onRootComposed = { playbackControlsRootCompositions++ },
                        onDurationFormatted = { durationFormatInvocations++ },
                        onButtonComposed = { idx -> buttonCompositions[idx]++ },
                        onSliderComposed = { fraction ->
                            sliderLeafCompositions++
                            latestSliderFraction = fraction
                        },
                        onCurrentTimeComposed = { formatted ->
                            currentTimeLeafCompositions++
                            latestFormattedPosition = formatted
                        },
                    )
                    IsolatedTimelineWrapperScope(
                        thumbnailCount = uiState.thumbnailCount,
                        currentPositionFraction = {
                            val dur = uiState.durationMs
                            if (dur > 0L) {
                                (playbackPositionState.value.toFloat() / dur).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                        },
                        onWrapperComposed = { timelineWrapperCompositions++ },
                        onSelectedThumbnailComposed = { selected ->
                            timelineStripCompositions++
                            latestSelectedThumbnail = selected
                        },
                    )
                    IsolatedFrameInfoScope(hasCapturedFrame = uiState.capturedFrame != null) {
                        frameInfoCardCompositions++
                    }
                }

                Snapshot.sendApplyNotifications()
                clock.sendFrame(0L)

                // Baseline initial composition: every scope ran exactly once
                assertEquals(1, rootCompositions)
                assertEquals(1, topBarCompositions)
                assertEquals(1, bottomBarCompositions)
                assertEquals(1, videoSurfaceCompositions)
                assertEquals(1, playbackControlsRootCompositions)
                assertEquals(1, timelineWrapperCompositions)
                assertEquals(1, frameInfoCardCompositions)
                assertEquals(1, durationFormatInvocations)
                for (i in buttonCompositions.indices) {
                    assertEquals("Button $i initial composition", 1, buttonCompositions[i])
                }
                assertEquals(1, sliderLeafCompositions)
                assertEquals(1, currentTimeLeafCompositions)
                assertEquals(1, timelineStripCompositions)

                // Simulate 16 ticks of 250ms playback polling (250ms .. 4_000ms)
                for (tick in 1..16) {
                    viewModel.updatePosition(tick * 250L)
                    Snapshot.sendApplyNotifications()
                    clock.sendFrame(tick * 250_000_000L)
                }

                // Non-position scopes must have ZERO recompositions during 250ms polling
                assertEquals(0, rootCompositions - 1)
                assertEquals(0, topBarCompositions - 1)
                assertEquals(0, bottomBarCompositions - 1)
                assertEquals(0, videoSurfaceCompositions - 1)
                assertEquals(0, playbackControlsRootCompositions - 1)
                assertEquals(0, timelineWrapperCompositions - 1)
                assertEquals(0, frameInfoCardCompositions - 1)
                assertEquals(0, durationFormatInvocations - 1)
                for (i in buttonCompositions.indices) {
                    assertEquals("Button $i recompositions during polling", 0, buttonCompositions[i] - 1)
                }

                // Leaf scopes updated accurately with playback position
                assertEquals(1 + 16, sliderLeafCompositions)
                assertEquals(1 + 16, currentTimeLeafCompositions)
                assertEquals(4_000f / 60_000f, latestSliderFraction, 1e-5f)
                assertEquals("0:04", latestFormattedPosition)
                // ThumbnailTimeline derivedStateOf only recomposed when crossing thumbnail boundaries
                assertTrue(
                    "Timeline strip should recompose only on thumbnail boundary crossings, got $timelineStripCompositions",
                    timelineStripCompositions in 2..5,
                )
                val expectedThumb = ((uiStateThumbnailCount(60_000L) - 1) * (4_000f / 60_000f)).roundToInt()
                assertEquals(expectedThumb, latestSelectedThumbnail)

                composition.dispose()
                recomposer.cancel()
                recomposerJob.join()
            } finally {
                unmockkStatic(Trace::class)
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testComposeRecompositionIsolationDuringHighRateCoarseAndFineScrubbing() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            mockkStatic(Trace::class)
            every { Trace.beginSection(any()) } just Runs
            every { Trace.endSection() } just Runs
            try {
                val durationMs = 64_000L
                val frameDurationMs = 33L
                val fineSensitivity = (frameDurationMs * 20f) / durationMs

                var passivePositionMs by mutableLongStateOf(2_000L)
                var isSliderDragging by mutableStateOf(false)
                var isFineScrubbing by mutableStateOf(false)
                val sliderTargetPositionMs = mutableLongStateOf(NO_SCRUB_TARGET_MS)
                val localSliderFraction = mutableFloatStateOf(0f)
                val fineScrubOffsetMs = mutableLongStateOf(0L)

                var controlsRootCompositions = 0
                var outerSurfaceCompositions = 0
                val buttonCompositions = IntArray(5)
                var indicatorContainerCompositions = 0
                var indicatorStaticHintCompositions = 0
                var indicatorPositionTextCompositions = 0
                var sliderLeafCompositions = 0
                var currentTimeLeafCompositions = 0
                var millisFormatInvocations = 0

                var latestSliderFraction = -1f
                var latestCurrentTimeText = ""
                var latestIndicatorText = ""

                val clock = BroadcastFrameClock()
                val recomposer = Recomposer(dispatcher + clock)
                val recomposerJob =
                    launch(dispatcher + clock) {
                        recomposer.runRecomposeAndApplyChanges()
                    }
                val composition = Composition(UnitApplier(), recomposer)

                composition.setContent {
                    controlsRootCompositions++
                    val currentPositionMs = { passivePositionMs }
                    val currentPositionProvider by rememberUpdatedState(currentPositionMs)
                    val formattedPreviewPosition =
                        remember {
                            derivedStateOf {
                                millisFormatInvocations++
                                val targetMs = sliderTargetPositionMs.longValue
                                val previewMs =
                                    if (targetMs != NO_SCRUB_TARGET_MS) {
                                        targetMs
                                    } else {
                                        currentPositionProvider()
                                    }
                                FileUtils.formatDurationWithMillis(previewMs)
                            }
                        }

                    IsolatedScrubControlsSurfaceScope(
                        currentPositionMs = currentPositionMs,
                        durationMs = durationMs,
                        frameDurationMs = frameDurationMs,
                        isPlaying = false,
                        seekIntervalMs = 5_000L,
                        isSliderDragging = isSliderDragging,
                        isFineScrubbing = isFineScrubbing,
                        sliderTargetPositionMs = sliderTargetPositionMs,
                        localSliderFraction = localSliderFraction,
                        fineScrubOffsetMs = fineScrubOffsetMs,
                        formattedPreviewPosition = formattedPreviewPosition,
                        onSurfaceComposed = { outerSurfaceCompositions++ },
                        onButtonComposed = { idx -> buttonCompositions[idx]++ },
                        onSliderComposed = { fraction ->
                            sliderLeafCompositions++
                            latestSliderFraction = fraction
                        },
                        onIndicatorContainerComposed = { indicatorContainerCompositions++ },
                        onIndicatorStaticHintComposed = { indicatorStaticHintCompositions++ },
                        onIndicatorPositionTextComposed = { text ->
                            indicatorPositionTextCompositions++
                            latestIndicatorText = text
                        },
                        onCurrentTimeComposed = { text ->
                            currentTimeLeafCompositions++
                            latestCurrentTimeText = text
                        },
                    )
                }

                Snapshot.sendApplyNotifications()
                clock.sendFrame(0L)

                // Phase 1: Initial & passive playback ticks -> zero millis formatting evaluations
                assertEquals(1, controlsRootCompositions)
                assertEquals(1, outerSurfaceCompositions)
                for (i in buttonCompositions.indices) {
                    assertEquals(1, buttonCompositions[i])
                }
                assertEquals(0, millisFormatInvocations)

                for (tick in 1..4) {
                    passivePositionMs = 2_000L + tick * 250L
                    Snapshot.sendApplyNotifications()
                    clock.sendFrame(tick * 250_000_000L)
                }
                assertEquals("Passive playback must never evaluate preview millis derivedStateOf", 0, millisFormatInvocations)
                for (i in buttonCompositions.indices) {
                    assertEquals(1, buttonCompositions[i])
                }

                // Phase 2: Enter coarse scrubbing and run 60 continuous 120Hz/240Hz drag frames
                isSliderDragging = true
                localSliderFraction.floatValue = 0f
                sliderTargetPositionMs.longValue = 0L
                Snapshot.sendApplyNotifications()
                clock.sendFrame(2_000_000_000L)

                val rootAfterDragStart = controlsRootCompositions
                val surfaceAfterDragStart = outerSurfaceCompositions
                val buttonsAfterDragStart = buttonCompositions.clone()
                val indicatorContainerAfterStart = indicatorContainerCompositions
                val indicatorHintAfterStart = indicatorStaticHintCompositions
                val millisAfterDragStart = millisFormatInvocations
                assertEquals("First drag frame formats preview timestamp exactly once across both leaves", 1, millisAfterDragStart)

                for (step in 1..60) {
                    val fraction = step / 512f
                    localSliderFraction.floatValue = fraction
                    sliderTargetPositionMs.longValue =
                        calculateScrubPosition(
                            isFineScrubbing = false,
                            clampedFraction = fraction,
                            sliderDragStartFraction = 0f,
                            durationMs = durationMs,
                            fineScrubSensitivity = fineSensitivity,
                            frameDurationMs = frameDurationMs,
                            sliderDragStartPositionMs = 0L,
                        )
                    Snapshot.sendApplyNotifications()
                    clock.sendFrame(2_000_000_000L + step * 8_000_000L)
                }

                assertEquals("Root must not recompose during 60 coarse drag frames", 0, controlsRootCompositions - rootAfterDragStart)
                assertEquals("Outer Surface must not recompose during 60 coarse drag frames", 0, outerSurfaceCompositions - surfaceAfterDragStart)
                for (i in buttonCompositions.indices) {
                    assertEquals("Button $i must not recompose during 60 coarse drag frames", 0, buttonCompositions[i] - buttonsAfterDragStart[i])
                }
                assertEquals("FineScrubIndicator container must not recompose during coarse drag", 0, indicatorContainerCompositions - indicatorContainerAfterStart)
                assertEquals("Static swipe hint must not recompose during coarse drag", 0, indicatorStaticHintCompositions - indicatorHintAfterStart)
                assertEquals("formatDurationWithMillis must run once per frame (shared by 2 leaves)", 60, millisFormatInvocations - millisAfterDragStart)
                assertEquals(60f / 512f, latestSliderFraction, 1e-6f)
                assertEquals("0:07.500", latestCurrentTimeText)
                assertEquals("Scrubbing: 0:07.500", latestIndicatorText)

                // Phase 3: Enter fine scrubbing + 20 sub-frame micro pointer moves (same snapped frame)
                val anchorMs = sliderTargetPositionMs.longValue
                val anchorFraction = anchorMs.toFloat() / durationMs.toFloat()
                isFineScrubbing = true
                fineScrubOffsetMs.longValue = 0L
                Snapshot.sendApplyNotifications()
                clock.sendFrame(3_000_000_000L)

                val rootBeforeFine = controlsRootCompositions
                val sliderBeforeSubFrame = sliderLeafCompositions
                val indicatorTextBeforeSubFrame = indicatorPositionTextCompositions
                val currentTimeBeforeSubFrame = currentTimeLeafCompositions
                val millisBeforeSubFrame = millisFormatInvocations
                val surfaceBeforeFine = outerSurfaceCompositions
                val buttonsBeforeFine = buttonCompositions.clone()
                val indicatorContainerBeforeFine = indicatorContainerCompositions
                val indicatorHintBeforeFine = indicatorStaticHintCompositions

                // Move localSliderFraction within < 1 frame (< 33ms) so snapped target does not change
                for (micro in 1..20) {
                    val microFraction = anchorFraction + micro * 0.0005f
                    localSliderFraction.floatValue = microFraction
                    val snapped =
                        calculateScrubPosition(
                            isFineScrubbing = true,
                            clampedFraction = microFraction,
                            sliderDragStartFraction = anchorFraction,
                            durationMs = durationMs,
                            fineScrubSensitivity = fineSensitivity,
                            frameDurationMs = frameDurationMs,
                            sliderDragStartPositionMs = anchorMs,
                        )
                    assertEquals(anchorMs, snapped)
                    fineScrubOffsetMs.longValue = snapped - anchorMs
                    sliderTargetPositionMs.longValue = snapped
                    Snapshot.sendApplyNotifications()
                    clock.sendFrame(3_000_000_000L + micro * 4_000_000L)
                }

                assertEquals("PlaybackSeekSlider must not subscribe to localSliderFraction during fine scrub", 0, sliderLeafCompositions - sliderBeforeSubFrame)
                assertEquals("ScrubIndicatorPositionText must not recompose on sub-frame move", 0, indicatorPositionTextCompositions - indicatorTextBeforeSubFrame)
                assertEquals("CurrentPositionText must not recompose on sub-frame move", 0, currentTimeLeafCompositions - currentTimeBeforeSubFrame)
                assertEquals("No millis formatting on sub-frame move", 0, millisFormatInvocations - millisBeforeSubFrame)

                // Phase 4: 15 frame-stepping fine-scrub moves (1 frame = 1/20 of width = 0.05f per frame)
                for (frameStep in 1..15) {
                    val fraction = (anchorFraction + frameStep * 0.051f).coerceIn(0f, 1f)
                    localSliderFraction.floatValue = fraction
                    val snapped =
                        calculateScrubPosition(
                            isFineScrubbing = true,
                            clampedFraction = fraction,
                            sliderDragStartFraction = anchorFraction,
                            durationMs = durationMs,
                            fineScrubSensitivity = fineSensitivity,
                            frameDurationMs = frameDurationMs,
                            sliderDragStartPositionMs = anchorMs,
                        )
                    fineScrubOffsetMs.longValue = snapped - anchorMs
                    sliderTargetPositionMs.longValue = snapped
                    Snapshot.sendApplyNotifications()
                    clock.sendFrame(3_100_000_000L + frameStep * 8_000_000L)
                }

                assertEquals("Root must not recompose during fine scrub frames", 0, controlsRootCompositions - rootBeforeFine)
                assertEquals("Outer Surface must not recompose during fine scrub frames", 0, outerSurfaceCompositions - surfaceBeforeFine)
                for (i in buttonCompositions.indices) {
                    assertEquals("Button $i must not recompose during fine scrub frames", 0, buttonCompositions[i] - buttonsBeforeFine[i])
                }
                assertEquals("FineScrubIndicator container must not recompose during fine scrub frames", 0, indicatorContainerCompositions - indicatorContainerBeforeFine)
                assertEquals("Static swipe hint must not recompose during fine scrub frames", 0, indicatorStaticHintCompositions - indicatorHintBeforeFine)
                assertEquals(15, sliderLeafCompositions - sliderBeforeSubFrame)
                assertEquals(15, indicatorPositionTextCompositions - indicatorTextBeforeSubFrame)
                assertEquals(15, currentTimeLeafCompositions - currentTimeBeforeSubFrame)
                assertEquals("Millis formatter must run once per crossed frame across both leaves", 15, millisFormatInvocations - millisBeforeSubFrame)

                // Phase 5: Finish drag and verify passive polling resumes with zero millis formatting
                passivePositionMs = sliderTargetPositionMs.longValue
                isSliderDragging = false
                isFineScrubbing = false
                fineScrubOffsetMs.longValue = 0L
                sliderTargetPositionMs.longValue = NO_SCRUB_TARGET_MS
                Snapshot.sendApplyNotifications()
                clock.sendFrame(4_000_000_000L)

                val millisAfterDragEnd = millisFormatInvocations
                for (tick in 1..6) {
                    passivePositionMs += 250L
                    Snapshot.sendApplyNotifications()
                    clock.sendFrame(4_000_000_000L + tick * 250_000_000L)
                }
                assertEquals("Passive polling after drag must trigger zero millis formatting", 0, millisFormatInvocations - millisAfterDragEnd)

                composition.dispose()
                recomposer.cancel()
                recomposerJob.join()
            } finally {
                unmockkStatic(Trace::class)
                Dispatchers.resetMain()
            }
        }

    @Test
    fun testCompiledPlayerScreenAndPlaybackControlsBytecodeScopeIsolation() {
        val playbackControlsClass = "com.shangjin.frameecho.app.ui.player.components.PlaybackControlsKt"
        val playbackControlsMain = javapClasses(listOf(playbackControlsClass))

        val mainControlsMethod =
            extractMethodSection(
                playbackControlsMain,
                "public static final void PlaybackControls(",
            )
        assertFalse(
            "PlaybackControls root body must not invoke currentPositionMs Function0 during composition",
            mainControlsMethod.contains("Function0.invoke"),
        )
        assertFalse(
            "PlaybackControls root body must not read LongState.getLongValue during composition",
            mainControlsMethod.contains("LongState.getLongValue") || mainControlsMethod.contains("getLongValue"),
        )
        assertFalse(
            "PlaybackControls root body must not read FloatState.getFloatValue during composition",
            mainControlsMethod.contains("FloatState.getFloatValue") || mainControlsMethod.contains("getFloatValue"),
        )

        val fineScrubIndicatorMethod =
            extractMethodSection(
                playbackControlsMain,
                "private static final void FineScrubIndicator(",
            )
        assertFalse(
            "FineScrubIndicator container must not invoke Function0 during composition",
            fineScrubIndicatorMethod.contains("Function0.invoke"),
        )
        assertFalse(
            "FineScrubIndicator container must not read LongState.getLongValue",
            fineScrubIndicatorMethod.contains("LongState.getLongValue") || fineScrubIndicatorMethod.contains("getLongValue"),
        )
        assertFalse(
            "FineScrubIndicator container must not read FloatState.getFloatValue",
            fineScrubIndicatorMethod.contains("FloatState.getFloatValue") || fineScrubIndicatorMethod.contains("getFloatValue"),
        )

        val sliderLeafMethod =
            extractMethodSection(
                playbackControlsMain,
                "private static final void PlaybackSeekSlider(",
            )
        assertTrue(
            "PlaybackSeekSlider leaf must invoke calculateSliderDisplayFraction",
            sliderLeafMethod.contains("calculateSliderDisplayFraction"),
        )

        val displayFractionMethod =
            extractMethodSection(
                playbackControlsMain,
                "public static final float calculateSliderDisplayFraction(",
            )
        assertTrue(
            "calculateSliderDisplayFraction must read LongState.getLongValue in fine-scrub branch",
            displayFractionMethod.contains("LongState.getLongValue"),
        )
        assertTrue(
            "calculateSliderDisplayFraction must read FloatState.getFloatValue in coarse-scrub branch",
            displayFractionMethod.contains("FloatState.getFloatValue"),
        )

        val scrubIndicatorLeafMethod =
            extractMethodSection(
                playbackControlsMain,
                "private static final void ScrubIndicatorPositionText(",
            )
        assertTrue(
            "ScrubIndicatorPositionText leaf must read shared formattedPreviewPosition State",
            scrubIndicatorLeafMethod.contains("State.getValue"),
        )
        assertTrue(
            "ScrubIndicatorPositionText leaf must read LongState.getLongValue in fine-scrub branch",
            scrubIndicatorLeafMethod.contains("LongState.getLongValue"),
        )
        assertTrue(
            "ScrubIndicatorPositionText leaf must hold fallback currentPositionMs Function0.invoke",
            scrubIndicatorLeafMethod.contains("Function0.invoke"),
        )
        assertFalse(
            "ScrubIndicatorPositionText must reuse formattedPreviewPosition rather than calling formatDurationWithMillis",
            scrubIndicatorLeafMethod.contains("formatDurationWithMillis"),
        )

        val currentTimeLeafMethod =
            extractMethodSection(
                playbackControlsMain,
                "private static final void CurrentPositionText(",
            )
        assertTrue(
            "CurrentPositionText leaf must invoke currentPositionMs Function0",
            currentTimeLeafMethod.contains("Function0.invoke"),
        )
        assertTrue(
            "CurrentPositionText leaf must read shared formattedPreviewPosition State during scrubbing",
            currentTimeLeafMethod.contains("State.getValue"),
        )
        assertFalse(
            "CurrentPositionText must reuse formattedPreviewPosition rather than calling formatDurationWithMillis",
            currentTimeLeafMethod.contains("formatDurationWithMillis"),
        )

        // Audit every inner composable class of PlaybackControlsKt (outer Surface content,
        // FineScrubIndicator AnimatedVisibility & Surface content, and all 5 control buttons):
        // NONE may invoke Function0.invoke or read LongState.getLongValue / FloatState.getFloatValue.
        val innerControlsClasses = listInnerClassNames(playbackControlsClass)
        assertTrue("Expected inner classes for PlaybackControlsKt", innerControlsClasses.isNotEmpty())
        val innerControlsDisassemblies = splitByClass(javapClasses(innerControlsClasses))
        var verifiedOuterSurfaceScope = false
        for ((classHeader, disassembly) in innerControlsDisassemblies) {
            for (line in disassembly.lines()) {
                if (line.contains("invoke(") &&
                    line.contains("androidx.compose.runtime.Composer")
                ) {
                    val section = extractMethodSection(disassembly, line.trim())
                    if (section.contains("PlaybackSeekSlider") && section.contains("FineScrubIndicator")) {
                        verifiedOuterSurfaceScope = true
                    }
                    assertFalse(
                        "$classHeader composable scope must not invoke Function0",
                        section.contains("Function0.invoke"),
                    )
                    assertFalse(
                        "$classHeader composable scope must not read LongState.getLongValue",
                        section.contains("LongState.getLongValue") || section.contains("getLongValue"),
                    )
                    assertFalse(
                        "$classHeader composable scope must not read FloatState.getFloatValue",
                        section.contains("FloatState.getFloatValue") || section.contains("getFloatValue"),
                    )
                }
            }
        }
        assertTrue("Expected to locate and verify PlaybackControls outer Surface composable closure", verifiedOuterSurfaceScope)

        val playerScreenClass = "com.shangjin.frameecho.app.ui.player.PlayerScreenKt"
        val playerScreenMain = javapClasses(listOf(playerScreenClass))
        val screenMethod =
            extractMethodSection(
                playerScreenMain,
                "public static final void PlayerScreen(",
            )
        val screenMethodLines = screenMethod.lines()
        val getPosIdx =
            screenMethodLines.indexOfFirst {
                it.contains("PlayerViewModel.getPlaybackPositionMs")
            }
        assertTrue(
            "PlayerScreen must access playbackPositionMs StateFlow",
            getPosIdx >= 0,
        )
        val collectWindow = screenMethodLines.drop(getPosIdx).take(12).joinToString("\n")
        assertTrue(
            "PlayerScreen must collect playbackPositionMs via collectAsStateWithLifecycle",
            collectWindow.contains("FlowExtKt.collectAsStateWithLifecycle"),
        )
        assertFalse(
            "PlayerScreen root must not unbox playbackPositionState.value via Long.longValue",
            screenMethod.contains("Long.longValue"),
        )
        assertFalse(
            "PlayerScreen root must not read PlayerSeekCoordinator.showBufferingIndicator directly",
            screenMethod.contains("getShowBufferingIndicator"),
        )
        assertFalse(
            "PlayerScreen root must not construct ExoPlayer.Builder during empty-state composition",
            screenMethod.contains("ExoPlayer\$Builder"),
        )
        assertFalse(
            "PlayerScreen root must not construct DefaultRenderersFactory during empty-state composition",
            screenMethod.contains("DefaultRenderersFactory"),
        )
        assertFalse(
            "PlayerScreen root must not construct DefaultMediaSourceFactory during empty-state composition",
            screenMethod.contains("DefaultMediaSourceFactory"),
        )
        assertFalse(
            "PlayerScreen root must not construct PlayerSeekCoordinator during empty-state composition",
            screenMethod.contains("PlayerSeekCoordinator"),
        )

        val activeSessionMethod =
            extractMethodSection(
                playerScreenMain,
                "private static final void ActiveVideoSessionContent(",
            )
        assertTrue(
            "ActiveVideoSessionContent must construct ExoPlayer via ExoPlayer.Builder",
            activeSessionMethod.contains("ExoPlayer\$Builder"),
        )
        assertTrue(
            "ActiveVideoSessionContent must configure DefaultRenderersFactory",
            activeSessionMethod.contains("DefaultRenderersFactory"),
        )
        assertTrue(
            "ActiveVideoSessionContent must configure DefaultMediaSourceFactory",
            activeSessionMethod.contains("DefaultMediaSourceFactory"),
        )
        assertTrue(
            "ActiveVideoSessionContent must construct PlayerSeekCoordinator",
            activeSessionMethod.contains("PlayerSeekCoordinator.\"<init>\""),
        )
        assertTrue(
            "ActiveVideoSessionContent must register DisposableEffect for player cleanup",
            activeSessionMethod.contains("EffectsKt.DisposableEffect"),
        )
        assertFalse(
            "ActiveVideoSessionContent root must not unbox playbackPositionState.value via Long.longValue",
            activeSessionMethod.contains("Long.longValue"),
        )
        assertFalse(
            "ActiveVideoSessionContent root must not read PlayerSeekCoordinator.showBufferingIndicator directly",
            activeSessionMethod.contains("getShowBufferingIndicator"),
        )

        // Audit every inner composable scope in PlayerScreenKt (TopBar, BottomBar, Scaffold Column,
        // ThumbnailTimeline outer Surface, etc.): none may unbox playbackPositionState.value directly
        // or read showBufferingIndicator inside a composable scope. Also verify that PlayerScreen's
        // own inner scopes do not eagerly instantiate ExoPlayer/PlayerSeekCoordinator, that
        // ActiveVideoSessionContent is invoked exclusively inside an `ifnull`-guarded
        // `uiState.videoUri != null` branch (preventing unconditional fallback-URI mounting), and
        // that ActiveVideoSessionContent's DisposableEffect releases ExoPlayer on dispose.
        assertFalse(
            "PlayerScreen root must not invoke ActiveVideoSessionContent directly",
            screenMethod.contains("ActiveVideoSessionContent"),
        )
        val innerScreenClasses = listInnerClassNames(playerScreenClass)
        assertTrue("Expected inner classes for PlayerScreenKt", innerScreenClasses.isNotEmpty())
        val innerScreenDisassemblies = splitByClass(javapClasses(innerScreenClasses))
        var verifiedExoPlayerReleaseInDispose = false
        var activeSessionMountCallSites = 0
        var verifiedGuardedActiveSessionMount = false
        val bytecodeOffsetRegex = Regex("""^\s*(\d+):\s*(.+)$""")
        val ifNullTargetRegex = Regex("""^ifnull\s+(\d+)\b""")
        for ((classHeader, disassembly) in innerScreenDisassemblies) {
            if (classHeader.contains("PlayerScreenKt\$PlayerScreen\$")) {
                assertFalse(
                    "$classHeader must not eagerly instantiate ExoPlayer.Builder",
                    disassembly.contains("ExoPlayer\$Builder"),
                )
                assertFalse(
                    "$classHeader must not eagerly instantiate DefaultRenderersFactory",
                    disassembly.contains("DefaultRenderersFactory"),
                )
                assertFalse(
                    "$classHeader must not eagerly instantiate DefaultMediaSourceFactory",
                    disassembly.contains("DefaultMediaSourceFactory"),
                )
                assertFalse(
                    "$classHeader must not eagerly instantiate PlayerSeekCoordinator",
                    disassembly.contains("PlayerSeekCoordinator.\"<init>\""),
                )
            }
            if (classHeader.contains("PlayerScreenKt\$ActiveVideoSessionContent\$") &&
                disassembly.contains("ExoPlayer.release")
            ) {
                verifiedExoPlayerReleaseInDispose = true
            }
            for (line in disassembly.lines()) {
                if (line.contains("invoke(") && line.contains("androidx.compose.runtime.Composer")) {
                    val section = extractMethodSection(disassembly, line.trim())
                    assertFalse(
                        "$classHeader composable scope must not read playbackPositionState.value directly",
                        section.contains("Long.longValue"),
                    )
                    assertFalse(
                        "$classHeader composable scope must not read showBufferingIndicator directly",
                        section.contains("getShowBufferingIndicator"),
                    )
                    if (classHeader.contains("PlayerScreenKt\$PlayerScreen\$") &&
                        section.contains("ActiveVideoSessionContent")
                    ) {
                        val instructions =
                            section.lines().mapNotNull { sectionLine ->
                                val match = bytecodeOffsetRegex.matchEntire(sectionLine) ?: return@mapNotNull null
                                match.groupValues[1].toInt() to match.groupValues[2].trim()
                            }
                        val mountIndices =
                            instructions.indices.filter { idx ->
                                instructions[idx].second.contains("ActiveVideoSessionContent")
                            }
                        activeSessionMountCallSites += mountIndices.size
                        for (mountIdx in mountIndices) {
                            val mountOffset = instructions[mountIdx].first
                            val getVideoUriIdx =
                                (mountIdx - 1 downTo 0).firstOrNull { idx ->
                                    instructions[idx].second.contains("PlayerUiState.getVideoUri:()Landroid/net/Uri;")
                                }
                            assertTrue(
                                "$classHeader must read PlayerUiState.getVideoUri() before mounting ActiveVideoSessionContent",
                                getVideoUriIdx != null,
                            )
                            val guardIdx =
                                ((getVideoUriIdx!! + 1) until mountIdx).firstOrNull { idx ->
                                    ifNullTargetRegex.containsMatchIn(instructions[idx].second)
                                }
                            assertTrue(
                                "$classHeader must guard ActiveVideoSessionContent with an `ifnull` check on uiState.videoUri",
                                guardIdx != null,
                            )
                            val betweenGetAndGuard =
                                ((getVideoUriIdx + 1) until guardIdx!!).map { idx ->
                                    instructions[idx].second
                                }
                            assertTrue(
                                "$classHeader must test uiState.videoUri directly without substituting a fallback Uri before `ifnull` (found: $betweenGetAndGuard)",
                                betweenGetAndGuard.all { op ->
                                    op.startsWith("astore") || op.startsWith("aload") || op.startsWith("dup")
                                },
                            )
                            val skipTargetOffset =
                                ifNullTargetRegex
                                    .find(instructions[guardIdx].second)!!
                                    .groupValues[1]
                                    .toInt()
                            assertTrue(
                                "$classHeader `ifnull` guard (target=$skipTargetOffset) must jump past ActiveVideoSessionContent (offset=$mountOffset) so empty state never mounts the player",
                                skipTargetOffset > mountOffset,
                            )
                            verifiedGuardedActiveSessionMount = true
                        }
                    }
                }
            }
        }
        assertEquals(
            "Expected exactly one guarded ActiveVideoSessionContent call site inside PlayerScreen",
            1,
            activeSessionMountCallSites,
        )
        assertTrue(
            "Expected ActiveVideoSessionContent mount to be guarded by uiState.videoUri != null",
            verifiedGuardedActiveSessionMount,
        )
        assertTrue(
            "Expected ActiveVideoSessionContent DisposableEffect inner class to invoke ExoPlayer.release()",
            verifiedExoPlayerReleaseInDispose,
        )

        // Verify ActiveVideoSessionContent's BackHandler stops and clears ExoPlayer before clearVideoUri()
        // so audio cannot continue playing while waiting for recomposition to dispose the child.
        val backHandlerHeader =
            playerScreenMain.lines().firstOrNull { line ->
                line.contains("ActiveVideoSessionContent\$lambda") &&
                    line.contains("PlayerViewModel") &&
                    line.contains("ExoPlayer") &&
                    line.contains("PlayerSeekCoordinator") &&
                    !line.contains("HapticFeedback")
            }
        assertTrue(
            "Expected to locate ActiveVideoSessionContent BackHandler lambda in PlayerScreenKt bytecode",
            backHandlerHeader != null,
        )
        val backHandlerSection = extractMethodSection(playerScreenMain, backHandlerHeader!!.trim())
        val onVideoClearedPos = backHandlerSection.indexOf("PlayerSeekCoordinator.onVideoCleared")
        val stopPos = backHandlerSection.indexOf("ExoPlayer.stop")
        val clearItemsPos = backHandlerSection.indexOf("ExoPlayer.clearMediaItems")
        val clearUriPos = backHandlerSection.indexOf("PlayerViewModel.clearVideoUri")
        assertTrue("BackHandler must call seekCoordinator.onVideoCleared(exoPlayer)", onVideoClearedPos >= 0)
        assertTrue("BackHandler must call exoPlayer.stop()", stopPos >= 0)
        assertTrue("BackHandler must call exoPlayer.clearMediaItems()", clearItemsPos >= 0)
        assertTrue("BackHandler must call viewModel.clearVideoUri()", clearUriPos >= 0)
        assertTrue(
            "BackHandler must stop and clear ExoPlayer before calling viewModel.clearVideoUri()",
            onVideoClearedPos < clearUriPos && stopPos < clearUriPos && clearItemsPos < clearUriPos,
        )

        // Verify VideoSurface delegates showBufferingIndicator reads exclusively to BufferingIndicatorOverlay
        val videoSurfaceClass = "com.shangjin.frameecho.app.ui.player.components.VideoSurfaceKt"
        val videoSurfaceDisassembly = javapClasses(listOf(videoSurfaceClass))
        val videoSurfaceMethod =
            extractMethodSection(
                videoSurfaceDisassembly,
                "public static final void VideoSurface(",
            )
        assertFalse(
            "VideoSurface root body must not invoke showBufferingIndicator or scrubPreview Function0",
            videoSurfaceMethod.contains("Function0.invoke"),
        )
        assertTrue(
            "VideoSurface must delegate buffering UI to BufferingIndicatorOverlay leaf",
            videoSurfaceMethod.contains("BufferingIndicatorOverlay"),
        )
        val bufferingOverlayMethod =
            extractMethodSection(
                videoSurfaceDisassembly,
                "public static final void BufferingIndicatorOverlay-",
            )
        assertTrue(
            "BufferingIndicatorOverlay leaf must evaluate showBufferingIndicator Function0",
            bufferingOverlayMethod.contains("Function0.invoke"),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testRunScrubSeekPipeline_throttlesGopPrewarmWhilePreviewLiveAndRefinesOnSettle() {
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        runTest(dispatcher) {
            val targets = kotlinx.coroutines.flow.MutableSharedFlow<Long>(extraBufferCapacity = 32)
            val coarseSeeks = mutableListOf<Pair<Long, Long>>()
            val exactSeeks = mutableListOf<Pair<Long, Long>>()

            val pipelineJob =
                launch {
                    runScrubSeekPipeline(
                        targetPositions = targets,
                        isFineScrubbing = false,
                        initialAnchorPositionMs = 0L,
                        isScrubPreviewLive = { true },
                        onCoarseSeek = { coarseSeeks.add(testScheduler.currentTime to it) },
                        onExactSeek = { exactSeeks.add(testScheduler.currentTime to it) },
                        elapsedRealtimeMs = { testScheduler.currentTime },
                    )
                }
            testScheduler.runCurrent()

            // Continuous fast drag: 20 pointer updates every 10ms across 0 -> 20_000ms (200ms total)
            for (step in 1..20) {
                targets.emit(step * 1_000L)
                testScheduler.runCurrent()
                if (step < 20) {
                    testScheduler.advanceTimeBy(10L)
                }
            }

            // Instead of 20 main-player seeks, only throttled GOP pre-warms (>= 120ms apart) fired:
            // t=0ms -> 1000ms, t=120ms -> 13000ms
            assertEquals(listOf(0L to 1_000L, 120L to 13_000L), coarseSeeks)
            assertTrue("Exact seek must wait for finger settle", exactSeeks.isEmpty())

            // Finger stops at t=190ms (target = 20_000ms):
            // Only 100ms elapsed since t=120ms (< 120ms interval), so decel prewarm stays throttled
            testScheduler.advanceTimeBy(PREVIEW_GOP_DECEL_PREWARM_DELAY_MS)
            testScheduler.runCurrent()
            assertEquals(listOf(0L to 1_000L, 120L to 13_000L), coarseSeeks)
            assertTrue(exactSeeks.isEmpty())

            // After remaining 60ms (total 90ms settle at t=280ms), exact frame refine fires once
            testScheduler.advanceTimeBy(SETTLE_REFINE_DELAY_MS - PREVIEW_GOP_DECEL_PREWARM_DELAY_MS)
            testScheduler.runCurrent()
            assertEquals(listOf(280L to 20_000L), exactSeeks)

            // Slow continuous drag (every 40ms across > 500ms jumps) also obeys >= 120ms throttle
            // while firing 30ms decel prewarm once >= 120ms has elapsed since previous prewarm (t=120ms)
            targets.emit(21_000L)
            testScheduler.runCurrent()
            assertEquals(3, coarseSeeks.size)
            assertEquals(280L to 21_000L, coarseSeeks.last())

            testScheduler.advanceTimeBy(40L)
            targets.emit(22_000L)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(35L) // t=355ms (75ms since 280ms < 120ms): decel check skipped
            testScheduler.runCurrent()
            assertEquals(3, coarseSeeks.size)

            // Wait until >= 120ms since 280ms (t=400ms), then emit a new jump and pause 30ms -> decel prewarm fires
            testScheduler.advanceTimeBy(45L) // t=400ms
            targets.emit(23_000L)
            testScheduler.runCurrent()
            assertEquals(4, coarseSeeks.size)
            assertEquals(400L to 23_000L, coarseSeeks.last())

            // Emit jump 100ms later (t=500ms); 30ms decel pause lands at t=530ms (>= 120ms since 400ms) -> decel prewarm fires
            testScheduler.advanceTimeBy(100L) // t=500ms
            targets.emit(24_000L)
            testScheduler.runCurrent()
            assertEquals(4, coarseSeeks.size)
            testScheduler.advanceTimeBy(PREVIEW_GOP_DECEL_PREWARM_DELAY_MS) // t=530ms
            testScheduler.runCurrent()
            assertEquals(5, coarseSeeks.size)
            assertEquals(530L to 24_000L, coarseSeeks.last())

            // Intra-GOP micro-adjustment (< 500ms delta while preview is live): zero coarse seeks,
            // refines straight to exact frame after 90ms
            targets.emit(24_300L)
            testScheduler.advanceTimeBy(SETTLE_REFINE_DELAY_MS)
            testScheduler.runCurrent()
            assertEquals("Intra-GOP move must not trigger extra coarse seeks", 5, coarseSeeks.size)
            assertEquals(listOf(280L to 20_000L, 490L to 23_000L, 620L to 24_300L), exactSeeks)

            pipelineJob.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testRunScrubSeekPipeline_withoutPreviewAndInFineScrubMode() {
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        runTest(dispatcher) {
            // 1) Without live preview: responsive 40ms-delta coarse seeks + 90ms exact settle
            val coarseTargets = kotlinx.coroutines.flow.MutableSharedFlow<Long>(extraBufferCapacity = 16)
            val coarseSeeks = mutableListOf<Long>()
            val exactSeeks = mutableListOf<Long>()
            val coarseJob =
                launch {
                    runScrubSeekPipeline(
                        targetPositions = coarseTargets,
                        isFineScrubbing = false,
                        initialAnchorPositionMs = 1_000L,
                        isScrubPreviewLive = { false },
                        onCoarseSeek = { coarseSeeks.add(it) },
                        onExactSeek = { exactSeeks.add(it) },
                        elapsedRealtimeMs = { testScheduler.currentTime },
                    )
                }
            testScheduler.runCurrent()

            coarseTargets.emit(1_020L) // < 40ms from 1_000L -> skipped coarse seek
            testScheduler.runCurrent()
            assertTrue(coarseSeeks.isEmpty())

            coarseTargets.emit(1_100L) // >= 40ms -> immediate coarse seek
            testScheduler.runCurrent()
            assertEquals(listOf(1_100L), coarseSeeks)
            assertTrue(exactSeeks.isEmpty())

            testScheduler.advanceTimeBy(SETTLE_REFINE_DELAY_MS)
            testScheduler.runCurrent()
            assertEquals(listOf(1_100L), exactSeeks)
            coarseJob.cancel()

            // 2) Fine-scrub mode: every frame target issues immediate exact seek with zero delay
            val fineTargets = kotlinx.coroutines.flow.MutableSharedFlow<Long>(extraBufferCapacity = 16)
            val fineCoarseSeeks = mutableListOf<Long>()
            val fineExactSeeks = mutableListOf<Long>()
            val fineJob =
                launch {
                    runScrubSeekPipeline(
                        targetPositions = fineTargets,
                        isFineScrubbing = true,
                        initialAnchorPositionMs = 5_000L,
                        isScrubPreviewLive = { false },
                        onCoarseSeek = { fineCoarseSeeks.add(it) },
                        onExactSeek = { fineExactSeeks.add(it) },
                        elapsedRealtimeMs = { testScheduler.currentTime },
                    )
                }
            testScheduler.runCurrent()

            fineTargets.emit(5_033L)
            fineTargets.emit(5_066L)
            testScheduler.runCurrent()
            assertTrue(fineCoarseSeeks.isEmpty())
            assertEquals(listOf(5_033L, 5_066L), fineExactSeeks)
            fineJob.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testDetectScrubSliderPointerGestures_abortsActiveDragDeterministicallyOnCancellation() =
        runTest {
            val fakeScope = FakePointerInputScope()
            val warmUpFlag = AtomicBoolean(false)
            var isDragging = false
            var isFine = false
            var cancelActiveDragCount = 0

            val gestureJob =
                launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    fakeScope.detectScrubSliderPointerGestures(
                        pressWarmUpNotified = warmUpFlag,
                        fineScrubThresholdPx = 24f,
                        isExporting = { false },
                        isSliderDragging = { isDragging },
                        isFineScrubbing = { isFine },
                        onSliderPressStarted = {},
                        onEnterFineScrub = { isFine = true },
                        onExitFineScrub = { isFine = false },
                        onResetFineScrubOnGestureEnd = { isFine = false },
                        onCancelActiveDrag = {
                            cancelActiveDragCount++
                            isDragging = false
                            isFine = false
                        },
                    )
                }

            // Pointer down + confirmed slider drag, then gesture cancelled mid-drag:
            // awaitEachGesture aborts the active drag, resets gate, and remains ready for the next gesture.
            fakeScope.sendChange(uptimeMillis = 10L, x = 100f, y = 24f, pressed = true, prevPressed = false)
            isDragging = true
            fakeScope.sendChange(uptimeMillis = 20L, x = 160f, y = 24f, pressed = true, prevPressed = true)
            fakeScope.cancelCurrentGesture(CancellationException("System gesture preemption"))

            assertEquals(1, cancelActiveDragCount)
            assertFalse(isDragging)
            assertFalse(warmUpFlag.get())
            assertTrue("awaitEachGesture must stay alive for subsequent gestures", gestureJob.isActive)
            gestureJob.cancel()
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAbortActiveSliderDragCleanup_resumesPlaybackOnGestureCancelOnlyAndNeverOnDispose() =
        runTest {
            val events = mutableListOf<String>()
            val exoPlayer =
                io.mockk.mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true) {
                    io.mockk.every { play() } answers { events.add("play") }
                    io.mockk.every { setSeekParameters(any()) } answers { events.add("setSeekParameters") }
                    io.mockk.every { setScrubbingModeEnabled(any()) } answers {
                        events.add("setScrubbingModeEnabled(${firstArg<Boolean>()})")
                    }
                }

            // 1) System gesture cancellation mid-drag while video was playing before drag -> restores & calls play()
            val fakeScope = FakePointerInputScope()
            val warmUpFlag = AtomicBoolean(false)
            var isDragging = false
            var isFine = false

            val gestureJob =
                launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    fakeScope.detectScrubSliderPointerGestures(
                        pressWarmUpNotified = warmUpFlag,
                        fineScrubThresholdPx = 24f,
                        isExporting = { false },
                        isSliderDragging = { isDragging },
                        isFineScrubbing = { isFine },
                        onSliderPressStarted = {},
                        onEnterFineScrub = { isFine = true },
                        onExitFineScrub = { isFine = false },
                        onResetFineScrubOnGestureEnd = { isFine = false },
                        onCancelActiveDrag = {
                            val wasDragging = isDragging
                            isDragging = false
                            isFine = false
                            abortActiveSliderDragCleanup(
                                exoPlayer = exoPlayer,
                                wasDragging = wasDragging,
                                wasPlayingBeforeSliderDrag = true,
                                resumePlaybackIfWasPlaying = true,
                                isExporting = false,
                                currentPositionProvider = { 6_400L },
                                onScrubStateChanged = { scrubbing, pos, _ ->
                                    events.add("scrubState($scrubbing,$pos)")
                                },
                                onDragEnded = { events.add("dragEnded") },
                                onScrubModeAborted = { events.add("scrubAborted") },
                            )
                        },
                    )
                }

            fakeScope.sendChange(uptimeMillis = 10L, x = 80f, y = 24f, pressed = true, prevPressed = false)
            isDragging = true
            fakeScope.sendChange(uptimeMillis = 20L, x = 150f, y = 24f, pressed = true, prevPressed = true)
            fakeScope.cancelCurrentGesture(CancellationException("System back gesture"))

            assertEquals(
                "Gesture cancellation must restore scrubbing state BEFORE resuming exoPlayer.play()",
                listOf("scrubState(false,6400)", "dragEnded", "scrubAborted", "play"),
                events,
            )
            gestureJob.cancel()

            // 2) Gesture cancellation while an export is running -> must NOT resume playback
            events.clear()
            abortActiveSliderDragCleanup(
                exoPlayer = exoPlayer,
                wasDragging = true,
                wasPlayingBeforeSliderDrag = true,
                resumePlaybackIfWasPlaying = true,
                isExporting = true,
                currentPositionProvider = { 6_400L },
                onScrubStateChanged = { _, _, _ -> },
                onDragEnded = {},
                onScrubModeAborted = { events.add("scrubAborted") },
            )
            assertEquals(listOf("scrubAborted"), events)

            // 3) DisposableEffect.onDispose (component teardown / video session switch) -> NEVER calls play()
            events.clear()
            abortActiveSliderDragCleanup(
                exoPlayer = exoPlayer,
                wasDragging = true,
                wasPlayingBeforeSliderDrag = true,
                resumePlaybackIfWasPlaying = false,
                isExporting = false,
                currentPositionProvider = { 6_400L },
                onScrubStateChanged = { scrubbing, pos, _ ->
                    events.add("scrubState($scrubbing,$pos)")
                },
                onDragEnded = { events.add("dragEnded") },
                onScrubModeAborted = { events.add("scrubAborted") },
            )
            assertEquals(
                "DisposableEffect.onDispose must clean up scrubbing state without calling play()",
                listOf("scrubState(false,6400)", "dragEnded", "scrubAborted"),
                events,
            )

            // 4) Cancelling outer pointerInput scope (modifier/session teardown) must NOT invoke onCancelActiveDrag
            val teardownScope = FakePointerInputScope()
            var teardownCancelDragCount = 0
            var teardownDragging = false
            val teardownJob =
                launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    teardownScope.detectScrubSliderPointerGestures(
                        pressWarmUpNotified = AtomicBoolean(false),
                        fineScrubThresholdPx = 24f,
                        isExporting = { false },
                        isSliderDragging = { teardownDragging },
                        isFineScrubbing = { false },
                        onSliderPressStarted = {},
                        onEnterFineScrub = {},
                        onExitFineScrub = {},
                        onResetFineScrubOnGestureEnd = {},
                        onCancelActiveDrag = { teardownCancelDragCount++ },
                    )
                }
            teardownScope.sendChange(uptimeMillis = 10L, x = 80f, y = 24f, pressed = true, prevPressed = false)
            teardownDragging = true
            teardownJob.cancel()
            teardownJob.join()
            assertEquals(0, teardownCancelDragCount)
        }

    private fun uiStateThumbnailCount(durationMs: Long): Int = PlayerViewModel.thumbnailCountForDuration(durationMs)

    private fun listInnerClassNames(outerClassName: String): List<String> {
        val outerResourcePath = outerClassName.replace('.', '/') + ".class"
        val classUrl = PlaybackControlsTest::class.java.classLoader!!.getResource(outerResourcePath)
        assertNotNull("Compiled class not found: $outerResourcePath", classUrl)
        val prefix = outerClassName.replace('.', '/') + "$"
        return if (classUrl!!.protocol == "jar") {
            val jarConn = classUrl.openConnection() as java.net.JarURLConnection
            jarConn.jarFile
                .entries()
                .asSequence()
                .map { it.name }
                .filter { it.startsWith(prefix) && it.endsWith(".class") }
                .map { it.removeSuffix(".class").replace('/', '.') }
                .toList()
        } else {
            val outerFile = File(classUrl.toURI())
            val simplePrefix = outerFile.name.removeSuffix(".class") + "$"
            val pkg = outerClassName.substringBeforeLast('.')
            outerFile.parentFile
                ?.listFiles { file -> file.name.startsWith(simplePrefix) && file.name.endsWith(".class") }
                .orEmpty()
                .map { "$pkg.${it.name.removeSuffix(".class")}" }
        }
    }

    private fun javapClasses(classNames: List<String>): String {
        val firstResource = classNames.first().replace('.', '/') + ".class"
        val classUrl = PlaybackControlsTest::class.java.classLoader!!.getResource(firstResource)
        assertNotNull("Compiled class not found: $firstResource", classUrl)
        val javapBin =
            File(System.getProperty("java.home"), "bin/javap").let {
                if (it.exists()) it.absolutePath else "javap"
            }
        val command =
            if (classUrl!!.protocol == "jar") {
                val jarConn = classUrl.openConnection() as java.net.JarURLConnection
                val jarFile = File(jarConn.jarFileURL.toURI())
                listOf(javapBin, "-cp", jarFile.absolutePath, "-c", "-p") + classNames
            } else {
                val files =
                    classNames.map { name ->
                        val url =
                            PlaybackControlsTest::class.java.classLoader!!.getResource(
                                name.replace('.', '/') + ".class",
                            )!!
                        File(url.toURI()).absolutePath
                    }
                listOf(javapBin, "-c", "-p") + files
            }
        val process =
            ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals("javap failed: $output", 0, process.waitFor())
        return output
    }

    private fun splitByClass(batchDisassembly: String): List<Pair<String, String>> {
        val chunks = batchDisassembly.split("Compiled from ").drop(1)
        return chunks.map { chunk ->
            val lines = chunk.lines()
            val header = lines.getOrNull(1)?.trim() ?: lines.first()
            header to chunk
        }
    }

    private fun extractMethodSection(
        disassembly: String,
        signaturePrefix: String,
    ): String {
        val lines = disassembly.lines()
        val startIdx = lines.indexOfFirst { it.contains(signaturePrefix) }
        assertTrue("Method '$signaturePrefix' not found", startIdx >= 0)
        val endIdx =
            (startIdx + 1 until lines.size).firstOrNull { idx ->
                val line = lines[idx]
                line == "}" || (line.startsWith("  ") && !line.startsWith("    ") && line.endsWith(";"))
            } ?: lines.size
        return lines.subList(startIdx, endIdx).joinToString("\n")
    }
}

private class UnitApplier : AbstractApplier<Unit>(Unit) {
    override fun insertTopDown(
        index: Int,
        instance: Unit,
    ) = Unit

    override fun insertBottomUp(
        index: Int,
        instance: Unit,
    ) = Unit

    override fun remove(
        index: Int,
        count: Int,
    ) = Unit

    override fun move(
        from: Int,
        to: Int,
        count: Int,
    ) = Unit

    override fun onClear() = Unit
}

private class FakePointerInputScope : PointerInputScope {
    override val density: Float = 1f
    override val fontScale: Float = 1f
    override val size: IntSize = IntSize(400, 48)
    override val viewConfiguration: ViewConfiguration = mockk(relaxed = true)

    private var currentPointerEvent = PointerEvent(emptyList())
    private var pendingContinuation: Continuation<PointerEvent>? = null
    private var lastUptimeMillis: Long = 0L
    private var lastOffset: Offset = Offset.Zero

    fun sendChange(
        uptimeMillis: Long,
        x: Float,
        y: Float,
        pressed: Boolean,
        prevPressed: Boolean,
    ) {
        val position = Offset(x, y)
        val change =
            PointerInputChange(
                id = PointerId(1L),
                uptimeMillis = uptimeMillis,
                position = position,
                pressed = pressed,
                pressure = if (pressed) 1f else 0f,
                previousUptimeMillis = lastUptimeMillis,
                previousPosition = if (prevPressed) lastOffset else position,
                previousPressed = prevPressed,
                isInitiallyConsumed = false,
                type = PointerType.Touch,
            )
        lastUptimeMillis = uptimeMillis
        lastOffset = position
        val event = PointerEvent(listOf(change))
        currentPointerEvent = event
        val continuation = pendingContinuation ?: error("No active awaitPointerEvent continuation")
        pendingContinuation = null
        continuation.resume(event)
    }

    fun cancelCurrentGesture(
        cause: CancellationException = CancellationException("Pointer gesture cancelled"),
    ) {
        currentPointerEvent = PointerEvent(emptyList())
        val continuation = pendingContinuation ?: error("No active awaitPointerEvent continuation")
        pendingContinuation = null
        continuation.resumeWithException(cause)
    }

    override suspend fun <R> awaitPointerEventScope(
        block: suspend AwaitPointerEventScope.() -> R,
    ): R =
        suspendCancellableCoroutine { outerContinuation ->
            val scope =
                object : AwaitPointerEventScope, Density by this@FakePointerInputScope {
                    override val size: IntSize
                        get() = this@FakePointerInputScope.size
                    override val currentEvent: PointerEvent
                        get() = currentPointerEvent
                    override val viewConfiguration: ViewConfiguration
                        get() = this@FakePointerInputScope.viewConfiguration

                    override suspend fun awaitPointerEvent(pass: PointerEventPass): PointerEvent =
                        suspendCoroutineUninterceptedOrReturn { cont ->
                            pendingContinuation = cont
                            COROUTINE_SUSPENDED
                        }
                }
            block.startCoroutine(
                scope,
                object : Continuation<R> {
                    override val context = EmptyCoroutineContext

                    override fun resumeWith(result: Result<R>) {
                        if (outerContinuation.isActive) {
                            outerContinuation.resumeWith(result)
                        }
                    }
                },
            )
            outerContinuation.invokeOnCancellation {
                pendingContinuation = null
            }
        }
}

@Composable
private fun IsolatedTopBarScope(
    hasVideo: Boolean,
    onComposed: () -> Unit,
) {
    onComposed()
    if (hasVideo) {
        // no-op
    }
}

@Composable
private fun IsolatedBottomBarScope(
    isMuted: Boolean,
    isExporting: Boolean,
    onComposed: () -> Unit,
) {
    onComposed()
    if (isMuted || isExporting) {
        // no-op
    }
}

@Composable
private fun IsolatedVideoSurfaceScope(
    isExporting: Boolean,
    onComposed: () -> Unit,
) {
    onComposed()
    if (isExporting) {
        // no-op
    }
}

@Composable
private fun IsolatedFrameInfoScope(
    hasCapturedFrame: Boolean,
    onComposed: () -> Unit,
) {
    onComposed()
    if (hasCapturedFrame) {
        // no-op
    }
}

@Composable
private fun IsolatedPlaybackControlsScope(
    currentPositionMs: () -> Long,
    durationMs: Long,
    isPlaying: Boolean,
    seekIntervalMs: Long,
    onRootComposed: () -> Unit,
    onDurationFormatted: () -> Unit,
    onButtonComposed: (Int) -> Unit,
    onSliderComposed: (Float) -> Unit,
    onCurrentTimeComposed: (String) -> Unit,
) {
    onRootComposed()
    val formattedDuration =
        remember(durationMs) {
            onDurationFormatted()
            FileUtils.formatDuration(durationMs)
        }
    if (formattedDuration.isEmpty()) return

    IsolatedSliderLeaf(
        currentPositionMs = currentPositionMs,
        durationMs = durationMs,
        onComposed = onSliderComposed,
    )
    IsolatedCurrentTimeLeaf(
        currentPositionMs = currentPositionMs,
        onComposed = onCurrentTimeComposed,
    )
    for (buttonIndex in 0 until 5) {
        IsolatedControlButtonLeaf(
            buttonIndex = buttonIndex,
            isPlaying = isPlaying,
            seekIntervalMs = seekIntervalMs,
            onComposed = onButtonComposed,
        )
    }
}

@Composable
private fun IsolatedSliderLeaf(
    currentPositionMs: () -> Long,
    durationMs: Long,
    onComposed: (Float) -> Unit,
) {
    val sliderTargetPositionMs = remember { mutableLongStateOf(NO_SCRUB_TARGET_MS) }
    val localSliderFraction = remember { mutableFloatStateOf(0f) }
    val fraction =
        calculateSliderDisplayFraction(
            currentPositionMs = currentPositionMs,
            durationMs = durationMs,
            isSliderDragging = false,
            isFineScrubbing = false,
            sliderTargetPositionMs = sliderTargetPositionMs,
            localSliderFraction = localSliderFraction,
        )
    onComposed(fraction)
}

@Composable
private fun IsolatedScrubControlsSurfaceScope(
    currentPositionMs: () -> Long,
    durationMs: Long,
    frameDurationMs: Long,
    isPlaying: Boolean,
    seekIntervalMs: Long,
    isSliderDragging: Boolean,
    isFineScrubbing: Boolean,
    sliderTargetPositionMs: LongState,
    localSliderFraction: FloatState,
    fineScrubOffsetMs: LongState,
    formattedPreviewPosition: State<String>,
    onSurfaceComposed: () -> Unit,
    onButtonComposed: (Int) -> Unit,
    onSliderComposed: (Float) -> Unit,
    onIndicatorContainerComposed: () -> Unit,
    onIndicatorStaticHintComposed: () -> Unit,
    onIndicatorPositionTextComposed: (String) -> Unit,
    onCurrentTimeComposed: (String) -> Unit,
) {
    onSurfaceComposed()
    IsolatedScrubSliderLeaf(
        currentPositionMs = currentPositionMs,
        durationMs = durationMs,
        isSliderDragging = isSliderDragging,
        isFineScrubbing = isFineScrubbing,
        sliderTargetPositionMs = sliderTargetPositionMs,
        localSliderFraction = localSliderFraction,
        onComposed = onSliderComposed,
    )
    IsolatedFineScrubIndicator(
        visible = isSliderDragging,
        isFineScrubbing = isFineScrubbing,
        frameDurationMs = frameDurationMs,
        currentPositionMs = currentPositionMs,
        sliderTargetPositionMs = sliderTargetPositionMs,
        fineScrubOffsetMs = fineScrubOffsetMs,
        formattedPreviewPosition = formattedPreviewPosition,
        onContainerComposed = onIndicatorContainerComposed,
        onStaticHintComposed = onIndicatorStaticHintComposed,
        onPositionTextComposed = onIndicatorPositionTextComposed,
    )
    IsolatedScrubCurrentTimeLeaf(
        currentPositionMs = currentPositionMs,
        isSliderDragging = isSliderDragging,
        isFineScrubbing = isFineScrubbing,
        formattedPreviewPosition = formattedPreviewPosition,
        onComposed = onCurrentTimeComposed,
    )
    for (buttonIndex in 0 until 5) {
        IsolatedControlButtonLeaf(
            buttonIndex = buttonIndex,
            isPlaying = isPlaying,
            seekIntervalMs = seekIntervalMs,
            onComposed = onButtonComposed,
        )
    }
}

@Composable
private fun IsolatedScrubSliderLeaf(
    currentPositionMs: () -> Long,
    durationMs: Long,
    isSliderDragging: Boolean,
    isFineScrubbing: Boolean,
    sliderTargetPositionMs: LongState,
    localSliderFraction: FloatState,
    onComposed: (Float) -> Unit,
) {
    val fraction =
        calculateSliderDisplayFraction(
            currentPositionMs = currentPositionMs,
            durationMs = durationMs,
            isSliderDragging = isSliderDragging,
            isFineScrubbing = isFineScrubbing,
            sliderTargetPositionMs = sliderTargetPositionMs,
            localSliderFraction = localSliderFraction,
        )
    onComposed(fraction)
}

@Composable
private fun IsolatedFineScrubIndicator(
    visible: Boolean,
    isFineScrubbing: Boolean,
    frameDurationMs: Long,
    currentPositionMs: () -> Long,
    sliderTargetPositionMs: LongState,
    fineScrubOffsetMs: LongState,
    formattedPreviewPosition: State<String>,
    onContainerComposed: () -> Unit,
    onStaticHintComposed: () -> Unit,
    onPositionTextComposed: (String) -> Unit,
) {
    if (!visible) return
    onContainerComposed()
    IsolatedScrubIndicatorPositionTextLeaf(
        isFineScrubbing = isFineScrubbing,
        frameDurationMs = frameDurationMs,
        currentPositionMs = currentPositionMs,
        sliderTargetPositionMs = sliderTargetPositionMs,
        fineScrubOffsetMs = fineScrubOffsetMs,
        formattedPreviewPosition = formattedPreviewPosition,
        onComposed = onPositionTextComposed,
    )
    IsolatedScrubIndicatorStaticHintLeaf(
        isFineScrubbing = isFineScrubbing,
        onComposed = onStaticHintComposed,
    )
}

@Composable
private fun IsolatedScrubIndicatorPositionTextLeaf(
    isFineScrubbing: Boolean,
    frameDurationMs: Long,
    currentPositionMs: () -> Long,
    sliderTargetPositionMs: LongState,
    fineScrubOffsetMs: LongState,
    formattedPreviewPosition: State<String>,
    onComposed: (String) -> Unit,
) {
    val previewTimeText = formattedPreviewPosition.value
    val text =
        if (isFineScrubbing) {
            val offsetText = "%+d".format(fineScrubOffsetMs.longValue)
            if (frameDurationMs > 0L) {
                val targetMs = sliderTargetPositionMs.longValue
                val previewMs = if (targetMs != NO_SCRUB_TARGET_MS) targetMs else currentPositionMs()
                val frameNumber = previewMs / frameDurationMs
                "Fine Scrubbing: $previewTimeText  F#$frameNumber ($offsetText ms)"
            } else {
                "Fine Scrubbing: $previewTimeText ($offsetText ms)"
            }
        } else {
            "Scrubbing: $previewTimeText"
        }
    onComposed(text)
}

@Composable
private fun IsolatedScrubIndicatorStaticHintLeaf(
    isFineScrubbing: Boolean,
    onComposed: () -> Unit,
) {
    onComposed()
    if (isFineScrubbing) {
        // Swipe down hint
    }
}

@Composable
private fun IsolatedScrubCurrentTimeLeaf(
    currentPositionMs: () -> Long,
    isSliderDragging: Boolean,
    isFineScrubbing: Boolean,
    formattedPreviewPosition: State<String>,
    onComposed: (String) -> Unit,
) {
    val text =
        if (isSliderDragging || isFineScrubbing) {
            formattedPreviewPosition.value
        } else {
            FileUtils.formatDuration(currentPositionMs())
        }
    onComposed(text)
}

@Composable
private fun IsolatedCurrentTimeLeaf(
    currentPositionMs: () -> Long,
    onComposed: (String) -> Unit,
) {
    val formatted = FileUtils.formatDuration(currentPositionMs())
    onComposed(formatted)
}

@Composable
private fun IsolatedControlButtonLeaf(
    buttonIndex: Int,
    isPlaying: Boolean,
    seekIntervalMs: Long,
    onComposed: (Int) -> Unit,
) {
    onComposed(buttonIndex)
    if (isPlaying && seekIntervalMs < 0L) return
}

@Composable
private fun IsolatedTimelineWrapperScope(
    thumbnailCount: Int,
    currentPositionFraction: () -> Float,
    onWrapperComposed: () -> Unit,
    onSelectedThumbnailComposed: (Int) -> Unit,
) {
    onWrapperComposed()
    IsolatedTimelineStripScope(
        thumbnailCount = thumbnailCount,
        currentPositionFraction = currentPositionFraction,
        onSelectedThumbnailComposed = onSelectedThumbnailComposed,
    )
}

@Composable
private fun IsolatedTimelineStripScope(
    thumbnailCount: Int,
    currentPositionFraction: () -> Float,
    onSelectedThumbnailComposed: (Int) -> Unit,
) {
    val fractionProvider by rememberUpdatedState(currentPositionFraction)
    val selectedIndex by remember(thumbnailCount) {
        derivedStateOf {
            if (thumbnailCount > 0) {
                ((thumbnailCount - 1) * fractionProvider())
                    .roundToInt()
                    .coerceIn(0, thumbnailCount - 1)
            } else {
                0
            }
        }
    }
    onSelectedThumbnailComposed(selectedIndex)
}
