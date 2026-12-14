package com.shangjin.frameecho.app.ui.about

import com.shangjin.frameecho.BuildConfig
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets

class UpdateCheckerTest {
    @Test
    fun isNewerVersion_comparisons_areCorrect() {
        // Newer versions
        assertTrue(UpdateChecker.isNewerVersion("1.0.0", "1.0.1"))
        assertTrue(UpdateChecker.isNewerVersion("1.0.0", "1.1.0"))
        assertTrue(UpdateChecker.isNewerVersion("1.0.0", "2.0.0"))
        assertTrue(UpdateChecker.isNewerVersion("1.2", "1.2.1"))

        // Older versions
        assertFalse(UpdateChecker.isNewerVersion("1.0.1", "1.0.0"))
        assertFalse(UpdateChecker.isNewerVersion("1.1.0", "1.0.0"))
        assertFalse(UpdateChecker.isNewerVersion("2.0.0", "1.0.0"))
        assertFalse(UpdateChecker.isNewerVersion("1.2.1", "1.2"))

        // Same versions
        assertFalse(UpdateChecker.isNewerVersion("1.0.0", "1.0.0"))
        assertFalse(UpdateChecker.isNewerVersion("v1.0.0", "1.0.0"))
        assertFalse(UpdateChecker.isNewerVersion("1.0.0", "v1.0.0"))

        // Handling suffixes
        assertFalse(UpdateChecker.isNewerVersion("1.0.0-beta", "1.0.0"))
        assertTrue(UpdateChecker.isNewerVersion("1.0.0-beta", "1.0.1"))
    }

    @Test
    fun inAppUpdate_flagAndFetcher_matchDistributionFlavor() =
        runTest {
            var connectionAttempts = 0
            val mockConnection =
                mockk<HttpURLConnection>(relaxed = true) {
                    every { responseCode } returns HttpURLConnection.HTTP_NOT_FOUND
                }

            when (BuildConfig.FLAVOR) {
                "play" -> {
                    assertFalse(BuildConfig.ENABLE_IN_APP_UPDATE)
                    // Must short-circuit before opening any network connection
                    val result =
                        UpdateChecker.fetchLatestReleaseInternal(
                            isInAppUpdateEnabled = BuildConfig.ENABLE_IN_APP_UPDATE,
                            connectionFactory = {
                                connectionAttempts++
                                mockConnection
                            },
                        )
                    assertNull(result)
                    assertEquals(0, connectionAttempts)
                    assertNull(UpdateChecker.fetchLatestRelease())
                }
                "github" -> {
                    assertTrue(BuildConfig.ENABLE_IN_APP_UPDATE)
                    UpdateChecker.fetchLatestReleaseInternal(
                        isInAppUpdateEnabled = BuildConfig.ENABLE_IN_APP_UPDATE,
                        connectionFactory = {
                            connectionAttempts++
                            mockConnection
                        },
                    )
                    assertEquals(1, connectionAttempts)
                }
                else -> throw AssertionError("Unexpected flavor: ${BuildConfig.FLAVOR}")
            }

            // Verify disabled flag short-circuits with zero network calls regardless of active test flavor
            var disabledConnectionAttempts = 0
            val disabledResult =
                UpdateChecker.fetchLatestReleaseInternal(
                    isInAppUpdateEnabled = false,
                    connectionFactory = {
                        disabledConnectionAttempts++
                        mockConnection
                    },
                )
            assertNull(disabledResult)
            assertEquals(0, disabledConnectionAttempts)
            assertEquals("com.shangjin.frameecho", BuildConfig.APPLICATION_ID)
        }

    @Test
    fun isTrustedReleaseUrl_allowsOfficialReleaseUrls() {
        val validUrls =
            listOf(
                "https://github.com/Shangjin-Xiao/FrameEcho/releases",
                "https://github.com/Shangjin-Xiao/FrameEcho/releases/",
                "https://github.com/Shangjin-Xiao/FrameEcho/releases/tag/v1.2.0",
                "https://github.com/Shangjin-Xiao/FrameEcho/releases/latest",
                "https://github.com/Shangjin-Xiao/FrameEcho/releases?page=2#latest",
                "HTTPS://GitHub.com/Shangjin-Xiao/FrameEcho/releases/tag/v2.0.0",
            )

        for (url in validUrls) {
            assertTrue("Expected valid release URL to be trusted: $url", UpdateChecker.isTrustedReleaseUrl(url))
            assertEquals(url, UpdateChecker.sanitizeReleaseUrl(url))
        }
    }

