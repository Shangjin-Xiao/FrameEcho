@file:androidx.annotation.OptIn(UnstableApi::class)

package com.shangjin.frameecho.app.ui.player.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.media3.common.util.UnstableApi
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ScrubbingModeParameters
import androidx.media3.exoplayer.SeekParameters
import com.shangjin.frameecho.R
import com.shangjin.frameecho.app.ui.components.TooltipWrapper
import com.shangjin.frameecho.core.common.FileUtils
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlin.math.abs

/** Sentinel value indicating no active scrub target position has been recorded yet. */
internal const val NO_SCRUB_TARGET_MS = -1L

/** A full-width drag in fine-scrub mode covers this many video frames. */
private const val FINE_SCRUB_FRAMES_PER_DRAG = 20

/** Fine-scrub span used when the frame rate is unknown and frames can't be counted. */
private const val FINE_SCRUB_FALLBACK_SPAN_MS = 500L

/** Coarse seeks closer together than this are skipped — they land on the same keyframe anyway. */
private const val COARSE_SEEK_MIN_DELTA_MS = 40L

/** How long the finger has to hold still before the preview is refined to the exact frame. */
private const val SETTLE_REFINE_DELAY_MS = 90L

/**
 * Playback controls: seek slider with fine scrubbing, play/pause, skip forward/back,
 * and frame-step buttons.
 *
 * Seeking is a two-tier pipeline (see the seek LaunchedEffect below): a moving finger
 * only triggers cheap keyframe seeks, and the exact frame is decoded once the drag
 * settles. Fine-scrub mode seeks exactly right away — its deltas are frame-sized, so
 * the decoder is already next to the target.
 *
 * Fine scrubbing details:
 * - Frame duration comes from the video frame rate, so deltas snap to real frames
 * - Sensitivity is counted in frames, so one frame costs the same finger travel on a
 *   5-second clip and on an hour-long one
 * - Shows frame number alongside time position in the scrubbing indicator
 * - Provides haptic feedback on frame boundary crossings
 * - Slider thumb stays in sync during fine-scrub mode
 */
