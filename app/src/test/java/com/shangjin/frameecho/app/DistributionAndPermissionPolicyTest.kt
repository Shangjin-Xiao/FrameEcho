package com.shangjin.frameecho.app

import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import com.shangjin.frameecho.app.ui.player.PlayerViewModel
import com.shangjin.frameecho.app.ui.player.shouldRequestLegacyWritePermission
import com.shangjin.frameecho.core.media.export.FrameExporter
import com.shangjin.frameecho.core.media.extraction.FrameExtractor
import com.shangjin.frameecho.core.model.CapturedFrame
import com.shangjin.frameecho.core.model.ExportFormat
import com.shangjin.frameecho.core.model.ExportResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import javax.xml.parsers.DocumentBuilderFactory

@OptIn(ExperimentalCoroutinesApi::class)
class DistributionAndPermissionPolicyTest {
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `scoped storage Android Q and above never requests legacy write permission`() {
        var permissionChecked = false
        for (sdk in listOf(Build.VERSION_CODES.Q, Build.VERSION_CODES.TIRAMISU, 36)) {
            val requiresPermission =
                shouldRequestLegacyWritePermission(
                    sdkInt = sdk,
                    hasCustomExportTreeUri = false,
                    hasWriteExternalStoragePermission = {
                        permissionChecked = true
                        false
                    },
                )
            assertFalse("SDK $sdk must not require WRITE_EXTERNAL_STORAGE", requiresPermission)
        }
        assertFalse(permissionChecked)
    }

    @Test
    fun `legacy Android P and below only requests write permission for non-SAF gallery exports`() {
        var permissionChecked = false
        assertFalse(
            shouldRequestLegacyWritePermission(
                sdkInt = Build.VERSION_CODES.P,
                hasCustomExportTreeUri = true,
                hasWriteExternalStoragePermission = {
                    permissionChecked = true
                    false
                },
            ),
        )
        assertFalse(permissionChecked)

        assertTrue(
            shouldRequestLegacyWritePermission(
                sdkInt = Build.VERSION_CODES.P,
                hasCustomExportTreeUri = false,
                hasWriteExternalStoragePermission = { false },
            ),
        )
        assertFalse(
            shouldRequestLegacyWritePermission(
                sdkInt = Build.VERSION_CODES.O,
                hasCustomExportTreeUri = false,
                hasWriteExternalStoragePermission = { true },
            ),
        )
    }

    @Test
    fun `main and play manifests declare zero media read permissions while play strips internet and preserves legacy write`() {
        val playManifest = resolveAppFile("src/play/AndroidManifest.xml")
        val mainManifest = resolveAppFile("src/main/AndroidManifest.xml")

        val playPermissions = parseUsesPermissionDeclarations(playManifest)
        val mainPermissions = parseUsesPermissionDeclarations(mainManifest)

        val forbiddenMediaReadPermissions =
            setOf(
                "android.permission.READ_MEDIA_VIDEO",
                "android.permission.READ_MEDIA_IMAGES",
                "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
                "android.permission.READ_EXTERNAL_STORAGE",
            )

        forbiddenMediaReadPermissions.forEach { permission ->
            assertFalse("$permission must not exist in main manifest", permission in mainPermissions)
            assertFalse("$permission must not exist in play manifest", permission in playPermissions)
        }

        // GitHub flavor declares INTERNET for manual update checks; Play flavor strips it
        assertTrue("android.permission.INTERNET" in mainPermissions)
        assertEquals(
            "android.permission.INTERNET should be removed with tools:node=\"remove\" in play manifest",
            "remove",
            playPermissions["android.permission.INTERNET"]?.toolsNode,
        )

        // Android 8/9 MediaStore gallery fallback still relies on WRITE_EXTERNAL_STORAGE (maxSdkVersion=28)
        assertTrue("android.permission.WRITE_EXTERNAL_STORAGE" in mainPermissions)
        assertFalse("android.permission.WRITE_EXTERNAL_STORAGE" in playPermissions)
        assertEquals(
            "28",
            mainPermissions["android.permission.WRITE_EXTERNAL_STORAGE"]?.maxSdkVersion,
        )
    }

    @Test
    fun `permission parser includes uses-permission-sdk-23 and uses-permission-sdk-m declarations`() {
        val manifestXml =
            """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                xmlns:tools="http://schemas.android.com/tools">
                <uses-permission android:name="android.permission.INTERNET" />
                <uses-permission-sdk-23 android:name="android.permission.READ_MEDIA_VIDEO" />
                <uses-permission-sdk-m
                    android:name="android.permission.READ_EXTERNAL_STORAGE"
                    android:maxSdkVersion="32"
                    tools:node="remove" />
            </manifest>
            """.trimIndent()

        val parsed =
            parseUsesPermissionDeclarations(
                ByteArrayInputStream(manifestXml.toByteArray(Charsets.UTF_8)),
            )

        assertTrue("android.permission.INTERNET" in parsed)
        assertTrue("android.permission.READ_MEDIA_VIDEO" in parsed)
        assertTrue("android.permission.READ_EXTERNAL_STORAGE" in parsed)
        assertEquals("32", parsed["android.permission.READ_EXTERNAL_STORAGE"]?.maxSdkVersion)
        assertEquals("remove", parsed["android.permission.READ_EXTERNAL_STORAGE"]?.toolsNode)
    }

