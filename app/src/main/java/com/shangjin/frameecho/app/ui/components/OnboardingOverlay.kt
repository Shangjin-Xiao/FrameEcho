package com.shangjin.frameecho.app.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.NavigateNext
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Swipe
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.shangjin.frameecho.R

/**
 * Defines the position of a tooltip bubble relative to its anchor.
 */
enum class BubblePosition {
    TOP,
    BOTTOM,
    CENTER,
}

/**
 * A single step in the onboarding guide.
 *
 * @param key Stable unique key for this step, used for per-step persistence.
 */
data class OnboardingStep(
    val key: String,
    val titleResId: Int,
    val descriptionResId: Int,
    val icon: ImageVector,
    val bubblePosition: BubblePosition = BubblePosition.CENTER,
)

/**
 * Full-screen overlay that guides users through non-obvious gesture features one bubble at a time.
 *
 * Only unseen steps are shown. Each step is anchored according to its [BubblePosition].
 * Pressing system back invokes [onDismiss] to close the overlay without disturbing the active video.
 *
 * @param steps The list of unseen steps to display.
 * @param currentStep The current step index within [steps] (0-based).
 * @param onNextStep Callback when user taps "Next".
 * @param onSkip Callback when user taps "Skip" or close.
 * @param onFinish Callback when user finishes the last step.
 * @param onDismiss Callback when user presses system back to dismiss the overlay.
 */
@Composable
fun OnboardingOverlay(
    steps: List<OnboardingStep>,
    currentStep: Int,
    onNextStep: () -> Unit,
    onSkip: () -> Unit,
    onFinish: () -> Unit,
    onDismiss: () -> Unit = onSkip,
) {
    if (currentStep !in steps.indices) return

    val totalSteps = steps.size
    val isLastStep = currentStep == totalSteps - 1

    val currentIsLastStep by rememberUpdatedState(isLastStep)
    val currentOnFinish by rememberUpdatedState(onFinish)
    val currentOnNextStep by rememberUpdatedState(onNextStep)
    val currentOnDismiss by rememberUpdatedState(onDismiss)

    BackHandler(onBack = { currentOnDismiss() })

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.6f))
                .systemBarsPadding()
                .pointerInput(Unit) {
                    detectTapGestures {
                        // Tapping the overlay advances to next step
                        if (currentIsLastStep) currentOnFinish() else currentOnNextStep()
                    }
                },
    ) {
        // Skip button — top-right
        TooltipWrapper(
            label = stringResource(R.string.onboarding_skip),
            modifier =
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 12.dp, end = 16.dp),
        ) {
            IconButton(onClick = onSkip) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(R.string.onboarding_skip),
                    tint = Color.White,
                )
            }
        }

        // Step indicator — top-center
        StepIndicator(
            currentStep = currentStep,
            totalSteps = totalSteps,
            modifier =
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp),
        )

        // Tooltip bubble card — anchored by BubblePosition with smooth step transition
        AnimatedContent(
            targetState = steps[currentStep],
            transitionSpec = {
                (
                    scaleIn(
                        initialScale = 0.92f,
                        animationSpec = tween(260, easing = FastOutSlowInEasing),
                    ) + fadeIn(animationSpec = tween(260))
                ).togetherWith(
                    scaleOut(
                        targetScale = 0.92f,
                        animationSpec = tween(180, easing = FastOutSlowInEasing),
                    ) + fadeOut(animationSpec = tween(180)),
                )
            },
            contentKey = { it.key },
            label = "onboardingStepTransition",
            modifier = Modifier.fillMaxSize(),
        ) { targetStep ->
            val targetIsLastStep = targetStep.key == steps.lastOrNull()?.key
            val bubbleAlignment =
                when (targetStep.bubblePosition) {
                    BubblePosition.TOP -> Alignment.TopCenter
                    BubblePosition.BOTTOM -> Alignment.BottomCenter
                    BubblePosition.CENTER -> Alignment.Center
                }

            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(
                            top = if (targetStep.bubblePosition == BubblePosition.TOP) 88.dp else 0.dp,
                            bottom = if (targetStep.bubblePosition == BubblePosition.BOTTOM) 156.dp else 0.dp,
                        ),
                contentAlignment = bubbleAlignment,
            ) {
                TooltipBubble(
                    step = targetStep,
                    isLastStep = targetIsLastStep,
                    onNext = if (targetIsLastStep) onFinish else onNextStep,
                    onSkip = onSkip,
                )
            }
        }
    }
}

