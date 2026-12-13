@file:androidx.annotation.OptIn(UnstableApi::class)

package com.shangjin.frameecho.core.media.extraction

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.net.Uri
import android.util.Log
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderException
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import com.google.common.util.concurrent.ListenableFuture
import com.shangjin.frameecho.core.media.utils.LogUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import androidx.media3.inspector.FrameExtractor as Media3FrameExtractor

internal interface PreviewDecoderSession : AutoCloseable {
    suspend fun extractFrame(positionMs: Long): Bitmap?

    override fun close()
}

internal fun interface PreviewSessionFactory {
    fun create(
        videoUri: Uri,
        previewShortSidePx: Int,
        mediaCodecSelector: MediaCodecSelector,
    ): PreviewDecoderSession
}

private class WarmUpSupersededException : CancellationException("Scrub preview warm-up superseded by target request")

private class PreviewExtractionPreemptedException : CancellationException("Scrub preview frame extraction preempted")

/**
 * Frame source for the seek-bar preview overlay.
 *
 * Seeking the playback decoder on every drag event is what makes scrubbing feel laggy:
 * a frame-accurate seek has to decode from the preceding keyframe up to the target, so
 * the preview falls further behind the finger the longer you drag. Players that scrub
 * smoothly don't do that at all — they show a separate preview image while the finger
 * moves and only seek the real player once it stops (YouTube storyboards, Google Play
 * Movies, NewPipe's seekbar thumbnails). This is that preview source.
 *
 * media3-inspector's FrameExtractor is used rather than [FrameExtractor]'s
 * MediaMetadataRetriever because it keeps one long-lived decoding session instead of
 * paying `setDataSource` on every call, converts colour on the GPU, and — via
 * [Presentation] — downscales the frame before it ever becomes a Bitmap, so a 4K source
 * doesn't allocate a 33MB bitmap per preview. Seeks are keyframe-accurate on purpose:
 * previews only have to keep up with a moving finger, and the exact frame comes from the
 * real player once the drag settles.
 *
 * Hardware decoding ([MediaCodecSelector.DEFAULT]) is preferred so high-resolution (1080p/4K/8K)
 * frames stay on the GPU pipeline instead of software-decoding full-resolution buffers on the CPU.
 * Because Media3's internal `FrameExtractorRenderer` does not enable decoder fallback, if the
 * hardware codec fails with a codec/renderer error (for example when concurrent codec instances
 * are exhausted while the main player holds the sole hardware decoder), the session automatically
 * falls back once to [MediaCodecSelector.PREFER_SOFTWARE] for the active URI. Non-codec transient
 * errors retry on the hardware session instead of degrading to CPU decoding.
 *
 * Not thread-safe. Create, use and [release] from a single thread (the main thread).
 */
