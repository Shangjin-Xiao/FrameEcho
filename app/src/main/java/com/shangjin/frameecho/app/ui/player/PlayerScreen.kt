@file:androidx.annotation.OptIn(UnstableApi::class)

package com.shangjin.frameecho.app.ui.player

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.shangjin.frameecho.R
import com.shangjin.frameecho.app.intent.ExportedMediaActionResult
import com.shangjin.frameecho.app.intent.ExportedMediaDispatcher
import com.shangjin.frameecho.app.intent.InboundVideoEvent
import com.shangjin.frameecho.app.ui.components.LEGACY_ONBOARDING_STEP_KEYS
import com.shangjin.frameecho.app.ui.components.OnboardingManager
import com.shangjin.frameecho.app.ui.components.OnboardingOverlay
import com.shangjin.frameecho.app.ui.components.ThumbnailTimeline
import com.shangjin.frameecho.app.ui.components.rememberAllOnboardingSteps
import com.shangjin.frameecho.app.ui.export.ExportSettingsSheet
import com.shangjin.frameecho.app.ui.player.components.EmptyState
import com.shangjin.frameecho.app.ui.player.components.FrameInfoCard
import com.shangjin.frameecho.app.ui.player.components.PendingExternalVideoDialog
import com.shangjin.frameecho.app.ui.player.components.PlaybackControls
import com.shangjin.frameecho.app.ui.player.components.PlayerBottomBar
import com.shangjin.frameecho.app.ui.player.components.PlayerTopBar
import com.shangjin.frameecho.app.ui.player.components.VideoSurface
import com.shangjin.frameecho.core.media.utils.LogUtils
import com.shangjin.frameecho.core.model.ExportErrorType
import com.shangjin.frameecho.core.model.ExportResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val scope = rememberCoroutineScope()

    // Onboarding state — version-based, only shows unseen steps
    val onboardingManager = remember { OnboardingManager(context) }
    val allOnboardingSteps = rememberAllOnboardingSteps()
    var unseenSteps by remember {
        mutableStateOf<List<com.shangjin.frameecho.app.ui.components.OnboardingStep>>(emptyList())
    }
    var showOnboarding by remember { mutableStateOf(false) }
    var onboardingStep by remember { mutableIntStateOf(0) }

    val isOnboardingActive = showOnboarding && uiState.videoUri != null && unseenSteps.isNotEmpty()

    // Trigger onboarding when a video is loaded — only show unseen steps
    LaunchedEffect(uiState.videoUri) {
        if (uiState.videoUri != null) {
            val allKeys = allOnboardingSteps.map { it.key }
            val unseenKeys = onboardingManager.getUnseenStepKeys(allKeys, LEGACY_ONBOARDING_STEP_KEYS).toSet()
            if (unseenKeys.isNotEmpty()) {
                unseenSteps = allOnboardingSteps.filter { it.key in unseenKeys }
                onboardingStep = 0
                delay(800)
                showOnboarding = true
            }
        } else {
            showOnboarding = false
            onboardingStep = 0
            unseenSteps = emptyList()
        }
    }

    // Persist each shown onboarding step incrementally so back-dismissing retains progress
    LaunchedEffect(isOnboardingActive, onboardingStep, unseenSteps) {
        if (isOnboardingActive && onboardingStep in unseenSteps.indices) {
            onboardingManager.markStepsSeen(setOf(unseenSteps[onboardingStep].key))
        }
    }

    // Initialize ViewModel
    LaunchedEffect(Unit) {
        viewModel.initialize(context)
    }

    // Consume external ACTION_VIEW / ACTION_SEND video events after ViewModel initialization
    LaunchedEffect(inboundVideoEvent) {
        val event = inboundVideoEvent ?: return@LaunchedEffect
        viewModel.initialize(context)
        when (event) {
            is InboundVideoEvent.OpenVideo -> viewModel.onExternalVideoReceived(event.uri)
            is InboundVideoEvent.Error -> viewModel.onExternalVideoError(event.error)
        }
        onInboundVideoEventConsumed(event.id)
    }

    // Video picker launcher (Android Photo Picker with automatic document fallback on older APIs)
    val videoPickerLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.PickVisualMedia(),
        ) { uri: Uri? ->
            uri?.let { viewModel.setVideoUri(it) }
        }
    val launchVideoPicker: () -> Unit = {
        videoPickerLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly),
        )
    }

    // SAF folder picker launcher for custom export directory
    val folderPickerLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocumentTree(),
        ) { uri: Uri? ->
            if (uri != null) {
                try {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                } catch (e: SecurityException) {
                    LogUtils.w(context, "PlayerScreen", "Failed to take persistable URI permission", e)
                }
                viewModel.setCustomExportTreeUri(uri)
            }
        }

    // Playback position collected without `by` so 250ms position polling never invalidates
    // this root scope — only leaf composables read `.value` via lambdas.
    val playbackPositionState = viewModel.playbackPositionMs.collectAsStateWithLifecycle()

    // Preview frame drawn over the surface while coarse-scrubbing. Collected without `by`
    // so this composable never reads the value — only VideoSurface does, via a lambda.
    val scrubPreviewState = viewModel.scrubPreview.collectAsStateWithLifecycle()

    // Plain mutable bridge between the Scaffold bottom bar shutter button and the active video
    // session composable so empty-state composition never instantiates ExoPlayer.
    val captureBridge = remember { CaptureActionBridge() }

    // Plain mutable bridge allowing top-bar back and system BackHandler to stop/clear ExoPlayer
    // immediately when a video session is active, while keeping empty-state free of ExoPlayer.
    val sessionExitBridge = remember { SessionExitBridge() }

    val canNavigateBack = uiState.videoUri != null || uiState.isExternalSession
    val isBusy = uiState.isCapturing || uiState.isExporting
    val handleNavigateBack: () -> Unit = {
        val exitedExternalSession =
            viewModel.tryClearVideoSession {
                sessionExitBridge.onPrepareExit?.invoke()
            }
        if (exitedExternalSession == true) {
            onExitExternalSession()
        }
    }

    // Back handler for empty-state external session (e.g. cold-start validation failure):
    // active video sessions register their own BackHandler inside ActiveVideoSessionContent.
    BackHandler(enabled = uiState.videoUri == null && uiState.isExternalSession && !showOnboarding) {
        handleNavigateBack()
    }

    var pendingCaptureAfterPermission by remember { mutableStateOf(false) }

    val writePermissionLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) { granted: Boolean ->
            if (granted && pendingCaptureAfterPermission) {
                pendingCaptureAfterPermission = false
                captureBridge.onCapture?.invoke()
            } else {
                pendingCaptureAfterPermission = false
            }
        }

    // Localized strings for snackbar & exported media actions
    val exportFallbackMsg = stringResource(R.string.export_format_fallback_message)
    val exportAudioDroppedMsg = stringResource(R.string.export_audio_dropped_message)
    val exportFallbackAudioDroppedMsg = stringResource(R.string.export_fallback_audio_dropped_message)
    val shareActionLabel = stringResource(R.string.snackbar_action_share)
    val shareFrameChooserTitle = stringResource(R.string.share_captured_frame)
    val viewFrameChooserTitle = stringResource(R.string.view_captured_frame)
    val exportedFileUnavailableMsg = stringResource(R.string.error_exported_file_unavailable)
    val noAppToOpenMediaMsg = stringResource(R.string.error_no_app_to_open_media)
    val exportErrorOutOfMemoryMsg = stringResource(R.string.error_export_out_of_memory)
    val exportErrorStoragePermissionMsg = stringResource(R.string.error_export_storage_permission_denied)
    val exportErrorClipExtractionMsg = stringResource(R.string.error_export_clip_extraction_failed)
    val exportErrorMotionFailedMsg = stringResource(R.string.error_export_motion_failed)
    val exportErrorMsgGeneric = stringResource(R.string.error_export_failed)

    val resolveExportErrorMessage: (ExportErrorType) -> String = { errorType ->
        when (resolveExportErrorMessageRes(errorType)) {
            R.string.error_export_out_of_memory -> exportErrorOutOfMemoryMsg
            R.string.error_export_storage_permission_denied -> exportErrorStoragePermissionMsg
            R.string.error_export_clip_extraction_failed -> exportErrorClipExtractionMsg
            R.string.error_export_motion_failed -> exportErrorMotionFailedMsg
            else -> exportErrorMsgGeneric
        }
    }

    val resolveDispatchErrorMessage: (ExportedMediaActionResult) -> String? = { dispatchResult ->
        when (dispatchResult) {
            ExportedMediaActionResult.SUCCESS -> null
            ExportedMediaActionResult.FILE_UNAVAILABLE -> exportedFileUnavailableMsg
            ExportedMediaActionResult.NO_APP_AVAILABLE -> noAppToOpenMediaMsg
        }
    }

    // Show export result
    ExportResultSnackbarEffect(
        exportResult = uiState.exportResult,
        snackbarHostState = snackbarHostState,
        snackbarCoroutineScope = scope,
        exportFallbackMsg = exportFallbackMsg,
        exportAudioDroppedMsg = exportAudioDroppedMsg,
        exportFallbackAudioDroppedMsg = exportFallbackAudioDroppedMsg,
        shareActionLabel = shareActionLabel,
        resolveErrorMessage = resolveExportErrorMessage,
        onClearExportResult = viewModel::clearExportResult,
        onShareExportedResult = { result ->
            val dispatchResult =
                ExportedMediaDispatcher.Default.share(
                    context = context,
                    outputPath = result.outputPath,
                    mimeType = result.format.mimeType,
                    chooserTitle = shareFrameChooserTitle,
                )
            resolveDispatchErrorMessage(dispatchResult)
        },
    )

    // Show errors
    val captureErrorMsg = stringResource(R.string.error_capture_failed)
    val permissionErrorMsg = stringResource(R.string.error_permission_denied)
    val unsupportedVideoFormatMsg = stringResource(R.string.error_unsupported_video_format)
    val externalVideoAccessFailedMsg = stringResource(R.string.error_external_video_access_failed)
    val returnActionLabel = stringResource(R.string.snackbar_action_return)
    PlayerErrorSnackbarEffect(
        error = uiState.error,
        showReturnToPreviousAppAction = uiState.videoUri == null && uiState.isExternalSession,
        snackbarHostState = snackbarHostState,
        captureErrorMsg = captureErrorMsg,
        exportErrorMsgGeneric = exportErrorMsgGeneric,
        permissionErrorMsg = permissionErrorMsg,
        unsupportedVideoFormatMsg = unsupportedVideoFormatMsg,
        externalVideoAccessFailedMsg = externalVideoAccessFailedMsg,
        returnActionLabel = returnActionLabel,
        onClearError = viewModel::clearError,
        onReturnToPreviousApp = handleNavigateBack,
    )

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
            topBar = {
                PlayerTopBar(
                    hasVideo = uiState.videoUri != null,
                    showNavigateBack = canNavigateBack,
                    isExternalSession = uiState.isExternalSession,
                    isNavigateBackEnabled = !isBusy,
                    scrollBehavior = scrollBehavior,
                    onNavigateBack = handleNavigateBack,
                    onSelectVideo = launchVideoPicker,
                    onOpenSettings = { viewModel.toggleExportSettings() },
                    onReplayOnboarding = {
                        unseenSteps = allOnboardingSteps
                        onboardingStep = 0
                        showOnboarding = true
                    },
                    onNavigateToAbout = onNavigateToAbout,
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
                                    motionPhoto = !uiState.exportConfig.motionPhoto,
                                ),
                            )
                        },
                        onToggleMetadata = {
                            viewModel.updateExportConfig(
                                uiState.exportConfig.copy(
                                    preserveMetadata = !uiState.exportConfig.preserveMetadata,
                                ),
                            )
                        },
                        onCapture = {
                            if (uiState.isCapturing || uiState.isExporting) return@PlayerBottomBar
                            val requiresLegacyWritePermission =
                                shouldRequestLegacyWritePermission(
                                    sdkInt = Build.VERSION.SDK_INT,
                                    hasCustomExportTreeUri = uiState.customExportTreeUri != null,
                                    hasWriteExternalStoragePermission = {
                                        ContextCompat.checkSelfPermission(
                                            context,
                                            Manifest.permission.WRITE_EXTERNAL_STORAGE,
                                        ) == PackageManager.PERMISSION_GRANTED
                                    },
                                )
                            if (requiresLegacyWritePermission) {
                                pendingCaptureAfterPermission = true
                                writePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                return@PlayerBottomBar
                            }
                            captureBridge.onCapture?.invoke()
                        },
                    )
                }
            },
            snackbarHost = { SnackbarHost(snackbarHostState) },
            containerColor = MaterialTheme.colorScheme.background,
        ) { paddingValues ->
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(paddingValues),
            ) {
                val activeVideoUri = uiState.videoUri
                if (activeVideoUri != null) {
                    ActiveVideoSessionContent(
                        videoUri = activeVideoUri,
                        uiState = uiState,
                        viewModel = viewModel,
                        isOnboardingVisible = isOnboardingActive,
                        playbackPositionState = playbackPositionState,
                        scrubPreviewState = scrubPreviewState,
                        captureBridge = captureBridge,
                        sessionExitBridge = sessionExitBridge,
                        snackbarHostState = snackbarHostState,
                        snackbarScope = scope,
                        shareFrameChooserTitle = shareFrameChooserTitle,
                        viewFrameChooserTitle = viewFrameChooserTitle,
                        resolveDispatchErrorMessage = resolveDispatchErrorMessage,
                        onExitExternalSession = onExitExternalSession,
                    )
                } else if (isResolvingInboundVideo || inboundVideoEvent is InboundVideoEvent.OpenVideo) {
                    val loadingLabel = stringResource(R.string.video_loading)
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.semantics { contentDescription = loadingLabel },
                        )
                    }
                } else {
                    // Empty state
                    EmptyState(
                        onSelectVideo = launchVideoPicker,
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
                    onKeepCurrent = { viewModel.dismissPendingExternalVideo() },
                )
            }

            // Export settings bottom sheet
            if (uiState.showExportSettings) {
                ExportSettingsSheet(
                    config = uiState.exportConfig,
                    onConfigChange = { viewModel.updateExportConfig(it) },
                    rememberQuickSettings = uiState.rememberQuickSettings,
                    onRememberQuickSettingsChange = { viewModel.setRememberQuickSettings(it) },
                    onDismiss = { viewModel.toggleExportSettings() },
                    customExportTreeUri = uiState.customExportTreeUri,
                    onPickCustomFolder = { folderPickerLauncher.launch(null) },
                    onClearCustomFolder = { viewModel.setCustomExportTreeUri(null) },
                )
            }
        }

        // Onboarding overlay — shows only unseen steps one bubble at a time
        if (isOnboardingActive) {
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
                    // Mark all steps (both seen and unseen) as seen
                    scope.launch {
                        onboardingManager.markAllSeen(allOnboardingSteps.map { it.key })
                        onboardingManager.markOnboardingCompleted()
                    }
                },
                onFinish = {
                    showOnboarding = false
                    scope.launch {
                        onboardingManager.markAllSeen(allOnboardingSteps.map { it.key })
                        onboardingManager.markOnboardingCompleted()
                    }
                },
                onDismiss = {
                    showOnboarding = false
                },
            )
        }
    }
}

