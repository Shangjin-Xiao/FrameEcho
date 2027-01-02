package com.shangjin.frameecho.core.media.metadata

import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.shangjin.frameecho.core.media.utils.LogUtils
import com.shangjin.frameecho.core.model.VideoMetadata
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MetadataWriterTest {
    @Before
    fun setup() {
        mockkStatic(Log::class)
        every { Log.isLoggable(any(), any()) } returns false
        mockkStatic(LogUtils::class)
    }

    @After
    fun teardown() {
        unmockkStatic(Log::class)
        unmockkStatic(LogUtils::class)
    }

    @Test
    fun `sanitizes make and model attributes before writing to EXIF`() {
        // Arrange
        val maliciousMake = "Sony\nCamera" // Has newline
        val longModel = "b".repeat(200) // Exceeds 100 chars
        val metadata =
            VideoMetadata(
                make = maliciousMake,
                model = longModel,
            )

        val exif = mockk<ExifInterface>(relaxed = true)

        // Act
        MetadataWriter.writeExifData(exif, metadata)

        // Assert
        val expectedMake = "SonyCamera"
        val expectedModel = "b".repeat(100)

        verify { exif.setAttribute(ExifInterface.TAG_MAKE, expectedMake) }
        verify { exif.setAttribute(ExifInterface.TAG_MODEL, expectedModel) }
    }

    @Test
    fun `omits sourceFileName and SAF paths from user comment while preserving sanitized codec and fps`() {
        // Arrange
        val longCodec = "a".repeat(200)
        val sensitiveInputs =
            listOf(
                "clip.mp4",
                "malicious\nfile.mp4",
                "primary:DCIM/Private/secret.mp4",
            )

        for (rawFileName in sensitiveInputs) {
            val metadata =
                VideoMetadata(
                    sourceFileName = rawFileName,
                    codec = longCodec,
                    frameRate = 30.0f,
                )

            // Act
            val comment = MetadataWriter.buildUserComment(metadata)
            val exif = mockk<ExifInterface>(relaxed = true)
            val commentSlot = slot<String>()
            MetadataWriter.writeExifData(exif, metadata)
            verify { exif.setAttribute(ExifInterface.TAG_USER_COMMENT, capture(commentSlot)) }

            // Assert both buildUserComment and writeExifData output
            for (actualComment in listOf(comment, commentSlot.captured)) {
                assertFalse("Comment should not contain newlines", actualComment.contains("\n"))
                assertTrue("Comment should contain generic source prefix", actualComment.startsWith("Source: video frame capture"))
                assertFalse("Comment should not contain File: label", actualComment.contains("File:"))
                assertFalse("Comment should not contain source filename", actualComment.contains("clip.mp4"))
                assertFalse("Comment should not contain sanitized malicious filename", actualComment.contains("maliciousfile.mp4"))
                assertFalse("Comment should not contain SAF volume or path", actualComment.contains("primary:"))
                assertFalse("Comment should not contain private directory segment", actualComment.contains("Private"))
                assertFalse("Comment should not contain secret filename", actualComment.contains("secret.mp4"))

                val expectedCodecPart = "; Codec: ${"a".repeat(100)}"
                assertTrue("Comment should contain truncated codec", actualComment.contains(expectedCodecPart))
                assertFalse("Comment should not contain full length codec", actualComment.contains("a".repeat(101)))
                assertTrue("Comment should contain FPS", actualComment.contains("; FPS: 30.0"))
            }
        }
    }

    @Test
    fun `buildUserComment outputs only generic source when codec is empty and fps is non-positive`() {
        val commentWithNullCodec =
            MetadataWriter.buildUserComment(
                VideoMetadata(
                    sourceFileName = "primary:DCIM/Private/secret.mp4",
                    codec = null,
                    frameRate = 0f,
                ),
            )
        assertEquals("Source: video frame capture", commentWithNullCodec)

        val commentWithBlankCodec =
            MetadataWriter.buildUserComment(
                VideoMetadata(
                    sourceFileName = "secret.mp4",
                    codec = " \n\t ",
                    frameRate = -1f,
                ),
            )
        assertEquals("Source: video frame capture", commentWithBlankCodec)
    }

    @Test
    fun `skips EXIF date tags for invalid MP4 and Unix epoch sentinels`() {
        for (sentinel in listOf("1904-01-01T00:00:00Z", "19040101T000000.000Z", "1970-01-01T00:00:00Z", "invalid")) {
            val exif = mockk<ExifInterface>(relaxed = true)
            MetadataWriter.writeExifData(exif, VideoMetadata(dateTime = sentinel))

            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_DATETIME, any()) }
            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, any()) }
            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, any()) }
            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME, any()) }
            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, any()) }
            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED, any()) }
            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_OFFSET_TIME, any()) }
            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, any()) }
            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, any()) }
        }
    }

    @Test
    fun `writes EXIF date, subsec, and original offset tags for offset-bearing timestamps and omits offset for local timestamps`() {
        val originalTz = java.util.TimeZone.getDefault()
        try {
            for (zoneId in listOf("Asia/Shanghai", "America/Los_Angeles")) {
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(zoneId))

                val tokyoExif = mockk<ExifInterface>(relaxed = true)
                MetadataWriter.writeExifData(tokyoExif, VideoMetadata(dateTime = "2026-04-05T19:30:00.450+09:00"))
                verify { tokyoExif.setAttribute(ExifInterface.TAG_DATETIME, "2026:04:05 19:30:00") }
                verify { tokyoExif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:04:05 19:30:00") }
                verify { tokyoExif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, "2026:04:05 19:30:00") }
                verify { tokyoExif.setAttribute(ExifInterface.TAG_SUBSEC_TIME, "450") }
                verify { tokyoExif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, "450") }
                verify { tokyoExif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED, "450") }
                verify { tokyoExif.setAttribute(ExifInterface.TAG_OFFSET_TIME, "+09:00") }
                verify { tokyoExif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+09:00") }
                verify { tokyoExif.setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, "+09:00") }

                val utcExif = mockk<ExifInterface>(relaxed = true)
                MetadataWriter.writeExifData(utcExif, VideoMetadata(dateTime = "2026-07-15T14:30:45Z"))
                verify { utcExif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:07:15 14:30:45") }
                verify { utcExif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, "000") }
                verify { utcExif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+00:00") }
            }

            val localExif = mockk<ExifInterface>(relaxed = true)
            MetadataWriter.writeExifData(localExif, VideoMetadata(dateTime = "2026-07-15T14:30:45.800"))
            verify { localExif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:07:15 14:30:45") }
            verify { localExif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, "800") }
            verify(exactly = 0) { localExif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, any()) }
        } finally {
            java.util.TimeZone.setDefault(originalTz)
        }
    }

    @Test
    fun `writes explicit scaled output dimensions to all four EXIF dimension tags and falls back to rotated source dimensions`() {
        val sourceMetadata = VideoMetadata(videoWidth = 3840, videoHeight = 2160, rotation = 90)

        // Explicit scaled dimensions take priority
        val scaledExif = mockk<ExifInterface>(relaxed = true)
        MetadataWriter.writeExifData(scaledExif, sourceMetadata, outputWidth = 1920, outputHeight = 1080)
        verify { scaledExif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, "1920") }
        verify { scaledExif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, "1080") }
        verify { scaledExif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, "1920") }
        verify { scaledExif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, "1080") }

        // Fallback to rotated source dimensions when output dimensions are omitted
        val fallbackExif = mockk<ExifInterface>(relaxed = true)
        MetadataWriter.writeExifData(fallbackExif, sourceMetadata)
        verify { fallbackExif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, "2160") }
        verify { fallbackExif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, "3840") }
        verify { fallbackExif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, "2160") }
        verify { fallbackExif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, "3840") }
    }
}
