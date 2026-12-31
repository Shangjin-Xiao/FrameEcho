package com.shangjin.frameecho.app.ui.about

import android.content.ActivityNotFoundException
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.shangjin.frameecho.BuildConfig
import com.shangjin.frameecho.R
import com.shangjin.frameecho.app.ui.components.OnboardingManager
import com.shangjin.frameecho.app.ui.components.TooltipWrapper
import kotlinx.coroutines.launch
import java.util.Locale

private const val WEBSITE_BASE_URL = "https://frameecho.shangjinyun.cn"

internal data class AboutWebsiteLinks(
    val officialWebsiteUrl: String,
    val officialWebsiteLabel: String,
    val privacyPolicyUrl: String,
    val privacyPolicyLabel: String,
)

internal fun resolveAboutWebsiteLinks(locale: Locale): AboutWebsiteLinks =
    if (locale.language.equals("zh", ignoreCase = true)) {
        AboutWebsiteLinks(
            officialWebsiteUrl = "$WEBSITE_BASE_URL/",
            officialWebsiteLabel = "frameecho.shangjinyun.cn",
            privacyPolicyUrl = "$WEBSITE_BASE_URL/privacy",
            privacyPolicyLabel = "frameecho.shangjinyun.cn/privacy",
        )
    } else {
        AboutWebsiteLinks(
            officialWebsiteUrl = "$WEBSITE_BASE_URL/en",
            officialWebsiteLabel = "frameecho.shangjinyun.cn/en",
            privacyPolicyUrl = "$WEBSITE_BASE_URL/privacy-en",
            privacyPolicyLabel = "frameecho.shangjinyun.cn/privacy-en",
        )
    }

