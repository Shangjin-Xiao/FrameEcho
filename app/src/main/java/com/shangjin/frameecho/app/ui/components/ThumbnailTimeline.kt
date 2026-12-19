package com.shangjin.frameecho.app.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.shangjin.frameecho.R
import com.shangjin.frameecho.core.common.FileUtils
import kotlinx.coroutines.flow.collectLatest
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val ThumbnailCornerRadius = 4.dp
private val ThumbnailShape = RoundedCornerShape(ThumbnailCornerRadius)
private val ThumbnailSelectedBorderWidth = 2.dp
private val ThumbnailUnselectedBorderWidth = 1.dp

internal fun formatThumbnailSeekDescription(
    index: Int,
    thumbnailCount: Int,
    durationMs: Long,
    seekToTimeTemplate: String,
    seekToIndexTemplate: String,
): String {
    if (durationMs > 0L && thumbnailCount > 0) {
        val fraction =
            if (thumbnailCount > 1) {
                index.toFloat() / (thumbnailCount - 1).toFloat()
            } else {
                0f
            }
        val timestampMs = (durationMs * fraction).toLong().coerceIn(0L, durationMs)
        return String.format(Locale.getDefault(), seekToTimeTemplate, FileUtils.formatDuration(timestampMs))
    }
    return String.format(Locale.getDefault(), seekToIndexTemplate, index + 1)
}

/**
 * Lazy-loaded thumbnail timeline strip using LazyRow.
 *
 * Each thumbnail is loaded on demand when it becomes visible.
 * Resolution is downscaled (120px wide) to ensure silky-smooth scrolling.
 * Thumbnails span the full video duration for stability.
 * Auto-scroll smoothly follows the playback position.
 */