/**
 * Lightweight non-state bridge connecting the Scaffold bottom bar shutter button
 * with [ActiveVideoSessionContent] without triggering recomposition or leaking
 * ExoPlayer creation into the empty-state root scope.
 */
internal class CaptureActionBridge {
    var onCapture: (() -> Unit)? = null

    fun bind(action: () -> Unit) {
        onCapture = action
    }

    fun unbind(action: () -> Unit) {
        if (onCapture === action) {
            onCapture = null
        }
    }
}

/**
 * Lightweight non-state bridge allowing [PlayerScreen]'s top-bar back button and [BackHandler]
 * to stop and clear `ExoPlayer` immediately on exit without instantiating the player in empty state.
 */
internal class SessionExitBridge {
    var onPrepareExit: (() -> Unit)? = null

    fun bind(action: () -> Unit) {
        onPrepareExit = action
    }

    fun unbind(action: () -> Unit) {
        if (onPrepareExit === action) {
            onPrepareExit = null
        }
    }
}

/**
 * Active video playback session scoped strictly to when `uiState.videoUri != null`.
 *
 * Keeping `ExoPlayer`, [PlayerSeekCoordinator], and all player lifecycle effects inside this
 * child composable ensures zero ExoPlayer/HandlerThread initialization on empty-state cold start
 * or empty-state navigation round-trips, and releases the player immediately upon returning home.
 */
