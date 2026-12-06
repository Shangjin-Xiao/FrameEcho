@file:androidx.annotation.OptIn(UnstableApi::class)

package com.shangjin.frameecho.app.ui.player

import android.Manifest
import androidx.media3.common.util.UnstableApi
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.shangjin.frameecho.core.media.utils.LogUtils
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import com.shangjin.frameecho.R
import com.shangjin.frameecho.app.intent.ExportedMediaActionResult
import com.shangjin.frameecho.app.intent.ExportedMediaDispatcher
import com.shangjin.frameecho.app.intent.InboundVideoEvent
import com.shangjin.frameecho.app.ui.components.ALL_ONBOARDING_STEP_KEYS
import com.shangjin.frameecho.app.ui.components.LEGACY_ONBOARDING_STEP_KEYS
import com.shangjin.frameecho.app.ui.components.OnboardingManager
import com.shangjin.frameecho.app.ui.components.OnboardingOverlay
import com.shangjin.frameecho.app.ui.components.ThumbnailTimeline
import com.shangjin.frameecho.app.ui.components.navigationBarBottomPadding
import com.shangjin.frameecho.app.ui.components.rememberAllOnboardingSteps
import com.shangjin.frameecho.app.ui.export.ExportSettingsSheet
import com.shangjin.frameecho.app.ui.player.components.EmptyState
import com.shangjin.frameecho.app.ui.player.components.FrameInfoCard
import com.shangjin.frameecho.app.ui.player.components.PendingExternalVideoDialog
import com.shangjin.frameecho.app.ui.player.components.PlaybackControls
import com.shangjin.frameecho.app.ui.player.components.PlayerBottomBar
import com.shangjin.frameecho.app.ui.player.components.PlayerTopBar
import com.shangjin.frameecho.app.ui.player.components.VideoSurface
import com.shangjin.frameecho.core.model.ExportResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope

