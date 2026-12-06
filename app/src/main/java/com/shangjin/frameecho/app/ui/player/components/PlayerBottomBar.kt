package com.shangjin.frameecho.app.ui.player.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MotionPhotosOn
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MotionPhotosOn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.shangjin.frameecho.R
import com.shangjin.frameecho.app.ui.components.DirectActionIconButton
import com.shangjin.frameecho.app.ui.components.TooltipWrapper
import com.shangjin.frameecho.app.ui.components.navigationBarBottomPadding

private val CaptureFabShape = RoundedCornerShape(16.dp)

/**
 * Bottom app bar for the player screen.
 *
 * Contains quick toggle buttons (mute, motion photo, metadata) and the main capture FAB,
 * rendered via single-node direct vector buttons to eliminate offscreen icon bitmaps on Frame 1.
 */
@Composable
fun PlayerBottomBar(
    isMuted: Boolean,
    motionPhotoEnabled: Boolean,
    preserveMetadata: Boolean,
    isCapturing: Boolean,
    isExporting: Boolean,
    onToggleMute: () -> Unit,
    onToggleMotionPhoto: () -> Unit,
    onToggleMetadata: () -> Unit,
    onCapture: () -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val bottomInset = navigationBarBottomPadding()
    val muteDesc = stringResource(if (isMuted) R.string.unmute else R.string.mute)
    val motionDesc = stringResource(
        if (motionPhotoEnabled) R.string.motion_photo_on else R.string.motion_photo_off
    )
    val metaDesc = stringResource(
        if (preserveMetadata) R.string.metadata_on else R.string.metadata_off
    )
    val captureDesc = stringResource(R.string.capture_and_save)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colorScheme.surfaceContainer)
            .padding(bottom = bottomInset, start = 4.dp, end = 16.dp)
            .height(80.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DirectActionIconButton(
            label = muteDesc,
            imageVector = if (isMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
            tint = colorScheme.onSurfaceVariant,
            colorScheme = colorScheme,
            typography = typography,
            onClick = onToggleMute,
            modifier = Modifier.size(48.dp)
        )
        DirectActionIconButton(
            label = motionDesc,
            imageVector = if (motionPhotoEnabled) Icons.Filled.MotionPhotosOn else Icons.Outlined.MotionPhotosOn,
            tint = if (motionPhotoEnabled) colorScheme.primary else colorScheme.onSurfaceVariant,
            colorScheme = colorScheme,
            typography = typography,
            onClick = onToggleMotionPhoto,
            modifier = Modifier.size(48.dp)
        )
        DirectActionIconButton(
            label = metaDesc,
            imageVector = if (preserveMetadata) Icons.Filled.Info else Icons.Outlined.Info,
            tint = if (preserveMetadata) colorScheme.primary else colorScheme.onSurfaceVariant,
            colorScheme = colorScheme,
            typography = typography,
            onClick = onToggleMetadata,
            modifier = Modifier.size(48.dp)
        )

        Spacer(modifier = Modifier.weight(1f))

        if (isCapturing || isExporting) {
            TooltipWrapper(label = captureDesc) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(56.dp)
                        .background(colorScheme.primaryContainer, CaptureFabShape)
                        .clickable(
                            interactionSource = null,
                            indication = null,
                            role = Role.Button,
                            onClick = onCapture
                        )
                        .semantics { contentDescription = captureDesc }
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        color = colorScheme.onPrimaryContainer,
                        strokeWidth = 2.dp
                    )
                }
            }
        } else {
            DirectActionIconButton(
                label = captureDesc,
                imageVector = Icons.Default.CameraAlt,
                tint = colorScheme.onPrimaryContainer,
                colorScheme = colorScheme,
                typography = typography,
                onClick = onCapture,
                pressCornerRadius = 16.dp,
                modifier = Modifier
                    .size(56.dp)
                    .background(colorScheme.primaryContainer, CaptureFabShape)
            )
        }
    }
}
