package com.shangjin.frameecho.app.ui

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.shangjin.frameecho.R
import com.shangjin.frameecho.app.StartupProcessCache
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 桌面图标冷启动（`ACTION_MAIN` 空状态主页）专用零膨胀原生首屏视图。
 *
 * - 零 `AndroidComposeView` / `WindowRecomposer` / `ExoPlayer` / `TextView` / `StaticLayout` JNI 阻塞；
 * - 直接使用原生浮点矢量指令与单遍 Canvas 绘制顶栏、圆角英雄徽章、Material 图标与居中多行文本，挂载 3 个真实可交互无障碍热区；
 * - 严格对齐 Material 3 动态配色（Android 12+ 系统色板令牌与深浅色回退方案）、按压态视觉反馈、长按 Tooltip 与系统栏 Insets；
 * - 用户点击“选择视频”、点击“关于”或收到外部视频 Intent 时，由 `MainActivity` 无缝切换至完整 Compose 宿主。
 */
internal class EmptyHomeNativeView(
    context: Context,
    private val onSelectVideo: () -> Unit,
    private val onNavigateToAbout: () -> Unit
) : ViewGroup(context) {

    private val topSelectTarget = HitTargetView(context).apply {
        setOnClickListener { onSelectVideo() }
    }
    private val topAboutTarget = HitTargetView(context).apply {
        setOnClickListener { onNavigateToAbout() }
    }
    private val pillSelectTarget = HitTargetView(context).apply {
        setOnClickListener { onSelectVideo() }
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT
        textAlign = Paint.Align.CENTER
    }
    private val headlinePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT
        textAlign = Paint.Align.CENTER
    }
    private val hintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT
        textAlign = Paint.Align.CENTER
    }
    private val buttonTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = MEDIUM_TYPEFACE
        letterSpacing = 0.1f / 14f
    }

    private val tempRect = RectF()
    private val iconMatrix = Matrix()
    private val topVideoIconPath = Path()
    private val topInfoIconPath = Path()
    private val heroVideoIconPath = Path()
    private val pillVideoIconPath = Path()

    private var bgColor: Int = 0
    private var surfaceColor: Int = 0
    private var onSurfaceColor: Int = 0
    private var onSurfaceVariantColor: Int = 0
    private var secondaryContainerColor: Int = 0
    private var onSecondaryContainerColor: Int = 0
    private var topPressOverlayColor: Int = 0
    private var pillPressOverlayColor: Int = 0

    private var appTitleText: String = ""
    private var selectVideoText: String = ""
    private var noVideoText: String = ""
    private var hintText: String = ""
    private var wrappedHintLines: List<String> = emptyList()

    private var statusBarInsetPx: Int = 0
    private var navBarInsetPx: Int = 0

    private var cachedLayoutWidth: Int = -1
    private var cachedLayoutHeight: Int = -1
    private var topBarBottomPx: Float = 0f
    private var titleBaselineY: Float = 0f
    private var ellipsizedTitle: String = ""
    private val badgeRect = RectF()
    private var headlineBaselineY: Float = 0f
    private var hintFirstBaselineY: Float = 0f
    private var hintLineStepPx: Float = 0f
    private val pillRect = RectF()
    private var pillTextX: Float = 0f
    private var pillTextBaselineY: Float = 0f

    init {
        setWillNotDraw(false)
        addView(topSelectTarget)
        addView(topAboutTarget)
        addView(pillSelectTarget)

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            if (top != statusBarInsetPx || bottom != navBarInsetPx) {
                statusBarInsetPx = top
                navBarInsetPx = bottom
                cachedLayoutWidth = -1
                requestLayout()
                invalidate()
            }
            insets
        }

        applyThemeAndStrings(resources.configuration)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyThemeAndStrings(newConfig)
        cachedLayoutWidth = -1
        requestLayout()
        invalidate()
    }

    private fun applyThemeAndStrings(config: Configuration) {
        val dm = resources.displayMetrics
        val scaledDensity = config.fontScale.coerceAtLeast(0.5f) * dm.density
        titlePaint.textSize = 22f * scaledDensity
        headlinePaint.textSize = 24f * scaledDensity
        hintPaint.textSize = 14f * scaledDensity
        buttonTextPaint.textSize = 14f * scaledDensity

        val isDark =
            (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        resolveHomePalette(isDark)

        titlePaint.color = onSurfaceColor
        headlinePaint.color = onSurfaceColor
        hintPaint.color = onSurfaceVariantColor
        buttonTextPaint.color = onSecondaryContainerColor

        val res = context.resources
        appTitleText = res.getString(R.string.app_name)
        selectVideoText = res.getString(R.string.select_video)
        val aboutText = res.getString(R.string.about)
        noVideoText = res.getString(R.string.no_video_selected)
        hintText = res.getString(R.string.select_video_hint)

        topSelectTarget.contentDescription = selectVideoText
        topSelectTarget.tooltipText = selectVideoText

        topAboutTarget.contentDescription = aboutText
        topAboutTarget.tooltipText = aboutText

        pillSelectTarget.contentDescription = selectVideoText

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            (context as? Activity)?.window?.let { window ->
                @Suppress("DEPRECATION")
                if (window.statusBarColor != surfaceColor) {
                    window.statusBarColor = surfaceColor
                }
            }
        }
    }

    private fun resolveHomePalette(isDark: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (isDark) {
                bgColor = context.getColor(android.R.color.system_surface_dark)
                surfaceColor = bgColor
                onSurfaceColor = context.getColor(android.R.color.system_on_surface_dark)
                onSurfaceVariantColor = context.getColor(android.R.color.system_on_surface_variant_dark)
                secondaryContainerColor = context.getColor(android.R.color.system_secondary_container_dark)
                onSecondaryContainerColor = context.getColor(android.R.color.system_on_secondary_container_dark)
            } else {
                bgColor = context.getColor(android.R.color.system_surface_light)
                surfaceColor = bgColor
                onSurfaceColor = context.getColor(android.R.color.system_on_surface_light)
                onSurfaceVariantColor = context.getColor(android.R.color.system_on_surface_variant_light)
                secondaryContainerColor = context.getColor(android.R.color.system_secondary_container_light)
                onSecondaryContainerColor = context.getColor(android.R.color.system_on_secondary_container_light)
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (isDark) {
                bgColor = context.getColor(android.R.color.system_neutral1_900)
                surfaceColor = bgColor
                onSurfaceColor = context.getColor(android.R.color.system_neutral1_100)
                onSurfaceVariantColor = context.getColor(android.R.color.system_neutral2_200)
                secondaryContainerColor = context.getColor(android.R.color.system_accent2_700)
                onSecondaryContainerColor = context.getColor(android.R.color.system_accent2_100)
            } else {
                bgColor = context.getColor(android.R.color.system_neutral1_10)
                surfaceColor = bgColor
                onSurfaceColor = context.getColor(android.R.color.system_neutral1_900)
                onSurfaceVariantColor = context.getColor(android.R.color.system_neutral2_700)
                secondaryContainerColor = context.getColor(android.R.color.system_accent2_100)
                onSecondaryContainerColor = context.getColor(android.R.color.system_accent2_900)
            }
        } else if (isDark) {
            bgColor = 0xFF121318.toInt()
            surfaceColor = 0xFF121318.toInt()
            onSurfaceColor = 0xFFE3E2E6.toInt()
            onSurfaceVariantColor = 0xFFC4C6D0.toInt()
            secondaryContainerColor = 0xFF3E4759.toInt()
            onSecondaryContainerColor = 0xFFDAE2F9.toInt()
        } else {
            bgColor = 0xFFFAF9FD.toInt()
            surfaceColor = 0xFFFAF9FD.toInt()
            onSurfaceColor = 0xFF1A1B20.toInt()
            onSurfaceVariantColor = 0xFF44474E.toInt()
            secondaryContainerColor = 0xFFDAE2F9.toInt()
            onSecondaryContainerColor = 0xFF131C2C.toInt()
        }
        topPressOverlayColor = withAlpha(onSurfaceVariantColor, 0.12f)
        pillPressOverlayColor = withAlpha(onSecondaryContainerColor, 0.12f)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        computeGeometryIfNeeded(w, h)

        val actionPx = dpInt(48f)
        val exactActionSpec = MeasureSpec.makeMeasureSpec(actionPx, MeasureSpec.EXACTLY)
        topSelectTarget.measure(exactActionSpec, exactActionSpec)
        topAboutTarget.measure(exactActionSpec, exactActionSpec)
        pillSelectTarget.measure(
            MeasureSpec.makeMeasureSpec(pillRect.width().roundToInt(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(pillRect.height().roundToInt(), MeasureSpec.EXACTLY)
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        computeGeometryIfNeeded(w, h)

        val actionPx = dpInt(48f)
        val barContentTop = statusBarInsetPx + ((dpInt(64f) - actionPx) shr 1)
        val rightEdge = w - dpInt(4f)
        val aboutLeft = rightEdge - actionPx
        val selectLeft = aboutLeft - actionPx

        topSelectTarget.layout(selectLeft, barContentTop, selectLeft + actionPx, barContentTop + actionPx)
        topAboutTarget.layout(aboutLeft, barContentTop, rightEdge, barContentTop + actionPx)
        pillSelectTarget.layout(
            pillRect.left.roundToInt(),
            pillRect.top.roundToInt(),
            pillRect.right.roundToInt(),
            pillRect.bottom.roundToInt()
        )
    }

    private fun computeGeometryIfNeeded(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (w == cachedLayoutWidth && h == cachedLayoutHeight) return
        cachedLayoutWidth = w
        cachedLayoutHeight = h

        val density = resources.displayMetrics.density
        val barHeight = 64f * density
        topBarBottomPx = statusBarInsetPx + barHeight

        val titleFm = titlePaint.fontMetrics
        val barCenterY = statusBarInsetPx + barHeight * 0.5f
        titleBaselineY = barCenterY - (titleFm.ascent + titleFm.descent) * 0.5f
        val maxTitleWidth = (w - 220f * density).coerceAtLeast(64f)
        ellipsizedTitle = if (titlePaint.measureText(appTitleText) <= maxTitleWidth) {
            appTitleText
        } else {
            TextUtils.ellipsize(appTitleText, titlePaint, maxTitleWidth, TextUtils.TruncateAt.END).toString()
        }

        val videoBasePath = StartupProcessCache.getOrCreateNativePath(KEY_PATH_VIDEO_FILE, ::buildVideoFilePath)
        val infoBasePath = StartupProcessCache.getOrCreateNativePath(KEY_PATH_INFO_OUTLINED, ::buildInfoOutlinedPath)

        val actionPx = 48f * density
        val rightEdge = w - 4f * density
        val aboutCenterX = rightEdge - actionPx * 0.5f
        val selectCenterX = rightEdge - actionPx * 1.5f
        buildScaledIconPath(videoBasePath, 24f * density, selectCenterX, barCenterY, topVideoIconPath)
        buildScaledIconPath(infoBasePath, 24f * density, aboutCenterX, barCenterY, topInfoIconPath)

        val contentPadding = 32f * density
        val maxTextWidth = max(64f, w - contentPadding * 2f)
        val badgeSize = 96f * density
        val gap24 = 24f * density
        val gap8 = 8f * density
        val pillHeight = 40f * density

        val headlineFm = headlinePaint.fontMetrics
        val headlineHeight = headlineFm.descent - headlineFm.ascent

        val hintFm = hintPaint.fontMetrics
        val singleHintHeight = hintFm.descent - hintFm.ascent
        hintLineStepPx = max(singleHintHeight, 20f * density)
        wrappedHintLines = wrapLinesFast(hintText, hintPaint, maxTextWidth)
        val hintTotalHeight = wrappedHintLines.size * hintLineStepPx

        val totalColumnHeight =
            badgeSize + gap24 + headlineHeight + gap8 + hintTotalHeight + gap24 + pillHeight
        val bodyTop = topBarBottomPx
        val bodyBottom = (h - navBarInsetPx).toFloat().coerceAtLeast(bodyTop)
        val startY = bodyTop + ((bodyBottom - bodyTop - totalColumnHeight) * 0.5f)

        val centerX = w * 0.5f
        badgeRect.set(
            centerX - badgeSize * 0.5f,
            startY,
            centerX + badgeSize * 0.5f,
            startY + badgeSize
        )
        buildScaledIconPath(videoBasePath, 48f * density, centerX, badgeRect.centerY(), heroVideoIconPath)

        val headlineTop = badgeRect.bottom + gap24
        headlineBaselineY = headlineTop - headlineFm.ascent

        val hintTop = headlineTop + headlineHeight + gap8
        hintFirstBaselineY = hintTop - hintFm.ascent

        val pillTop = hintTop + hintTotalHeight + gap24
        val pillIconPx = 18f * density
        val pillIconGap = 8f * density
        val pillHorizontalPad = 24f * density
        val labelWidth = buttonTextPaint.measureText(selectVideoText)
        val innerWidth = pillIconPx + pillIconGap + labelWidth
        val pillWidth = max(64f * density, innerWidth + pillHorizontalPad * 2f)

        pillRect.set(
            centerX - pillWidth * 0.5f,
            pillTop,
            centerX + pillWidth * 0.5f,
            pillTop + pillHeight
        )
        val innerStartX = centerX - innerWidth * 0.5f
        buildScaledIconPath(
            videoBasePath,
            pillIconPx,
            innerStartX + pillIconPx * 0.5f,
            pillRect.centerY(),
            pillVideoIconPath
        )
        pillTextX = innerStartX + pillIconPx + pillIconGap
        val btnFm = buttonTextPaint.fontMetrics
        pillTextBaselineY = pillRect.centerY() - (btnFm.ascent + btnFm.descent) * 0.5f
    }

    private fun wrapLinesFast(text: String, paint: TextPaint, maxWidth: Float): List<String> {
        if (text.isEmpty()) return emptyList()
        if (paint.measureText(text) <= maxWidth) return listOf(text)
        val lines = ArrayList<String>(3)
        var start = 0
        val len = text.length
        while (start < len) {
            val count = paint.breakText(text, start, len, true, maxWidth, null)
            if (count <= 0) break
            var end = start + count
            if (end < len && text[end] != ' ' && text[end] != '\n') {
                val lastSpace = text.lastIndexOf(' ', end - 1)
                if (lastSpace > start) {
                    end = lastSpace
                }
            }
            lines.add(text.substring(start, end).trim())
            start = end
            while (start < len && text[start] == ' ') start++
        }
        return lines
    }

    private fun buildScaledIconPath(
        source: Path,
        targetSizePx: Float,
        centerX: Float,
        centerY: Float,
        outPath: Path
    ) {
        val scale = targetSizePx / 24f
        iconMatrix.reset()
        iconMatrix.postScale(scale, scale)
        iconMatrix.postTranslate(centerX - targetSizePx * 0.5f, centerY - targetSizePx * 0.5f)
        outPath.set(source)
        outPath.transform(iconMatrix)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val density = resources.displayMetrics.density
        val centerX = w * 0.5f

        // 单遍全屏底色填充（配合 windowBackground=@null 彻底消除 DecorView 双重全屏绘制）
        canvas.drawColor(bgColor)
        if (surfaceColor != bgColor) {
            fillPaint.color = surfaceColor
            canvas.drawRect(0f, 0f, w, topBarBottomPx, fillPaint)
        }

        // 顶栏标题与操作图标
        canvas.drawText(ellipsizedTitle, centerX, titleBaselineY, titlePaint)
        if (topSelectTarget.isPressed) {
            fillPaint.color = topPressOverlayColor
            canvas.drawCircle(
                (topSelectTarget.left + topSelectTarget.right) * 0.5f,
                (topSelectTarget.top + topSelectTarget.bottom) * 0.5f,
                20f * density,
                fillPaint
            )
        }
        if (topAboutTarget.isPressed) {
            fillPaint.color = topPressOverlayColor
            canvas.drawCircle(
                (topAboutTarget.left + topAboutTarget.right) * 0.5f,
                (topAboutTarget.top + topAboutTarget.bottom) * 0.5f,
                20f * density,
                fillPaint
            )
        }
        fillPaint.color = onSurfaceVariantColor
        canvas.drawPath(topVideoIconPath, fillPaint)
        canvas.drawPath(topInfoIconPath, fillPaint)

        // 英雄圆角徽章与中心图标
        val badgeCorner = 28f * density
        fillPaint.color = secondaryContainerColor
        canvas.drawRoundRect(badgeRect, badgeCorner, badgeCorner, fillPaint)
        fillPaint.color = onSecondaryContainerColor
        canvas.drawPath(heroVideoIconPath, fillPaint)

        // 标题与副标题说明
        canvas.drawText(noVideoText, centerX, headlineBaselineY, headlinePaint)
        var lineY = hintFirstBaselineY
        for (i in wrappedHintLines.indices) {
            canvas.drawText(wrappedHintLines[i], centerX, lineY, hintPaint)
            lineY += hintLineStepPx
        }

        // 选择视频胶囊按钮
        val pillCorner = 20f * density
        fillPaint.color = secondaryContainerColor
        canvas.drawRoundRect(pillRect, pillCorner, pillCorner, fillPaint)
        if (pillSelectTarget.isPressed) {
            tempRect.set(pillRect)
            fillPaint.color = pillPressOverlayColor
            canvas.drawRoundRect(tempRect, pillCorner, pillCorner, fillPaint)
        }
        fillPaint.color = onSecondaryContainerColor
        canvas.drawPath(pillVideoIconPath, fillPaint)
        canvas.drawText(selectVideoText, pillTextX, pillTextBaselineY, buttonTextPaint)
    }

    private fun dpInt(dp: Float): Int =
        (dp * resources.displayMetrics.density).roundToInt()

    private fun withAlpha(argb: Int, alphaFraction: Float): Int {
        val alpha = ((argb ushr 24) * alphaFraction).roundToInt().coerceIn(0, 255)
        return (argb and 0x00FFFFFF) or (alpha shl 24)
    }

    private inner class HitTargetView(context: Context) : View(context) {
        init {
            isClickable = true
            isFocusable = true
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val handled = super.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> this@EmptyHomeNativeView.invalidate()
            }
            return handled
        }
    }

    private companion object {
        const val KEY_PATH_VIDEO_FILE = "filled_video_file_24"
        const val KEY_PATH_INFO_OUTLINED = "outlined_info_24"

        val MEDIUM_TYPEFACE: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

        // 直接通过原生浮点指令构建 Material Filled.VideoFile 24x24 路径，免除 SVG 字符串正则解析开销
        fun buildVideoFilePath(): Path = Path().apply {
            moveTo(14f, 2f)
            lineTo(6.01f, 2f)
            rCubicTo(-1.1f, 0f, -2f, 0.89f, -2f, 2f)
            lineTo(4f, 20f)
            rCubicTo(0f, 1.1f, 0.9f, 2f, 2f, 2f)
            rLineTo(12f, 0f)
            rCubicTo(1.1f, 0f, 2f, -0.9f, 2f, -2f)
            lineTo(20f, 8f)
            lineTo(14f, 2f)
            close()

            moveTo(13f, 9f)
            lineTo(13f, 3.5f)
            lineTo(18.5f, 9f)
            lineTo(13f, 9f)
            close()

            moveTo(14f, 14f)
            rLineTo(2f, -1.06f)
            rLineTo(0f, 4.12f)
            lineTo(14f, 16f)
            rLineTo(0f, 1f)
            rCubicTo(0f, 0.55f, -0.45f, 1f, -1f, 1f)
            lineTo(9f, 18f)
            rCubicTo(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
            rLineTo(0f, -4f)
            rCubicTo(0f, -0.55f, 0.45f, -1f, 1f, -1f)
            rLineTo(4f, 0f)
            rCubicTo(0.55f, 0f, 1f, 0.45f, 1f, 1f)
            lineTo(14f, 14f)
            close()
        }

        // 直接通过原生浮点指令构建 Material Outlined.Info 24x24 路径
        fun buildInfoOutlinedPath(): Path = Path().apply {
            moveTo(11f, 7f)
            rLineTo(2f, 0f)
            rLineTo(0f, 2f)
            rLineTo(-2f, 0f)
            close()

            moveTo(11f, 11f)
            rLineTo(2f, 0f)
            rLineTo(0f, 6f)
            rLineTo(-2f, 0f)
            close()

            moveTo(12f, 2f)
            cubicTo(6.48f, 2f, 2f, 6.48f, 2f, 12f)
            rCubicTo(0f, 5.52f, 4.48f, 10f, 10f, 10f)
            rCubicTo(5.52f, 0f, 10f, -4.48f, 10f, -10f)
            cubicTo(22f, 6.48f, 17.52f, 2f, 12f, 2f)
            close()

            moveTo(12f, 20f)
            rCubicTo(-4.41f, 0f, -8f, -3.59f, -8f, -8f)
            rCubicTo(0f, -4.41f, 3.59f, -8f, 8f, -8f)
            rCubicTo(4.41f, 0f, 8f, 3.59f, 8f, 8f)
            rCubicTo(0f, 4.41f, -3.59f, 8f, -8f, 8f)
            close()
        }
    }
}
