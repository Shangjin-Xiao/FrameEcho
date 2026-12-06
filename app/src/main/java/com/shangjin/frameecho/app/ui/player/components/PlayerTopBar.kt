package com.shangjin.frameecho.app.ui.player.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.shangjin.frameecho.R
import com.shangjin.frameecho.app.ui.components.DirectActionIconButton
import com.shangjin.frameecho.app.ui.components.TooltipWrapper
import com.shangjin.frameecho.app.ui.components.statusBarTopPadding

/**
 * Top app bar for the player screen.
 *
 * Shows the app name with contextual action buttons:
 * - "Select Video" is always visible.
 * - "Export Settings" is visible only when a video is loaded.
 * - "About" is visible only on the empty (home) state.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerTopBar(
    hasVideo: Boolean,
    scrollBehavior: TopAppBarScrollBehavior? = null,
    onSelectVideo: () -> Unit,
    onOpenSettings: () -> Unit,
    onNavigateToAbout: () -> Unit
) {
    if (scrollBehavior == null) {
        val colorScheme = MaterialTheme.colorScheme
        val typography = MaterialTheme.typography
        val topInset = statusBarTopPadding()
        val appTitle = stringResource(R.string.app_name)
        val selectVideoLabel = stringResource(R.string.select_video)

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(colorScheme.surface)
                .padding(top = topInset, start = 4.dp, end = 4.dp)
                .height(64.dp)
        ) {
            BasicText(
                text = appTitle,
                style = typography.titleLarge.copy(color = colorScheme.onSurface),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.Center)
            )
            Row(
                modifier = Modifier.align(Alignment.CenterEnd),
                verticalAlignment = Alignment.CenterVertically
            ) {
                DirectActionIconButton(
                    label = selectVideoLabel,
                    imageVector = Icons.Default.VideoFile,
                    tint = colorScheme.onSurfaceVariant,
                    colorScheme = colorScheme,
                    typography = typography,
                    onClick = onSelectVideo,
                    modifier = Modifier.size(48.dp)
                )
                if (hasVideo) {
                    val exportSettingsLabel = stringResource(R.string.export_settings)
                    DirectActionIconButton(
                        label = exportSettingsLabel,
                        imageVector = Icons.Default.Settings,
                        tint = colorScheme.onSurfaceVariant,
                        colorScheme = colorScheme,
                        typography = typography,
                        onClick = onOpenSettings,
                        modifier = Modifier.size(48.dp)
                    )
                } else {
                    val aboutLabel = stringResource(R.string.about)
                    DirectActionIconButton(
                        label = aboutLabel,
                        imageVector = Icons.Outlined.Info,
                        tint = colorScheme.onSurfaceVariant,
                        colorScheme = colorScheme,
                        typography = typography,
                        onClick = onNavigateToAbout,
                        modifier = Modifier.size(48.dp)
                    )
                }
            }
        }
        return
    }

    CenterAlignedTopAppBar(
        title = {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.titleLarge
            )
        },
        actions = {
            TooltipWrapper(label = stringResource(R.string.select_video)) {
                IconButton(onClick = onSelectVideo) {
                    Icon(
                        Icons.Default.VideoFile,
                        contentDescription = stringResource(R.string.select_video)
                    )
                }
            }
            if (hasVideo) {
                TooltipWrapper(label = stringResource(R.string.export_settings)) {
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            Icons.Default.Settings,
                            contentDescription = stringResource(R.string.export_settings)
                        )
                    }
                }
            }
            if (!hasVideo) {
                TooltipWrapper(label = stringResource(R.string.about)) {
                    IconButton(onClick = onNavigateToAbout) {
                        Icon(
                            Icons.Outlined.Info,
                            contentDescription = stringResource(R.string.about)
                        )
                    }
                }
            }
        },
        scrollBehavior = scrollBehavior,
        colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
        )
    )
}