class ScrubPreviewExtractor internal constructor(
    private val previewShortSidePx: Int = DEFAULT_PREVIEW_SHORT_SIDE_PX,
    private val sessionFactory: PreviewSessionFactory,
    private val onTerminalFailure: ((message: String, error: Throwable) -> Unit)? = null,
) {
    constructor(
        context: Context,
        previewShortSidePx: Int = DEFAULT_PREVIEW_SHORT_SIDE_PX,
    ) : this(
        previewShortSidePx = previewShortSidePx,
        sessionFactory = defaultPreviewSessionFactory(context),
        onTerminalFailure = { message, error ->
            logPreviewWarningSafe(context, message, error)
        },
    )

    private var session: PreviewDecoderSession? = null
    private var preparedUri: Uri? = null
    private var activeCodecSelector: MediaCodecSelector = MediaCodecSelector.DEFAULT
    private var isWarmedUp: Boolean = false
    private var activeWarmUpJob: Job? = null
    private var activeExtractionJob: Job? = null

    /**
     * Whether this extractor currently has no active decoding session (for example before
     * [prepare], after [release], or after terminal decode failure).
     */
    val isSessionUnavailable: Boolean
        get() = session == null

    companion object {
        /**
         * Short side of extracted previews. Big enough to judge the shot while dragging,
         * small enough that each bitmap is a few hundred KB rather than tens of MB.
         */
        const val DEFAULT_PREVIEW_SHORT_SIDE_PX = 480
    }

    /**
     * Open a decoding session for [videoUri]. Cheap to call repeatedly with the same URI;
     * switching URIs closes the previous session.
     */
    fun prepare(videoUri: Uri) {
        if (preparedUri == videoUri && session != null) return
        release()
        preparedUri = videoUri
        isWarmedUp = false
        session =
            try {
                activeCodecSelector = MediaCodecSelector.DEFAULT
                sessionFactory.create(videoUri, previewShortSidePx, MediaCodecSelector.DEFAULT)
            } catch (primaryError: Exception) {
                val retrySelector =
                    if (isDecoderRelatedFailure(primaryError)) {
                        MediaCodecSelector.PREFER_SOFTWARE
                    } else {
                        MediaCodecSelector.DEFAULT
                    }
                try {
                    activeCodecSelector = retrySelector
                    sessionFactory.create(videoUri, previewShortSidePx, retrySelector)
                } catch (retryError: Exception) {
                    recordTerminalFailure(
                        message = "Failed to prepare scrub preview session",
                        primaryError = primaryError,
                        terminalError = retryError,
                    )
                    activeCodecSelector = MediaCodecSelector.DEFAULT
                    preparedUri = null
                    null
                }
            }
    }

    /**
     * Pre-initialize the underlying Media3 `ExoPlayer` and media source at `0ms` while the
     * user's finger is still pressing the slider before crossing touch slop.
     *
     * Uses `getFrame(0L)` rather than `getThumbnail()` so videos carrying non-zero cover
     * metadata don't pay a second seek after the mandatory `0ms` preparation decode.
     * Idempotent for an already-warmed session, and immediately superseded if [cancelWarmUp]
     * or [frameAt] is invoked while warm-up is still in flight.
     */
    suspend fun warmUp() {
        if (session == null || isWarmedUp) return
        try {
            coroutineScope {
                val job =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        extractWithFallback(0L)
                    }
                activeWarmUpJob = job
                try {
                    job.join()
                } finally {
                    if (activeWarmUpJob === job) {
                        activeWarmUpJob = null
                    }
                }
            }
        } catch (expected: WarmUpSupersededException) {
            currentCoroutineContext().ensureActive()
        }
    }

    /**
     * Cancel an in-flight [warmUp] extraction so a queued scrub target can proceed immediately
     * without waiting for the `0ms` warm-up frame to complete.
     */
    fun cancelWarmUp() {
        activeWarmUpJob?.cancel(WarmUpSupersededException())
        activeWarmUpJob = null
    }

    private fun cancelActiveExtraction() {
        activeExtractionJob?.cancel(PreviewExtractionPreemptedException())
        activeExtractionJob = null
    }

    /**
     * Cancel any in-flight [warmUp] or [frameAt] decode immediately while preserving the
     * prepared decoder session so subsequent drags can reuse it without cold initialization.
     */
    fun cancelInFlight() {
        cancelWarmUp()
        cancelActiveExtraction()
    }

    /**
     * Extract the preview frame nearest [positionMs].
     *
     * Suspends until the frame is ready, so callers can use the completion to pace
     * requests — one extraction in flight at a time, newest target wins — instead of
     * queueing work the decoder can't keep up with.
     *
     * @return the frame, or null if this extractor has no session, was preempted, or failed.
     */
    suspend fun frameAt(positionMs: Long): Bitmap? {
        cancelWarmUp()
        cancelActiveExtraction()
        if (session == null) return null
        var extracted: Bitmap? = null
        try {
            coroutineScope {
                val job =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        extracted = extractWithFallback(positionMs)
                    }
                activeExtractionJob = job
                try {
                    job.join()
                } finally {
                    if (activeExtractionJob === job) {
                        activeExtractionJob = null
                    }
                }
            }
        } catch (expected: PreviewExtractionPreemptedException) {
            currentCoroutineContext().ensureActive()
            return null
        }
        return extracted
    }

    /** Close the decoding session, freeing its decoder and GL context. */
    fun release() {
        cancelInFlight()
        val openSession = session
        session = null
        preparedUri = null
        activeCodecSelector = MediaCodecSelector.DEFAULT
        isWarmedUp = false
        openSession?.closeQuietly()
    }

    private suspend fun extractWithFallback(positionMs: Long): Bitmap? {
        val currentSession = session ?: return null
        val uri = preparedUri ?: return null
        return try {
            val bitmap = currentSession.extractFrame(positionMs)
            if (bitmap != null) {
                isWarmedUp = true
            }
            bitmap
        } catch (e: CancellationException) {
            throw e
        } catch (primaryError: Exception) {
            currentSession.closeQuietly()
            if (session !== currentSession || preparedUri != uri) {
                return null
            }
            val codecFailure = isDecoderRelatedFailure(primaryError)
            if (activeCodecSelector !== MediaCodecSelector.DEFAULT && codecFailure) {
                recordTerminalFailure(
                    message = "Scrub preview software decoder failed at ${positionMs}ms",
                    primaryError = primaryError,
                    terminalError = primaryError,
                )
                session = null
                activeCodecSelector = MediaCodecSelector.DEFAULT
                isWarmedUp = false
                return null
            }
            val retrySelector =
                if (codecFailure) {
                    MediaCodecSelector.PREFER_SOFTWARE
                } else {
                    activeCodecSelector
                }
            val retrySession =
                try {
                    sessionFactory.create(uri, previewShortSidePx, retrySelector)
                } catch (e: CancellationException) {
                    throw e
                } catch (createError: Exception) {
                    recordTerminalFailure(
                        message = "Scrub preview retry session creation failed at ${positionMs}ms",
                        primaryError = primaryError,
                        terminalError = createError,
                    )
                    session = null
                    activeCodecSelector = MediaCodecSelector.DEFAULT
                    isWarmedUp = false
                    return null
                }
            session = retrySession
            activeCodecSelector = retrySelector
            isWarmedUp = false
            try {
                val bitmap = retrySession.extractFrame(positionMs)
                if (bitmap != null) {
                    isWarmedUp = true
                }
                bitmap
            } catch (e: CancellationException) {
                throw e
            } catch (retryError: Exception) {
                recordTerminalFailure(
                    message =
                        if (codecFailure) {
                            "Scrub preview failed at ${positionMs}ms after software fallback"
                        } else {
                            "Scrub preview failed at ${positionMs}ms after session retry"
                        },
                    primaryError = primaryError,
                    terminalError = retryError,
                )
                retrySession.closeQuietly()
                if (session === retrySession) {
                    session = null
                    activeCodecSelector = MediaCodecSelector.DEFAULT
                    isWarmedUp = false
                }
                null
            }
        }
    }

    private fun recordTerminalFailure(
        message: String,
        primaryError: Throwable,
        terminalError: Throwable,
    ) {
        if (terminalError !== primaryError && !terminalError.suppressed.contains(primaryError)) {
            terminalError.addSuppressed(primaryError)
        }
        val fullMessage = "$message (initial=${primaryError.javaClass.simpleName})"
        val logger = onTerminalFailure
        if (logger != null) {
            logger(fullMessage, terminalError)
        } else {
            logPreviewWarningSafe(null, fullMessage, terminalError)
        }
    }
}