    @Test
    fun isTrustedReleaseUrl_rejectsUntrustedOrMalformedUrls() {
        val invalidUrls =
            listOf(
                "",
                "   ",
                "not a valid uri",
                "https://example.invalid/marker-untrusted-release",
                "https://github.com.example.invalid/Shangjin-Xiao/FrameEcho/releases/tag/v1.2.0",
                "http://github.com/Shangjin-Xiao/FrameEcho/releases/tag/v1.2.0",
                "example-scheme://marker-test",
                "intent://github.com/Shangjin-Xiao/FrameEcho/releases#Intent;scheme=https;end",
                "javascript:alert(1)",
                "https://github.com@example.invalid/Shangjin-Xiao/FrameEcho/releases/tag/v1.2.0",
                "https://user@github.com/Shangjin-Xiao/FrameEcho/releases/tag/v1.2.0",
                "https://@github.com/Shangjin-Xiao/FrameEcho/releases/tag/v1.2.0",
                "https://github.com:443/Shangjin-Xiao/FrameEcho/releases/tag/v1.2.0",
                "https://github.com:8443/Shangjin-Xiao/FrameEcho/releases/tag/v1.2.0",
                "https://github.com/Shangjin-Xiao/FrameEcho/releases/../../other-org/repo",
                "https://github.com/Shangjin-Xiao/FrameEcho/releases/tag/v1.2.0/..",
                "https://github.com/Shangjin-Xiao/FrameEcho/releases/%2e%2e/%2e%2e/other-org/repo",
                "https://github.com/Shangjin-Xiao/FrameEcho/releases-evil/tag/v1.2.0",
                "https://github.com/Shangjin-Xiao/FrameEcho/issues",
                "https://github.com/other-org/FrameEcho/releases/tag/v1.2.0",
                "/releases/latest",
                "https:///Shangjin-Xiao/FrameEcho/releases",
                "https://github.com:abc/Shangjin-Xiao/FrameEcho/releases",
            )

        for (url in invalidUrls) {
            assertFalse("Expected untrusted URL to be rejected: $url", UpdateChecker.isTrustedReleaseUrl(url))
            assertEquals(UpdateChecker.OFFICIAL_RELEASES_URL, UpdateChecker.sanitizeReleaseUrl(url))
        }
    }

    @Test
    fun fetchLatestReleaseInternal_sanitizesUntrustedHtmlUrlAndPreservesOfficialUrl() =
        runTest {
            fun mockConnectionWithBody(body: String): HttpURLConnection =
                mockk(relaxed = true) {
                    every { responseCode } returns HttpURLConnection.HTTP_OK
                    every { inputStream } returns ByteArrayInputStream(body.toByteArray(StandardCharsets.UTF_8))
                }

            suspend fun fetchWithMockedJson(htmlUrl: String): ReleaseInfo? {
                mockkConstructor(JSONObject::class)
                return try {
                    every { anyConstructed<JSONObject>().optString("tag_name", "") } returns "v2.0.0"
                    every { anyConstructed<JSONObject>().optString("name", "") } returns "FrameEcho v2.0.0"
                    every { anyConstructed<JSONObject>().optString("html_url", "") } returns htmlUrl
                    every { anyConstructed<JSONObject>().optString("body", "") } returns "Release notes"

                    UpdateChecker.fetchLatestReleaseInternal(
                        isInAppUpdateEnabled = true,
                        connectionFactory = { mockConnectionWithBody("{}") },
                    )
                } finally {
                    unmockkConstructor(JSONObject::class)
                }
            }

            val officialUrl = "https://github.com/Shangjin-Xiao/FrameEcho/releases/tag/v2.0.0"
            val validResult = fetchWithMockedJson(officialUrl)
            assertNotNull(validResult)
            assertEquals(officialUrl, validResult!!.htmlUrl)

            val untrustedCases =
                listOf(
                    "https://example.invalid/marker-untrusted-release",
                    "example-scheme://marker-test",
                    "",
                    "http://github.com/Shangjin-Xiao/FrameEcho/releases/tag/v2.0.0",
                    "https://github.com@example.invalid/Shangjin-Xiao/FrameEcho/releases/tag/v2.0.0",
                    "https://github.com/Shangjin-Xiao/FrameEcho/releases/../../other-org/repo",
                )

            for (untrustedUrl in untrustedCases) {
                val result = fetchWithMockedJson(untrustedUrl)
                assertNotNull("Expected safe fallback ReleaseInfo for $untrustedUrl", result)
                assertEquals(UpdateChecker.OFFICIAL_RELEASES_URL, result!!.htmlUrl)
                assertTrue(UpdateChecker.isTrustedReleaseUrl(result.htmlUrl))
            }
        }
}
