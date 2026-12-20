package com.shangjin.frameecho.app.ui.player

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSessionGuardsTest {
    @Test
    fun `togglePlayback pauses when player is currently playing`() {
        val exoPlayer = mockk<ExoPlayer>(relaxed = true)
        every { exoPlayer.isPlaying } returns true
        every { exoPlayer.playWhenReady } returns true
        every { exoPlayer.playbackState } returns Player.STATE_READY
        var prepared = false
        var replayReset = false

        val feedback =
            togglePlayback(
                exoPlayer = exoPlayer,
                onPrepareForPlayback = { prepared = true },
                onReplayResetPosition = { replayReset = true },
            )

        assertEquals(PlaybackTapFeedback.PAUSE, feedback)
        assertFalse(prepared)
        assertFalse(replayReset)
        verify(exactly = 1) { exoPlayer.pause() }
        verify(exactly = 0) { exoPlayer.play() }
        verify(exactly = 0) { exoPlayer.seekTo(any<Long>()) }
    }

    @Test
    fun `togglePlayback seeks to zero and replays when player is in STATE_ENDED`() {
        val exoPlayer = mockk<ExoPlayer>(relaxed = true)
        every { exoPlayer.isPlaying } returns false
        every { exoPlayer.playWhenReady } returns true
        every { exoPlayer.playbackState } returns Player.STATE_ENDED
        val callOrder = mutableListOf<String>()

        val feedback =
            togglePlayback(
                exoPlayer = exoPlayer,
                onPrepareForPlayback = { callOrder.add("prepare") },
                onReplayResetPosition = { callOrder.add("resetPosition") },
            )

        assertEquals(PlaybackTapFeedback.REPLAY, feedback)
        assertEquals(listOf("prepare", "resetPosition"), callOrder)
        verifyOrder {
            exoPlayer.seekTo(0L)
            exoPlayer.play()
        }
        verify(exactly = 0) { exoPlayer.pause() }
    }

    @Test
    fun `togglePlayback plays without seeking when player is in STATE_READY`() {
        val exoPlayer = mockk<ExoPlayer>(relaxed = true)
        every { exoPlayer.isPlaying } returns false
        every { exoPlayer.playWhenReady } returns false
        every { exoPlayer.playbackState } returns Player.STATE_READY
        var prepared = false
        var replayReset = false

        val feedback =
            togglePlayback(
                exoPlayer = exoPlayer,
                onPrepareForPlayback = { prepared = true },
                onReplayResetPosition = { replayReset = true },
            )

        assertEquals(PlaybackTapFeedback.PLAY, feedback)
        assertTrue(prepared)
        assertFalse(replayReset)
        verify(exactly = 1) { exoPlayer.play() }
        verify(exactly = 0) { exoPlayer.seekTo(any<Long>()) }
    }

    @Test
    fun `togglePlayback plays when player is in STATE_BUFFERING and paused`() {
        val exoPlayer = mockk<ExoPlayer>(relaxed = true)
        every { exoPlayer.isPlaying } returns false
        every { exoPlayer.playWhenReady } returns false
        every { exoPlayer.playbackState } returns Player.STATE_BUFFERING
        var prepared = false

        val feedback =
            togglePlayback(
                exoPlayer = exoPlayer,
                onPrepareForPlayback = { prepared = true },
                onReplayResetPosition = {},
            )

        assertEquals(PlaybackTapFeedback.PLAY, feedback)
        assertTrue(prepared)
        verify(exactly = 1) { exoPlayer.play() }
    }

    @Test
    fun `togglePlayback pauses pending playback when player is buffering with playWhenReady true`() {
        val exoPlayer = mockk<ExoPlayer>(relaxed = true)
        every { exoPlayer.isPlaying } returns false
        every { exoPlayer.playWhenReady } returns true
        every { exoPlayer.playbackState } returns Player.STATE_BUFFERING
        var prepared = false

        val feedback =
            togglePlayback(
                exoPlayer = exoPlayer,
                onPrepareForPlayback = { prepared = true },
                onReplayResetPosition = {},
            )

        assertEquals(PlaybackTapFeedback.PAUSE, feedback)
        assertFalse(prepared)
        verify(exactly = 1) { exoPlayer.pause() }
        verify(exactly = 0) { exoPlayer.play() }
    }

    @Test
    fun `togglePlayback returns null and is a no-op when player is in STATE_IDLE`() {
        val exoPlayer = mockk<ExoPlayer>(relaxed = true)
        every { exoPlayer.isPlaying } returns false
        every { exoPlayer.playbackState } returns Player.STATE_IDLE
        var prepared = false
        var replayReset = false

        val feedback =
            togglePlayback(
                exoPlayer = exoPlayer,
                onPrepareForPlayback = { prepared = true },
                onReplayResetPosition = { replayReset = true },
            )

        assertNull(feedback)
        assertFalse(prepared)
        assertFalse(replayReset)
        verify(exactly = 0) { exoPlayer.play() }
        verify(exactly = 0) { exoPlayer.pause() }
        verify(exactly = 0) { exoPlayer.seekTo(any<Long>()) }
    }

    @Test
    fun `createPlaybackAudioAttributes configures media movie attributes`() {
        val attributes = createPlaybackAudioAttributes()

        assertEquals(C.USAGE_MEDIA, attributes.usage)
        assertEquals(C.AUDIO_CONTENT_TYPE_MOVIE, attributes.contentType)
    }

    @Test
    fun `applyMuteAndAudioFocus enables audio focus when unmuted and releases it when muted`() {
        val exoPlayer = mockk<ExoPlayer>(relaxed = true)
        val attributes = createPlaybackAudioAttributes()

        applyMuteAndAudioFocus(
            exoPlayer = exoPlayer,
            audioAttributes = attributes,
            isMuted = false,
        )
        verify(exactly = 1) { exoPlayer.volume = 1f }
        verify(exactly = 1) { exoPlayer.setAudioAttributes(attributes, true) }

        applyMuteAndAudioFocus(
            exoPlayer = exoPlayer,
            audioAttributes = attributes,
            isMuted = true,
        )
        verify(exactly = 1) { exoPlayer.volume = 0f }
        verify(exactly = 1) { exoPlayer.setAudioAttributes(attributes, false) }
    }

    @Test
    fun `shouldKeepScreenOn stays true during playback capture or export and false when idle`() {
        assertFalse(shouldKeepScreenOn(isPlaying = false, isCapturing = false, isExporting = false))
        assertTrue(shouldKeepScreenOn(isPlaying = true, isCapturing = false, isExporting = false))
        assertTrue(shouldKeepScreenOn(isPlaying = false, isCapturing = true, isExporting = false))
        assertTrue(shouldKeepScreenOn(isPlaying = false, isCapturing = false, isExporting = true))
        assertTrue(shouldKeepScreenOn(isPlaying = true, isCapturing = true, isExporting = true))
    }

    @Test
    fun `backExitGuard ignores back events while scrubbing or exporting`() {
        val guard = BackExitGuard(confirmWindowMs = 2_000L)

        assertEquals(
            BackPressDecision.IGNORE,
            guard.onBackPressed(nowMs = 1_000L, isCapturingOrExporting = false, isScrubbing = true),
        )
        assertEquals(
            BackPressDecision.IGNORE,
            guard.onBackPressed(nowMs = 1_500L, isCapturingOrExporting = true, isScrubbing = false),
        )
    }

    @Test
    fun `backExitGuard prompts first and exits on second press within confirmation window`() {
        val guard = BackExitGuard(confirmWindowMs = 2_000L)

        assertEquals(
            BackPressDecision.PROMPT_CONFIRMATION,
            guard.onBackPressed(nowMs = 10_000L, isCapturingOrExporting = false, isScrubbing = false),
        )
        assertEquals(
            BackPressDecision.EXIT_SESSION,
            guard.onBackPressed(nowMs = 12_000L, isCapturingOrExporting = false, isScrubbing = false),
        )
        // After exiting, guard resets and requires a fresh confirmation window.
        assertEquals(
            BackPressDecision.PROMPT_CONFIRMATION,
            guard.onBackPressed(nowMs = 12_500L, isCapturingOrExporting = false, isScrubbing = false),
        )
    }

    @Test
    fun `backExitGuard requires new prompt when confirmation window expires or scrubbing interrupts`() {
        val guard = BackExitGuard(confirmWindowMs = 2_000L)

        assertEquals(
            BackPressDecision.PROMPT_CONFIRMATION,
            guard.onBackPressed(nowMs = 5_000L, isCapturingOrExporting = false, isScrubbing = false),
        )
        assertEquals(
            BackPressDecision.PROMPT_CONFIRMATION,
            guard.onBackPressed(nowMs = 7_001L, isCapturingOrExporting = false, isScrubbing = false),
        )
        // Scrubbing clears any pending confirmation prompt.
        assertEquals(
            BackPressDecision.IGNORE,
            guard.onBackPressed(nowMs = 7_500L, isCapturingOrExporting = false, isScrubbing = true),
        )
        assertEquals(
            BackPressDecision.PROMPT_CONFIRMATION,
            guard.onBackPressed(nowMs = 8_000L, isCapturingOrExporting = false, isScrubbing = false),
        )
    }

    @Test
    fun `backExitGuard confirmExit enforces confirmation window busy state and reset`() {
        val guard = BackExitGuard(confirmWindowMs = 2_000L)

        // Cannot confirm without a pending prompt.
        assertFalse(guard.confirmExit(nowMs = 1_000L, isCapturingOrExporting = false, isScrubbing = false))

        // Confirm succeeds within the window and consumes the pending prompt.
        assertEquals(
            BackPressDecision.PROMPT_CONFIRMATION,
            guard.onBackPressed(nowMs = 10_000L, isCapturingOrExporting = false, isScrubbing = false),
        )
        assertTrue(guard.confirmExit(nowMs = 11_500L, isCapturingOrExporting = false, isScrubbing = false))
        assertFalse(guard.confirmExit(nowMs = 11_600L, isCapturingOrExporting = false, isScrubbing = false))

        // Expired confirmation window is rejected.
        assertEquals(
            BackPressDecision.PROMPT_CONFIRMATION,
            guard.onBackPressed(nowMs = 20_000L, isCapturingOrExporting = false, isScrubbing = false),
        )
        assertFalse(guard.confirmExit(nowMs = 22_001L, isCapturingOrExporting = false, isScrubbing = false))

        // Explicit reset (e.g. on drag start) clears pending confirmation.
        assertEquals(
            BackPressDecision.PROMPT_CONFIRMATION,
            guard.onBackPressed(nowMs = 30_000L, isCapturingOrExporting = false, isScrubbing = false),
        )
        guard.reset()
        assertFalse(guard.confirmExit(nowMs = 30_500L, isCapturingOrExporting = false, isScrubbing = false))
        assertEquals(
            BackPressDecision.PROMPT_CONFIRMATION,
            guard.onBackPressed(nowMs = 30_600L, isCapturingOrExporting = false, isScrubbing = false),
        )
    }
}
