@file:androidx.annotation.OptIn(UnstableApi::class)

package com.shangjin.frameecho.app.ui.player.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.media3.common.util.UnstableApi
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import com.shangjin.frameecho.R
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
private val whiteColor60 = Color.White.copy(alpha = 0.6f)


/**
 * Draws the scrub preview frame over the video surface.
 *
 * Its own composable so that a new preview frame — which arrives many times per drag —
 * only invalidates this leaf, and it mirrors the surface's zoom/pan so the preview lines
 * up with what it is covering.
 */
@Composable
private fun ScrubPreviewOverlay(
    preview: () -> Bitmap?,
    scale: () -> Float,
    offsetX: () -> Float,
    offsetY: () -> Float
) {
    // No isRecycled guard: preview frames are never recycled (see PlayerViewModel), and
    // checking would only paper over the race — the bitmap could be recycled between the
    // check and the draw pass that reads it.
    val bitmap = preview() ?: return
    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    Image(
        bitmap = imageBitmap,
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                scaleX = scale()
                scaleY = scale()
                translationX = offsetX()
                translationY = offsetY()
            }
    )
}

/**
 * Video surface with gesture handling (tap-to-play/pause, pinch-to-zoom, pan).
 *
 * Also renders overlays for:
 * - Export progress
 * - Video loading (sustained buffering)
 * - Tap play/pause feedback
 * - Capture flash effect
 * - Zoom level indicator + reset button
 */