/**
 * Main player screen with M3 design — video playback and frame capture controls.
 *
 * Design choices:
 * - PlayerView built-in controller is disabled; custom M3 controls are used instead.
 * - Single progress slider (no duplicate progress bars).
 * - Bottom bar: toggle buttons (mute, motion photo, metadata) + capture FAB.
 * - Dragging slider seeks video in real-time for instant preview.
 * - ExoPlayer (Media3) is the optimal engine — only the UI layer is customized.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(
    viewModel: PlayerViewModel = viewModel(),
    inboundVideoEvent: InboundVideoEvent? = null,
    isResolvingInboundVideo: Boolean = false,
    onInboundVideoEventConsumed: (Long) -> Unit = {},
    onExitExternalSession: () -> Unit = {},
    onNavigateToAbout: () -> Unit = {},
    onLaunchVideoPicker: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    if (!viewModel.isInitialized) {
        LaunchedEffect(Unit) {
            viewModel.initialize(context)
        }
    }

    if (inboundVideoEvent != null) {
        LaunchedEffect(inboundVideoEvent) {
            viewModel.initialize(context)
            when (inboundVideoEvent) {
                is InboundVideoEvent.OpenVideo -> viewModel.onExternalVideoReceived(inboundVideoEvent.uri)
                is InboundVideoEvent.Error -> viewModel.onExternalVideoError(inboundVideoEvent.error)
            }
            onInboundVideoEventConsumed(inboundVideoEvent.id)
        }
    }

    val fallbackVideoPickerLauncher = if (onLaunchVideoPicker == null) {
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.GetContent()
        ) { uri: Uri? ->
            uri?.let { viewModel.setVideoUri(it) }
        }
    } else {
        null
    }
    val launchVideoPicker: () -> Unit = onLaunchVideoPicker ?: {
        fallbackVideoPickerLauncher?.launch("video/*")
    }

    // 按需懒加载 ExoPlayer：空状态阶段不创建解码渲染器与播放线程；首次加载视频时实例化并在会话内复用
    val exoPlayerHolder = remember { mutableStateOf<ExoPlayer?>(null) }
    val activeExoPlayer: ExoPlayer? = if (uiState.videoUri != null && exoPlayerHolder.value == null) {
        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
        ExoPlayer.Builder(context)
            .setRenderersFactory(renderersFactory)
            .experimentalSetDynamicSchedulingEnabled(true)
            .build()
            .apply {
                playWhenReady = false
            }
            .also { exoPlayerHolder.value = it }
    } else {
        exoPlayerHolder.value
    }

    // Back handler: end external Intent session to return to caller app, or return to in-app home
    BackHandler(enabled = uiState.videoUri != null) {
        if (uiState.isCapturing || uiState.isExporting) return@BackHandler
        val shouldExitExternalSession = uiState.isExternalSession
        activeExoPlayer?.stop()
        activeExoPlayer?.clearMediaItems()
        viewModel.clearVideoUri()
        if (shouldExitExternalSession) {
            onExitExternalSession()
        }
    }

    var pendingCaptureAfterPermission by remember { mutableStateOf(false) }
    val hapticFeedback = LocalHapticFeedback.current

    var showBufferingIndicator by remember { mutableStateOf(false) }

    // Scrub sync state (shared between PlaybackControls and ThumbnailTimeline)
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubPreviewPositionMs by remember { mutableLongStateOf(0L) }

    // Playback position collected without `by` so 250ms position polling never invalidates
    // this root scope — only leaf composables read `.value` via lambdas.
    val playbackPositionState = viewModel.playbackPositionMs.collectAsStateWithLifecycle()

    // Preview frame drawn over the surface while coarse-scrubbing. Collected without `by`
    // so this composable never reads the value — only VideoSurface does, via a lambda.
    val scrubPreviewState = viewModel.scrubPreview.collectAsState()
    // True between issuing a frame-exact seek and the player actually rendering it. The
    // preview is held until then, otherwise retiring it would flash the pre-seek frame.
    var awaitingSettledFrame by remember { mutableStateOf(false) }

    if (awaitingSettledFrame) {
        LaunchedEffect(Unit) {
            delay(1_500L)
            awaitingSettledFrame = false
            viewModel.clearScrubPreview()
        }
    }

    // Capture flash effect
    var showCaptureFlash by remember { mutableStateOf(false) }

    val runCaptureAndSave by rememberUpdatedState(newValue = {
        val player = activeExoPlayer
        if (player == null || uiState.isCapturing || uiState.isExporting) {
            Unit
        } else {
            hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
            player.pause()
            viewModel.updatePosition(player.currentPosition)
            viewModel.captureAndSave(uiState.exportConfig.motionPhoto)
        }
    })

    val writePermissionLauncher = if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission()
        ) { granted: Boolean ->
            if (granted && pendingCaptureAfterPermission) {
                pendingCaptureAfterPermission = false
                runCaptureAndSave()
            } else {
                pendingCaptureAfterPermission = false
            }
        }
    } else {
        null
    }

    if (uiState.exportResult is ExportResult.Success) {
        LaunchedEffect(uiState.exportResult) {
            showCaptureFlash = true
            delay(150)
            showCaptureFlash = false
        }
    }

    if (activeExoPlayer != null) {
        LaunchedEffect(activeExoPlayer, uiState.videoUri, uiState.videoSessionId) {
            uiState.videoUri?.let { uri ->
                if (activeExoPlayer.playWhenReady || activeExoPlayer.isPlaying) {
                    activeExoPlayer.pause()
                }
                val savedPositionMs = viewModel.playbackPositionMs.value.coerceAtLeast(0L)
                activeExoPlayer.setMediaItem(MediaItem.fromUri(uri), savedPositionMs)
                activeExoPlayer.prepare()
            }
        }

        LaunchedEffect(activeExoPlayer, uiState.isMuted) {
            activeExoPlayer.volume = if (uiState.isMuted) 0f else 1f
        }

        if (uiState.isPlaying) {
            LaunchedEffect(activeExoPlayer) {
                while (true) {
                    if (!isScrubbing) {
                        viewModel.updatePosition(activeExoPlayer.currentPosition)
                    }
                    delay(250L)
                }
            }
        }

        DisposableEffect(activeExoPlayer) {
            var bufferingDelayJob: Job? = null
            val listener = object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_BUFFERING) {
                        if (bufferingDelayJob == null && !showBufferingIndicator) {
                            bufferingDelayJob = scope.launch {
                                delay(500L)
                                showBufferingIndicator = true
                            }
                        }
                    } else {
                        bufferingDelayJob?.cancel()
                        bufferingDelayJob = null
                        if (showBufferingIndicator) {
                            showBufferingIndicator = false
                        }
                    }
                    if (playbackState == Player.STATE_READY) {
                        viewModel.updateDuration(activeExoPlayer.duration)
                        activeExoPlayer.videoFormat?.takeIf { it.frameRate > 0f }?.let { format ->
                            viewModel.updateVideoFrameRate(format.frameRate)
                        }
                    }
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int
                ) {
                    if (reason == Player.DISCONTINUITY_REASON_SEEK && !isScrubbing) {
                        viewModel.updatePosition(newPosition.positionMs)
                    }
                }

                override fun onRenderedFirstFrame() {
                    if (awaitingSettledFrame) {
                        awaitingSettledFrame = false
                        viewModel.clearScrubPreview()
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    viewModel.setPlaying(isPlaying)
                    if (!isPlaying && !isScrubbing) {
                        viewModel.updatePosition(activeExoPlayer.currentPosition)
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    bufferingDelayJob?.cancel()
                    bufferingDelayJob = null
                    if (showBufferingIndicator) {
                        showBufferingIndicator = false
                    }
                    if (awaitingSettledFrame) {
                        awaitingSettledFrame = false
                        viewModel.clearScrubPreview()
                    }
                    LogUtils.w(
                        context,
                        "PlayerScreen",
                        "ExoPlayer playback error (code=${error.errorCode})",
                        error
                    )
                    viewModel.onPlaybackError(error.errorCode, error.cause)
                }
            }
            activeExoPlayer.addListener(listener)

            onDispose {
                bufferingDelayJob?.cancel()
                activeExoPlayer.removeListener(listener)
                activeExoPlayer.release()
            }
        }

        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner, activeExoPlayer) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_STOP -> {
                        if (activeExoPlayer.playWhenReady || activeExoPlayer.isPlaying) {
                            activeExoPlayer.pause()
                        }
                    }
                    Lifecycle.Event.ON_DESTROY -> {
                        activeExoPlayer.stop()
                        activeExoPlayer.clearMediaItems()
                    }
                    else -> { /* no-op */ }
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
    }

    if (uiState.exportResult != null) {
        val exportSuccessMsg = stringResource(R.string.export_success_message)
        val exportFallbackMsg = stringResource(R.string.export_format_fallback_message)
        val exportAudioDroppedMsg = stringResource(R.string.export_audio_dropped_message)
        val exportFallbackAudioDroppedMsg = stringResource(R.string.export_fallback_audio_dropped_message)
        val shareActionLabel = stringResource(R.string.snackbar_action_share)
        val shareFrameChooserTitle = stringResource(R.string.share_captured_frame)
        val exportedFileUnavailableMsg = stringResource(R.string.error_exported_file_unavailable)
        val noAppToOpenMediaMsg = stringResource(R.string.error_no_app_to_open_media)

        ExportResultSnackbarEffect(
            exportResult = uiState.exportResult,
            snackbarHostState = snackbarHostState,
            snackbarCoroutineScope = scope,
            exportSuccessMsg = exportSuccessMsg,
            exportFallbackMsg = exportFallbackMsg,
            exportAudioDroppedMsg = exportAudioDroppedMsg,
            exportFallbackAudioDroppedMsg = exportFallbackAudioDroppedMsg,
            shareActionLabel = shareActionLabel,
            onClearExportResult = viewModel::clearExportResult,
            onShareExportedResult = { result ->
                val dispatchResult = ExportedMediaDispatcher.Default.share(
                    context = context,
                    outputPath = result.outputPath,
                    mimeType = result.format.mimeType,
                    chooserTitle = shareFrameChooserTitle
                )
                when (dispatchResult) {
                    ExportedMediaActionResult.SUCCESS -> null
                    ExportedMediaActionResult.FILE_UNAVAILABLE -> exportedFileUnavailableMsg
                    ExportedMediaActionResult.NO_APP_AVAILABLE -> noAppToOpenMediaMsg
                }
            }
        )
    }

    uiState.error?.let { activeError ->
        val captureErrorMsg = stringResource(R.string.error_capture_failed)
        val exportErrorMsgGeneric = stringResource(R.string.error_export_failed)
        val permissionErrorMsg = stringResource(R.string.error_permission_denied)
        val unsupportedVideoFormatMsg = stringResource(R.string.error_unsupported_video_format)
        val externalVideoAccessFailedMsg = stringResource(R.string.error_external_video_access_failed)
        LaunchedEffect(activeError) {
            val message = when (activeError) {
                is PlayerError.CaptureFailed -> captureErrorMsg
                is PlayerError.PermissionDenied -> permissionErrorMsg
                is PlayerError.UnsupportedVideoFormat -> unsupportedVideoFormatMsg
                is PlayerError.ExternalVideoAccessFailed -> externalVideoAccessFailedMsg
                is PlayerError.ExportFailed -> activeError.detail ?: exportErrorMsgGeneric
            }
            snackbarHostState.showSnackbar(
                message = message,
                duration = SnackbarDuration.Long
            )
            viewModel.clearError()
        }
    }

    var hasEverCapturedFrame by remember { mutableStateOf(false) }
    if (uiState.capturedFrame != null && !hasEverCapturedFrame) {
        hasEverCapturedFrame = true
    }

    Box(modifier = Modifier.fillMaxSize()) {
        PlayerScreenScaffold(
            topBar = {
                PlayerTopBar(
                    hasVideo = uiState.videoUri != null,
                    onSelectVideo = launchVideoPicker,
                    onOpenSettings = { viewModel.toggleExportSettings() },
                    onNavigateToAbout = onNavigateToAbout
                )
            },
            bottomBar = {
                if (uiState.videoUri != null) {
                    PlayerBottomBar(
                        isMuted = uiState.isMuted,
                        motionPhotoEnabled = uiState.exportConfig.motionPhoto,
                        preserveMetadata = uiState.exportConfig.preserveMetadata,
                        isCapturing = uiState.isCapturing,
                        isExporting = uiState.isExporting,
                        onToggleMute = { viewModel.setMuted(!uiState.isMuted) },
                        onToggleMotionPhoto = {
                            viewModel.updateExportConfig(
                                uiState.exportConfig.copy(
                                    motionPhoto = !uiState.exportConfig.motionPhoto
                                )
                            )
                        },
                        onToggleMetadata = {
                            viewModel.updateExportConfig(
                                uiState.exportConfig.copy(
                                    preserveMetadata = !uiState.exportConfig.preserveMetadata
                                )
                            )
                        },
                        onCapture = {
                            if (uiState.isCapturing || uiState.isExporting) return@PlayerBottomBar
                            val requiresLegacyWritePermission = shouldRequestLegacyWritePermission(
                                sdkInt = Build.VERSION.SDK_INT,
                                hasCustomExportTreeUri = uiState.customExportTreeUri != null,
                                hasWriteExternalStoragePermission = {
                                    ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                                    ) == PackageManager.PERMISSION_GRANTED
                                }
                            )
                            if (requiresLegacyWritePermission) {
                                pendingCaptureAfterPermission = true
                                writePermissionLauncher?.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                return@PlayerBottomBar
                            }
                            runCaptureAndSave()
                        }
                    )
                }
            },
            snackbarHost = {
                if (uiState.error != null ||
                    uiState.exportResult != null ||
                    snackbarHostState.currentSnackbarData != null
                ) {
                    SnackbarHost(snackbarHostState)
                }
            },
            containerColor = if (uiState.videoUri != null) {
                androidx.compose.ui.graphics.Color.Unspecified
            } else {
                MaterialTheme.colorScheme.background
            }
        ) { paddingValues ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
            ) {
                val exoPlayer = activeExoPlayer
                if (uiState.videoUri != null && exoPlayer != null) {
                    // Video Player
                    VideoSurface(
                        exoPlayer = exoPlayer,
                        isExporting = uiState.isExporting,
                        showBufferingIndicator = showBufferingIndicator,
                        isSliderDragging = isScrubbing,
                        showCaptureFlash = showCaptureFlash,
                        onTogglePlayPause = {
                            if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                        },
                        onCancelExport = { viewModel.cancelExport() },
                        scrubPreview = { scrubPreviewState.value },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    )

                    // Playback controls with fine scrubbing
                    PlaybackControls(
                        exoPlayer = exoPlayer,
                        currentPositionMs = { playbackPositionState.value },
                        durationMs = uiState.durationMs,
                        isPlaying = uiState.isPlaying,
                        videoFrameRate = uiState.videoFrameRate,
                        isExporting = uiState.isExporting,
                        seekIntervalMs = uiState.seekIntervalMs,
                        onUpdatePosition = { viewModel.updatePosition(it) },
                        onTogglePlayPause = {
                            if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                        },
                        onSeekTo = { exoPlayer.seekTo(it) },
                        // Pre-warm the preview decoding session on pointer-down before touch-slop
                        // confirmation, while keeping onDragStarted for confirmed slider drags.
                        onSliderPressStarted = { viewModel.warmUpScrubPreview() },
                        onDragStarted = { viewModel.beginScrubPreview() },
                        onDragEnded = { /* preview retires when the final seek renders */ },
                        onScrubStateChanged = { scrubbing, posMs, isFine ->
                            isScrubbing = scrubbing
                            scrubPreviewPositionMs = posMs
                            // Coarse drag wants speed, so it gets the extractor's preview.
                            // Fine scrub wants the exact frame, which only the real decoder
                            // can give — drop the preview and let it show through.
                            if (scrubbing && !isFine) {
                                // Moving again — cancel the pending hand-back to the surface.
                                awaitingSettledFrame = false
                                viewModel.requestScrubPreview(posMs)
                            } else if (isFine && scrubPreviewState.value != null) {
                                viewModel.clearScrubPreview()
                            }
                        },
                        isScrubPreviewLive = { scrubPreviewState.value != null },
                        onExactSeekIssued = { awaitingSettledFrame = true }
                    )

                    // Thumbnail timeline strip
                    if (uiState.thumbnailCount > 0) {
                        Surface(
                            tonalElevation = 2.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            val onThumbnailClick = remember(exoPlayer, viewModel) {
                                { index: Int ->
                                    val state = viewModel.uiState.value
                                    val denominator =
                                        (state.thumbnailCount - 1).coerceAtLeast(1)
                                    val newPosition = (state.durationMs * index) / denominator
                                    exoPlayer.seekTo(newPosition)
                                    viewModel.updatePosition(newPosition)
                                }
                            }

                            ThumbnailTimeline(
                                thumbnailCount = uiState.thumbnailCount,
                                // Passed as a lambda so the position read happens inside
                                // ThumbnailTimeline: a scrub then recomposes only the strip
                                // instead of this whole Column.
                                currentPositionFraction = {
                                    val durationMs = uiState.durationMs
                                    if (durationMs > 0) {
                                        val posMs =
                                            if (isScrubbing) scrubPreviewPositionMs else playbackPositionState.value
                                        (posMs.toFloat() / durationMs).coerceIn(0f, 1f)
                                    } else 0f
                                },
                                isScrubbing = isScrubbing,
                                getThumbnail = viewModel::getThumbnail,
                                requestThumbnail = viewModel::requestThumbnail,
                                onThumbnailClick = onThumbnailClick,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            )
                        }
                    }

                    // Frame info card (persistent preview + system share & external view)
                    if (hasEverCapturedFrame) {
                        val isBusyExporting = uiState.isCapturing || uiState.isExporting
                        val lastExported = uiState.lastExportSuccess
                        val canOpenOrShare = !isBusyExporting &&
                            lastExported != null &&
                            lastExported.outputPath.isNotBlank()
                        val shareFrameChooserTitle =
                            if (canOpenOrShare) stringResource(R.string.share_captured_frame) else ""
                        val viewFrameChooserTitle =
                            if (canOpenOrShare) stringResource(R.string.view_captured_frame) else ""
                        val exportedFileUnavailableMsg =
                            if (canOpenOrShare) stringResource(R.string.error_exported_file_unavailable) else ""
                        val noAppToOpenMediaMsg =
                            if (canOpenOrShare) stringResource(R.string.error_no_app_to_open_media) else ""

                        FrameInfoCard(
                            capturedFrame = uiState.capturedFrame,
                            previewBitmap = uiState.capturedPreviewBitmap,
                            isMotionPhoto = lastExported?.isMotionPhoto ?: uiState.isCapturedMotionPhoto,
                            isExporting = isBusyExporting,
                            canOpenOrShare = canOpenOrShare,
                            onShareClick = {
                                val target = uiState.lastExportSuccess
                                if (target != null && !uiState.isCapturing && !uiState.isExporting) {
                                    val dispatchResult = ExportedMediaDispatcher.Default.share(
                                        context = context,
                                        outputPath = target.outputPath,
                                        mimeType = target.format.mimeType,
                                        chooserTitle = shareFrameChooserTitle
                                    )
                                    val errorText = when (dispatchResult) {
                                        ExportedMediaActionResult.SUCCESS -> null
                                        ExportedMediaActionResult.FILE_UNAVAILABLE -> exportedFileUnavailableMsg
                                        ExportedMediaActionResult.NO_APP_AVAILABLE -> noAppToOpenMediaMsg
                                    }
                                    if (errorText != null) {
                                        scope.launch {
                                            snackbarHostState.currentSnackbarData?.dismiss()
                                            snackbarHostState.showSnackbar(
                                                message = errorText,
                                                duration = SnackbarDuration.Long
                                            )
                                        }
                                    }
                                }
                            },
                            onViewClick = {
                                val target = uiState.lastExportSuccess
                                if (target != null && !uiState.isCapturing && !uiState.isExporting) {
                                    val dispatchResult = ExportedMediaDispatcher.Default.view(
                                        context = context,
                                        outputPath = target.outputPath,
                                        mimeType = target.format.mimeType,
                                        chooserTitle = viewFrameChooserTitle
                                    )
                                    val errorText = when (dispatchResult) {
                                        ExportedMediaActionResult.SUCCESS -> null
                                        ExportedMediaActionResult.FILE_UNAVAILABLE -> exportedFileUnavailableMsg
                                        ExportedMediaActionResult.NO_APP_AVAILABLE -> noAppToOpenMediaMsg
                                    }
                                    if (errorText != null) {
                                        scope.launch {
                                            snackbarHostState.currentSnackbarData?.dismiss()
                                            snackbarHostState.showSnackbar(
                                                message = errorText,
                                                duration = SnackbarDuration.Long
                                            )
                                        }
                                    }
                                }
                            }
                        )
                    }
                } else if (isResolvingInboundVideo || inboundVideoEvent is InboundVideoEvent.OpenVideo) {
                    val loadingLabel = stringResource(R.string.video_loading)
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.semantics { contentDescription = loadingLabel }
                        )
                    }
                } else {
                    // Empty state
                    EmptyState(
                        onSelectVideo = launchVideoPicker
                    )
                }
            }

            if (uiState.pendingExternalVideoUri != null &&
                !uiState.deferPendingExternalSwitchUntilExportEnds
            ) {
                PendingExternalVideoDialog(
                    isExportStillRunning = uiState.isCapturing || uiState.isExporting,
                    onSwitchNow = { viewModel.confirmReplaceWithExternalVideo() },
                    onSwitchAfterExport = { viewModel.switchToExternalVideoAfterExport() },
                    onKeepCurrent = { viewModel.dismissPendingExternalVideo() }
                )
            }

            // Export settings bottom sheet
            if (uiState.showExportSettings) {
                val folderPickerLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocumentTree()
                ) { uri: Uri? ->
                    if (uri != null) {
                        try {
                            context.contentResolver.takePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            )
                        } catch (e: SecurityException) {
                            LogUtils.w(context, "PlayerScreen", "Failed to take persistable URI permission", e)
                        }
                        viewModel.setCustomExportTreeUri(uri)
                    }
                }
                ExportSettingsSheet(
                    config = uiState.exportConfig,
                    onConfigChange = { viewModel.updateExportConfig(it) },
                    rememberQuickSettings = uiState.rememberQuickSettings,
                    onRememberQuickSettingsChange = { viewModel.setRememberQuickSettings(it) },
                    onDismiss = { viewModel.toggleExportSettings() },
                    customExportTreeUri = uiState.customExportTreeUri,
                    onPickCustomFolder = { folderPickerLauncher.launch(null) },
                    onClearCustomFolder = { viewModel.setCustomExportTreeUri(null) }
                )
            }
        }

        uiState.videoUri?.let { activeUri ->
            DeferredPlayerOnboarding(
                videoUri = activeUri,
                scope = scope
            )
        }
    }
}

