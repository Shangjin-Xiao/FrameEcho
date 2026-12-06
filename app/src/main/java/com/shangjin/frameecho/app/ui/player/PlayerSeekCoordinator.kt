@file:androidx.annotation.OptIn(UnstableApi::class)

package com.shangjin.frameecho.app.ui.player

import androidx.compose.runtime.mutableStateOf
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ScrubbingModeParameters
import androidx.media3.exoplayer.SeekParameters
import com.shangjin.frameecho.app.ui.player.components.NO_SCRUB_TARGET_MS
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 精确寻道请求的处理结果，用于区分「目标帧已在屏上落定」「精确寻道已在途」与「新发起精确寻道」。
 */
internal enum class ExactSeekOutcome {
    /** 目标帧此前已按 `SeekParameters.EXACT` 解码并完成首帧渲染，无需再次 `seekTo`。 */
    ALREADY_SETTLED,

    /** 相同毫秒目标的 `SeekParameters.EXACT` 寻道正在解码途中，无需打断重发。 */
    ALREADY_IN_FLIGHT,

    /** 已向 `ExoPlayer` 下发新的 `SeekParameters.EXACT` 寻道请求。 */
    ISSUED
}

/**
 * 统一协调主播放器寻道精度、GOP 预定位锚点、预览浮层交接与初始加载指示器门控。
 *
 * 设计目标：
 * 1. **消除松手「正在加载」误闪**：仅在当前视频会话尚未渲染出首帧（`!hasRenderedFirstFrame`）、
 *    未处于滑块拖动且无预览位图覆盖时，才允许持续超过 [INITIAL_BUFFERING_DELAY_MS] 的缓冲显示加载指示器；
 *    拖动期间与松手落帧阶段绝不预置或闪出「正在加载」。
 * 2. **消除全屏重组**：`isPlayerBuffering`、`awaitingSettledFrame` 等高频瞬态标志均以普通字段 +
 *    协程定时器维护，不触发 `PlayerScreen` 根作用域重组；唯一供 UI 展示的 [showBufferingIndicator]
 *    仅由 `VideoSurface` 内部的叶节点闭包按需读取。
 * 3. **松手落帧 10x 提速**：精确记录最近一次已渲染落定的精确帧时间戳与在途寻道状态，
 *    在停顿后松手、精细拖动后松手、拖回原位松手或关键帧命中时直接跳过冗余 `seekTo` 并 `0ms` 撤除预览浮层。
 */
