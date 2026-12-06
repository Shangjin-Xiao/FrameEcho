package com.shangjin.frameecho.app.ui.components

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MotionPhotosOff
import androidx.compose.material.icons.filled.MotionPhotosOn
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material.icons.outlined.Info
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorGroup
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.graphics.vector.toPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.shangjin.frameecho.app.StartupProcessCache
import kotlinx.coroutines.delay

/**
 * 将单色 Material [ImageVector] 转换为进程内缓存的原生 [Path] 并直接在窗口 Canvas 上绘制：
 * 省去 Compose `VectorPainter` 为每个首屏图标分配离屏 `DrawCache` Bitmap 与二次光栅化的冷启动开销。
 */
internal fun obtainCachedVectorPath(imageVector: ImageVector): Path {
    StartupProcessCache.getVectorPath(imageVector)?.let { return it }
    val combined = Path()
    var assignedFillType = false

    fun appendGroup(group: VectorGroup) {
        for (i in 0 until group.size) {
            when (val node = group[i]) {
                is VectorPath -> {
                    val subPath = node.pathData.toPath()
                    if (!assignedFillType) {
                        combined.fillType = if (node.pathFillType == PathFillType.EvenOdd) {
                            PathFillType.EvenOdd
                        } else {
                            PathFillType.NonZero
                        }
                        assignedFillType = true
                    }
                    combined.addPath(subPath)
                }
                is VectorGroup -> appendGroup(node)
            }
        }
    }

    appendGroup(imageVector.root)
    StartupProcessCache.putVectorPath(imageVector, combined)
    return combined
}

/**
 * 在外部视频冷启动 I/O 线程并行预解析播放页顶栏与底栏所需的 Material 矢量图标，
 * 避免首帧组合期间在主线程同步反射加载 `material-icons-extended` 类并构建路径。
 */
internal fun prewarmPlayerBarVectorIcons() {
    obtainCachedVectorPath(Icons.Filled.VideoFile)
    obtainCachedVectorPath(Icons.Default.Settings)
    obtainCachedVectorPath(Icons.AutoMirrored.Filled.VolumeUp)
    obtainCachedVectorPath(Icons.AutoMirrored.Filled.VolumeOff)
    obtainCachedVectorPath(Icons.Default.MotionPhotosOn)
    obtainCachedVectorPath(Icons.Default.MotionPhotosOff)
    obtainCachedVectorPath(Icons.Filled.Info)
    obtainCachedVectorPath(Icons.Outlined.Info)
    obtainCachedVectorPath(Icons.Default.CameraAlt)
}

/**
 * 单节点轻量操作图标按钮（合并点击、按压态高亮、长按提示气泡、无障碍语义与矢量直绘）：
 * 相比 `TooltipWrapper + IconButton + Icon` 三层嵌套结构，省去 2 层 LayoutNode、
 * `AndroidRippleNode` 监听协程、`MutableSharedFlow` 与离屏 `DrawCache` Bitmap。
 */
@Composable
internal fun DirectActionIconButton(
    label: String,
    imageVector: ImageVector,
    tint: Color,
    colorScheme: ColorScheme,
    typography: Typography,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconSize: Dp = 24.dp,
    pressCornerRadius: Dp? = null
) {
    var showTooltip by remember { mutableStateOf(false) }
    var isPressed by remember { mutableStateOf(false) }
    val currentOnClick by rememberUpdatedState(onClick)
    val cachedPath = remember(imageVector) { obtainCachedVectorPath(imageVector) }

    if (showTooltip) {
        LaunchedEffect(label) {
            delay(1_500L)
            showTooltip = false
        }
    }

    Box(
        modifier = modifier
            .semantics {
                role = Role.Button
                contentDescription = label
                this.onClick(label = label) {
                    currentOnClick()
                    true
                }
                onLongClick(label = label) {
                    showTooltip = true
                    true
                }
            }
            .pointerInput(label) {
                detectTapGestures(
                    onPress = {
                        isPressed = true
                        try {
                            tryAwaitRelease()
                        } finally {
                            isPressed = false
                        }
                    },
                    onTap = { currentOnClick() },
                    onLongPress = { showTooltip = true }
                )
            }
            .drawBehind {
                if (isPressed) {
                    val overlayColor = tint.copy(alpha = 0.12f)
                    if (pressCornerRadius != null) {
                        val cr = pressCornerRadius.toPx()
                        drawRoundRect(
                            color = overlayColor,
                            cornerRadius = CornerRadius(cr, cr)
                        )
                    } else {
                        drawCircle(
                            color = overlayColor,
                            radius = 20.dp.toPx()
                        )
                    }
                }
                val iconPx = iconSize.toPx()
                val dx = (size.width - iconPx) * 0.5f
                val dy = (size.height - iconPx) * 0.5f
                val sx = iconPx / imageVector.viewportWidth
                val sy = iconPx / imageVector.viewportHeight
                withTransform({
                    translate(left = dx, top = dy)
                    scale(scaleX = sx, scaleY = sy, pivot = Offset.Zero)
                }) {
                    drawPath(path = cachedPath, color = tint)
                }
            }
    ) {
        if (showTooltip) {
            Popup(
                alignment = Alignment.TopCenter,
                offset = IntOffset(0, -96),
                onDismissRequest = { showTooltip = false },
                properties = PopupProperties(focusable = false)
            ) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = colorScheme.inverseSurface,
                    tonalElevation = 3.dp,
                    shadowElevation = 2.dp
                ) {
                    BasicText(
                        text = label,
                        style = typography.bodySmall.copy(color = colorScheme.inverseOnSurface),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
}