    @Test
    fun `video selection, frame capture, and gallery or SAF motion photo export succeed without media read permissions`() =
        runTest {
            val frameExtractor = mockk<FrameExtractor>(relaxed = true)
            val frameExporter = mockk<FrameExporter>(relaxed = true)
            val viewModel = PlayerViewModel()
            viewModel.setDependenciesForTesting(frameExtractor, frameExporter)

            val videoUri = mockk<Uri>()
            val safTreeUri = mockk<Uri>()
            val frameBitmap = mockk<Bitmap>(relaxed = true)
            val previewBitmap = mockk<Bitmap>(relaxed = true)
            val capturedFrame = mockk<CapturedFrame>(relaxed = true)

            val galleryStaticSuccess =
                ExportResult.Success(
                    outputPath = "content://media/external/images/media/1001",
                    width = 1920,
                    height = 1080,
                    fileSizeBytes = 320_000L,
                    format = ExportFormat.JPEG,
                    isMotionPhoto = false,
                )
            val safMotionSuccess =
                ExportResult.Success(
                    outputPath = "content://com.android.externalstorage.documents/tree/primary%3APictures/document/1002",
                    width = 1920,
                    height = 1080,
                    fileSizeBytes = 2_400_000L,
                    format = ExportFormat.JPEG,
                    isMotionPhoto = true,
                )

            coEvery { frameExtractor.extractFrameWithInfo(videoUri, any()) } returns (frameBitmap to capturedFrame)
            coEvery { frameExtractor.createPreviewThumbnail(frameBitmap, any()) } returns previewBitmap
            coEvery {
                frameExporter.exportStaticFrame(frameBitmap, capturedFrame, any(), null)
            } returns galleryStaticSuccess
            coEvery {
                frameExporter.exportMotionPhoto(videoUri, frameBitmap, capturedFrame, any(), safTreeUri)
            } returns safMotionSuccess

            // 1. Select video via picker / content:// URI and capture static frame to MediaStore gallery
            viewModel.setVideoUri(videoUri)
            assertSame(videoUri, viewModel.uiState.value.videoUri)
            viewModel.captureAndSave(motionPhoto = false)

            assertEquals(galleryStaticSuccess, viewModel.uiState.value.exportResult)
            assertEquals(galleryStaticSuccess, viewModel.uiState.value.lastExportSuccess)
            coVerify(exactly = 1) {
                frameExporter.exportStaticFrame(frameBitmap, capturedFrame, any(), null)
            }

            // 2. Switch to custom SAF export folder and capture Motion Photo
            viewModel.setCustomExportTreeUri(safTreeUri)
            viewModel.captureAndSave(motionPhoto = true)

            assertEquals(safMotionSuccess, viewModel.uiState.value.exportResult)
            assertEquals(safMotionSuccess, viewModel.uiState.value.lastExportSuccess)
            assertTrue(viewModel.uiState.value.isCapturedMotionPhoto)
            coVerify(exactly = 1) {
                frameExporter.exportMotionPhoto(videoUri, frameBitmap, capturedFrame, any(), safTreeUri)
            }
        }

    private fun resolveAppFile(relativeToApp: String): File =
        listOf(File(relativeToApp), File("app", relativeToApp))
            .firstOrNull { it.isFile }
            ?: throw AssertionError("Could not locate $relativeToApp from ${File(".").absolutePath}")

    private data class PermissionDeclaration(
        val toolsNode: String,
        val maxSdkVersion: String,
    )

    private fun parseUsesPermissionDeclarations(manifestFile: File): Map<String, PermissionDeclaration> = manifestFile.inputStream().use { parseUsesPermissionDeclarations(it) }

    private fun parseUsesPermissionDeclarations(inputStream: InputStream): Map<String, PermissionDeclaration> {
        val doc =
            DocumentBuilderFactory
                .newInstance()
                .apply {
                    isNamespaceAware = true
                }.newDocumentBuilder()
                .parse(inputStream)

        val result = linkedMapOf<String, PermissionDeclaration>()
        val permissionTagNames =
            listOf(
                "uses-permission",
                "uses-permission-sdk-23",
                "uses-permission-sdk-m",
            )
        permissionTagNames.forEach { tagName ->
            val nodes = doc.getElementsByTagName(tagName)
            for (i in 0 until nodes.length) {
                val element = nodes.item(i) as Element
                val name = element.getAttributeNS("http://schemas.android.com/apk/res/android", "name")
                if (name.isNotBlank()) {
                    result[name] =
                        PermissionDeclaration(
                            toolsNode = element.getAttributeNS("http://schemas.android.com/tools", "node"),
                            maxSdkVersion =
                                element.getAttributeNS("http://schemas.android.com/apk/res/android", "maxSdkVersion"),
                        )
                }
            }
        }
        return result
    }
}