@Composable
private fun ColumnScope.ActiveVideoSessionContent(
    videoUri: Uri,
    uiState: PlayerUiState,
    viewModel: PlayerViewModel,
    isOnboardingVisible: Boolean,
    playbackPositionState: State<Long>,
    scrubPreviewState: State<Bitmap?>,
    captureBridge: CaptureActionBridge,
    sessionExitBridge: SessionExitBridge,
    snackbarHostState: SnackbarHostState,
    snackbarScope: CoroutineScope,
    shareFrameChooserTitle: String,
    viewFrameChooserTitle: String,
    resolveDispatchErrorMessage: (ExportedMediaActionResult) -> String?,
    onExitExternalSession: () -> Unit,
) {
    val context = LocalContext.current
    val hostView = LocalView.current
    val playerContext = context.applicationContext ?: context
    val sessionScope = rememberCoroutineScope()
    val hapticFeedback = LocalHapticFeedback.current
    val playbackAudioAttributes = remember { createPlaybackAudioAttributes() }
    val initialMuted = uiState.isMuted

    // ExoPlayer instance — created lazily only when a video session is active,
    // and released automatically in DisposableEffect.onDispose when leaving composition.
    val exoPlayer =
        remember(playerContext, playbackAudioAttributes) {
            val renderersFactory =
                DefaultRenderersFactory(playerContext)
                    .setEnableDecoderFallback(true)
            val mediaSourceFactory =
                DefaultMediaSourceFactory(playerContext)
                    .experimentalSetCodecsToParseWithinGopSampleDependencies(
                        C.VIDEO_CODEC_FLAG_H264 or C.VIDEO_CODEC_FLAG_H265,
                    )
            ExoPlayer
                .Builder(playerContext)
                .setRenderersFactory(renderersFactory)
                .setMediaSourceFactory(mediaSourceFactory)
                .setAudioAttributes(playbackAudioAttributes, !initialMuted)
                .setHandleAudioBecomingNoisy(true)
                .experimentalSetDynamicSchedulingEnabled(true)
                .build()
                .apply {
                    playWhenReady = false
                }
        }

    // Low-frequency playback ended state (flips only on STATE_ENDED entry/exit or session change)
    var isPlaybackEnded by remember { mutableStateOf(false) }

    // Scrub sync state (shared between PlaybackControls and ThumbnailTimeline)
    var isScrubbing by remember { mutableStateOf(false) }
    val scrubPreviewPositionMs = remember { mutableLongStateOf(0L) }

    // Monotonic error token to abort active slider drags when ExoPlayer errors mid-scrub
    var playbackErrorGeneration by remember { mutableIntStateOf(0) }

    // Capture flash effect
    var showCaptureFlash by remember { mutableStateOf(false) }

    // Guard against accidental edge-swipe back exits while scrubbing or browsing
    val backExitGuard = remember { BackExitGuard() }
    val backPressAgainMsg = stringResource(R.string.back_press_again_to_exit_video)
    val backPressCloseActionLabel = stringResource(R.string.back_press_close_action)

    // Keep screen awake during active playback, frame capture, and motion photo export
    val keepScreenOn =
        shouldKeepScreenOn(
            isPlaying = uiState.isPlaying,
            isCapturing = uiState.isCapturing,
            isExporting = uiState.isExporting,
        )
    DisposableEffect(hostView, keepScreenOn) {
        hostView.keepScreenOn = keepScreenOn
        onDispose {
            hostView.keepScreenOn = false
        }
    }

    // Coordinates seek precision, GOP pre-warm anchors, preview handoff, and initial-only
    // buffering indicator without subscribing this scope to transient seek states.
    val seekCoordinator =
        remember(exoPlayer, viewModel) {
            PlayerSeekCoordinator(
                scope = sessionScope,
                isScrubPreviewLive = { scrubPreviewState.value != null },
                onClearScrubPreview = { viewModel.clearScrubPreview() },
            )
        }

    // Stop and clear playback immediately before clearing the video URI so audio cannot linger
    // while recomposition unmounts this composable, leaving final release() to DisposableEffect.
    val closeVideoSession: () -> Unit = {
        if (!viewModel.isCaptureOrExportActive()) {
            val shouldExitExternalSession = viewModel.uiState.value.isExternalSession
            isScrubbing = false
            backExitGuard.reset()
            seekCoordinator.onVideoCleared(exoPlayer)
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
            viewModel.clearVideoUri()
            if (shouldExitExternalSession) {
                onExitExternalSession()
            }
        }
    }
    val currentCloseVideoSession by rememberUpdatedState(closeVideoSession)
    val currentIsScrubbing by rememberUpdatedState(isScrubbing)
    val currentVideoSessionId by rememberUpdatedState(uiState.videoSessionId)
    val dismissBackConfirmSnackbarIfShowing: () -> Unit = {
        if (snackbarHostState.currentSnackbarData?.visuals?.message == backPressAgainMsg) {
            snackbarHostState.currentSnackbarData?.dismiss()
        }
    }

    // Back handler: disabled while onboarding overlay is visible; ignore while exporting or scrubbing;
    // require double-back or explicit Snackbar confirmation within 2 seconds to prevent accidental clears.
    BackHandler(enabled = !isOnboardingVisible) {
        when (
            backExitGuard.onBackPressed(
                nowMs = SystemClock.elapsedRealtime(),
                isCapturingOrExporting = viewModel.isCaptureOrExportActive(),
                isScrubbing = isScrubbing,
            )
        ) {
            BackPressDecision.IGNORE -> Unit
            BackPressDecision.PROMPT_CONFIRMATION -> {
                val promptedSessionId = uiState.videoSessionId
                snackbarScope.launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    val autoDismissJob =
                        launch {
                            delay(BackExitGuard.CONFIRM_WINDOW_MS)
                            dismissBackConfirmSnackbarIfShowing()
                        }
                    val result =
                        try {
                            snackbarHostState.showSnackbar(
                                message = backPressAgainMsg,
                                actionLabel = backPressCloseActionLabel,
                                duration = SnackbarDuration.Short,
                            )
                        } finally {
                            autoDismissJob.cancel()
                        }
                    if (result == SnackbarResult.ActionPerformed &&
                        currentVideoSessionId == promptedSessionId &&
                        backExitGuard.confirmExit(
                            nowMs = SystemClock.elapsedRealtime(),
                            isCapturingOrExporting = viewModel.isCaptureOrExportActive(),
                            isScrubbing = currentIsScrubbing,
                        )
                    ) {
                        currentCloseVideoSession()
                    }
                }
            }
            BackPressDecision.EXIT_SESSION -> {
                snackbarHostState.currentSnackbarData?.dismiss()
                closeVideoSession()
            }
        }
    }

    // Bind immediate player teardown for PlayerTopBar's back button while this video session is active.
    DisposableEffect(sessionExitBridge, exoPlayer, seekCoordinator, snackbarHostState, backPressAgainMsg) {
        val prepareExit: () -> Unit = {
            isScrubbing = false
            backExitGuard.reset()
            dismissBackConfirmSnackbarIfShowing()
            seekCoordinator.onVideoCleared(exoPlayer)
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
        }
        sessionExitBridge.bind(prepareExit)
        onDispose {
            sessionExitBridge.unbind(prepareExit)
        }
    }

    val runCaptureAndSave by rememberUpdatedState(newValue = {
        if (uiState.isCapturing || uiState.isExporting) {
            Unit
        } else {
            hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
            val wasPlaying = exoPlayer.isPlaying
            exoPlayer.pause()
            val capturePositionMs =
                seekCoordinator.resolveCapturePositionMs(
                    exoPlayer = exoPlayer,
                    wasPlayingBeforeCapture = wasPlaying,
                )
            viewModel.updatePosition(capturePositionMs)
            viewModel.captureAndSave(uiState.exportConfig.motionPhoto)
        }
    })

    DisposableEffect(captureBridge, exoPlayer, seekCoordinator) {
        val action: () -> Unit = { runCaptureAndSave() }
        captureBridge.bind(action)
        onDispose {
            captureBridge.unbind(action)
        }
    }

    // Camera flash effect on successful export
    LaunchedEffect(uiState.exportResult) {
        if (uiState.exportResult is ExportResult.Success) {
            showCaptureFlash = true
        }
    }
    LaunchedEffect(showCaptureFlash) {
        if (showCaptureFlash) {
            try {
                delay(150)
            } finally {
                showCaptureFlash = false
            }
        }
    }

    // Update ExoPlayer when video URI or session changes
    LaunchedEffect(videoUri, uiState.videoSessionId) {
        isScrubbing = false
        isPlaybackEnded = false
        backExitGuard.reset()
        dismissBackConfirmSnackbarIfShowing()
        val savedPositionMs = viewModel.playbackPositionMs.value.coerceAtLeast(0L)
        seekCoordinator.onNewVideoSession(exoPlayer, savedPositionMs)
        exoPlayer.pause()
        exoPlayer.setMediaItem(MediaItem.fromUri(videoUri))
        exoPlayer.prepare()
        exoPlayer.seekTo(savedPositionMs)
        seekCoordinator.attachInitialSeekRenderBarrier(exoPlayer)
    }

    LaunchedEffect(exoPlayer, playbackAudioAttributes, uiState.isMuted) {
        applyMuteAndAudioFocus(
            exoPlayer = exoPlayer,
            audioAttributes = playbackAudioAttributes,
            isMuted = uiState.isMuted,
        )
    }

    // Periodically sync player position to ViewModel
    LaunchedEffect(uiState.isPlaying) {
        while (uiState.isPlaying) {
            if (!isScrubbing) {
                viewModel.updatePosition(exoPlayer.currentPosition)
            }
            delay(250L)
        }
    }

    // Listen to player state changes + extract frame rate from video track
    DisposableEffect(exoPlayer) {
        val listener =
            object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    seekCoordinator.onPlaybackStateChanged(playbackState)
                    isPlaybackEnded = playbackState == Player.STATE_ENDED
                    if (playbackState == Player.STATE_READY) {
                        val duration = exoPlayer.duration
                        if (duration > 0L && duration != seekCoordinator.lastReportedDurationMs) {
                            seekCoordinator.lastReportedDurationMs = duration
                            viewModel.updateDuration(duration)
                        }
                        // Extract frame rate from ExoPlayer's selected video track only when changed
                        val frameRate = exoPlayer.videoFormat?.frameRate ?: 0f
                        if (frameRate > 0f && frameRate != seekCoordinator.lastReportedFrameRate) {
                            seekCoordinator.lastReportedFrameRate = frameRate
                            viewModel.updateVideoFrameRate(frameRate)
                        }
                    } else if (playbackState == Player.STATE_ENDED && !seekCoordinator.isScrubbing) {
                        val endPositionMs =
                            exoPlayer.duration.takeIf { it > 0L }
                                ?: viewModel.uiState.value.durationMs
                                    .takeIf { it > 0L }
                                ?: exoPlayer.currentPosition.coerceAtLeast(0L)
                        viewModel.updatePosition(endPositionMs)
                    }
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int,
                ) {
                    seekCoordinator.onPositionDiscontinuity(reason, newPosition.positionMs)
                    // While scrubbing or while a newer exact seek target is settling, ignore stale
                    // seek discontinuities so coarse pre-warm keyframes never clobber the locked target.
                    if (reason == Player.DISCONTINUITY_REASON_SEEK &&
                        !seekCoordinator.isScrubbing &&
                        !seekCoordinator.hasPendingExactSeekOtherThan(newPosition.positionMs)
                    ) {
                        viewModel.updatePosition(newPosition.positionMs)
                    }
                }

                override fun onRenderedFirstFrame() {
                    seekCoordinator.onRenderedFirstFrame(exoPlayer)
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    seekCoordinator.onIsPlayingChanged(exoPlayer, isPlaying)
                    viewModel.setPlaying(isPlaying)
                    if (!isPlaying && !seekCoordinator.isScrubbing && !seekCoordinator.hasPendingSeek) {
                        viewModel.updatePosition(exoPlayer.currentPosition.coerceAtLeast(0L))
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    isScrubbing = false
                    playbackErrorGeneration++
                    seekCoordinator.onPlayerError(exoPlayer)
                    LogUtils.w(
                        context,
                        "PlayerScreen",
                        "ExoPlayer playback error (code=${error.errorCode})",
                        error,
                    )
                    viewModel.onPlaybackError(error.errorCode, error.cause)
                }
            }
        exoPlayer.addListener(listener)

        onDispose {
            seekCoordinator.onVideoCleared(exoPlayer)
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    // Pause ExoPlayer when app goes to background;
    // stop playback fully on ON_DESTROY to release codec resources promptly
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, exoPlayer) {
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_STOP -> exoPlayer.pause()
                    Lifecycle.Event.ON_DESTROY -> {
                        exoPlayer.stop()
                        exoPlayer.clearMediaItems()
                    }
                    else -> { /* no-op */ }
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val handleTogglePlayPause: () -> PlaybackTapFeedback? =
        remember(exoPlayer, seekCoordinator, viewModel) {
            {
                togglePlayback(
                    exoPlayer = exoPlayer,
                    onPrepareForPlayback = { seekCoordinator.prepareForPlayback(exoPlayer) },
                    onReplayResetPosition = {
                        isPlaybackEnded = false
                        viewModel.updatePosition(0L)
                    },
                )
            }
        }

    // Video Player
    VideoSurface(
        exoPlayer = exoPlayer,
        isExporting = uiState.isExporting,
        isPlaybackEnded = isPlaybackEnded,
        showBufferingIndicator = { seekCoordinator.showBufferingIndicator },
        isSliderDragging = isScrubbing,
        showCaptureFlash = showCaptureFlash,
        onTogglePlayPause = handleTogglePlayPause,
        onCancelExport = { viewModel.cancelExport() },
        scrubPreview = { scrubPreviewState.value },
        modifier =
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(MaterialTheme.colorScheme.surfaceContainerLow),
    )

    // Playback controls with fine scrubbing
    PlaybackControls(
        exoPlayer = exoPlayer,
        currentPositionMs = { playbackPositionState.value },
        durationMs = uiState.durationMs,
        isPlaying = uiState.isPlaying,
        isPlaybackEnded = isPlaybackEnded,
        videoFrameRate = uiState.videoFrameRate,
        isExporting = uiState.isExporting,
        seekIntervalMs = uiState.seekIntervalMs,
        onUpdatePosition = { viewModel.updatePosition(it) },
        onTogglePlayPause = { handleTogglePlayPause() },
        onSeekTo = { targetMs ->
            seekCoordinator.issueExactSeek(
                exoPlayer = exoPlayer,
                targetMs = targetMs,
                holdPreviewUntilRendered = false,
            )
        },
        // Pre-warm the preview decoding session on pointer-down before touch-slop
        // confirmation, while keeping onDragStarted for confirmed slider drags.
        onSliderPressStarted = { viewModel.warmUpScrubPreview() },
        onDragStarted = {
            backExitGuard.reset()
            dismissBackConfirmSnackbarIfShowing()
            viewModel.beginScrubPreview()
        },
        onDragEnded = { viewModel.preemptScrubPreview() },
        onScrubStateChanged = { scrubbing, posMs, isFine ->
            if (scrubbing) {
                backExitGuard.reset()
                dismissBackConfirmSnackbarIfShowing()
            }
            isScrubbing = scrubbing
            scrubPreviewPositionMs.longValue = posMs
            seekCoordinator.onScrubStateChanged(scrubbing, posMs, isFine)
            // Coarse drag wants speed, so it gets the extractor's preview.
            // Fine scrub wants the exact frame, which only the real decoder
            // can give — drop the preview and let it show through.
            if (scrubbing && !isFine) {
                viewModel.requestScrubPreview(posMs)
            } else {
                viewModel.endCoarseScrub()
                if (isFine && scrubPreviewState.value != null) {
                    viewModel.clearScrubPreview()
                }
            }
        },
        isScrubPreviewLive = { scrubPreviewState.value != null },
        onExactSeekIssued = { },
        videoSessionId = uiState.videoSessionId,
        playbackErrorSignal = playbackErrorGeneration,
        scrubAnchorPositionMs = {
            val anchor = seekCoordinator.lastAnchorPositionMs
            if (anchor != C.TIME_UNSET) {
                anchor
            } else if (seekCoordinator.hasRenderedFirstFrame) {
                exoPlayer.currentPosition.coerceAtLeast(0L)
            } else {
                playbackPositionState.value
            }
        },
        onEnableScrubbingMode = { params, startPosMs ->
            seekCoordinator.enableScrubbingMode(exoPlayer, params, startPosMs)
        },
        onCoarseSeekTo = { targetMs ->
            seekCoordinator.issueCoarseSeek(exoPlayer, targetMs)
        },
        onExactSeekTo = { targetMs, fromDragRelease, shouldResumePlayback ->
            if (fromDragRelease) {
                seekCoordinator.onDragReleaseExactSeek(
                    exoPlayer = exoPlayer,
                    targetMs = targetMs,
                    shouldResumePlayback = shouldResumePlayback,
                )
            } else {
                seekCoordinator.issueExactSeek(
                    exoPlayer = exoPlayer,
                    targetMs = targetMs,
                    holdPreviewUntilRendered = isScrubbing && scrubPreviewState.value != null,
                )
            }
        },
        onScrubModeAborted = { restoreStartPosition ->
            seekCoordinator.onScrubAborted(
                exoPlayer = exoPlayer,
                restoreStartPosition = restoreStartPosition,
            )
            viewModel.clearScrubPreview()
        },
    )

    // Thumbnail timeline strip
    if (uiState.thumbnailCount > 0) {
        Surface(
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            val onThumbnailClick =
                remember(exoPlayer, viewModel, seekCoordinator) {
                    { index: Int ->
                        val state = viewModel.uiState.value
                        val denominator =
                            (state.thumbnailCount - 1).coerceAtLeast(1)
                        val newPosition = (state.durationMs * index) / denominator
                        seekCoordinator.issueExactSeek(
                            exoPlayer = exoPlayer,
                            targetMs = newPosition,
                            holdPreviewUntilRendered = false,
                        )
                        viewModel.updatePosition(newPosition)
                    }
                }

            ThumbnailTimeline(
                thumbnailCount = uiState.thumbnailCount,
                durationMs = uiState.durationMs,
                // Passed as a lambda so the position read happens inside
                // ThumbnailTimeline: a scrub then recomposes only the strip
                // instead of this whole Column.
                currentPositionFraction = {
                    val durationMs = uiState.durationMs
                    if (durationMs > 0) {
                        val posMs =
                            if (isScrubbing) scrubPreviewPositionMs.longValue else playbackPositionState.value
                        (posMs.toFloat() / durationMs).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                },
                isScrubbing = isScrubbing,
                getThumbnail = viewModel::getThumbnail,
                requestThumbnail = viewModel::requestThumbnail,
                onThumbnailClick = onThumbnailClick,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .systemGestureExclusion()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
            )
        }
    }

    // Frame info card (persistent preview + system share & external view)
    val isBusyExporting = uiState.isCapturing || uiState.isExporting
    val lastExported = uiState.lastExportSuccess
    FrameInfoCard(
        capturedFrame = uiState.capturedFrame,
        previewBitmap = uiState.capturedPreviewBitmap,
        isMotionPhoto = lastExported?.isMotionPhoto ?: uiState.isCapturedMotionPhoto,
        isExporting = isBusyExporting,
        canOpenOrShare =
            !isBusyExporting &&
                lastExported != null &&
                lastExported.outputPath.isNotBlank(),
        onShareClick = {
            val target = uiState.lastExportSuccess
            if (target != null && !uiState.isCapturing && !uiState.isExporting) {
                val dispatchResult =
                    ExportedMediaDispatcher.Default.share(
                        context = context,
                        outputPath = target.outputPath,
                        mimeType = target.format.mimeType,
                        chooserTitle = shareFrameChooserTitle,
                    )
                resolveDispatchErrorMessage(dispatchResult)?.let { errorText ->
                    snackbarScope.launch {
                        snackbarHostState.currentSnackbarData?.dismiss()
                        snackbarHostState.showSnackbar(
                            message = errorText,
                            duration = SnackbarDuration.Long,
                        )
                    }
                }
            }
        },
        onViewClick = {
            val target = uiState.lastExportSuccess
            if (target != null && !uiState.isCapturing && !uiState.isExporting) {
                val dispatchResult =
                    ExportedMediaDispatcher.Default.view(
                        context = context,
                        outputPath = target.outputPath,
                        mimeType = target.format.mimeType,
                        chooserTitle = viewFrameChooserTitle,
                    )
                resolveDispatchErrorMessage(dispatchResult)?.let { errorText ->
                    snackbarScope.launch {
                        snackbarHostState.currentSnackbarData?.dismiss()
                        snackbarHostState.showSnackbar(
                            message = errorText,
                            duration = SnackbarDuration.Long,
                        )
                    }
                }
            }
        },
    )
}

internal fun shouldRequestLegacyWritePermission(
    sdkInt: Int,
    hasCustomExportTreeUri: Boolean,
    hasWriteExternalStoragePermission: () -> Boolean,
): Boolean =
    sdkInt <= Build.VERSION_CODES.P &&
        !hasCustomExportTreeUri &&
        !hasWriteExternalStoragePermission()

@StringRes
internal fun resolveExportErrorMessageRes(type: ExportErrorType): Int =
    when (type) {
        ExportErrorType.OUT_OF_MEMORY -> R.string.error_export_out_of_memory
        ExportErrorType.STORAGE_PERMISSION_DENIED -> R.string.error_export_storage_permission_denied
        ExportErrorType.CLIP_EXTRACTION_FAILED -> R.string.error_export_clip_extraction_failed
        ExportErrorType.STATIC_EXPORT_FAILED -> R.string.error_export_failed
        ExportErrorType.MOTION_EXPORT_FAILED -> R.string.error_export_motion_failed
    }

@Composable
internal fun ExportResultSnackbarEffect(
    exportResult: ExportResult?,
    snackbarHostState: SnackbarHostState,
    snackbarCoroutineScope: CoroutineScope,
    exportFallbackMsg: String,
    exportAudioDroppedMsg: String,
    exportFallbackAudioDroppedMsg: String,
    shareActionLabel: String,
    resolveErrorMessage: (ExportErrorType) -> String,
    onClearExportResult: () -> Unit,
    onShareExportedResult: (ExportResult.Success) -> String?,
) {
    val currentOnClearExportResult by rememberUpdatedState(onClearExportResult)
    val currentOnShareExportedResult by rememberUpdatedState(onShareExportedResult)
    val currentResolveErrorMessage by rememberUpdatedState(resolveErrorMessage)

    LaunchedEffect(exportResult) {
        when (exportResult) {
            is ExportResult.Success -> {
                val warningMessage =
                    when {
                        exportResult.formatFallbackOccurred && exportResult.audioDropped ->
                            exportFallbackAudioDroppedMsg.format(
                                exportResult.requestedFormat!!.name,
                                exportResult.format.name,
                            )
                        exportResult.audioDropped -> exportAudioDroppedMsg
                        exportResult.formatFallbackOccurred ->
                            exportFallbackMsg.format(
                                exportResult.requestedFormat!!.name,
                                exportResult.format.name,
                            )
                        else -> null
                    }
                if (warningMessage == null) {
                    // Normal export success is already surfaced by the persistent FrameInfoCard,
                    // so consume the transient event without showing a redundant Snackbar.
                    currentOnClearExportResult()
                } else {
                    val snackbarResult =
                        snackbarHostState.showSnackbar(
                            message = warningMessage,
                            actionLabel = shareActionLabel,
                            duration = SnackbarDuration.Short,
                        )
                    currentOnClearExportResult()
                    if (snackbarResult == SnackbarResult.ActionPerformed) {
                        currentOnShareExportedResult(exportResult)?.let { errorText ->
                            snackbarCoroutineScope.launch {
                                snackbarHostState.currentSnackbarData?.dismiss()
                                snackbarHostState.showSnackbar(
                                    message = errorText,
                                    duration = SnackbarDuration.Long,
                                )
                            }
                        }
                    }
                }
            }
            is ExportResult.Error -> {
                snackbarHostState.showSnackbar(
                    message = currentResolveErrorMessage(exportResult.type),
                    duration = SnackbarDuration.Long,
                )
                currentOnClearExportResult()
            }
            null -> {}
        }
    }
}

@Composable
internal fun PlayerErrorSnackbarEffect(
    error: PlayerError?,
    showReturnToPreviousAppAction: Boolean,
    snackbarHostState: SnackbarHostState,
    captureErrorMsg: String,
    exportErrorMsgGeneric: String,
    permissionErrorMsg: String,
    unsupportedVideoFormatMsg: String,
    externalVideoAccessFailedMsg: String,
    returnActionLabel: String,
    onClearError: () -> Unit,
    onReturnToPreviousApp: () -> Unit,
) {
    val currentOnClearError by rememberUpdatedState(onClearError)
    val currentOnReturnToPreviousApp by rememberUpdatedState(onReturnToPreviousApp)

    LaunchedEffect(error, showReturnToPreviousAppAction) {
        error?.let { activeError ->
            val message =
                when (activeError) {
                    is PlayerError.CaptureFailed -> captureErrorMsg
                    is PlayerError.PermissionDenied -> permissionErrorMsg
                    is PlayerError.UnsupportedVideoFormat -> unsupportedVideoFormatMsg
                    is PlayerError.ExternalVideoAccessFailed -> externalVideoAccessFailedMsg
                    is PlayerError.ExportFailed -> exportErrorMsgGeneric
                }
            val result =
                snackbarHostState.showSnackbar(
                    message = message,
                    actionLabel = if (showReturnToPreviousAppAction) returnActionLabel else null,
                    duration = SnackbarDuration.Long,
                )
            currentOnClearError()
            if (showReturnToPreviousAppAction && result == SnackbarResult.ActionPerformed) {
                currentOnReturnToPreviousApp()
            }
        }
    }
}
