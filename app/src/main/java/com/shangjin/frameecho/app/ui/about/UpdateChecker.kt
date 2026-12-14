package com.shangjin.frameecho.app.ui.about

import com.shangjin.frameecho.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.net.URL

/**
 * Represents a GitHub Release.
 *
 * @param tagName The tag name of the release (e.g., "v1.2.0").
 * @param name The human-readable name of the release.
 * @param htmlUrl The URL to the release page on GitHub.
 * @param body The release notes / changelog.
 */
data class ReleaseInfo(
    val tagName: String,
    val name: String,
    val htmlUrl: String,
    val body: String,
) {
    /** Extracts the version string by stripping the leading 'v' if present. */
    val versionName: String
        get() = tagName.removePrefix("v").removePrefix("V")
}

/**
 * Checks for new releases of the app on GitHub.
 *
 * Uses the public GitHub API (no authentication required) to fetch
 * the latest release. Compares against the current app version using
 * simple semantic version comparison.
 */
object UpdateChecker {
    private const val GITHUB_API_URL =
        "https://api.github.com/repos/Shangjin-Xiao/FrameEcho/releases/latest"

    private const val OFFICIAL_RELEASES_HOST = "github.com"
    private const val OFFICIAL_RELEASES_PATH = "/Shangjin-Xiao/FrameEcho/releases"

    const val OFFICIAL_RELEASES_URL =
        "https://github.com/Shangjin-Xiao/FrameEcho/releases"

    /**
     * Fetches the latest release from GitHub.
     *
     * @return [ReleaseInfo] if a release was found, or `null` on any error.
     */
    suspend fun fetchLatestRelease(): ReleaseInfo? = fetchLatestReleaseInternal()

    internal suspend fun fetchLatestReleaseInternal(
        isInAppUpdateEnabled: Boolean = BuildConfig.ENABLE_IN_APP_UPDATE,
        connectionFactory: (String) -> HttpURLConnection = { url ->
            URL(url).openConnection() as HttpURLConnection
        },
    ): ReleaseInfo? =
        withContext(Dispatchers.IO) {
            if (!isInAppUpdateEnabled) {
                return@withContext null
            }
            try {
                val connection = connectionFactory(GITHUB_API_URL)
                connection.apply {
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/vnd.github.v3+json")
                    connectTimeout = 10_000
                    readTimeout = 10_000
                }

                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    connection.disconnect()
                    return@withContext null
                }

                // Impose a 1MB limit to prevent Unbounded HTTP Response Reading (DoS/OOM)
                val maxBytes = 1024 * 1024
                val responseBody =
                    buildString {
                        connection.inputStream.bufferedReader().use { reader ->
                            val buffer = CharArray(8192)
                            var charsRead: Int
                            var totalChars = 0
                            while (reader.read(buffer).also { charsRead = it } != -1) {
                                totalChars += charsRead
                                if (totalChars > maxBytes) {
                                    throw java.io.IOException("Response exceeded maximum size limit of $maxBytes bytes")
                                }
                                append(buffer, 0, charsRead)
                            }
                        }
                    }
                connection.disconnect()

                val json = JSONObject(responseBody)
                val safeHtmlUrl = sanitizeReleaseUrl(json.optString("html_url", ""))
                ReleaseInfo(
                    tagName = json.optString("tag_name", ""),
                    name = json.optString("name", ""),
                    htmlUrl = safeHtmlUrl,
                    body = json.optString("body", ""),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (ignored: Exception) {
                null
            }
        }

    /**
     * Validates that [rawUrl] points strictly to the official FrameEcho GitHub Releases page
     * over HTTPS without userInfo, custom ports, or path traversal segments.
     */
    fun isTrustedReleaseUrl(rawUrl: String): Boolean {
        val candidate = rawUrl.trim()
        if (candidate.isEmpty()) return false

        val uri =
            try {
                URI(candidate)
            } catch (ignored: URISyntaxException) {
                return false
            }

        val hasTrustedAuthority =
            !uri.isOpaque &&
                uri.scheme.equals("https", ignoreCase = true) &&
                uri.host.equals(OFFICIAL_RELEASES_HOST, ignoreCase = true) &&
                uri.userInfo == null &&
                uri.rawUserInfo == null &&
                uri.rawAuthority?.contains('@') != true &&
                uri.port == -1
        if (!hasTrustedAuthority) return false

        val rawPath = uri.rawPath ?: return false
        val decodedPath = uri.path ?: return false
        val hasTraversalOrBackslash =
            rawPath.contains('\\') ||
                decodedPath.contains('\\') ||
                rawPath.split('/').any { it == ".." } ||
                decodedPath.split('/').any { it == ".." }
        if (hasTraversalOrBackslash) return false

        val normalizedPath = uri.normalize().path ?: return false
        val isTrustedPath =
            !normalizedPath.split('/').any { it == ".." } &&
                (
                    normalizedPath == OFFICIAL_RELEASES_PATH ||
                        normalizedPath.startsWith("$OFFICIAL_RELEASES_PATH/")
                )
        return isTrustedPath
    }

    /**
     * Returns [rawUrl] (trimmed) if it passes [isTrustedReleaseUrl], or [OFFICIAL_RELEASES_URL]
     * as a safe fallback otherwise.
     */
    fun sanitizeReleaseUrl(rawUrl: String): String {
        val candidate = rawUrl.trim()
        return if (isTrustedReleaseUrl(candidate)) candidate else OFFICIAL_RELEASES_URL
    }

    /**
     * Returns `true` when [remoteVersion] is strictly newer than [currentVersion].
     *
     * Both versions are expected to be in semantic-versioning format (e.g., "1.2.3").
     * Non-numeric suffixes (e.g., "-beta") are ignored during comparison.
     */
    fun isNewerVersion(
        currentVersion: String,
        remoteVersion: String,
    ): Boolean {
        val current = parseVersion(currentVersion)
        val remote = parseVersion(remoteVersion)

        for (i in 0 until maxOf(current.size, remote.size)) {
            val c = current.getOrElse(i) { 0 }
            val r = remote.getOrElse(i) { 0 }
            if (r > c) return true
            if (r < c) return false
        }
        return false
    }

    private fun parseVersion(version: String): List<Int> =
        version
            .removePrefix("v")
            .removePrefix("V")
            .split(".")
            .map { segment ->
                // Strip non-numeric suffixes like "-beta", "-rc1"
                segment.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
            }
}