/**
 * Tooltip bubble card showing the current step's info.
 */
@Composable
private fun TooltipBubble(
    step: OnboardingStep,
    isLastStep: Boolean,
    onNext: () -> Unit,
    onSkip: () -> Unit,
) {
    // Pulse animation for the icon
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.15f,
        animationSpec =
            infiniteRepeatable(
                animation = tween(800, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
        label = "pulseScale",
    )

    Surface(
        modifier =
            Modifier
                .widthIn(max = 320.dp)
                .padding(horizontal = 24.dp)
                .shadow(
                    elevation = 8.dp,
                    shape = RoundedCornerShape(20.dp),
                ).pointerInput(Unit) {
                    detectTapGestures { /* consume click — don't pass through to overlay */ }
                },
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp,
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Animated icon
            Surface(
                modifier =
                    Modifier
                        .size((56 * pulseScale).dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        step.icon,
                        contentDescription = null,
                        modifier = Modifier.size(28.dp),
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Title
            Text(
                text = stringResource(step.titleResId),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface,
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Description
            Text(
                text = stringResource(step.descriptionResId),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(20.dp))

            // Action buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!isLastStep) {
                    TextButton(onClick = onSkip) {
                        Text(
                            text = stringResource(R.string.onboarding_skip),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.width(1.dp))
                }

                FilledTonalButton(onClick = onNext) {
                    Text(
                        text =
                            stringResource(
                                if (isLastStep) {
                                    R.string.onboarding_got_it
                                } else {
                                    R.string.onboarding_next
                                },
                            ),
                    )
                    if (!isLastStep) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            Icons.AutoMirrored.Filled.NavigateNext,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Dot-style step indicator.
 */
@Composable
private fun StepIndicator(
    currentStep: Int,
    totalSteps: Int,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(totalSteps) { index ->
            val isActive = index == currentStep
            Box(
                modifier =
                    Modifier
                        .size(if (isActive) 10.dp else 6.dp)
                        .clip(CircleShape)
                        .background(
                            if (isActive) {
                                Color.White
                            } else {
                                Color.White.copy(alpha = 0.4f)
                            },
                        ),
            )
        }
    }
}

/** Ordered keys for the default hidden-gesture onboarding steps. */
val DEFAULT_ONBOARDING_STEP_KEYS: List<String> =
    listOf(
        "slider",
        "gestures",
    )

/** Keys for steps that existed before the versioned onboarding system. */
val LEGACY_ONBOARDING_STEP_KEYS: Set<String> =
    setOf(
        "capture",
        "mute",
        "motion_photo",
        "metadata",
        "format",
        "slider",
        "gestures",
    )

/**
 * Creates and remembers the ordered list of onboarding steps for non-obvious gestures.
 * Each step has a stable [OnboardingStep.key] for per-step persistence.
 */
@Composable
fun rememberAllOnboardingSteps(): List<OnboardingStep> =
    remember {
        listOf(
            // Step 1: Seek slider & fine scrubbing (anchored near bottom controls)
            OnboardingStep(
                key = "slider",
                titleResId = R.string.onboarding_slider_title,
                descriptionResId = R.string.onboarding_slider_desc,
                icon = Icons.Default.Swipe,
                bubblePosition = BubblePosition.BOTTOM,
            ),
            // Step 2: Video gestures (tap, pinch, zoom, double-tap reset)
            OnboardingStep(
                key = "gestures",
                titleResId = R.string.onboarding_gestures_title,
                descriptionResId = R.string.onboarding_gestures_desc,
                icon = Icons.Default.TouchApp,
                bubblePosition = BubblePosition.CENTER,
            ),
        )
    }