internal fun isDecoderRelatedFailure(error: Throwable): Boolean {
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 8) {
        when (current) {
            is PlaybackException -> {
                if (current.errorCode in
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED ||
                    current.errorCode ==
                    PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED ||
                    current.errorCode ==
                    PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED
                ) {
                    return true
                }
                if (current is ExoPlaybackException &&
                    current.type == ExoPlaybackException.TYPE_RENDERER
                ) {
                    return true
                }
            }
            is DecoderException,
            is MediaCodecRenderer.DecoderInitializationException,
            is MediaCodecUtil.DecoderQueryException,
            is VideoFrameProcessingException,
            is MediaCodec.CodecException,
            -> return true
        }
        current = current.cause
        depth++
    }
    return false
}

private const val TAG = "ScrubPreviewExtractor"

private fun logPreviewWarningSafe(
    context: Context?,
    message: String,
    error: Throwable,
) {
    try {
        if (context != null) {
            LogUtils.w(context, TAG, message, error)
        } else {
            Log.w(TAG, "$message: ${error.javaClass.simpleName}")
        }
    } catch (ignored: RuntimeException) {
        // android.util.Log may be unmocked in local JVM unit tests.
    }
}

internal fun createMedia3PreviewExtractor(
    context: Context,
    videoUri: Uri,
    previewShortSidePx: Int,
    mediaCodecSelector: MediaCodecSelector,
): Media3FrameExtractor =
    Media3FrameExtractor
        .Builder(context, MediaItem.fromUri(videoUri))
        .setEffects(listOf<Effect>(Presentation.createForShortSide(previewShortSidePx)))
        // Keyframe-accurate: a preview that keeps up beats a preview that is exact.
        .setSeekParameters(SeekParameters.CLOSEST_SYNC)
        .setMediaCodecSelector(mediaCodecSelector)
        .build()

private fun defaultPreviewSessionFactory(context: Context): PreviewSessionFactory =
    PreviewSessionFactory { videoUri, previewShortSidePx, mediaCodecSelector ->
        val extractor =
            createMedia3PreviewExtractor(
                context = context,
                videoUri = videoUri,
                previewShortSidePx = previewShortSidePx,
                mediaCodecSelector = mediaCodecSelector,
            )
        object : PreviewDecoderSession {
            override suspend fun extractFrame(positionMs: Long): Bitmap? = extractor.getFrame(positionMs).awaitFrameBitmap()

            override fun close() {
                extractor.close()
            }
        }
    }

private fun PreviewDecoderSession.closeQuietly() {
    try {
        close()
    } catch (e: Exception) {
        logPreviewWarningSafe(null, "Failed to close preview decoder session", e)
    }
}

/**
 * Await a [ListenableFuture] frame, unwrapping [ExecutionException] so [ScrubPreviewExtractor]
 * can distinguish hardware codec failures (eligible for software fallback) from cancellation.
 */
internal suspend fun ListenableFuture<Media3FrameExtractor.Frame>.awaitFrameBitmap(): Bitmap? =
    suspendCancellableCoroutine { continuation ->
        addListener(
            {
                try {
                    continuation.resume(get()?.bitmap)
                } catch (e: ExecutionException) {
                    continuation.resumeWithException(e.cause ?: e)
                } catch (e: java.util.concurrent.CancellationException) {
                    continuation.cancel(e)
                } catch (t: Throwable) {
                    continuation.resumeWithException(t)
                }
            },
            Executor { it.run() },
        )
        continuation.invokeOnCancellation { cancel(false) }
    }