/**
 * 零 `SubcomposeLayout` 的轻量播放页骨架容器：
 * 使用单遍 `Box + Column` 替代 Material 3 `Scaffold` 的 5 路子组合（topBar / bottomBar / snackbar / fab / body），
 * 消除首帧重复组合开销，同时保持主体区域 `PaddingValues` 契约与子组件结构一致。
 */
@Composable
private fun PlayerScreenScaffold(
    modifier: Modifier = Modifier,
    topBar: @Composable () -> Unit,
    bottomBar: @Composable () -> Unit,
    snackbarHost: @Composable () -> Unit,
    containerColor: androidx.compose.ui.graphics.Color,
    content: @Composable (PaddingValues) -> Unit
) {
    Box(
        modifier = if (containerColor != androidx.compose.ui.graphics.Color.Unspecified) {
            modifier.fillMaxSize().background(containerColor)
        } else {
            modifier.fillMaxSize()
        }
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            topBar()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                content(PaddingValues(0.dp))
            }
            bottomBar()
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = navigationBarBottomPadding())
        ) {
            snackbarHost()
        }
    }
}

@Composable
private fun DeferredPlayerOnboarding(
    videoUri: Uri,
    scope: CoroutineScope
) {
    val context = LocalContext.current
    var unseenKeySet by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showOnboarding by remember { mutableStateOf(false) }
    var onboardingStep by remember { mutableIntStateOf(0) }

    LaunchedEffect(videoUri) {
        delay(800)
        val manager = OnboardingManager(context)
        val unseen = manager.getUnseenStepKeys(ALL_ONBOARDING_STEP_KEYS, LEGACY_ONBOARDING_STEP_KEYS).toSet()
        if (unseen.isNotEmpty()) {
            unseenKeySet = unseen
            onboardingStep = 0
            showOnboarding = true
        }
    }

    if (showOnboarding && unseenKeySet.isNotEmpty()) {
        val onboardingManager = remember(context) { OnboardingManager(context) }
        val allOnboardingSteps = rememberAllOnboardingSteps()
        val unseenSteps = remember(allOnboardingSteps, unseenKeySet) {
            allOnboardingSteps.filter { it.key in unseenKeySet }
        }
        if (unseenSteps.isNotEmpty()) {
            OnboardingOverlay(
                steps = unseenSteps,
                currentStep = onboardingStep,
                onNextStep = {
                    if (onboardingStep < unseenSteps.size - 1) {
                        onboardingStep++
                    }
                },
                onSkip = {
                    showOnboarding = false
                    scope.launch {
                        onboardingManager.markAllSeen(ALL_ONBOARDING_STEP_KEYS)
                        onboardingManager.markOnboardingCompleted()
                    }
                },
                onFinish = {
                    showOnboarding = false
                    scope.launch {
                        onboardingManager.markAllSeen(ALL_ONBOARDING_STEP_KEYS)
                        onboardingManager.markOnboardingCompleted()
                    }
                }
            )
        }
    }
}