@Composable
fun VideoSurface(
    exoPlayer: ExoPlayer,
    isExporting: Boolean,
    showBufferingIndicator: Boolean,
    isSliderDragging: Boolean,
    showCaptureFlash: Boolean,
    onTogglePlayPause: () -> Unit,
    onCancelExport: () -> Unit,
    /**
     * Preview frame to show instead of the live surface while scrubbing, or null.
     * A lambda so the (frequently changing) bitmap is only read inside the leaf
     * composable that draws it, rather than recomposing this whole surface.
     */
    scrubPreview: () -> Bitmap? = { null },
    modifier: Modifier = Modifier
) {
    // Zoom and pan state
    var videoScale by remember { mutableFloatStateOf(1f) }
    var videoOffsetX by remember { mutableFloatStateOf(0f) }
    var videoOffsetY by remember { mutableFloatStateOf(0f) }

    // Tap-to-play/pause visual feedback (null = hidden)
    var tapFeedbackIsPlaying by remember { mutableStateOf<Boolean?>(null) }
    var hasShownTapFeedback by remember { mutableStateOf(false) }
    var hasShownCaptureFlash by remember { mutableStateOf(showCaptureFlash) }
    if (tapFeedbackIsPlaying != null && !hasShownTapFeedback) {
        hasShownTapFeedback = true
    }
    if (showCaptureFlash && !hasShownCaptureFlash) {
        hasShownCaptureFlash = true
    }
    var lastTapTimeMs by remember { mutableLongStateOf(0L) }

    // Derive colors with copy(alpha) directly. Do NOT use remember{} for Color.copy()
    // because Color is a value class (wrapping ULong). copy() is just lightweight bitwise math.
    // Using remember forces boxing of the primitive to store it in the Compose slot table,
    // which introduces memory allocation and overhead.
    val colorScheme = MaterialTheme.colorScheme
    val scrimColor32 = colorScheme.scrim.copy(alpha = 0.32f)
    val scrimColor18 = colorScheme.scrim.copy(alpha = 0.18f)
    val inverseSurfaceColor70 = colorScheme.inverseSurface.copy(alpha = 0.7f)
    val inverseSurfaceColor60 = colorScheme.inverseSurface.copy(alpha = 0.6f)

    if (tapFeedbackIsPlaying != null) {
        LaunchedEffect(tapFeedbackIsPlaying) {
            delay(600L)
            tapFeedbackIsPlaying = null
        }
    }

    val currentOnTogglePlayPause by rememberUpdatedState(onTogglePlayPause)
    val currentExoPlayer by rememberUpdatedState(exoPlayer)

    // Reset zoom when video changes (parent re-creates this composable)
    val letterboxColorArgb = colorScheme.surfaceContainerLow.toArgb()
    Box(modifier = modifier) {
        AndroidView(
            factory = { ctx ->
                LightweightVideoSurfaceView(ctx).apply {
                    setLetterboxColor(letterboxColorArgb)
                    bindPlayer(exoPlayer)
                }
            },
            update = { view ->
                view.setLetterboxColor(letterboxColorArgb)
                view.bindPlayer(exoPlayer)
            },
            onRelease = { view ->
                view.bindPlayer(null)
            },
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val firstDown = awaitFirstDown(requireUnconsumed = false)
                        var pastTouchSlop = false
                        var isTap = true
                        var hasMultiTouch = false

                        while (true) {
                            val event = awaitPointerEvent()

                            if (event.changes.size > 1) {
                                isTap = false
                                hasMultiTouch = true
                                val zoomChange = event.calculateZoom()
                                val panChange = event.calculatePan()
                                if (zoomChange != 1f || panChange != Offset.Zero) {
                                    val newScale = (videoScale * zoomChange).coerceIn(1f, 3f)
                                    val maxOffsetX = (size.width * (newScale - 1f)) / 2f
                                    val maxOffsetY = (size.height * (newScale - 1f)) / 2f
                                    videoScale = newScale
                                    videoOffsetX =
                                        (videoOffsetX + panChange.x).coerceIn(-maxOffsetX, maxOffsetX)
                                    videoOffsetY =
                                        (videoOffsetY + panChange.y).coerceIn(-maxOffsetY, maxOffsetY)
                                    if (newScale <= 1f) {
                                        videoOffsetX = 0f
                                        videoOffsetY = 0f
                                    }
                                    event.changes.forEach { it.consume() }
                                }
                            } else {
                                val change = event.changes.first()
                                if (!pastTouchSlop) {
                                    val distance =
                                        (change.position - firstDown.position).getDistance()
                                    if (distance > viewConfiguration.touchSlop) {
                                        pastTouchSlop = true
                                        isTap = false
                                    }
                                }
                                if (videoScale > 1f) {
                                    val panChange = change.positionChange()
                                    if (panChange != Offset.Zero) {
                                        val maxOffsetX = (size.width * (videoScale - 1f)) / 2f
                                        val maxOffsetY = (size.height * (videoScale - 1f)) / 2f
                                        videoOffsetX =
                                            (videoOffsetX + panChange.x).coerceIn(-maxOffsetX, maxOffsetX)
                                        videoOffsetY =
                                            (videoOffsetY + panChange.y).coerceIn(-maxOffsetY, maxOffsetY)
                                        change.consume()
                                    }
                                }
                            }
                            if (event.changes.none { it.pressed }) {
                                break
                            }
                        }

                        // Tap gesture handling:
                        // - Not zoomed: single tap toggles play/pause
                        // - Zoomed: double-tap resets zoom to 1x
                        if (isTap && !hasMultiTouch) {
                            if (videoScale > 1f) {
                                val now = System.currentTimeMillis()
                                if (now - lastTapTimeMs < 300L) {
                                    videoScale = 1f
                                    videoOffsetX = 0f
                                    videoOffsetY = 0f
                                    lastTapTimeMs = 0L
                                } else {
                                    lastTapTimeMs = now
                                }
                            } else {
                                tapFeedbackIsPlaying = !currentExoPlayer.isPlaying
                                currentOnTogglePlayPause()
                            }
                        }
                    }
                }
                // ⚡ Bolt: Use lambda-based graphicsLayer to defer state reading to the draw phase.
                // This prevents expensive full recompositions of the VideoSurface during
                // high-frequency gesture events like panning and zooming.
                .graphicsLayer {
                    scaleX = videoScale
                    scaleY = videoScale
                    translationX = videoOffsetX
                    translationY = videoOffsetY
                }
        )

        // Scrub preview: while the finger is moving, the frame under it is decoded by a
        // separate extractor and drawn here, so the playback decoder is left alone. The
        // real surface takes over once the drag settles and the exact seek has rendered.
        ScrubPreviewOverlay(
            preview = scrubPreview,
            scale = { videoScale },
            offsetX = { videoOffsetX },
            offsetY = { videoOffsetY }
        )

        // Loading/exporting overlay
        if (isExporting) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(scrimColor32)
                    .pointerInput(Unit) { detectTapGestures { } },
                contentAlignment = Alignment.Center
            ) {
                ElevatedCard(shape = RoundedCornerShape(28.dp)) {
                    Column(
                        modifier = Modifier.padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        val exportLoadingLabel = stringResource(R.string.exporting)
                        CircularProgressIndicator(
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.semantics { contentDescription = exportLoadingLabel }
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = stringResource(R.string.exporting),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        TextButton(onClick = onCancelExport) {
                            Text(stringResource(R.string.cancel))
                        }
                    }
                }
            }
        }

        // Video loading indicator (only for sustained buffering, not brief seeks)
        if (showBufferingIndicator && !isExporting && !isSliderDragging) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(scrimColor18)
                    .pointerInput(Unit) { detectTapGestures { } },
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    val bufferingLabel = stringResource(R.string.video_loading)
                    CircularProgressIndicator(
                        modifier = Modifier
                            .size(40.dp)
                            .semantics { contentDescription = bufferingLabel },
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 3.dp
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = inverseSurfaceColor70
                    ) {
                        Text(
                            text = stringResource(R.string.video_loading),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.inverseOnSurface,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }

        // Tap-to-play/pause visual feedback overlay
        if (hasShownTapFeedback) {
            AnimatedVisibility(
                visible = tapFeedbackIsPlaying != null,
                enter = fadeIn() + scaleIn(initialScale = 0.7f),
                exit = fadeOut() + scaleOut(targetScale = 0.7f),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = inverseSurfaceColor60,
                    modifier = Modifier.size(72.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (tapFeedbackIsPlaying == true)
                                Icons.Default.PlayArrow else Icons.Default.Pause,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.inverseOnSurface,
                            modifier = Modifier.size(40.dp)
                        )
                    }
                }
            }
        }

        // Capture flash overlay (camera shutter effect)
        if (hasShownCaptureFlash) {
            AnimatedVisibility(
                visible = showCaptureFlash,
                enter = fadeIn(animationSpec = tween(50)),
                exit = fadeOut(animationSpec = tween(200)),
                modifier = Modifier.fillMaxSize()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(whiteColor60)
                )
            }
        }

        // Zoom level indicator + reset button (visible when zoomed in)
        if (videoScale > 1.05f) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = inverseSurfaceColor70
                ) {
                    Text(
                        text = "\u00d7${"%.1f".format(videoScale)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.inverseOnSurface,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = inverseSurfaceColor70,
                    onClick = {
                        videoScale = 1f
                        videoOffsetX = 0f
                        videoOffsetY = 0f
                    }
                ) {
                    Text(
                        text = stringResource(R.string.zoom_reset),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.inverseOnSurface,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
}

/**
 * 专为 FrameEcho 定制的极简视频渲染容器：
 * 仅包含 1 个居中自适应宽高比的 [SurfaceView] 与首帧快门遮罩 [shutterView]，
 * 完全省去 Media3 `PlayerView` 构造函数中 40+ 个控制器/字幕/广告/列表 XML 视图的布局膨胀开销。
 */
private class LightweightVideoSurfaceView(context: Context) : FrameLayout(context) {

    private val surfaceView = SurfaceView(context)
    private val shutterView = View(context).apply {
        setBackgroundColor(AndroidColor.BLACK)
    }

    private var boundPlayer: ExoPlayer? = null
    private var videoAspectRatio: Float = 0f
    private var letterboxColorArgb: Int = AndroidColor.BLACK

    private val playerListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            updateAspectRatio(videoSize)
        }

        override fun onRenderedFirstFrame() {
            shutterView.visibility = View.GONE
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                shutterView.visibility = View.VISIBLE
            }
        }
    }

    init {
        val matchCenterParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER)
        addView(surfaceView, matchCenterParams)
        addView(shutterView, matchCenterParams)
        isClickable = false
        isFocusable = false
    }

    fun bindPlayer(player: ExoPlayer?) {
        if (boundPlayer === player) return
        boundPlayer?.let { old ->
            old.removeListener(playerListener)
            old.clearVideoSurfaceView(surfaceView)
        }
        boundPlayer = player
        if (player != null) {
            shutterView.visibility = View.VISIBLE
            player.addListener(playerListener)
            player.setVideoSurfaceView(surfaceView)
            updateAspectRatio(player.videoSize)
        } else {
            videoAspectRatio = 0f
        }
    }

    fun setLetterboxColor(argb: Int) {
        if (letterboxColorArgb != argb) {
            letterboxColorArgb = argb
            if (videoAspectRatio > 0f) {
                setBackgroundColor(argb)
            }
        }
    }

    private fun updateAspectRatio(videoSize: VideoSize) {
        val nextRatio = if (videoSize.width > 0 && videoSize.height > 0) {
            (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
        } else {
            0f
        }
        if (abs(nextRatio - videoAspectRatio) > 0.001f) {
            videoAspectRatio = nextRatio
            if (nextRatio > 0f) {
                setBackgroundColor(letterboxColorArgb)
            } else {
                background = null
            }
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val containerWidth = measuredWidth
        val containerHeight = measuredHeight
        val ratio = videoAspectRatio
        if (ratio <= 0f || containerWidth <= 0 || containerHeight <= 0) return

        val containerRatio = containerWidth.toFloat() / containerHeight.toFloat()
        val targetWidth: Int
        val targetHeight: Int
        if (containerRatio > ratio) {
            targetHeight = containerHeight
            targetWidth = (containerHeight * ratio).roundToInt().coerceAtMost(containerWidth)
        } else {
            targetWidth = containerWidth
            targetHeight = (containerWidth / ratio).roundToInt().coerceAtMost(containerHeight)
        }
        val childWidthSpec = MeasureSpec.makeMeasureSpec(targetWidth, MeasureSpec.EXACTLY)
        val childHeightSpec = MeasureSpec.makeMeasureSpec(targetHeight, MeasureSpec.EXACTLY)
        surfaceView.measure(childWidthSpec, childHeightSpec)
        shutterView.measure(childWidthSpec, childHeightSpec)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        boundPlayer?.let { active ->
            active.removeListener(playerListener)
            active.clearVideoSurfaceView(surfaceView)
        }
        boundPlayer = null
    }
}
