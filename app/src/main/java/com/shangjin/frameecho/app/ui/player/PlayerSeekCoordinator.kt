@file:androidx.annotation.OptIn(UnstableApi::class)

package com.shangjin.frameecho.app.ui.player

import androidx.compose.runtime.mutableStateOf
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.ScrubbingModeParameters
import androidx.media3.exoplayer.SeekParameters
import com.shangjin.frameecho.app.ui.player.components.NO_SCRUB_TARGET_MS
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * 精确寻道请求的处理结果，用于区分「目标帧已在屏上落定」「精确寻道已在途」与「新发起精确寻道」。
 */
internal enum class ExactSeekOutcome {
    /** 目标帧此前已按 `SeekParameters.EXACT` 解码并完成首帧渲染，无需再次 `seekTo`。 */
    ALREADY_SETTLED,

    /** 相同毫秒目标的 `SeekParameters.EXACT` 寻道正在解码途中，无需打断重发。 */
    ALREADY_IN_FLIGHT,

    /** 已向 `ExoPlayer` 下发新的 `SeekParameters.EXACT` 寻道请求。 */
    ISSUED,
}

/**
 * 统一协调主播放器寻道精度、寻道世代确认、GOP 预定位锚点、预览浮层交接与初始加载指示器门控。
 *
 * 设计目标：
 * 1. **消除松手「正在加载」误闪**：仅在当前视频会话尚未渲染出首帧（`!hasRenderedFirstFrame`）、
 *    未处于滑块拖动且无预览位图覆盖时，才允许持续超过 [INITIAL_BUFFERING_DELAY_MS] 的缓冲显示加载指示器；
 *    拖动期间与松手落帧阶段绝不预置或闪出「正在加载」。
 * 2. **消除全屏重组**：`isPlayerBuffering`、`awaitingSettledFrame` 等高频瞬态标志均以普通字段 +
 *    协程定时器维护，不触发 `PlayerScreen` 根作用域重组；唯一供 UI 展示的 [showBufferingIndicator]
 *    仅由 `VideoSurface` 内部的叶节点闭包按需读取。
 * 3. **松手落帧提速与世代精确交接**：精确关联每次寻道世代与渲染确认，防止旧寻道回调误标新目标已落定，
 *    并在停顿后松手、精细拖动后松手、拖回原位松手或关键帧命中时直接跳过冗余 `seekTo`、`0ms` 撤除预览浮层。
 */