internal fun shouldRequestLegacyWritePermission(
    sdkInt: Int,
    hasCustomExportTreeUri: Boolean,
    hasWriteExternalStoragePermission: () -> Boolean
): Boolean =
    sdkInt <= Build.VERSION_CODES.P &&
        !hasCustomExportTreeUri &&
        !hasWriteExternalStoragePermission()

@Composable
internal fun ExportResultSnackbarEffect(
    exportResult: ExportResult?,
    snackbarHostState: SnackbarHostState,
    snackbarCoroutineScope: CoroutineScope,
    exportSuccessMsg: String,
    exportFallbackMsg: String,
    exportAudioDroppedMsg: String,
    exportFallbackAudioDroppedMsg: String,
    shareActionLabel: String,
    onClearExportResult: () -> Unit,
    onShareExportedResult: (ExportResult.Success) -> String?
) {
    val currentOnClearExportResult by rememberUpdatedState(onClearExportResult)
    val currentOnShareExportedResult by rememberUpdatedState(onShareExportedResult)

    LaunchedEffect(exportResult) {
        when (exportResult) {
            is ExportResult.Success -> {
                val message = when {
                    exportResult.formatFallbackOccurred && exportResult.audioDropped ->
                        exportFallbackAudioDroppedMsg.format(
                            exportResult.requestedFormat!!.name,
                            exportResult.format.name
                        )
                    exportResult.audioDropped -> exportAudioDroppedMsg
                    exportResult.formatFallbackOccurred -> exportFallbackMsg.format(
                        exportResult.requestedFormat!!.name,
                        exportResult.format.name
                    )
                    else -> exportSuccessMsg
                }
                val snackbarResult = snackbarHostState.showSnackbar(
                    message = message,
                    actionLabel = shareActionLabel,
                    duration = SnackbarDuration.Short
                )
                currentOnClearExportResult()
                if (snackbarResult == SnackbarResult.ActionPerformed) {
                    currentOnShareExportedResult(exportResult)?.let { errorText ->
                        snackbarCoroutineScope.launch {
                            snackbarHostState.currentSnackbarData?.dismiss()
                            snackbarHostState.showSnackbar(
                                message = errorText,
                                duration = SnackbarDuration.Long
                            )
                        }
                    }
                }
            }
            is ExportResult.Error -> {
                snackbarHostState.showSnackbar(
                    message = exportResult.message,
                    duration = SnackbarDuration.Long
                )
                currentOnClearExportResult()
            }
            null -> {}
        }
    }
}
