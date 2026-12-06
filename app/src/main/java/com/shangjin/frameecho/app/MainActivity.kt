package com.shangjin.frameecho.app

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelProvider
import com.shangjin.frameecho.app.intent.ClaimedInboundIntent
import com.shangjin.frameecho.app.intent.InboundVideoIntentProcessor
import com.shangjin.frameecho.app.intent.InboundVideoResult
import com.shangjin.frameecho.app.ui.EmptyHomeNativeView
import com.shangjin.frameecho.app.ui.FrameEchoNavHost
import com.shangjin.frameecho.app.ui.components.prewarmPlayerBarVectorIcons
import com.shangjin.frameecho.app.ui.player.PlayerPreferencesStore
import com.shangjin.frameecho.app.ui.player.PlayerViewModel
import com.shangjin.frameecho.app.ui.theme.FrameEchoTheme
import com.shangjin.frameecho.app.ui.theme.resolveFrameEchoColorScheme
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking

/**
 * Main entry point for FrameEcho.
 */
class MainActivity : ComponentActivity() {

    private class PendingInboundValidation(
        val eventId: Long,
        val targetIntent: Intent?,
        val precomputedKey: String?,
        val future: CompletableFuture<InboundVideoResult>,
        val applied: AtomicBoolean = AtomicBoolean(false)
    )

    private class ComposeHostState {
        val isResolvingInboundVideo = mutableStateOf(false)
        val inboundNavigationSignal = mutableLongStateOf(0L)
    }

    private var cachedInboundProcessor: InboundVideoIntentProcessor? = null
    private var cachedPlayerViewModel: PlayerViewModel? = null
    private var composeState: ComposeHostState? = null

    private var composeContentMounted: Boolean = false
    private var playerSessionActivated: Boolean = false
    private var showingAboutScreen: Boolean = false

    private val nextInboundEventId = AtomicLong(1L)
    private var latestValidationEventId: Long = 0L
    private var initialIntentHandled: Boolean = false
    private var handledIntentKey: String? = null
    private var pendingValidation: PendingInboundValidation? = null
    private var lazyVideoPickerLauncher: ActivityResultLauncher<String>? = null

    private fun obtainInboundProcessor(): InboundVideoIntentProcessor {
        return cachedInboundProcessor ?: InboundVideoIntentProcessor().also {
            cachedInboundProcessor = it
        }
    }

