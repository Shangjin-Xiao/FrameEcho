package com.shangjin.frameecho.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * 轻量读取状态栏与导航栏安全区内边距：
 * 避免在首帧触发 Compose `WindowInsetsHolder.current` 初始化 21 个状态对象及注册动画监听器。
 */
@Composable
internal fun statusBarTopPadding(): Dp {
    val view = LocalView.current
    val rootInsets = ViewCompat.getRootWindowInsets(view) ?: return 0.dp
    val topPx = rootInsets.getInsets(WindowInsetsCompat.Type.statusBars()).top
    if (topPx <= 0) return 0.dp
    return with(LocalDensity.current) { topPx.toDp() }
}

@Composable
internal fun navigationBarBottomPadding(): Dp {
    val view = LocalView.current
    val rootInsets = ViewCompat.getRootWindowInsets(view) ?: return 0.dp
    val bottomPx = rootInsets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
    if (bottomPx <= 0) return 0.dp
    return with(LocalDensity.current) { bottomPx.toDp() }
}
