package com.shangjin.frameecho.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.shangjin.frameecho.app.intent.InboundVideoEvent
import com.shangjin.frameecho.app.ui.about.AboutScreen
import com.shangjin.frameecho.app.ui.player.PlayerScreen
import com.shangjin.frameecho.app.ui.player.PlayerViewModel

/**
 * Navigation routes for the FrameEcho app.
 */
sealed class Screen(val route: String) {
    data object Player : Screen("player")
    data object About : Screen("about")
}

/**
 * 轻量双屏状态导航宿主（Player <-> About）：
 * 省去冷启动首帧构建 `NavController`、路由图解析与双层 `NavBackStackEntry` 的开销，
 * 同时完整保留返回栈、配置变更状态保存以及外部视频进入时自动从 About 退回播放页的行为。
 */
@Composable
fun FrameEchoNavHost(
    playerViewModel: PlayerViewModel? = null,
    initialShowAbout: Boolean = false,
    inboundNavigationSignal: Long = 0L,
    inboundVideoEvent: InboundVideoEvent? = null,
    isResolvingInboundVideo: Boolean = false,
    onInboundVideoEventConsumed: (Long) -> Unit = {},
    onExitExternalSession: () -> Unit = {},
    onLaunchVideoPicker: (() -> Unit)? = null,
    onAboutVisibilityChanged: (Boolean) -> Unit = {}
) {
    var showAboutScreen by rememberSaveable { mutableStateOf(initialShowAbout) }
    var lastHandledSignal by rememberSaveable { mutableLongStateOf(0L) }

    if (inboundNavigationSignal > lastHandledSignal) {
        lastHandledSignal = inboundNavigationSignal
        if (showAboutScreen) {
            showAboutScreen = false
            onAboutVisibilityChanged(false)
        }
    } else if ((inboundVideoEvent != null || isResolvingInboundVideo) && showAboutScreen) {
        showAboutScreen = false
        onAboutVisibilityChanged(false)
    }

    if (showAboutScreen) {
        BackHandler {
            showAboutScreen = false
            onAboutVisibilityChanged(false)
        }
        AboutScreen(
            onNavigateBack = {
                showAboutScreen = false
                onAboutVisibilityChanged(false)
            }
        )
        return
    }

    if (playerViewModel != null) {
        PlayerScreen(
            viewModel = playerViewModel,
            inboundVideoEvent = inboundVideoEvent,
            isResolvingInboundVideo = isResolvingInboundVideo,
            onInboundVideoEventConsumed = onInboundVideoEventConsumed,
            onExitExternalSession = onExitExternalSession,
            onNavigateToAbout = {
                showAboutScreen = true
                onAboutVisibilityChanged(true)
            },
            onLaunchVideoPicker = onLaunchVideoPicker
        )
    } else {
        PlayerScreen(
            inboundVideoEvent = inboundVideoEvent,
            isResolvingInboundVideo = isResolvingInboundVideo,
            onInboundVideoEventConsumed = onInboundVideoEventConsumed,
            onExitExternalSession = onExitExternalSession,
            onNavigateToAbout = {
                showAboutScreen = true
                onAboutVisibilityChanged(true)
            },
            onLaunchVideoPicker = onLaunchVideoPicker
        )
    }
}