    private fun obtainPlayerViewModel(): PlayerViewModel {
        return cachedPlayerViewModel ?: ViewModelProvider(this)[PlayerViewModel::class.java].also {
            cachedPlayerViewModel = it
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val appCtx = applicationContext
        val launchIntent = intent
        val launchAction = launchIntent?.action
        val isInboundCandidate =
            launchAction == Intent.ACTION_VIEW || launchAction == Intent.ACTION_SEND

        var earlyCandidateKey: String? = null
        var earlyValidationFuture: CompletableFuture<InboundVideoResult>? = null
        var shouldDispatchInbound = false

        if (isInboundCandidate) {
            val processor = obtainInboundProcessor()
            val previouslyHandled = savedInstanceState?.getBoolean(
                InboundVideoIntentProcessor.STATE_KEY_INITIAL_INTENT_HANDLED,
                false
            ) ?: false
            val previousKey = savedInstanceState?.getString(
                InboundVideoIntentProcessor.STATE_KEY_INITIAL_INTENT_KEY
            )
            earlyCandidateKey = processor.buildIntentKey(launchIntent)
            shouldDispatchInbound = earlyCandidateKey != null &&
                (!previouslyHandled || earlyCandidateKey != previousKey)
            if (shouldDispatchInbound) {
                val claimed = processor.claimIntent(appCtx, launchIntent)
                if (claimed !is ClaimedInboundIntent.Ignored) {
                    earlyValidationFuture = CompletableFuture.supplyAsync(
                        { processor.validateClaimed(appCtx, claimed) },
                        STARTUP_IO_EXECUTOR
                    )
                    STARTUP_IO_EXECUTOR.execute {
                        runCatching {
                            val isDark =
                                (appCtx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                                    Configuration.UI_MODE_NIGHT_YES
                            resolveFrameEchoColorScheme(appCtx, darkTheme = isDark)
                            prewarmPlayerBarVectorIcons()
                        }
                        if (PlayerPreferencesStore(appCtx).peekCached() == null) {
                            runBlocking {
                                runCatching {
                                    PlayerPreferencesStore(appCtx).load()
                                }
                            }
                        }
                    }
                } else {
                    shouldDispatchInbound = false
                }
            }
        }

        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        var restoredShowAbout = false
        if (savedInstanceState != null) {
            initialIntentHandled = savedInstanceState.getBoolean(
                InboundVideoIntentProcessor.STATE_KEY_INITIAL_INTENT_HANDLED,
                false
            )
            handledIntentKey = savedInstanceState.getString(
                InboundVideoIntentProcessor.STATE_KEY_INITIAL_INTENT_KEY
            )
            val wasActivated = savedInstanceState.getBoolean(
                STATE_KEY_PLAYER_SESSION_ACTIVATED,
                false
            )
            restoredShowAbout = savedInstanceState.getBoolean(
                STATE_KEY_SHOWING_ABOUT,
                false
            )
            if (wasActivated) {
                activatePlayerSession()
            }
        }

        if (shouldDispatchInbound && earlyValidationFuture != null) {
            activatePlayerSession()
            attachInboundValidationFuture(
                targetIntent = launchIntent,
                precomputedKey = earlyCandidateKey,
                future = earlyValidationFuture
            )
            ensureComposeContentMounted(initialShowAbout = false)
            return
        }

        val existingVm = cachedPlayerViewModel
        val hasActiveVideoOrError = existingVm != null &&
            (existingVm.uiState.value.videoUri != null || existingVm.uiState.value.error != null)

        if (restoredShowAbout || hasActiveVideoOrError) {
            ensureComposeContentMounted(initialShowAbout = restoredShowAbout)
        } else {
            // 默认桌面图标冷启动与无活跃视频重建唤醒快路径：直接挂载极简原生空态视图，零 Compose/ExoPlayer 冷初始化阻塞
            setContentView(
                EmptyHomeNativeView(
                    context = this,
                    onSelectVideo = ::launchSystemVideoPicker,
                    onNavigateToAbout = {
                        showingAboutScreen = true
                        ensureComposeContentMounted(initialShowAbout = true)
                    }
                )
            )
        }
    }

    override fun onResume() {
        super.onResume()
        drainCompletedValidationIfReady()
    }

    private fun awaitPendingValidationBriefly() {
        val pending = pendingValidation ?: return
        if (!pending.future.isDone && !pending.future.isCancelled) {
            runCatching {
                pending.future.get(30L, TimeUnit.MILLISECONDS)
            }
        }
        drainCompletedValidationIfReady()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dispatchInboundIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(
            InboundVideoIntentProcessor.STATE_KEY_INITIAL_INTENT_HANDLED,
            initialIntentHandled
        )
        outState.putString(
            InboundVideoIntentProcessor.STATE_KEY_INITIAL_INTENT_KEY,
            handledIntentKey
        )
        outState.putBoolean(
            STATE_KEY_PLAYER_SESSION_ACTIVATED,
            playerSessionActivated
        )
        outState.putBoolean(
            STATE_KEY_SHOWING_ABOUT,
            showingAboutScreen
        )
    }

    override fun onDestroy() {
        lazyVideoPickerLauncher?.unregister()
        lazyVideoPickerLauncher = null
        pendingValidation?.future?.cancel(true)
        pendingValidation = null
        super.onDestroy()
    }

    private fun obtainComposeState(): ComposeHostState {
        return composeState ?: ComposeHostState().also { composeState = it }
    }

    private fun ensureComposeContentMounted(initialShowAbout: Boolean) {
        if (composeContentMounted) return
        composeContentMounted = true
        showingAboutScreen = initialShowAbout
        val vm = obtainPlayerViewModel()
        val hostState = obtainComposeState()
        setContent {
            awaitPendingValidationBriefly()
            FrameEchoTheme {
                FrameEchoNavHost(
                    playerViewModel = vm,
                    initialShowAbout = initialShowAbout,
                    inboundNavigationSignal = hostState.inboundNavigationSignal.longValue,
                    isResolvingInboundVideo = hostState.isResolvingInboundVideo.value,
                    onExitExternalSession = { finish() },
                    onLaunchVideoPicker = ::launchSystemVideoPicker,
                    onAboutVisibilityChanged = { visible -> showingAboutScreen = visible }
                )
            }
        }
    }

    private fun launchSystemVideoPicker() {
        val launcher = lazyVideoPickerLauncher ?: activityResultRegistry.register(
            VIDEO_PICKER_REGISTRY_KEY,
            ActivityResultContracts.GetContent()
        ) { uri: Uri? ->
            if (uri != null) {
                val vm = activatePlayerSession()
                vm.setVideoUri(uri)
                showingAboutScreen = false
                ensureComposeContentMounted(initialShowAbout = false)
            }
        }.also { lazyVideoPickerLauncher = it }
        launcher.launch("video/*")
    }

    private fun activatePlayerSession(): PlayerViewModel {
        val vm = obtainPlayerViewModel()
        vm.initialize(applicationContext)
        playerSessionActivated = true
        return vm
    }

    private fun dispatchInboundIntent(
        targetIntent: Intent?,
        precomputedKey: String? = null
    ) {
        val appCtx = applicationContext
        val processor = obtainInboundProcessor()
        val claimed = processor.claimIntent(appCtx, targetIntent)
        if (claimed is ClaimedInboundIntent.Ignored) return

        activatePlayerSession()
        val future = CompletableFuture.supplyAsync(
            { processor.validateClaimed(appCtx, claimed) },
            STARTUP_IO_EXECUTOR
        )
        attachInboundValidationFuture(
            targetIntent = targetIntent,
            precomputedKey = precomputedKey,
            future = future
        )
        ensureComposeContentMounted(initialShowAbout = false)
    }

    private fun attachInboundValidationFuture(
        targetIntent: Intent?,
        precomputedKey: String?,
        future: CompletableFuture<InboundVideoResult>
    ) {
        pendingValidation?.future?.cancel(true)

        val eventId = nextInboundEventId.getAndIncrement()
        latestValidationEventId = eventId
        val pending = PendingInboundValidation(
            eventId = eventId,
            targetIntent = targetIntent,
            precomputedKey = precomputedKey,
            future = future
        )
        val hostState = obtainComposeState()
        pendingValidation = pending
        hostState.inboundNavigationSignal.longValue = eventId
        showingAboutScreen = false

        if (future.isDone) {
            drainCompletedValidationIfReady()
            return
        }

        hostState.isResolvingInboundVideo.value = true
        future.whenComplete { _, _ ->
            if (!isDestroyed) {
                runOnUiThread {
                    drainCompletedValidationIfReady()
                }
            }
        }
    }

    private fun drainCompletedValidationIfReady() {
        val pending = pendingValidation ?: return
        if (!pending.future.isDone || pending.future.isCancelled) return
        val result = runCatching { pending.future.getNow(null) }.getOrNull() ?: return
        applyValidationResult(pending, result)
        if (latestValidationEventId == pending.eventId) {
            composeState?.isResolvingInboundVideo?.value = false
            if (pendingValidation === pending) {
                pendingValidation = null
            }
        }
    }

    private fun applyValidationResult(
        pending: PendingInboundValidation,
        result: InboundVideoResult
    ) {
        if (!pending.applied.compareAndSet(false, true)) return
        val vm = obtainPlayerViewModel()
        when (result) {
            InboundVideoResult.Ignored -> Unit
            is InboundVideoResult.Valid -> {
                if (latestValidationEventId == pending.eventId) {
                    initialIntentHandled = true
                    handledIntentKey =
                        pending.precomputedKey ?: obtainInboundProcessor().buildIntentKey(pending.targetIntent)
                }
                vm.onExternalVideoReceived(result.uri)
            }
            is InboundVideoResult.Invalid -> {
                if (latestValidationEventId == pending.eventId) {
                    initialIntentHandled = true
                    handledIntentKey =
                        pending.precomputedKey ?: obtainInboundProcessor().buildIntentKey(pending.targetIntent)
                }
                vm.onExternalVideoError(result.error)
            }
        }
    }

    private companion object {
        const val STATE_KEY_PLAYER_SESSION_ACTIVATED = "frameecho_player_session_activated"
        const val STATE_KEY_SHOWING_ABOUT = "frameecho_showing_about"
        const val VIDEO_PICKER_REGISTRY_KEY = "frameecho_lazy_video_picker"

        val STARTUP_IO_EXECUTOR = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "FrameEcho-StartupIO").apply {
                isDaemon = true
            }
        }
    }
}