internal class PlayerSeekCoordinator(
    private val scope: CoroutineScope,
    private val isScrubPreviewLive: () -> Boolean,
    private val onClearScrubPreview: () -> Unit,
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

    /** 当前在途（尚未收到确认的 `onRenderedFirstFrame`）的寻道目标位置（毫秒）。 */
    var inFlightSeekPositionMs: Long = C.TIME_UNSET
        private set

    /** 当前在途寻道是否为 `SeekParameters.EXACT`。 */
    var inFlightSeekIsExact: Boolean = false
        private set

    /** 当前在途寻道对应的单调递增世代号；无在途寻道时为 `0L`。 */
    var inFlightSeekGeneration: Long = 0L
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
    private var scrubStartPositionMs: Long = C.TIME_UNSET
    private var coarseSeekIssuedInCurrentDrag: Boolean = false

    // 寻道世代与确认追踪：防止较早 seek 的迟到渲染回调误将较新在途 seek 标为已落定
    private var nextSeekGeneration: Long = 0L
    private var armedBarrierGeneration: Long = 0L
    private var confirmedBarrierGeneration: Long = 0L
    private var deferredRenderGeneration: Long = 0L
    private var supersededUnrenderedSeekCount: Int = 0
    private var observedSeekDiscontinuity: Boolean = false
    private var awaitingDiscontinuityForCurrentSeek: Boolean = false
    private var lastDiscontinuityPositionMs: Long = C.TIME_UNSET

    val isScrubbingModeActive: Boolean
        get() = isScrubbingModeEnabledOnPlayer

    val hasPendingSeek: Boolean
        get() = inFlightSeekPositionMs != C.TIME_UNSET

    fun hasPendingExactSeekOtherThan(positionMs: Long): Boolean =
        inFlightSeekIsExact &&
            inFlightSeekPositionMs != C.TIME_UNSET &&
            inFlightSeekPositionMs != positionMs

    /**
     * 切换或加载新视频会话时重置全部寻道、上一会话遗留的缓冲定时器与上报缓存状态，并确定性恢复播放器寻道参数。
     */
    fun onNewVideoSession(
        exoPlayer: ExoPlayer,
        initialPositionMs: Long,
    ) {
        val clampedInitialMs = initialPositionMs.coerceAtLeast(0L)
        val hadPriorSessionActivity = hasRenderedFirstFrame || inFlightSeekPositionMs != C.TIME_UNSET
        pendingDisableScrubbingOnRender = false
        restoreExactAndDisableScrubbingMode(exoPlayer, force = true)
        cancelBufferingDelay()
        isPlayerBuffering = false
        if (_showBufferingIndicator.value) {
            _showBufferingIndicator.value = false
        }
        hasRenderedFirstFrame = false
        isScrubbing = false
        activeScrubPositionMs = NO_SCRUB_TARGET_MS
        scrubStartPositionMs = C.TIME_UNSET
        coarseSeekIssuedInCurrentDrag = false
        settledExactPositionMs = C.TIME_UNSET
        clearInFlightSeek()
        observedSeekDiscontinuity = false
        registerIssuedSeekBeforePlayerCall(targetMs = clampedInitialMs, isExact = true)
        if (hadPriorSessionActivity) {
            supersededUnrenderedSeekCount = 1
        }
        lastAnchorPositionMs = clampedInitialMs
        lastReportedDurationMs = C.TIME_UNSET
        lastReportedFrameRate = 0f
        cancelAwaitingSettledFrame()
        settleTimeoutJob?.cancel()
        settleTimeoutJob = null
        syncBufferingIndicatorGate()
    }

    /**
     * 新会话在主线程调用 `exoPlayer.seekTo(initialPositionMs)` 后挂载播放线程 FIFO 渲染确认屏障。
     */
    fun attachInitialSeekRenderBarrier(exoPlayer: ExoPlayer) {
        if (inFlightSeekGeneration > 0L) {
            tryArmPlaybackThreadRenderBarrier(exoPlayer, inFlightSeekGeneration)
        }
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
        scrubStartPositionMs = C.TIME_UNSET
        coarseSeekIssuedInCurrentDrag = false
        settledExactPositionMs = C.TIME_UNSET
        clearInFlightSeek()
        observedSeekDiscontinuity = false
        lastAnchorPositionMs = C.TIME_UNSET
        lastReportedDurationMs = C.TIME_UNSET
        lastReportedFrameRate = 0f
        cancelAwaitingSettledFrame()
        settleTimeoutJob?.cancel()
        settleTimeoutJob = null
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
        startPositionMs: Long,
    ) {
        val safeStartMs = startPositionMs.coerceAtLeast(0L)
        pendingDisableScrubbingOnRender = false
        cancelAwaitingSettledFrame()
        isScrubbing = true
        activeScrubPositionMs = safeStartMs
        scrubStartPositionMs = safeStartMs
        coarseSeekIssuedInCurrentDrag = false
        if (lastAnchorPositionMs == C.TIME_UNSET) {
            lastAnchorPositionMs = safeStartMs
        }
        exoPlayer.setScrubbingModeParameters(parameters)
        exoPlayer.setScrubbingModeEnabled(true)
        isScrubbingModeEnabledOnPlayer = true
        syncBufferingIndicatorGate()
    }

    /**
     * 确定性关闭 `ScrubbingMode` 并恢复 `SeekParameters.EXACT`。
     */
    fun restoreExactAndDisableScrubbingMode(
        exoPlayer: ExoPlayer,
        force: Boolean = false,
    ) {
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
    fun onScrubStateChanged(
        scrubbing: Boolean,
        positionMs: Long,
        isFine: Boolean,
    ) {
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
     * 当处于同一会话的手势取消（[restoreStartPosition] == true）且粗略寻道已移动播放器位置时，
     * 发起精确寻道恢复起拖位置；否则仅清除未完成的粗略在途目标与过时锚点。
     */
    fun onScrubAborted(
        exoPlayer: ExoPlayer,
        restoreStartPosition: Boolean = false,
    ) {
        val startPosToRestore =
            if (restoreStartPosition && coarseSeekIssuedInCurrentDrag) {
                scrubStartPositionMs
            } else {
                C.TIME_UNSET
            }
        isScrubbing = false
        activeScrubPositionMs = NO_SCRUB_TARGET_MS
        scrubStartPositionMs = C.TIME_UNSET
        coarseSeekIssuedInCurrentDrag = false
        pendingDisableScrubbingOnRender = false
        if (!inFlightSeekIsExact) {
            clearInFlightSeek()
            lastAnchorPositionMs = C.TIME_UNSET
        }
        cancelAwaitingSettledFrame()
        settleTimeoutJob?.cancel()
        settleTimeoutJob = null
        restoreExactAndDisableScrubbingMode(exoPlayer, force = true)
        if (startPosToRestore != C.TIME_UNSET) {
            issueExactSeek(
                exoPlayer = exoPlayer,
                targetMs = startPosToRestore,
                holdPreviewUntilRendered = false,
            )
        }
        syncBufferingIndicatorGate()
    }

    /**
     * 下发关键帧级（`SeekParameters.CLOSEST_SYNC`）粗寻道以预定位当前 GOP。
     */
    fun issueCoarseSeek(
        exoPlayer: ExoPlayer,
        targetMs: Long,
    ) {
        val safeTargetMs = targetMs.coerceAtLeast(0L)
        if (activeSeekParameters != SeekParameters.CLOSEST_SYNC) {
            exoPlayer.setSeekParameters(SeekParameters.CLOSEST_SYNC)
            activeSeekParameters = SeekParameters.CLOSEST_SYNC
        }
        coarseSeekIssuedInCurrentDrag = true
        settledExactPositionMs = C.TIME_UNSET
        val generation = registerIssuedSeekBeforePlayerCall(targetMs = safeTargetMs, isExact = false)
        lastAnchorPositionMs = safeTargetMs
        exoPlayer.seekTo(safeTargetMs)
        tryArmPlaybackThreadRenderBarrier(exoPlayer, generation)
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
        shouldResumePlayback: Boolean,
    ): ExactSeekOutcome {
        scrubStartPositionMs = C.TIME_UNSET
        coarseSeekIssuedInCurrentDrag = false
        val outcome =
            issueExactSeek(
                exoPlayer = exoPlayer,
                targetMs = targetMs,
                holdPreviewUntilRendered = true,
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
     * 当 `holdPreviewUntilRendered == false` 时，若此前处于交接等待或仍有残留预览图，立即清除预览。
     */
    fun issueExactSeek(
        exoPlayer: ExoPlayer,
        targetMs: Long,
        holdPreviewUntilRendered: Boolean,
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

        // 情况 2：完全一致的 EXACT 寻道已在解码途中 -> 不重复 seekTo 冲洗解码器，按需维持或立即撤除预览
        if (inFlightSeekIsExact && inFlightSeekPositionMs == safeTargetMs) {
            if (holdPreviewUntilRendered && isScrubPreviewLive()) {
                armAwaitingSettledFrame(exoPlayer)
            } else {
                val shouldClearPreview =
                    !holdPreviewUntilRendered &&
                        (isAwaitingSettledFrame || isScrubPreviewLive())
                cancelAwaitingSettledFrame()
                if (shouldClearPreview) {
                    onClearScrubPreview()
                }
            }
            return ExactSeekOutcome.ALREADY_IN_FLIGHT
        }

        // 情况 3：发起新的 EXACT 寻道（在松手路径中先于 setScrubbingModeEnabled(false) 执行以复用当前 GOP）
        settledExactPositionMs = C.TIME_UNSET
        val generation = registerIssuedSeekBeforePlayerCall(targetMs = safeTargetMs, isExact = true)
        lastAnchorPositionMs = safeTargetMs
        exoPlayer.seekTo(safeTargetMs)
        tryArmPlaybackThreadRenderBarrier(exoPlayer, generation)

        if (holdPreviewUntilRendered && isScrubPreviewLive()) {
            armAwaitingSettledFrame(exoPlayer)
        } else {
            val shouldClearPreview =
                holdPreviewUntilRendered ||
                    isAwaitingSettledFrame ||
                    isScrubPreviewLive()
            cancelAwaitingSettledFrame()
            if (shouldClearPreview) {
                // 松手时若预览尚未产出帧（启动空闲回收），或发起不保留预览的步进/跳转寻道时，立即清除残留预览
                onClearScrubPreview()
            }
        }
        return ExactSeekOutcome.ISSUED
    }

    /**
     * 记录 `ExoPlayer` 寻道位置不连续事件，用于确认在途 seek 世代与核验迟到回调。
     */
    fun onPositionDiscontinuity(
        reason: Int,
        newPositionMs: Long,
    ) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK ||
            reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
        ) {
            observedSeekDiscontinuity = true
            awaitingDiscontinuityForCurrentSeek = false
            if (inFlightSeekPositionMs != C.TIME_UNSET) {
                lastDiscontinuityPositionMs = newPositionMs.coerceAtLeast(0L)
            }
        }
    }

    /**
     * 处理 `ExoPlayer` 播放状态变化（仅允许初始未出首帧时展示缓冲指示器）。
     */
    fun onPlaybackStateChanged(playbackState: Int) {
        isPlayerBuffering = playbackState == Player.STATE_BUFFERING
        syncBufferingIndicatorGate()
    }

    /**
     * 处理 `ExoPlayer` 渲染出新帧事件：仅当确认该帧属于当前会话与最新在途寻道时，
     * 才标记首帧已就绪、记录精确落帧位置、撤除拖动预览浮层并在松手落帧完成后退出 `ScrubbingMode`。
     */
    fun onRenderedFirstFrame(exoPlayer: ExoPlayer) {
        if (!isRenderConfirmedForInFlightSeek(exoPlayer)) {
            if (inFlightSeekGeneration > 0L &&
                armedBarrierGeneration == inFlightSeekGeneration &&
                confirmedBarrierGeneration < inFlightSeekGeneration &&
                isDiscontinuitySatisfiedForCurrentSeek()
            ) {
                deferredRenderGeneration = inFlightSeekGeneration
            }
            if (supersededUnrenderedSeekCount > 0) {
                supersededUnrenderedSeekCount--
            }
            return
        }
        hasRenderedFirstFrame = true
        syncBufferingIndicatorGate()
        deferredRenderGeneration = 0L
        supersededUnrenderedSeekCount = 0

        val pendingTargetMs = inFlightSeekPositionMs
        val wasExactSeek = inFlightSeekIsExact
        if (pendingTargetMs != C.TIME_UNSET) {
            if (exoPlayer.isPlaying) {
                settledExactPositionMs = C.TIME_UNSET
                lastAnchorPositionMs = C.TIME_UNSET
            } else if (wasExactSeek) {
                settledExactPositionMs = pendingTargetMs
                lastAnchorPositionMs = pendingTargetMs
            } else {
                // CLOSEST_SYNC 实际停靠并渲染出关键帧后，exoPlayer.currentPosition 即为该同步帧的真实毫秒位置
                val snappedSyncMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                settledExactPositionMs = snappedSyncMs
                lastAnchorPositionMs = snappedSyncMs
            }
            clearInFlightSeek()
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
     * 准备开始播放前确保退出拖动模式并清除残留预览与挂起等待，使音频轨道与实时视频画面立即生效。
     */
    fun prepareForPlayback(exoPlayer: ExoPlayer) {
        if (!isScrubbing) {
            val shouldClearPreview = isAwaitingSettledFrame || isScrubPreviewLive()
            pendingDisableScrubbingOnRender = false
            cancelAwaitingSettledFrame()
            settleTimeoutJob?.cancel()
            settleTimeoutJob = null
            clearInFlightSeek()
            if (isScrubbingModeEnabledOnPlayer) {
                restoreExactAndDisableScrubbingMode(exoPlayer)
            }
            if (shouldClearPreview) {
                onClearScrubPreview()
            }
        }
    }

    /**
     * 处理播放/暂停切换：
     * - 播放推进时清除静态精确帧缓存与旧拖动锚点；若此时仍有松手精确寻道正在等待落帧渲染，
     *   保留在途精确寻道与预览浮层直至 [onRenderedFirstFrame] 确认渲染或兜底超时，避免闪出旧帧；
     * - 暂停且无在途寻道时记录当前精确画面位置与锚点。
     */
    fun onIsPlayingChanged(
        exoPlayer: ExoPlayer,
        isPlaying: Boolean,
    ) {
        if (isPlaying) {
            val awaitingExactHandoff =
                inFlightSeekIsExact &&
                    inFlightSeekPositionMs != C.TIME_UNSET &&
                    isAwaitingSettledFrame
            if (!isScrubbing && !awaitingExactHandoff) {
                val shouldClearPreview = isAwaitingSettledFrame || isScrubPreviewLive()
                pendingDisableScrubbingOnRender = false
                cancelAwaitingSettledFrame()
                settleTimeoutJob?.cancel()
                settleTimeoutJob = null
                if (isScrubbingModeEnabledOnPlayer) {
                    restoreExactAndDisableScrubbingMode(exoPlayer)
                }
                if (shouldClearPreview) {
                    onClearScrubPreview()
                }
            }
            if (!awaitingExactHandoff) {
                clearInFlightSeek()
            }
            settledExactPositionMs = C.TIME_UNSET
            lastAnchorPositionMs = C.TIME_UNSET
        } else if (inFlightSeekPositionMs == C.TIME_UNSET && hasRenderedFirstFrame) {
            val posMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            settledExactPositionMs = posMs
            lastAnchorPositionMs = posMs
        }
    }

    /**
     * 播放器报错时重置活动拖动状态、在途寻道、瞬态缓冲与预览遮罩，防止报错画面被旧预览图或加载态遮挡。
     */
    fun onPlayerError(exoPlayer: ExoPlayer? = null) {
        isPlayerBuffering = false
        isScrubbing = false
        activeScrubPositionMs = NO_SCRUB_TARGET_MS
        scrubStartPositionMs = C.TIME_UNSET
        coarseSeekIssuedInCurrentDrag = false
        settledExactPositionMs = C.TIME_UNSET
        lastAnchorPositionMs = C.TIME_UNSET
        clearInFlightSeek()
        if (exoPlayer != null) {
            restoreExactAndDisableScrubbingMode(exoPlayer)
        } else {
            pendingDisableScrubbingOnRender = false
        }
        cancelBufferingDelay()
        if (_showBufferingIndicator.value) {
            _showBufferingIndicator.value = false
        }
        cancelAwaitingSettledFrame()
        settleTimeoutJob?.cancel()
        settleTimeoutJob = null
        onClearScrubPreview()
    }

    /**
     * 解析点击快门抓拍时应使用的精确目标时间戳：
     * - 正在拖动滑块：使用手指锁定的实时目标位置；
     * - 非拖动状态下仍有精确寻道（`SeekParameters.EXACT`）在途（含超过 1500ms 预览交接超时但尚未落帧）：
     *   使用锁定的精确在途目标位置，绝不使用已取消的粗略寻道目标或滞后旧帧；
     * - 已暂停且精确帧已到位：使用已到位精确时间戳；
     * - 其他情况（如正常播放途中抓拍或粗拖取消后回退）：使用 `exoPlayer.currentPosition`。
     */
    fun resolveCapturePositionMs(
        exoPlayer: ExoPlayer,
        wasPlayingBeforeCapture: Boolean,
    ): Long {
        if (isScrubbing && activeScrubPositionMs != NO_SCRUB_TARGET_MS) {
            return activeScrubPositionMs
        }
        if (inFlightSeekIsExact && inFlightSeekPositionMs != C.TIME_UNSET) {
            return inFlightSeekPositionMs
        }
        if (!wasPlayingBeforeCapture && settledExactPositionMs != C.TIME_UNSET) {
            return settledExactPositionMs
        }
        return exoPlayer.currentPosition.coerceAtLeast(0L)
    }

    private fun registerIssuedSeekBeforePlayerCall(
        targetMs: Long,
        isExact: Boolean,
    ): Long {
        if (inFlightSeekPositionMs != C.TIME_UNSET) {
            supersededUnrenderedSeekCount++
        }
        val generation = ++nextSeekGeneration
        inFlightSeekGeneration = generation
        inFlightSeekPositionMs = targetMs
        inFlightSeekIsExact = isExact
        deferredRenderGeneration = 0L
        awaitingDiscontinuityForCurrentSeek = true
        lastDiscontinuityPositionMs = C.TIME_UNSET
        return generation
    }

    private fun tryArmPlaybackThreadRenderBarrier(
        exoPlayer: ExoPlayer,
        generation: Long,
    ) {
        val appLooper = exoPlayer.applicationLooper ?: return
        val looperThread: Thread? = appLooper.thread
        if (looperThread == null || !looperThread.isAlive) return
        val target =
            PlayerMessage.Target { _, _ ->
                if (generation > confirmedBarrierGeneration) {
                    confirmedBarrierGeneration = generation
                }
                if (deferredRenderGeneration == generation && inFlightSeekGeneration == generation) {
                    deferredRenderGeneration = 0L
                    onRenderedFirstFrame(exoPlayer)
                }
            }
        val message = exoPlayer.createMessage(target) ?: return
        if (message.target !== target) return
        armedBarrierGeneration = generation
        message.setLooper(appLooper)
        message.send()
    }

    private fun isDiscontinuitySatisfiedForCurrentSeek(): Boolean {
        if (!observedSeekDiscontinuity) return true
        if (awaitingDiscontinuityForCurrentSeek) return false
        val pendingTargetMs = inFlightSeekPositionMs
        if (inFlightSeekIsExact &&
            pendingTargetMs != C.TIME_UNSET &&
            lastDiscontinuityPositionMs != C.TIME_UNSET &&
            lastDiscontinuityPositionMs != pendingTargetMs
        ) {
            return false
        }
        return true
    }

    private fun isRenderConfirmedForInFlightSeek(exoPlayer: ExoPlayer): Boolean {
        val pendingTargetMs = inFlightSeekPositionMs
        if (pendingTargetMs == C.TIME_UNSET) {
            return true
        }
        // 0. 若真实 ExoPlayer FIFO 播放线程屏障已对当前寻道世代返回，则该寻道（含被合并/微调而未再触发
        //    DISCONTINUITY_REASON_SEEK 的情况）确定已由播放线程处理完毕，后续渲染帧必属当前世代。
        val barrierConfirmed =
            armedBarrierGeneration == inFlightSeekGeneration &&
                confirmedBarrierGeneration >= inFlightSeekGeneration
        if (barrierConfirmed) {
            return true
        }
        // 1. 若已接入寻道不连续事件流，当前寻道尚未收到对应 discontinuity 或停留在旧位置时拒绝提前落定
        if (!isDiscontinuitySatisfiedForCurrentSeek()) {
            return false
        }
        // 2. 快速通道：若最新 seek 之前不存在尚未渲染就被覆盖的旧 seek（或旧会话残余），管道中不可能有旧帧迟到；
        //    直接确认当前渲染有效，避免 ScrubbingMode 动态调度下 playbackLooper 在 MSG_SEEK_TO 与
        //    MSG_SEND_MESSAGE 之间当场完成渲染时被尚未往返的 PlayerMessage 屏障误拒而退化等待 1500ms 超时
        if (supersededUnrenderedSeekCount <= 0) {
            return true
        }
        // 3. 存在被覆盖的未渲染旧 seek 且已挂载 Looper 屏障时，等待步骤 0 的屏障确认拦截旧帧
        if (armedBarrierGeneration == inFlightSeekGeneration) {
            return false
        }
        // 4. 无 Looper 屏障环境（如无头单测）下，存在被覆盖的旧 seek 时结合 playbackState 与当前播放器位置核验
        if (exoPlayer.playbackState == Player.STATE_BUFFERING) {
            return false
        }
        if (inFlightSeekIsExact) {
            val currentPosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            if (abs(currentPosMs - pendingTargetMs) > 1L) {
                return false
            }
        }
        return true
    }

    private fun clearInFlightSeek() {
        inFlightSeekPositionMs = C.TIME_UNSET
        inFlightSeekIsExact = false
        inFlightSeekGeneration = 0L
        armedBarrierGeneration = 0L
        deferredRenderGeneration = 0L
        supersededUnrenderedSeekCount = 0
        awaitingDiscontinuityForCurrentSeek = false
        lastDiscontinuityPositionMs = C.TIME_UNSET
    }

    private fun shouldAllowBufferingIndicator(): Boolean =
        isPlayerBuffering &&
            !hasRenderedFirstFrame &&
            !isScrubbing &&
            !isScrubPreviewLive()

    private fun syncBufferingIndicatorGate() {
        if (shouldAllowBufferingIndicator()) {
            if (!_showBufferingIndicator.value && bufferingDelayJob?.isActive != true) {
                bufferingDelayJob =
                    scope.launch {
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
        settleTimeoutJob =
            scope.launch {
                delay(SETTLED_FRAME_HANDOFF_TIMEOUT_MS)
                val shouldClearPreview = isAwaitingSettledFrame
                val shouldRestoreScrubbing = pendingDisableScrubbingOnRender
                isAwaitingSettledFrame = false
                settleTimeoutJob = null
                // 仅解除 UI 预览等待并恢复 ScrubbingMode，保留仍在解码途中的精确目标（inFlightSeekPositionMs /
                // inFlightSeekIsExact），确保超时后至真正落帧前的快门抓拍与过时 discontinuity 过滤依然准确。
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