@Composable
fun ThumbnailTimeline(
    thumbnailCount: Int,
    /** Playback position as a 0..1 fraction. A lambda so the state read stays in this composable. */
    currentPositionFraction: () -> Float,
    getThumbnail: (index: Int) -> Bitmap?,
    requestThumbnail: (index: Int) -> Unit,
    onThumbnailClick: (index: Int) -> Unit,
    modifier: Modifier = Modifier,
    /** True while the user is dragging the seek bar — auto-scroll then follows without animating. */
    isScrubbing: Boolean = false,
    /** Total video duration in milliseconds, used for accessible timestamp labels. */
    durationMs: Long = 0L,
) {
    val listState = rememberLazyListState()
    val fractionProvider by rememberUpdatedState(currentPositionFraction)
    // Keep selectedIndexState as State<Int> without reading .value during composition so
    // crossing thumbnail slots never invalidates ThumbnailTimeline or recreates LazyRow's provider.
    val selectedIndexState =
        remember(thumbnailCount) {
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

    // Use rememberUpdatedState to ensure the latest lambdas are used
    // without triggering recomposition of the items block.
    Box(modifier = modifier) {
        ThumbnailTimelineList(
            thumbnailCount = thumbnailCount,
            selectedIndexState = selectedIndexState,
            listState = listState,
            getThumbnail = getThumbnail,
            requestThumbnail = requestThumbnail,
            onThumbnailClick = onThumbnailClick,
            durationMs = durationMs,
        )

        // Auto-scroll to follow playback position smoothly.
        // Uses animateScrollToItem for natural visual movement, except while scrubbing:
        // a drag changes the target many times a second, so animating would mean starting
        // and cancelling a scroll animation per pointer event.
        LaunchedEffect(selectedIndexState, thumbnailCount, isScrubbing) {
            if (thumbnailCount <= 0) return@LaunchedEffect
            snapshotFlow { selectedIndexState.value }.collectLatest { targetIndex ->
                if (!listState.isScrollInProgress) {
                    // Center the target in the viewport by computing an offset
                    val viewportWidth = listState.layoutInfo.viewportSize.width
                    val itemWidth =
                        listState.layoutInfo.visibleItemsInfo
                            .firstOrNull()
                            ?.size ?: 0
                    val offset =
                        if (itemWidth > 0) {
                            ((viewportWidth - itemWidth) / 2).coerceAtLeast(0)
                        } else {
                            0
                        }
                    val currentIndex = listState.firstVisibleItemIndex
                    if (isScrubbing || abs(targetIndex - currentIndex) <= 1) {
                        listState.scrollToItem(targetIndex.coerceAtLeast(0), -offset)
                    } else {
                        listState.animateScrollToItem(targetIndex.coerceAtLeast(0), -offset)
                    }
                }
            }
        }
    }
}

@Composable
private fun ThumbnailTimelineList(
    thumbnailCount: Int,
    selectedIndexState: State<Int>,
    listState: androidx.compose.foundation.lazy.LazyListState,
    getThumbnail: (index: Int) -> Bitmap?,
    requestThumbnail: (index: Int) -> Unit,
    onThumbnailClick: (index: Int) -> Unit,
    durationMs: Long,
) {
    val currentRequestThumbnail by rememberUpdatedState(requestThumbnail)
    val currentOnThumbnailClick by rememberUpdatedState(onThumbnailClick)
    val currentGetThumbnail by rememberUpdatedState(getThumbnail)
    val seekToTimeTemplate = stringResource(R.string.timeline_thumbnail_seek_to_time)
    val seekToIndexTemplate = stringResource(R.string.timeline_thumbnail_seek_to_index)

    LazyRow(
        state = listState,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(
            count = thumbnailCount,
            key = { it },
        ) { index ->
            // Wrap the lambdas in remember to provide stable instances to ThumbnailItem.
            // These will only be recreated if the index changes (which it doesn't for a given item).
            val requestLoad =
                remember(index) {
                    { currentRequestThumbnail(index) }
                }
            val onClick =
                remember(index) {
                    { currentOnThumbnailClick(index) }
                }
            val isSelectedState =
                remember(index, selectedIndexState) {
                    derivedStateOf { selectedIndexState.value == index }
                }
            val isSelected =
                remember(isSelectedState) {
                    { isSelectedState.value }
                }
            val itemDescription =
                remember(index, thumbnailCount, durationMs, seekToTimeTemplate, seekToIndexTemplate) {
                    formatThumbnailSeekDescription(
                        index = index,
                        thumbnailCount = thumbnailCount,
                        durationMs = durationMs,
                        seekToTimeTemplate = seekToTimeTemplate,
                        seekToIndexTemplate = seekToIndexTemplate,
                    )
                }

            ThumbnailItem(
                index = index,
                bitmap = currentGetThumbnail(index),
                isSelected = isSelected,
                contentDescription = itemDescription,
                requestLoad = requestLoad,
                onClick = onClick,
            )
        }
    }
}

@Composable
private fun ThumbnailItem(
    index: Int,
    bitmap: Bitmap?,
    isSelected: () -> Boolean,
    contentDescription: String,
    requestLoad: () -> Unit,
    onClick: () -> Unit,
) {
    // Request loading when this item becomes visible
    LaunchedEffect(index) {
        requestLoad()
    }

    val selectedBorderColor = MaterialTheme.colorScheme.primary
    val unselectedBorderColor = MaterialTheme.colorScheme.outline

    Box(
        modifier =
            Modifier
                .width(60.dp)
                .height(48.dp)
                .clip(ThumbnailShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .drawWithCache {
                    val maxHalfDimension = ceil(size.minDimension / 2f)
                    val clampedCornerRadiusPx = min(ThumbnailCornerRadius.toPx(), size.minDimension / 2f)

                    val selectedStrokeWidthPx = min(ceil(ThumbnailSelectedBorderWidth.toPx()), maxHalfDimension)
                    val selectedHalfStroke = selectedStrokeWidthPx / 2f
                    val selectedTopLeft = Offset(selectedHalfStroke, selectedHalfStroke)
                    val selectedBorderSize =
                        Size(
                            size.width - selectedStrokeWidthPx,
                            size.height - selectedStrokeWidthPx,
                        )
                    val selectedCornerRadius = CornerRadius(max(0f, clampedCornerRadiusPx - selectedHalfStroke))
                    val selectedStroke = Stroke(width = selectedStrokeWidthPx)

                    val unselectedStrokeWidthPx = min(ceil(ThumbnailUnselectedBorderWidth.toPx()), maxHalfDimension)
                    val unselectedHalfStroke = unselectedStrokeWidthPx / 2f
                    val unselectedTopLeft = Offset(unselectedHalfStroke, unselectedHalfStroke)
                    val unselectedBorderSize =
                        Size(
                            size.width - unselectedStrokeWidthPx,
                            size.height - unselectedStrokeWidthPx,
                        )
                    val unselectedCornerRadius = CornerRadius(max(0f, clampedCornerRadiusPx - unselectedHalfStroke))
                    val unselectedStroke = Stroke(width = unselectedStrokeWidthPx)

                    onDrawWithContent {
                        drawContent()
                        if (isSelected()) {
                            drawRoundRect(
                                color = selectedBorderColor,
                                topLeft = selectedTopLeft,
                                size = selectedBorderSize,
                                cornerRadius = selectedCornerRadius,
                                style = selectedStroke,
                            )
                        } else {
                            drawRoundRect(
                                color = unselectedBorderColor,
                                topLeft = unselectedTopLeft,
                                size = unselectedBorderSize,
                                cornerRadius = unselectedCornerRadius,
                                style = unselectedStroke,
                            )
                        }
                    }
                }.semantics {
                    this.contentDescription = contentDescription
                    this.selected = isSelected()
                }.clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null && !bitmap.isRecycled) {
            val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
            Image(
                bitmap = imageBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier =
                    Modifier
                        .width(60.dp)
                        .height(48.dp),
            )
        } else {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 1.5.dp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
            )
        }
    }
}
