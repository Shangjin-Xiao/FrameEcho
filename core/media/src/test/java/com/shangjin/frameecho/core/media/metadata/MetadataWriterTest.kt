package com.shangjin.frameecho.core.media.metadata

import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.shangjin.frameecho.core.media.utils.LogUtils
import com.shangjin.frameecho.core.model.VideoMetadata
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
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
    fun `sanitizes metadata in user comment`() {
        // Arrange
        val maliciousFileName = "malicious\nfile.mp4"
        // Create a very long string (200 chars)
        val longCodec = "a".repeat(200)

        val metadata =
            VideoMetadata(
                sourceFileName = maliciousFileName,
                codec = longCodec,
                frameRate = 30.0f,
            )

        // Act
        val comment = MetadataWriter.buildUserComment(metadata)

        // Log output for debugging
        println("Generated Comment: $comment")

        // Assert
        // 1. Check for absence of newlines
        assertFalse("Comment should not contain newlines", comment.contains("\n"))

        // 2. Check filename sanitization (newline removed)
        // "malicious\nfile.mp4" -> "maliciousfile.mp4"
        assertTrue("Comment should contain sanitized filename", comment.contains("maliciousfile.mp4"))

        // 3. Check codec truncation (max 100 chars)
        // The codec part should look like "; Codec: aaaaa..." (100 'a's)
        val expectedCodecPart = "a".repeat(100)
        assertTrue("Comment should contain truncated codec", comment.contains(expectedCodecPart))
        assertFalse("Comment should not contain full length codec", comment.contains("a".repeat(101)))
    }

    @Test
    fun `skips EXIF date tags for invalid MP4 and Unix epoch sentinels`() {
        for (sentinel in listOf("1904-01-01T00:00:00Z", "19040101T000000.000Z", "1970-01-01T00:00:00Z", "invalid")) {
            val exif = mockk<ExifInterface>(relaxed = true)
            MetadataWriter.writeExifData(exif, VideoMetadata(dateTime = sentinel))

            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_DATETIME, any()) }
            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, any()) }
            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, any()) }
            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_OFFSET_TIME, any()) }
            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, any()) }
            verify(exactly = 0) { exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, any()) }
        }
    }

    @Test
    fun `writes EXIF date and offset tags for valid offset-bearing timestamps and omits offset for local timestamps`() {
        val originalTz = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"))

            val offsetExif = mockk<ExifInterface>(relaxed = true)
            MetadataWriter.writeExifData(offsetExif, VideoMetadata(dateTime = "2026-07-15T14:30:45Z"))
            verify { offsetExif.setAttribute(ExifInterface.TAG_DATETIME, "2026:07:15 22:30:45") }
            verify { offsetExif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:07:15 22:30:45") }
            verify { offsetExif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, "2026:07:15 22:30:45") }
            verify { offsetExif.setAttribute(ExifInterface.TAG_OFFSET_TIME, "+08:00") }
            verify { offsetExif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+08:00") }
            verify { offsetExif.setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, "+08:00") }

            val localExif = mockk<ExifInterface>(relaxed = true)
            MetadataWriter.writeExifData(localExif, VideoMetadata(dateTime = "2026-07-15T14:30:45"))
            verify { localExif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:07:15 14:30:45") }
            verify(exactly = 0) { localExif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, any()) }
        } finally {
            java.util.TimeZone.setDefault(originalTz)
        }
    }
}
