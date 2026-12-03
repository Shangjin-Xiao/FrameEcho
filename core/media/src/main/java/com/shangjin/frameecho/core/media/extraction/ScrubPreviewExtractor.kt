@file:androidx.annotation.OptIn(UnstableApi::class)

package com.shangjin.frameecho.core.media.extraction

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.inspector.FrameExtractor as Media3FrameExtractor
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine

internal interface PreviewDecoderSession : AutoCloseable {
    suspend fun extractFrame(positionMs: Long): Bitmap?
    override fun close()
}

internal fun interface PreviewSessionFactory {
    fun create(
        videoUri: Uri,
        previewShortSidePx: Int,
        mediaCodecSelector: MediaCodecSelector
    ): PreviewDecoderSession
}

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
 * hardware codec fails (for example when concurrent codec instances are exhausted while the main
 * player holds the sole hardware decoder), the session automatically falls back once to
 * [MediaCodecSelector.PREFER_SOFTWARE] for the active URI.
 *
 * Not thread-safe. Create, use and [release] from a single thread (the main thread).
 */
class ScrubPreviewExtractor internal constructor(
    private val previewShortSidePx: Int = DEFAULT_PREVIEW_SHORT_SIDE_PX,
    private val sessionFactory: PreviewSessionFactory
) {

    constructor(
        context: Context,
        previewShortSidePx: Int = DEFAULT_PREVIEW_SHORT_SIDE_PX
    ) : this(
        previewShortSidePx = previewShortSidePx,
        sessionFactory = defaultPreviewSessionFactory(context)
    )

    private var session: PreviewDecoderSession? = null
    private var preparedUri: Uri? = null
    private var activeCodecSelector: MediaCodecSelector = MediaCodecSelector.DEFAULT
    private var isWarmedUp: Boolean = false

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
        session = try {
            activeCodecSelector = MediaCodecSelector.DEFAULT
            sessionFactory.create(videoUri, previewShortSidePx, MediaCodecSelector.DEFAULT)
        } catch (_: Exception) {
            try {
                activeCodecSelector = MediaCodecSelector.PREFER_SOFTWARE
                sessionFactory.create(
                    videoUri,
                    previewShortSidePx,
                    MediaCodecSelector.PREFER_SOFTWARE
                )
            } catch (_: Exception) {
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
     * Idempotent for an already-warmed session.
     */
    suspend fun warmUp() {
        if (session == null || isWarmedUp) return
        extractWithFallback(0L)
    }

    /**
     * Extract the preview frame nearest [positionMs].
     *
     * Suspends until the frame is ready, so callers can use the completion to pace
     * requests — one extraction in flight at a time, newest target wins — instead of
     * queueing work the decoder can't keep up with.
     *
     * @return the frame, or null if this extractor has no session or extraction failed.
     */
    suspend fun frameAt(positionMs: Long): Bitmap? {
        if (session == null) return null
        return extractWithFallback(positionMs)
    }

    /** Close the decoding session, freeing its decoder and GL context. */
    fun release() {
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
        } catch (_: Exception) {
            currentSession.closeQuietly()
            if (session !== currentSession || preparedUri != uri) {
                return null
            }
            if (activeCodecSelector !== MediaCodecSelector.DEFAULT) {
                session = null
                isWarmedUp = false
                return null
            }
            val softwareSession = try {
                sessionFactory.create(
                    uri,
                    previewShortSidePx,
                    MediaCodecSelector.PREFER_SOFTWARE
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                session = null
                isWarmedUp = false
                return null
            }
            session = softwareSession
            activeCodecSelector = MediaCodecSelector.PREFER_SOFTWARE
            isWarmedUp = false
            try {
                val bitmap = softwareSession.extractFrame(positionMs)
                if (bitmap != null) {
                    isWarmedUp = true
                }
                bitmap
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                softwareSession.closeQuietly()
                if (session === softwareSession) {
                    session = null
                    isWarmedUp = false
                }
                null
            }
        }
    }
}

internal fun createMedia3PreviewExtractor(
    context: Context,
    videoUri: Uri,
    previewShortSidePx: Int,
    mediaCodecSelector: MediaCodecSelector
): Media3FrameExtractor =
    Media3FrameExtractor.Builder(context, MediaItem.fromUri(videoUri))
        .setEffects(listOf<Effect>(Presentation.createForShortSide(previewShortSidePx)))
        // Keyframe-accurate: a preview that keeps up beats a preview that is exact.
        .setSeekParameters(SeekParameters.CLOSEST_SYNC)
        .setMediaCodecSelector(mediaCodecSelector)
        .build()

private fun defaultPreviewSessionFactory(context: Context): PreviewSessionFactory =
    PreviewSessionFactory { videoUri, previewShortSidePx, mediaCodecSelector ->
        val extractor = createMedia3PreviewExtractor(
            context = context,
            videoUri = videoUri,
            previewShortSidePx = previewShortSidePx,
            mediaCodecSelector = mediaCodecSelector
        )
        object : PreviewDecoderSession {
            override suspend fun extractFrame(positionMs: Long): Bitmap? =
                extractor.getFrame(positionMs).awaitFrameBitmap()

            override fun close() {
                extractor.close()
            }
        }
    }

private fun PreviewDecoderSession.closeQuietly() {
    try {
        close()
    } catch (_: Exception) {
        // Nothing useful to do — the session is being discarded either way.
    }
}

/**
 * Await a [ListenableFuture] frame, unwrapping [ExecutionException] so [ScrubPreviewExtractor]
 * can distinguish hardware codec failures (eligible for software fallback) from cancellation.
 */
private suspend fun ListenableFuture<Media3FrameExtractor.Frame>.awaitFrameBitmap(): Bitmap? =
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
            Executor { it.run() }
        )
        continuation.invokeOnCancellation { cancel(false) }
    }