private val ModifierFillMaxWidth = Modifier.fillMaxWidth()
private val ModifierHeight12 = Modifier.height(12.dp)
private val ModifierHeight16 = Modifier.height(16.dp)
private val ModifierHeight20 = Modifier.height(20.dp)
private val ModifierSize72 = Modifier.size(72.dp)
private val ModifierSize24 = Modifier.size(24.dp)
private val ModifierPaddingHorizontal16 = Modifier.padding(horizontal = 16.dp)
private val ModifierPaddingVertical4 = Modifier.padding(vertical = 4.dp)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    onNavigateBack: () -> Unit = {},
) {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val activeLocale =
        remember(configuration) {
            val locales = configuration.locales
            if (!locales.isEmpty) locales[0] else Locale.getDefault()
        }
    val websiteLinks = remember(activeLocale) { resolveAboutWebsiteLinks(activeLocale) }
    val onboardingManager = remember { OnboardingManager(context) }
    val updatePreferences =
        remember {
            if (BuildConfig.ENABLE_IN_APP_UPDATE) UpdatePreferences(context) else null
        }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    // Update check state (only active when BuildConfig.ENABLE_IN_APP_UPDATE is true)
    var isCheckingUpdate by remember { mutableStateOf(false) }
    var showUpdateDialog by remember { mutableStateOf(false) }
    var latestRelease by remember { mutableStateOf<ReleaseInfo?>(null) }
    var isResettingOnboarding by remember { mutableStateOf(false) }

    // Snackbar messages (read here to stay in @Composable context)
    val msgAlreadyLatest = stringResource(R.string.update_already_latest)
    val msgCheckFailed = stringResource(R.string.update_check_failed)
    val msgOpenUrlFailed = stringResource(R.string.error_no_app_to_open_media)
    val msgOnboardingReset = stringResource(R.string.onboarding_reset_confirmed)
    val openExternalUri: (String) -> Unit = { url ->
        try {
            uriHandler.openUri(url)
        } catch (ignored: ActivityNotFoundException) {
            scope.launch {
                snackbarHostState.showSnackbar(msgOpenUrlFailed)
            }
        } catch (ignored: IllegalArgumentException) {
            scope.launch {
                snackbarHostState.showSnackbar(msgOpenUrlFailed)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.about)) },
                navigationIcon = {
                    TooltipWrapper(label = stringResource(R.string.go_back)) {
                        IconButton(onClick = onNavigateBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.go_back),
                            )
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        LazyColumn(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = 16.dp),
        ) {
            // ── Hero ──────────────────────────────────────────────────
            item {
                Spacer(modifier = ModifierHeight16)
                Row(
                    modifier = ModifierFillMaxWidth,
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_launcher_about),
                        contentDescription = stringResource(R.string.app_name),
                        modifier = ModifierSize72.clip(RoundedCornerShape(16.dp)),
                    )
                    Column {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.headlineSmall,
                        )
                        Text(
                            text = stringResource(R.string.app_slogan),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "${stringResource(R.string.app_version)} ${BuildConfig.VERSION_NAME}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(modifier = ModifierHeight12)
            }

            // ── Description ───────────────────────────────────────────
            item {
                Text(
                    text = stringResource(R.string.app_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = ModifierHeight20)
            }

            // ── Check for Updates ─────────────────────────────────────
            if (BuildConfig.ENABLE_IN_APP_UPDATE) {
                item {
                    Card(
                        modifier = ModifierFillMaxWidth,
                        colors =
                            CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            ),
                    ) {
                        ListItem(
                            headlineContent = { Text(stringResource(R.string.update_check_for_updates)) },
                            supportingContent = {
                                Text(
                                    text =
                                        stringResource(
                                            R.string.update_current_version,
                                            BuildConfig.VERSION_NAME,
                                        ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            leadingContent = {
                                if (isCheckingUpdate) {
                                    CircularProgressIndicator(
                                        modifier = ModifierSize24,
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.SystemUpdate,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            },
                            modifier =
                                Modifier.clickable(
                                    enabled = !isCheckingUpdate,
                                    role = Role.Button,
                                ) {
                                    scope.launch {
                                        isCheckingUpdate = true
                                        val release = UpdateChecker.fetchLatestRelease()
                                        isCheckingUpdate = false

                                        if (release != null &&
                                            UpdateChecker.isNewerVersion(
                                                BuildConfig.VERSION_NAME,
                                                release.versionName,
                                            )
                                        ) {
                                            latestRelease = release
                                            showUpdateDialog = true
                                        } else if (release != null) {
                                            snackbarHostState.showSnackbar(msgAlreadyLatest)
                                        } else {
                                            snackbarHostState.showSnackbar(msgCheckFailed)
                                        }
                                    }
                                },
                        )
                    }
                    Spacer(modifier = ModifierHeight12)
                }
            }

            // ── Links ─────────────────────────────────────────────────
            item {
                Card(
                    modifier = ModifierFillMaxWidth,
                    colors =
                        CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                ) {
                    Column(modifier = ModifierPaddingVertical4) {
                        ListItem(
                            headlineContent = { Text(stringResource(R.string.developer)) },
                            supportingContent = {
                                Text(
                                    text = "Shangjin-Xiao",
                                    color = MaterialTheme.colorScheme.primary,
                                    textDecoration = TextDecoration.Underline,
                                )
                            },
                            trailingContent = {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            modifier =
                                Modifier.clickable(role = Role.Button) {
                                    openExternalUri("https://github.com/Shangjin-Xiao")
                                },
                        )

                        HorizontalDivider(modifier = ModifierPaddingHorizontal16)

                        ListItem(
                            headlineContent = { Text(stringResource(R.string.project_homepage)) },
                            supportingContent = {
                                Text(
                                    text = "github.com/Shangjin-Xiao/FrameEcho",
                                    color = MaterialTheme.colorScheme.primary,
                                    textDecoration = TextDecoration.Underline,
                                )
                            },
                            trailingContent = {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            modifier =
                                Modifier.clickable(role = Role.Button) {
                                    openExternalUri("https://github.com/Shangjin-Xiao/FrameEcho")
                                },
                        )

                        HorizontalDivider(modifier = ModifierPaddingHorizontal16)

                        ListItem(
                            headlineContent = { Text(stringResource(R.string.official_website)) },
                            supportingContent = {
                                Text(
                                    text = websiteLinks.officialWebsiteLabel,
                                    color = MaterialTheme.colorScheme.primary,
                                    textDecoration = TextDecoration.Underline,
                                )
                            },
                            trailingContent = {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            modifier =
                                Modifier.clickable(role = Role.Button) {
                                    openExternalUri(websiteLinks.officialWebsiteUrl)
                                },
                        )

                        HorizontalDivider(modifier = ModifierPaddingHorizontal16)

                        ListItem(
                            headlineContent = { Text(stringResource(R.string.privacy_policy)) },
                            supportingContent = {
                                Text(
                                    text = websiteLinks.privacyPolicyLabel,
                                    color = MaterialTheme.colorScheme.primary,
                                    textDecoration = TextDecoration.Underline,
                                )
                            },
                            trailingContent = {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            modifier =
                                Modifier.clickable(role = Role.Button) {
                                    openExternalUri(websiteLinks.privacyPolicyUrl)
                                },
                        )

                        HorizontalDivider(modifier = ModifierPaddingHorizontal16)

                        ListItem(
                            headlineContent = { Text(stringResource(R.string.feedback)) },
                            supportingContent = {
                                Text(
                                    text = "GitHub Issues",
                                    color = MaterialTheme.colorScheme.primary,
                                    textDecoration = TextDecoration.Underline,
                                )
                            },
                            trailingContent = {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            modifier =
                                Modifier.clickable(role = Role.Button) {
                                    openExternalUri("https://github.com/Shangjin-Xiao/FrameEcho/issues")
                                },
                        )
                    }
                }
                Spacer(modifier = ModifierHeight12)
            }

            // ── Show Guide Again ──────────────────────────────────────
            item {
                Card(
                    modifier = ModifierFillMaxWidth,
                    colors =
                        CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                ) {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.onboarding_show_guide)) },
                        leadingContent = {
                            Icon(
                                imageVector = Icons.Default.School,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        },
                        modifier =
                            Modifier.clickable(
                                enabled = !isResettingOnboarding,
                                role = Role.Button,
                            ) {
                                if (isResettingOnboarding) return@clickable
                                scope.launch {
                                    isResettingOnboarding = true
                                    try {
                                        onboardingManager.resetOnboarding()
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        snackbarHostState.showSnackbar(msgOnboardingReset)
                                    } finally {
                                        isResettingOnboarding = false
                                    }
                                }
                            },
                    )
                }
                Spacer(modifier = ModifierHeight12)
            }

            // ── License ───────────────────────────────────────────────
            item {
                Card(
                    modifier = ModifierFillMaxWidth,
                    colors =
                        CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                ) {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.license)) },
                        supportingContent = { Text("MIT License") },
                        leadingContent = {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        },
                        trailingContent = {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        modifier =
                            Modifier.clickable(role = Role.Button) {
                                openExternalUri("https://github.com/Shangjin-Xiao/FrameEcho/blob/main/LICENSE")
                            },
                    )
                }
                Spacer(modifier = ModifierHeight16)
            }
        }

        // ── Update Dialog ─────────────────────────────────────────
        val currentRelease = latestRelease
        if (BuildConfig.ENABLE_IN_APP_UPDATE && showUpdateDialog && currentRelease != null) {
            UpdateDialog(
                releaseInfo = currentRelease,
                onGoToRelease = {
                    showUpdateDialog = false
                    scope.launch {
                        updatePreferences?.unignoreVersion(currentRelease.tagName)
                    }
                    val targetUrl = UpdateChecker.sanitizeReleaseUrl(currentRelease.htmlUrl)
                    openExternalUri(targetUrl)
                },
                onIgnoreThisTime = {
                    showUpdateDialog = false
                },
                onIgnorePermanently = {
                    showUpdateDialog = false
                    scope.launch {
                        updatePreferences?.ignoreVersionPermanently(currentRelease.tagName)
                    }
                },
            )
        }
    }
}