@Composable
fun PlaybackControls(
    exoPlayer: ExoPlayer,
    currentPositionMs: () -> Long,
    durationMs: Long,
    isPlaying: Boolean,
    videoFrameRate: Float,
    isExporting: Boolean,
    seekIntervalMs: Long,
    onUpdatePosition: (Long) -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Long) -> Unit,
    /** Called when slider drag starts */
    onDragStarted: () -> Unit,
    /** Called when slider drag ends */
    onDragEnded: () -> Unit,
    /** Provides the current scrub state to the parent (thumbnail timeline sync, preview) */
    onScrubStateChanged: (isScrubbing: Boolean, previewPositionMs: Long, isFine: Boolean) -> Unit,
    /**
     * Whether a preview frame is currently covering the video surface. While it is, coarse
     * drag movements don't seek the player at all — the preview is what the user sees, and
     * seeking underneath it would just make the decoder fight the extractor for no gain.
     */
    isScrubPreviewLive: () -> Boolean = { false },
    /** Called when a frame-exact seek is issued, so the caller can retire the preview. */
    onExactSeekIssued: () -> Unit = {},
    /** Called on initial slider pointer-down before touch-slop confirmation to warm up preview decoding. */
    onSliderPressStarted: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val hapticFeedback = LocalHapticFeedback.current
    val fineScrubThresholdPx = with(LocalDensity.current) { 24.dp.toPx() }

    // Slider user-dragging state
    var isSliderDragging by remember { mutableStateOf(false) }
    var isFineScrubbing by remember { mutableStateOf(false) }
    var sliderDragStartFraction by remember { mutableFloatStateOf(0f) }
    var sliderDragStartPositionMs by remember { mutableLongStateOf(0L) }
    var wasPlayingBeforeSliderDrag by remember { mutableStateOf(false) }
    // Per-gesture gate so initial pointer-down warm-up fires at most once per touch gesture.
    val pressWarmUpNotified = remember { AtomicBoolean(false) }
    val fineScrubOffsetMs = remember { mutableLongStateOf(0L) }
    val sliderTargetPositionMs = remember { mutableLongStateOf(NO_SCRUB_TARGET_MS) }
    // Local slider fraction for instant visual feedback during drag (bypasses StateFlow)
    val localSliderFraction = remember { mutableFloatStateOf(0f) }

    // Frame duration calculation for frame-precise seeking
    val frameDurationMs = remember(videoFrameRate) {
        if (videoFrameRate > 0f) (1000.0 / videoFrameRate).toLong().coerceAtLeast(1L) else 0L
    }

    // Fine-scrub sensitivity: a full-width drag covers FINE_SCRUB_FRAMES_PER_DRAG frames, so
    // one frame always costs the same finger travel whatever the clip length or frame rate.
    // The previous formula (500 / durationMs, floored at 0.02) only got that far on clips
    // under ~25s — the floor meant an hour-long video moved 72s per drag, which is not fine
    // scrubbing at all. 20 frames is ~660ms at 30fps, i.e. the short-clip feel it already had.
    val fineScrubSensitivity = remember(durationMs, frameDurationMs) {
        if (durationMs <= 0) {
            0.10f
        } else {
            val spanMs = if (frameDurationMs > 0L) {
                frameDurationMs * FINE_SCRUB_FRAMES_PER_DRAG
            } else {
                FINE_SCRUB_FALLBACK_SPAN_MS
            }
            // Only the upper bound is clamped. A lower clamp would put the span back
            // under the video's duration for very long clips — exactly the drift this
            // is meant to remove — and the ratio can't underflow to zero for any
            // duration a video file can actually have.
            (spanMs.toFloat() / durationMs).coerceAtMost(1f)
        }
    }

    val currentLocales = LocalConfiguration.current.locales
    val formattedDuration = remember(durationMs, currentLocales) {
        FileUtils.formatDuration(durationMs)
    }

    // Track last frame boundary for haptic feedback on frame crossings
    var lastFrameBoundaryMs by remember { mutableLongStateOf(0L) }

    // Keep latest references for gesture/slider callbacks so position ticks never recreate closures
    val currentPositionProvider by rememberUpdatedState(currentPositionMs)
    val currentDurationMs by rememberUpdatedState(durationMs)
    val currentFrameDurationMs by rememberUpdatedState(frameDurationMs)
    val currentFineScrubSensitivity by rememberUpdatedState(fineScrubSensitivity)
    val currentIsExporting by rememberUpdatedState(isExporting)
    val currentOnUpdatePosition by rememberUpdatedState(onUpdatePosition)
    val currentOnDragStarted by rememberUpdatedState(onDragStarted)
    val currentOnDragEnded by rememberUpdatedState(onDragEnded)
    val currentOnScrubStateChanged by rememberUpdatedState(onScrubStateChanged)
    val currentIsScrubPreviewLive by rememberUpdatedState(isScrubPreviewLive)
    val currentOnExactSeekIssued by rememberUpdatedState(onExactSeekIssued)
    val currentOnSliderPressStarted by rememberUpdatedState(onSliderPressStarted)

    // Lazily formatted millisecond preview string shared by ScrubIndicatorPositionText and
    // CurrentPositionText during scrubbing; never evaluated during passive playback.
    val formattedPreviewPosition = remember(currentLocales) {
        derivedStateOf {
            val targetMs = sliderTargetPositionMs.longValue
            val previewPositionMs = if (targetMs != NO_SCRUB_TARGET_MS) {
                targetMs
            } else {
                currentPositionProvider()
            }
            FileUtils.formatDurationWithMillis(previewPositionMs)
        }
    }

    // Seek pipeline. Issuing an exact seek per pointer event is what makes a drag feel
    // laggy: each one decodes from the preceding keyframe up to the target, so the picture
    // falls further behind the thumb the longer you drag. Three tiers instead:
    //
    //  - coarse drag with a live preview → don't seek the player at all; the extractor's
    //    preview is what's on screen (how YouTube, Play Movies and NewPipe do it)
    //  - coarse drag without a preview (extraction unsupported or not warmed up yet) →
    //    CLOSEST_SYNC, one keyframe decode, near-instant
    //  - finger settles, or fine scrub → EXACT, the frame the user is actually choosing
    //
    // collectLatest cancels the pending refine the moment the target moves again, so a
    // moving finger never pays for an exact seek.
    LaunchedEffect(isSliderDragging, isFineScrubbing) {
        if (!isSliderDragging) return@LaunchedEffect
        var lastCoarseSeekMs = Long.MIN_VALUE
        snapshotFlow { sliderTargetPositionMs.longValue }
            .filter { it != NO_SCRUB_TARGET_MS }
            .distinctUntilChanged()
            .collectLatest { target ->
                if (isFineScrubbing) {
                    // Fine scrub is the precision tool: deltas are frame-sized, so the
                    // decoder is already next to the target and exact costs almost nothing.
                    exoPlayer.setSeekParameters(SeekParameters.EXACT)
                    exoPlayer.seekTo(target)
                    currentOnExactSeekIssued()
                    return@collectLatest
                }
                if (!currentIsScrubPreviewLive() &&
                    abs(target - lastCoarseSeekMs) >= COARSE_SEEK_MIN_DELTA_MS
                ) {
                    lastCoarseSeekMs = target
                    exoPlayer.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                    exoPlayer.seekTo(target)
                }
                delay(SETTLE_REFINE_DELAY_MS)
                exoPlayer.setSeekParameters(SeekParameters.EXACT)
                exoPlayer.seekTo(target)
                currentOnExactSeekIssued()
            }
    }

    val onSliderValueChange = remember(exoPlayer, hapticFeedback) {
        { fraction: Float ->
            val clampedFraction = fraction.coerceIn(0f, 1f)
            localSliderFraction.floatValue = clampedFraction
            val activeDurationMs = currentDurationMs
            val activeFrameDurationMs = currentFrameDurationMs
            if (!isSliderDragging) {
                wasPlayingBeforeSliderDrag = exoPlayer.isPlaying
                if (wasPlayingBeforeSliderDrag) {
                    exoPlayer.pause()
                }
                // Scrubbing mode: Media3 1.8+ optimization. Every flag is spelled
                // out rather than relying on the library defaults, so a future
                // Media3 release can't quietly turn one of them off. Fractional
                // seek tolerance is deliberately left unset — setting it would
                // override the SeekParameters the seek pipeline above chooses.
                val scrubbingParams = ScrubbingModeParameters.Builder()
                    .setDisabledTrackTypes(
                        setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_METADATA)
                    )
                    .setShouldIncreaseCodecOperatingRate(true)
                    .setShouldEnableDynamicScheduling(true)
                    .setAllowSkippingMediaCodecFlush(true)
                    .setAllowSkippingKeyFrameReset(true)
                    .setUseDecodeOnlyFlag(true)
                    .build()
                exoPlayer.setScrubbingModeParameters(scrubbingParams)
                exoPlayer.setScrubbingModeEnabled(true)
                val startPositionMs = currentPositionProvider()
                sliderDragStartFraction = clampedFraction
                sliderDragStartPositionMs = startPositionMs
                fineScrubOffsetMs.longValue = 0L
                sliderTargetPositionMs.longValue = NO_SCRUB_TARGET_MS
                lastFrameBoundaryMs = if (activeFrameDurationMs > 0L) {
                    (startPositionMs / activeFrameDurationMs) * activeFrameDurationMs
                } else startPositionMs
                currentOnDragStarted()
            }
            isSliderDragging = true
            val newPosition = calculateScrubPosition(
                isFineScrubbing = isFineScrubbing,
                clampedFraction = clampedFraction,
                sliderDragStartFraction = sliderDragStartFraction,
                durationMs = activeDurationMs,
                fineScrubSensitivity = currentFineScrubSensitivity,
                frameDurationMs = activeFrameDurationMs,
                sliderDragStartPositionMs = sliderDragStartPositionMs
            )

            // Haptic feedback on frame boundary crossing during fine scrub
            if (isFineScrubbing && activeFrameDurationMs > 0L) {
                val currentFrameBoundary = (newPosition / activeFrameDurationMs) * activeFrameDurationMs
                if (currentFrameBoundary != lastFrameBoundaryMs) {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    lastFrameBoundaryMs = currentFrameBoundary
                }
            }

            fineScrubOffsetMs.longValue = newPosition - sliderDragStartPositionMs
            // The seek itself is driven by the pipeline above, off the gesture thread.
            sliderTargetPositionMs.longValue = newPosition
            currentOnScrubStateChanged(true, newPosition, isFineScrubbing)
        }
    }

    val onSliderValueChangeFinished = remember(exoPlayer) {
        {
            val targetMs = sliderTargetPositionMs.longValue
            val finalPosition = if (targetMs != NO_SCRUB_TARGET_MS) {
                targetMs
            } else {
                currentPositionProvider()
            }
            // Restore exact seeking and disable scrubbing mode
            exoPlayer.setSeekParameters(SeekParameters.EXACT)
            exoPlayer.setScrubbingModeEnabled(false)
            currentOnUpdatePosition(finalPosition)
            exoPlayer.seekTo(finalPosition)
            currentOnExactSeekIssued()
            isSliderDragging = false
            isFineScrubbing = false
            pressWarmUpNotified.set(false)
            fineScrubOffsetMs.longValue = 0L
            sliderTargetPositionMs.longValue = NO_SCRUB_TARGET_MS
            currentOnScrubStateChanged(false, finalPosition, false)
            currentOnDragEnded()
            if (wasPlayingBeforeSliderDrag && !currentIsExporting) {
                exoPlayer.play()
            }
            wasPlayingBeforeSliderDrag = false
        }
    }

    Surface(
        tonalElevation = 1.dp,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        ) {
            // Seek slider with real-time preview and fine scrubbing
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(Unit) {
                        detectScrubSliderPointerGestures(
                            pressWarmUpNotified = pressWarmUpNotified,
                            fineScrubThresholdPx = fineScrubThresholdPx,
                            isExporting = { currentIsExporting },
                            isSliderDragging = { isSliderDragging },
                            isFineScrubbing = { isFineScrubbing },
                            onSliderPressStarted = { currentOnSliderPressStarted() },
                            onEnterFineScrub = {
                                isFineScrubbing = true
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                // Anchor from current target so thumb doesn't jump
                                val activeDurationMs = currentDurationMs
                                val activeFrameDurationMs = currentFrameDurationMs
                                val targetMs = sliderTargetPositionMs.longValue
                                val anchorMs = if (targetMs != NO_SCRUB_TARGET_MS) {
                                    targetMs
                                } else {
                                    currentPositionProvider()
                                }
                                sliderDragStartFraction = if (activeDurationMs > 0L) {
                                    anchorMs.toFloat() / activeDurationMs.toFloat()
                                } else 0f
                                sliderDragStartPositionMs = anchorMs
                                fineScrubOffsetMs.longValue = 0L
                                // Initialize frame boundary tracking
                                lastFrameBoundaryMs = if (activeFrameDurationMs > 0L) {
                                    (anchorMs / activeFrameDurationMs) * activeFrameDurationMs
                                } else anchorMs
                            },
                            onExitFineScrub = {
                                isFineScrubbing = false
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                // Re-anchor normal drag from current position
                                val activeDurationMs = currentDurationMs
                                val targetMs = sliderTargetPositionMs.longValue
                                val currentTarget = if (targetMs != NO_SCRUB_TARGET_MS) {
                                    targetMs
                                } else {
                                    currentPositionProvider()
                                }
                                localSliderFraction.floatValue = if (activeDurationMs > 0L) {
                                    currentTarget.toFloat() / activeDurationMs.toFloat()
                                } else 0f
                            },
                            onResetFineScrubOnGestureEnd = {
                                isFineScrubbing = false
                            }
                        )
                    }
            ) {
                PlaybackSeekSlider(
                    currentPositionMs = currentPositionMs,
                    durationMs = durationMs,
                    isSliderDragging = isSliderDragging,
                    isFineScrubbing = isFineScrubbing,
                    sliderTargetPositionMs = sliderTargetPositionMs,
                    localSliderFraction = localSliderFraction,
                    onValueChange = onSliderValueChange,
                    onValueChangeFinished = onSliderValueChangeFinished
                )

                // Scrubbing indicator with fine-scrub info
                FineScrubIndicator(
                    visible = isSliderDragging,
                    isFineScrubbing = isFineScrubbing,
                    frameDurationMs = frameDurationMs,
                    currentPositionMs = currentPositionMs,
                    sliderTargetPositionMs = sliderTargetPositionMs,
                    fineScrubOffsetMs = fineScrubOffsetMs,
                    formattedPreviewPosition = formattedPreviewPosition,
                    modifier = Modifier.align(Alignment.TopCenter)
                )
            }

            // Time labels + play controls
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                CurrentPositionText(
                    currentPositionMs = currentPositionMs,
                    isSliderDragging = isSliderDragging,
                    isFineScrubbing = isFineScrubbing,
                    formattedPreviewPosition = formattedPreviewPosition
                )

                // Play controls: prev frame, replay 5s, play/pause, forward 5s, next frame
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    // Previous frame
                    if (frameDurationMs > 0L) {
                        val prevFrameDesc = stringResource(R.string.prev_frame)
                        TooltipWrapper(label = prevFrameDesc) {
                            IconButton(
                                onClick = {
                                    if (exoPlayer.isPlaying) exoPlayer.pause()
                                    exoPlayer.setSeekParameters(SeekParameters.EXACT)
                                    val newPos = maxOf(0L, exoPlayer.currentPosition - frameDurationMs)
                                    exoPlayer.seekTo(newPos)
                                    onUpdatePosition(newPos)
                                    hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                },
                                modifier = Modifier
                                    .size(36.dp)
                                    .clearAndSetSemantics { contentDescription = prevFrameDesc }
                            ) {
                                Text(
                                    text = "‹‹",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }

                    val replayDesc = stringResource(R.string.replay_5s)
                    TooltipWrapper(label = replayDesc) {
                        IconButton(
                            onClick = {
                                val newPos = maxOf(0L, exoPlayer.currentPosition - seekIntervalMs)
                                onSeekTo(newPos)
                                onUpdatePosition(newPos)
                            },
                            modifier = Modifier
                                .size(40.dp)
                                .clearAndSetSemantics { contentDescription = replayDesc }
                        ) {
                            Text(
                                text = "-${seekIntervalMs / 1000}s",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                    TooltipWrapper(
                        label = stringResource(if (isPlaying) R.string.pause else R.string.play)
                    ) {
                        IconButton(
                            onClick = onTogglePlayPause,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = stringResource(
                                    if (isPlaying) R.string.pause else R.string.play
                                ),
                                modifier = Modifier.size(32.dp)
                            )
                        }
                    }
                    val forwardDesc = stringResource(R.string.forward_5s)
                    TooltipWrapper(label = forwardDesc) {
                        IconButton(
                            onClick = {
                                val newPos = minOf(durationMs, exoPlayer.currentPosition + seekIntervalMs)
                                onSeekTo(newPos)
                                onUpdatePosition(newPos)
                            },
                            modifier = Modifier
                                .size(40.dp)
                                .clearAndSetSemantics { contentDescription = forwardDesc }
                        ) {
                            Text(
                                text = "+${seekIntervalMs / 1000}s",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    // Next frame
                    if (frameDurationMs > 0L) {
                        val nextFrameDesc = stringResource(R.string.next_frame)
                        TooltipWrapper(label = nextFrameDesc) {
                            IconButton(
                                onClick = {
                                    if (exoPlayer.isPlaying) exoPlayer.pause()
                                    exoPlayer.setSeekParameters(SeekParameters.EXACT)
                                    val newPos = minOf(durationMs, exoPlayer.currentPosition + frameDurationMs)
                                    exoPlayer.seekTo(newPos)
                                    onUpdatePosition(newPos)
                                    hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                },
                                modifier = Modifier
                                    .size(36.dp)
                                    .clearAndSetSemantics { contentDescription = nextFrameDesc }
                            ) {
                                Text(
                                    text = "››",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }

                Text(
                    text = formattedDuration,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Leaf composable for the seek slider so 250ms playback position updates and 60Hz-240Hz
 * scrub drags only recompose the slider itself without invalidating [PlaybackControls] or
 * its button subtrees.
 */
@Composable
private fun PlaybackSeekSlider(
    currentPositionMs: () -> Long,
    durationMs: Long,
    isSliderDragging: Boolean,
    isFineScrubbing: Boolean,
    sliderTargetPositionMs: LongState,
    localSliderFraction: FloatState,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit
) {
    // Compute the slider display fraction: always reflect the actual target position
    val displayFraction = calculateSliderDisplayFraction(
        currentPositionMs = currentPositionMs,
        durationMs = durationMs,
        isSliderDragging = isSliderDragging,
        isFineScrubbing = isFineScrubbing,
        sliderTargetPositionMs = sliderTargetPositionMs,
        localSliderFraction = localSliderFraction
    )

    Slider(
        value = displayFraction,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        modifier = Modifier.fillMaxWidth(),
        colors = SliderDefaults.colors(
            thumbColor = if (isFineScrubbing) {
                MaterialTheme.colorScheme.tertiary
            } else {
                MaterialTheme.colorScheme.primary
            },
            activeTrackColor = if (isFineScrubbing) {
                MaterialTheme.colorScheme.tertiary
            } else {
                MaterialTheme.colorScheme.primary
            },
            inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant
        )
    )
}

/**
 * Scrubbing tooltip container isolated from per-frame scrub state so [Surface], [Column],
 * and the static swipe hint [Text] only recompose when [visible] or [isFineScrubbing] changes.
 */
@Composable
private fun FineScrubIndicator(
    visible: Boolean,
    isFineScrubbing: Boolean,
    frameDurationMs: Long,
    currentPositionMs: () -> Long,
    sliderTargetPositionMs: LongState,
    fineScrubOffsetMs: LongState,
    formattedPreviewPosition: State<String>,
    modifier: Modifier = Modifier
) {
    androidx.compose.animation.AnimatedVisibility(
        visible = visible,
        modifier = modifier
    ) {
        val colorScheme = MaterialTheme.colorScheme
        val onTertiaryContainer70 = colorScheme.onTertiaryContainer.copy(alpha = 0.7f)
        val onPrimaryContainer70 = colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = if (isFineScrubbing) {
                colorScheme.tertiaryContainer
            } else {
                colorScheme.primaryContainer
            },
            modifier = Modifier.padding(bottom = 4.dp)
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
            ) {
                ScrubIndicatorPositionText(
                    isFineScrubbing = isFineScrubbing,
                    frameDurationMs = frameDurationMs,
                    currentPositionMs = currentPositionMs,
                    sliderTargetPositionMs = sliderTargetPositionMs,
                    fineScrubOffsetMs = fineScrubOffsetMs,
                    formattedPreviewPosition = formattedPreviewPosition
                )
                Text(
                    text = if (isFineScrubbing) {
                        stringResource(R.string.swipe_down_exit_fine_scrub)
                    } else {
                        stringResource(R.string.swipe_up_fine_scrub)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isFineScrubbing) {
                        onTertiaryContainer70
                    } else {
                        onPrimaryContainer70
                    }
                )
            }
        }
    }
}

/**
 * Leaf composable for the dynamic scrubbing timestamp/frame/offset label inside [FineScrubIndicator].
 */
@Composable
private fun ScrubIndicatorPositionText(
    isFineScrubbing: Boolean,
    frameDurationMs: Long,
    currentPositionMs: () -> Long,
    sliderTargetPositionMs: LongState,
    fineScrubOffsetMs: LongState,
    formattedPreviewPosition: State<String>
) {
    val colorScheme = MaterialTheme.colorScheme
    val previewTimeText = formattedPreviewPosition.value
    Text(
        text = if (isFineScrubbing) {
            val offsetText = "%+d".format(fineScrubOffsetMs.longValue)
            // Show frame number when frame rate is known
            if (frameDurationMs > 0L) {
                val targetMs = sliderTargetPositionMs.longValue
                val previewPositionMs = if (targetMs != NO_SCRUB_TARGET_MS) {
                    targetMs
                } else {
                    currentPositionMs()
                }
                val frameNumber = previewPositionMs / frameDurationMs
                stringResource(
                    R.string.fine_scrubbing_frame_position,
                    previewTimeText,
                    frameNumber,
                    offsetText
                )
            } else {
                stringResource(
                    R.string.fine_scrubbing_position,
                    previewTimeText,
                    offsetText
                )
            }
        } else {
            stringResource(
                R.string.scrubbing_position,
                previewTimeText
            )
        },
        style = MaterialTheme.typography.labelSmall,
        color = if (isFineScrubbing) {
            colorScheme.onTertiaryContainer
        } else {
            colorScheme.onPrimaryContainer
        }
    )
}

/**
 * Leaf composable for the current playback timestamp label so 250ms position ticks and
 * 60Hz-240Hz scrub drags only recompose this text leaf rather than the surrounding row
 * and control buttons.
 */
@Composable
private fun CurrentPositionText(
    currentPositionMs: () -> Long,
    isSliderDragging: Boolean,
    isFineScrubbing: Boolean,
    formattedPreviewPosition: State<String>
) {
    Text(
        text = if (isSliderDragging || isFineScrubbing) {
            formattedPreviewPosition.value
        } else {
            FileUtils.formatDuration(currentPositionMs())
        },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

/**
 * Computes the 0..1 display fraction for the seek slider, reading [currentPositionMs],
 * [sliderTargetPositionMs], or [localSliderFraction] lazily only in the active branch.
 */
internal fun calculateSliderDisplayFraction(
    currentPositionMs: () -> Long,
    durationMs: Long,
    isSliderDragging: Boolean,
    isFineScrubbing: Boolean,
    sliderTargetPositionMs: LongState,
    localSliderFraction: FloatState
): Float = when {
    isSliderDragging && isFineScrubbing -> {
        val targetMs = sliderTargetPositionMs.longValue
        val target = if (targetMs != NO_SCRUB_TARGET_MS) targetMs else currentPositionMs()
        if (durationMs > 0L) target.toFloat() / durationMs.toFloat() else 0f
    }
    isSliderDragging -> localSliderFraction.floatValue
    durationMs > 0L -> currentPositionMs().toFloat() / durationMs.toFloat()
    else -> 0f
}

/**
 * Calculates target position in milliseconds during scrubbing.
 */
internal fun calculateScrubPosition(
    isFineScrubbing: Boolean,
    clampedFraction: Float,
    sliderDragStartFraction: Float,
    durationMs: Long,
    fineScrubSensitivity: Float,
    frameDurationMs: Long,
    sliderDragStartPositionMs: Long
): Long {
    val safeDurationMs = durationMs.coerceAtLeast(0L)
    if (safeDurationMs == 0L) {
        return 0L
    }
    if (!isFineScrubbing) {
        return (clampedFraction.coerceIn(0f, 1f) * safeDurationMs).toLong().coerceIn(0L, safeDurationMs)
    }
    val deltaFraction = clampedFraction - sliderDragStartFraction
    val rawDeltaMs = (deltaFraction * safeDurationMs * fineScrubSensitivity).toLong()
    return if (frameDurationMs > 0L) {
        // Snap to frame boundaries for true frame-level precision
        val snappedDeltaMs = (rawDeltaMs / frameDurationMs) * frameDurationMs
        (sliderDragStartPositionMs + snappedDeltaMs).coerceIn(0L, safeDurationMs)
    } else {
        (sliderDragStartPositionMs + rawDeltaMs).coerceIn(0L, safeDurationMs)
    }
}

/**
 * Pointer-input gesture loop for the seek slider container: triggers pre-slop decoder warm-up on
 * initial pointer-down (separate from confirmed [PlaybackControls] `onDragStarted`), tracks
 * vertical swipe transitions into/out of fine-scrub mode, and unconditionally resets the per-gesture
 * warm-up gate when the touch gesture finishes or is cancelled.
 */
internal suspend fun PointerInputScope.detectScrubSliderPointerGestures(
    pressWarmUpNotified: AtomicBoolean,
    fineScrubThresholdPx: Float,
    isExporting: () -> Boolean,
    isSliderDragging: () -> Boolean,
    isFineScrubbing: () -> Boolean,
    onSliderPressStarted: () -> Unit,
    onEnterFineScrub: () -> Unit,
    onExitFineScrub: () -> Unit,
    onResetFineScrubOnGestureEnd: () -> Unit
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (tryAcquireScrubPressWarmUp(
                pressWarmUpNotified = pressWarmUpNotified,
                isExporting = isExporting(),
                isSliderDragging = isSliderDragging()
            )
        ) {
            onSliderPressStarted()
        }
        val startY = down.position.y
        try {
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull() ?: break
                val verticalOffset = startY - change.position.y
                if (!isFineScrubbing() && verticalOffset > fineScrubThresholdPx) {
                    onEnterFineScrub()
                } else if (isFineScrubbing() && verticalOffset < fineScrubThresholdPx / 2) {
                    onExitFineScrub()
                }
                if (event.changes.none { it.pressed }) {
                    break
                }
            }
        } finally {
            pressWarmUpNotified.set(false)
            if (!isSliderDragging() && isFineScrubbing()) {
                onResetFineScrubOnGestureEnd()
            }
        }
    }
}

/**
 * Single-gesture gate ensuring `onSliderPressStarted` fires at most once per pointer-down gesture
 * and is suppressed while an export is active or a slider drag is already in progress.
 */
internal fun tryAcquireScrubPressWarmUp(
    pressWarmUpNotified: AtomicBoolean,
    isExporting: Boolean,
    isSliderDragging: Boolean
): Boolean {
    if (isExporting || isSliderDragging) return false
    return pressWarmUpNotified.compareAndSet(false, true)
}