internal class PlayerSeekCoordinator(
    private val scope: CoroutineScope,
    private val isScrubPreviewLive: () -> Boolean,
    private val onClearScrubPreview: () -> Unit
) {
    companion object {
        /** 初始加载尚无任何可显示画面时，展示加载指示器前的防抖延迟（毫秒）。 */
        const val INITIAL_BUFFERING_DELAY_MS = 500L

        /** 精确寻道等待 `onRenderedFirstFrame` 撤除预览浮层的安全兜底超时（毫秒）。 */
        const val SETTLED_FRAME_HANDOFF_TIMEOUT_MS = 1_500L
    }

    private val _showBufferingIndicator = mutableStateOf(false)

    /** 仅限叶节点闭包读取的缓冲加载指示状态。 */
    val showBufferingIndicator: Boolean
        get() = _showBufferingIndicator.value

    /** 当前视频会话是否已至少成功渲染过一帧画面。 */
    var hasRenderedFirstFrame: Boolean = false
        private set

    /** 当前是否处于滑块拖动状态。 */
    var isScrubbing: Boolean = false
        private set

    /** 拖动期间最新的滑块目标位置（毫秒）。 */
    var activeScrubPositionMs: Long = NO_SCRUB_TARGET_MS
        private set

    /** 主播放器已按精确帧渲染到位的位置（毫秒）；未知或已被后续移动覆盖时为 [C.TIME_UNSET]。 */
    var settledExactPositionMs: Long = C.TIME_UNSET
        private set

    /** 当前在途（尚未收到 `onRenderedFirstFrame`）的寻道目标位置（毫秒）。 */
    var inFlightSeekPositionMs: Long = C.TIME_UNSET
        private set

    /** 当前在途寻道是否为 `SeekParameters.EXACT`。 */
    var inFlightSeekIsExact: Boolean = false
        private set

    /** 主播放器最近一次发起或落定的位置锚点，用于计算粗拖 GOP 预定位跨度。 */
    var lastAnchorPositionMs: Long = C.TIME_UNSET
        private set

    /** 是否正在等待精确落帧完成后撤除预览浮层。 */
    var isAwaitingSettledFrame: Boolean = false
        private set

    /** 当前会话已同步给 ViewModel 的视频时长，避免每次 `STATE_READY` 重复推送。 */
    var lastReportedDurationMs: Long = C.TIME_UNSET

    /** 当前会话已同步给 ViewModel 的视频帧率，避免每次 `STATE_READY` 重复推送。 */
    var lastReportedFrameRate: Float = 0f

    private var isPlayerBuffering: Boolean = false
    private var isScrubbingModeEnabledOnPlayer: Boolean = false
    private var pendingDisableScrubbingOnRender: Boolean = false
    private var activeSeekParameters: SeekParameters = SeekParameters.EXACT
    private var bufferingDelayJob: Job? = null
    private var settleTimeoutJob: Job? = null

    val isScrubbingModeActive: Boolean
        get() = isScrubbingModeEnabledOnPlayer

    val hasPendingSeek: Boolean
        get() = inFlightSeekPositionMs != C.TIME_UNSET

    fun hasPendingExactSeekOtherThan(positionMs: Long): Boolean =
        inFlightSeekIsExact &&
            inFlightSeekPositionMs != C.TIME_UNSET &&
            inFlightSeekPositionMs != positionMs

    /**
     * 切换或加载新视频会话时重置全部寻道、缓冲门控与上报缓存状态，并确定性恢复播放器寻道参数。
     */
    fun onNewVideoSession(exoPlayer: ExoPlayer, initialPositionMs: Long) {
        val clampedInitialMs = initialPositionMs.coerceAtLeast(0L)
        pendingDisableScrubbingOnRender = false
        restoreExactAndDisableScrubbingMode(exoPlayer, force = true)
        hasRenderedFirstFrame = false
        isScrubbing = false
        activeScrubPositionMs = NO_SCRUB_TARGET_MS
        settledExactPositionMs = C.TIME_UNSET
        inFlightSeekPositionMs = clampedInitialMs
        inFlightSeekIsExact = true
        lastAnchorPositionMs = clampedInitialMs
        lastReportedDurationMs = C.TIME_UNSET
        lastReportedFrameRate = 0f
        cancelAwaitingSettledFrame()
        syncBufferingIndicatorGate()
    }

    /**
     * 清空视频返回首页或销毁时重置全部状态并恢复播放器默认参数。
     */
    fun onVideoCleared(exoPlayer: ExoPlayer) {
        pendingDisableScrubbingOnRender = false
        restoreExactAndDisableScrubbingMode(exoPlayer, force = true)
        hasRenderedFirstFrame = false
        isPlayerBuffering = false
        isScrubbing = false
        activeScrubPositionMs = NO_SCRUB_TARGET_MS
        settledExactPositionMs = C.TIME_UNSET
        inFlightSeekPositionMs = C.TIME_UNSET
        inFlightSeekIsExact = false
        lastAnchorPositionMs = C.TIME_UNSET
        lastReportedDurationMs = C.TIME_UNSET
        lastReportedFrameRate = 0f
        cancelAwaitingSettledFrame()
        cancelBufferingDelay()
        if (_showBufferingIndicator.value) {
            _showBufferingIndicator.value = false
        }
    }

    /**
     * 开启滑块拖动模式并记录起拖锚点。
     */
    fun enableScrubbingMode(
        exoPlayer: ExoPlayer,
        parameters: ScrubbingModeParameters,
        startPositionMs: Long
    ) {
        pendingDisableScrubbingOnRender = false
        cancelAwaitingSettledFrame()
        isScrubbing = true
        activeScrubPositionMs = startPositionMs.coerceAtLeast(0L)
        if (lastAnchorPositionMs == C.TIME_UNSET) {
            lastAnchorPositionMs = activeScrubPositionMs
        }
        exoPlayer.setScrubbingModeParameters(parameters)
        exoPlayer.setScrubbingModeEnabled(true)
        isScrubbingModeEnabledOnPlayer = true
        syncBufferingIndicatorGate()
    }

    /**
     * 确定性关闭 `ScrubbingMode` 并恢复 `SeekParameters.EXACT`。
     */
    fun restoreExactAndDisableScrubbingMode(exoPlayer: ExoPlayer, force: Boolean = false) {
        pendingDisableScrubbingOnRender = false
        if (force || activeSeekParameters != SeekParameters.EXACT) {
            exoPlayer.setSeekParameters(SeekParameters.EXACT)
            activeSeekParameters = SeekParameters.EXACT
        }
        if (force || isScrubbingModeEnabledOnPlayer) {
            exoPlayer.setScrubbingModeEnabled(false)
            isScrubbingModeEnabledOnPlayer = false
        }
    }

    /**
     * 同步滑块拖动状态与实时位置。
     */
    fun onScrubStateChanged(scrubbing: Boolean, positionMs: Long, isFine: Boolean) {
        isScrubbing = scrubbing
        activeScrubPositionMs = if (scrubbing) positionMs.coerceAtLeast(0L) else NO_SCRUB_TARGET_MS
        if (scrubbing && !isFine) {
            // 再次粗拖移动时取消上一次等待交接的定时器，防止旧超时提前清掉新预览帧
            cancelAwaitingSettledFrame()
        }
        syncBufferingIndicatorGate()
    }

    /**
     * 拖拽被手势取消、视频切换或组件卸载中断时的幂等兜底恢复。
     */
    fun onScrubAborted(exoPlayer: ExoPlayer) {
        isScrubbing = false
        activeScrubPositionMs = NO_SCRUB_TARGET_MS
        pendingDisableScrubbingOnRender = false
        cancelAwaitingSettledFrame()
        restoreExactAndDisableScrubbingMode(exoPlayer, force = true)
        syncBufferingIndicatorGate()
    }

    /**
     * 下发关键帧级（`SeekParameters.CLOSEST_SYNC`）粗寻道以预定位当前 GOP。
     */
    fun issueCoarseSeek(exoPlayer: ExoPlayer, targetMs: Long) {
        val safeTargetMs = targetMs.coerceAtLeast(0L)
        if (activeSeekParameters != SeekParameters.CLOSEST_SYNC) {
            exoPlayer.setSeekParameters(SeekParameters.CLOSEST_SYNC)
            activeSeekParameters = SeekParameters.CLOSEST_SYNC
        }
        settledExactPositionMs = C.TIME_UNSET
        inFlightSeekPositionMs = safeTargetMs
        inFlightSeekIsExact = false
        lastAnchorPositionMs = safeTargetMs
        exoPlayer.seekTo(safeTargetMs)
    }

    /**
     * 处理滑块松手时的精确落帧请求：
     * - 若目标帧已落定或松手后需立即恢复播放，则当场退出 `ScrubbingMode`；
     * - 若处于暂停选帧场景且需等待精确帧解码，则在 `ScrubbingMode` 保持开启（禁用音频重选冲洗、
     *   维持最高解码器工作频率与 `BUFFER_FLAG_DECODE_ONLY` 跳帧加速）的状态下完成 GOP 内前向解码，
     *   待 [onRenderedFirstFrame] 落帧上屏后再退出 `ScrubbingMode`。
     */
    fun onDragReleaseExactSeek(
        exoPlayer: ExoPlayer,
        targetMs: Long,
        shouldResumePlayback: Boolean
    ): ExactSeekOutcome {
        val outcome = issueExactSeek(
            exoPlayer = exoPlayer,
            targetMs = targetMs,
            holdPreviewUntilRendered = true
        )
        if (shouldResumePlayback || outcome == ExactSeekOutcome.ALREADY_SETTLED) {
            restoreExactAndDisableScrubbingMode(exoPlayer)
        } else if (isScrubbingModeEnabledOnPlayer) {
            pendingDisableScrubbingOnRender = true
            ensureSettleTimeoutArmed(exoPlayer)
        }
        return outcome
    }

    /**
     * 下发精确帧寻道（`SeekParameters.EXACT`），自动识别已到位或已在途目标以消除冗余重解码与卡死等待。
     */
    fun issueExactSeek(
        exoPlayer: ExoPlayer,
        targetMs: Long,
        holdPreviewUntilRendered: Boolean
    ): ExactSeekOutcome {
        if (!holdPreviewUntilRendered && !isScrubbing && isScrubbingModeEnabledOnPlayer) {
            restoreExactAndDisableScrubbingMode(exoPlayer)
        }
        val safeTargetMs = targetMs.coerceAtLeast(0L)
        if (activeSeekParameters != SeekParameters.EXACT) {
            exoPlayer.setSeekParameters(SeekParameters.EXACT)
            activeSeekParameters = SeekParameters.EXACT
        }

        // 情况 1：主播放器当前已精确落定在 safeTargetMs 且无其他在途寻道 -> 跳过 seekTo，0ms 立即撤除预览
        if (!exoPlayer.isPlaying &&
            settledExactPositionMs == safeTargetMs &&
            inFlightSeekPositionMs == C.TIME_UNSET
        ) {
            cancelAwaitingSettledFrame()
            onClearScrubPreview()
            return ExactSeekOutcome.ALREADY_SETTLED
        }

        // 情况 2：完全一致的 EXACT 寻道已在解码途中 -> 不重复 seekTo 冲洗解码器，仅按需维持预览交接等待
        if (inFlightSeekIsExact && inFlightSeekPositionMs == safeTargetMs) {
            if (holdPreviewUntilRendered && isScrubPreviewLive()) {
                armAwaitingSettledFrame(exoPlayer)
            } else if (!isScrubPreviewLive()) {
                cancelAwaitingSettledFrame()
            }
            return ExactSeekOutcome.ALREADY_IN_FLIGHT
        }

        // 情况 3：发起新的 EXACT 寻道（在松手路径中先于 setScrubbingModeEnabled(false) 执行以复用当前 GOP）
        settledExactPositionMs = C.TIME_UNSET
        inFlightSeekPositionMs = safeTargetMs
        inFlightSeekIsExact = true
        lastAnchorPositionMs = safeTargetMs
        exoPlayer.seekTo(safeTargetMs)

        if (holdPreviewUntilRendered && isScrubPreviewLive()) {
            armAwaitingSettledFrame(exoPlayer)
        } else {
            cancelAwaitingSettledFrame()
            if (holdPreviewUntilRendered) {
                // 松手时若预览尚未产出任何帧，立即触发清理以便启动预览提取器空闲回收计时
                onClearScrubPreview()
            }
        }
        return ExactSeekOutcome.ISSUED
    }

    /**
     * 处理 `ExoPlayer` 播放状态变化（仅允许初始未出首帧时展示缓冲指示器）。
     */
    fun onPlaybackStateChanged(playbackState: Int) {
        isPlayerBuffering = playbackState == Player.STATE_BUFFERING
        syncBufferingIndicatorGate()
    }

    /**
     * 处理 `ExoPlayer` 渲染出新帧事件：标记首帧已就绪、记录精确落帧位置、无缝撤除拖动预览浮层，
     * 并在松手落帧完成后退出 `ScrubbingMode`。
     */
    fun onRenderedFirstFrame(exoPlayer: ExoPlayer) {
        hasRenderedFirstFrame = true
        syncBufferingIndicatorGate()

        val pendingTargetMs = inFlightSeekPositionMs
        val wasExactSeek = inFlightSeekIsExact
        if (pendingTargetMs != C.TIME_UNSET) {
            if (wasExactSeek) {
                settledExactPositionMs = pendingTargetMs
                lastAnchorPositionMs = pendingTargetMs
            } else {
                // CLOSEST_SYNC 实际停靠并渲染出关键帧后，exoPlayer.currentPosition 即为该同步帧的真实毫秒位置
                val snappedSyncMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                settledExactPositionMs = snappedSyncMs
                lastAnchorPositionMs = snappedSyncMs
            }
            inFlightSeekPositionMs = C.TIME_UNSET
            inFlightSeekIsExact = false
        } else if (!exoPlayer.isPlaying) {
            val actualPosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            settledExactPositionMs = actualPosMs
            lastAnchorPositionMs = actualPosMs
        }

        if (isAwaitingSettledFrame && (wasExactSeek || pendingTargetMs == C.TIME_UNSET)) {
            cancelAwaitingSettledFrame()
            onClearScrubPreview()
        } else if (!pendingDisableScrubbingOnRender && !isAwaitingSettledFrame) {
            settleTimeoutJob?.cancel()
            settleTimeoutJob = null
        }

        if (pendingDisableScrubbingOnRender && (wasExactSeek || pendingTargetMs == C.TIME_UNSET)) {
            restoreExactAndDisableScrubbingMode(exoPlayer)
            if (!isAwaitingSettledFrame) {
                settleTimeoutJob?.cancel()
                settleTimeoutJob = null
            }
        }
    }

    /**
     * 准备开始播放前确保退出拖动模式，使音频轨道立即参与播放。
     */
    fun prepareForPlayback(exoPlayer: ExoPlayer) {
        if (!isScrubbing && isScrubbingModeEnabledOnPlayer) {
            restoreExactAndDisableScrubbingMode(exoPlayer)
        }
    }

    /**
     * 处理播放/暂停切换：播放推进时使静态精确帧缓存失效，暂停且无在途寻道时记录当前精确画面位置。
     */
    fun onIsPlayingChanged(exoPlayer: ExoPlayer, isPlaying: Boolean) {
        if (isPlaying) {
            if (!isScrubbing && isScrubbingModeEnabledOnPlayer) {
                restoreExactAndDisableScrubbingMode(exoPlayer)
            }
            settledExactPositionMs = C.TIME_UNSET
        } else if (inFlightSeekPositionMs == C.TIME_UNSET && hasRenderedFirstFrame) {
            val posMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            settledExactPositionMs = posMs
            lastAnchorPositionMs = posMs
        }
    }

    /**
     * 播放器报错时重置瞬态缓冲与预览交接等待，防止界面残留加载态或旧预览遮罩。
     */
    fun onPlayerError(exoPlayer: ExoPlayer? = null) {
        isPlayerBuffering = false
        inFlightSeekPositionMs = C.TIME_UNSET
        inFlightSeekIsExact = false
        if (exoPlayer != null) {
            restoreExactAndDisableScrubbingMode(exoPlayer)
        } else {
            pendingDisableScrubbingOnRender = false
        }
        cancelBufferingDelay()
        if (_showBufferingIndicator.value) {
            _showBufferingIndicator.value = false
        }
        if (isAwaitingSettledFrame) {
            cancelAwaitingSettledFrame()
            onClearScrubPreview()
        } else {
            settleTimeoutJob?.cancel()
            settleTimeoutJob = null
        }
    }

    /**
     * 解析点击快门抓拍时应使用的精确目标时间戳：
     * - 正在拖动滑块：使用手指锁定的实时目标位置；
     * - 松手或步进寻道尚未落帧完成：使用最新的在途寻道目标位置（避免回退到滞后的旧帧或粗关键帧）；
     * - 已暂停且精确帧已到位：使用已到位精确时间戳；
     * - 其他情况（如正常播放途中抓拍）：使用 `exoPlayer.currentPosition`。
     */
    fun resolveCapturePositionMs(exoPlayer: ExoPlayer, wasPlayingBeforeCapture: Boolean): Long {
        if (isScrubbing && activeScrubPositionMs != NO_SCRUB_TARGET_MS) {
            return activeScrubPositionMs
        }
        if (inFlightSeekPositionMs != C.TIME_UNSET) {
            return inFlightSeekPositionMs
        }
        if (!wasPlayingBeforeCapture && settledExactPositionMs != C.TIME_UNSET) {
            return settledExactPositionMs
        }
        return exoPlayer.currentPosition.coerceAtLeast(0L)
    }

    private fun shouldAllowBufferingIndicator(): Boolean =
        isPlayerBuffering &&
            !hasRenderedFirstFrame &&
            !isScrubbing &&
            !isScrubPreviewLive()

    private fun syncBufferingIndicatorGate() {
        if (shouldAllowBufferingIndicator()) {
            if (!_showBufferingIndicator.value && bufferingDelayJob?.isActive != true) {
                bufferingDelayJob = scope.launch {
                    delay(INITIAL_BUFFERING_DELAY_MS)
                    if (shouldAllowBufferingIndicator()) {
                        _showBufferingIndicator.value = true
                    }
                }
            }
        } else {
            cancelBufferingDelay()
            if (_showBufferingIndicator.value) {
                _showBufferingIndicator.value = false
            }
        }
    }

    private fun cancelBufferingDelay() {
        bufferingDelayJob?.cancel()
        bufferingDelayJob = null
    }

    private fun armAwaitingSettledFrame(exoPlayer: ExoPlayer) {
        isAwaitingSettledFrame = true
        ensureSettleTimeoutArmed(exoPlayer)
    }

    private fun ensureSettleTimeoutArmed(exoPlayer: ExoPlayer) {
        settleTimeoutJob?.cancel()
        settleTimeoutJob = scope.launch {
            delay(SETTLED_FRAME_HANDOFF_TIMEOUT_MS)
            val shouldClearPreview = isAwaitingSettledFrame
            val shouldRestoreScrubbing = pendingDisableScrubbingOnRender
            isAwaitingSettledFrame = false
            if (shouldClearPreview || shouldRestoreScrubbing) {
                inFlightSeekPositionMs = C.TIME_UNSET
                inFlightSeekIsExact = false
            }
            if (shouldRestoreScrubbing) {
                restoreExactAndDisableScrubbingMode(exoPlayer)
            }
            if (shouldClearPreview) {
                onClearScrubPreview()
            }
        }
    }

    private fun cancelAwaitingSettledFrame() {
        isAwaitingSettledFrame = false
        if (!pendingDisableScrubbingOnRender) {
            settleTimeoutJob?.cancel()
            settleTimeoutJob = null
        }
    }
}
