package com.shangjin.frameecho.app.ui.player

import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

/**
 * Visual feedback icon to display on [com.shangjin.frameecho.app.ui.player.components.VideoSurface]
 * when a tap-to-toggle playback action actually takes effect.
 */
enum class PlaybackTapFeedback {
    PLAY,
    PAUSE,
    REPLAY,
}

/**
 * Unified play/pause/replay toggle aligned with Media3 [Player.STATE_ENDED] semantics.
 *
 * Returns the [PlaybackTapFeedback] that should be animated on-screen, or `null` when the
 * player is not in a playable state (e.g. [Player.STATE_IDLE]) so no false feedback is shown.
 */
internal fun togglePlayback(
    exoPlayer: ExoPlayer,
    onPrepareForPlayback: () -> Unit,
    onReplayResetPosition: () -> Unit,
): PlaybackTapFeedback? =
    when (exoPlayer.playbackState) {
        Player.STATE_ENDED -> {
            onPrepareForPlayback()
            exoPlayer.seekTo(0L)
            onReplayResetPosition()
            exoPlayer.play()
            PlaybackTapFeedback.REPLAY
        }
        Player.STATE_READY,
        Player.STATE_BUFFERING,
        -> {
            if (exoPlayer.isPlaying || exoPlayer.playWhenReady) {
                exoPlayer.pause()
                PlaybackTapFeedback.PAUSE
            } else {
                onPrepareForPlayback()
                exoPlayer.play()
                PlaybackTapFeedback.PLAY
            }
        }
        else -> null
    }

/**
 * Creates standard media [AudioAttributes] for video playback.
 */
internal fun createPlaybackAudioAttributes(): AudioAttributes =
    AudioAttributes
        .Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

/**
 * Synchronizes player volume and Android system audio focus ownership with mute state.
 *
 * When unmuted (`isMuted == false`), ExoPlayer manages audio focus automatically so other
 * media apps pause. When muted (`isMuted == true`), audio focus handling is disabled so
 * background music continues uninterrupted during silent frame browsing.
 */
internal fun applyMuteAndAudioFocus(
    exoPlayer: ExoPlayer,
    audioAttributes: AudioAttributes,
    isMuted: Boolean,
) {
    exoPlayer.volume = if (isMuted) 0f else 1f
    exoPlayer.setAudioAttributes(audioAttributes, !isMuted)
}

/**
 * Returns `true` when the host view should keep the screen awake (active video playback,
 * frame capture, or motion photo / image export).
 */
internal fun shouldKeepScreenOn(
    isPlaying: Boolean,
    isCapturing: Boolean,
    isExporting: Boolean,
): Boolean = isPlaying || isCapturing || isExporting

/**
 * Decision returned by [BackExitGuard] when a system back event arrives during an active
 * video session.
 */
internal enum class BackPressDecision {
    /** Ignore back event (e.g. while capturing/exporting or actively scrubbing the timeline). */
    IGNORE,

    /** First back press outside scrubbing: show a lightweight confirmation prompt. */
    PROMPT_CONFIRMATION,

    /** Second back press within the confirmation window: exit the current video session. */
    EXIT_SESSION,
}

/**
 * Guards against accidental session exit caused by edge-swipe back gestures near the seek
 * slider or thumbnail timeline.
 */
internal class BackExitGuard(
    private val confirmWindowMs: Long = CONFIRM_WINDOW_MS,
) {
    companion object {
        const val CONFIRM_WINDOW_MS = 2_000L
    }

    private var lastPromptTimestampMs: Long = Long.MIN_VALUE

    fun onBackPressed(
        nowMs: Long,
        isCapturingOrExporting: Boolean,
        isScrubbing: Boolean,
    ): BackPressDecision {
        if (isCapturingOrExporting || isScrubbing) {
            reset()
            return BackPressDecision.IGNORE
        }
        return if (isWithinConfirmWindow(nowMs)) {
            reset()
            BackPressDecision.EXIT_SESSION
        } else {
            lastPromptTimestampMs = nowMs
            BackPressDecision.PROMPT_CONFIRMATION
        }
    }

    /**
     * Validates an explicit exit confirmation (e.g. tapping the Snackbar "Close" action) against
     * the same confirmation window and busy/scrubbing guards as a second back press.
     */
    fun confirmExit(
        nowMs: Long,
        isCapturingOrExporting: Boolean,
        isScrubbing: Boolean,
    ): Boolean {
        if (isCapturingOrExporting || isScrubbing || !isWithinConfirmWindow(nowMs)) {
            reset()
            return false
        }
        reset()
        return true
    }

    fun reset() {
        lastPromptTimestampMs = Long.MIN_VALUE
    }

    private fun isWithinConfirmWindow(nowMs: Long): Boolean {
        if (lastPromptTimestampMs == Long.MIN_VALUE) return false
        val elapsedMs = nowMs - lastPromptTimestampMs
        return elapsedMs in 0L..confirmWindowMs
    }
}
