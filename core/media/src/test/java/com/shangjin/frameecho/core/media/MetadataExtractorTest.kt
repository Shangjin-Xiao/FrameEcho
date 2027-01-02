package com.shangjin.frameecho.core.media

import com.shangjin.frameecho.core.media.metadata.MetadataExtractor
import com.shangjin.frameecho.core.model.VideoMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Tests for MetadataExtractor.
 */
class MetadataExtractorTest {
    @Test
    fun `parseLocation with valid positive coordinates`() {
        val (lat, lon) = MetadataExtractor.parseLocation("+34.0522-118.2437/")
        assertEquals(34.0522, lat!!, 0.0001)
        assertEquals(-118.2437, lon!!, 0.0001)
    }

    @Test
    fun `parseLocation with valid negative coordinates`() {
        val (lat, lon) = MetadataExtractor.parseLocation("-33.8688+151.2093/")
        assertEquals(-33.8688, lat!!, 0.0001)
        assertEquals(151.2093, lon!!, 0.0001)
    }

    @Test
    fun `parseLocation with null returns nulls`() {
        val (lat, lon) = MetadataExtractor.parseLocation(null)
        assertNull(lat)
        assertNull(lon)
    }

    @Test
    fun `parseLocation with empty string returns nulls`() {
        val (lat, lon) = MetadataExtractor.parseLocation("")
        assertNull(lat)
        assertNull(lon)
    }

    @Test
    fun `parseLocation with blank string returns nulls`() {
        val (lat, lon) = MetadataExtractor.parseLocation("   ")
        assertNull(lat)
        assertNull(lon)
    }

    @Test
    fun `parseLocation with invalid format returns nulls`() {
        val (lat, lon) = MetadataExtractor.parseLocation("invalid")
        assertNull(lat)
        assertNull(lon)
    }

    @Test
    fun `parseLocation without trailing slash`() {
        val (lat, lon) = MetadataExtractor.parseLocation("+40.7128-74.0060")
        assertEquals(40.7128, lat!!, 0.0001)
        assertEquals(-74.0060, lon!!, 0.0001)
    }

    @Test
    fun `parseLocation with single coordinate returns nulls`() {
        val (lat, lon) = MetadataExtractor.parseLocation("+34.0522")
        assertNull(lat)
        assertNull(lon)
    }

    @Test
    fun `parseLocation with non-numeric location returns nulls`() {
        val (lat, lon) = MetadataExtractor.parseLocation("invalid-location")
        assertNull(lat)
        assertNull(lon)
    }

    @Test
    fun `parseLocation with non-numeric coordinates returns nulls`() {
        val (lat, lon) = MetadataExtractor.parseLocation("+abc-def")
        assertNull(lat)
        assertNull(lon)
    }

    @Test
    fun `parseLocation with multiple trailing slashes works correctly`() {
        val (lat, lon) = MetadataExtractor.parseLocation("+34.0522-118.2437//")
        assertEquals(34.0522, lat!!, 0.0001)
        assertEquals(-118.2437, lon!!, 0.0001)
    }

    @Test
    fun `parseLocation with garbage data mixed with signs returns nulls`() {
        val (lat, lon) = MetadataExtractor.parseLocation("+-/")
        assertNull(lat)
        assertNull(lon)
    }

    @Test
    fun `parseLocation with double signs returns nulls`() {
        val (lat, lon) = MetadataExtractor.parseLocation("++34.0522--118.2437")
        assertNull(lat)
        assertNull(lon)
    }

    @Test
    fun `parseLocation with altitude suffix parses lat lon correctly`() {
        val (lat, lon) = MetadataExtractor.parseLocation("+34.0522-118.2437+89.0/")
        assertEquals(34.0522, lat!!, 0.0001)
        assertEquals(-118.2437, lon!!, 0.0001)
    }

    @Test
    fun `getStringFromKeys returns first non-blank string value`() {
        val format = io.mockk.mockk<android.media.MediaFormat>(relaxed = true)
        io.mockk.every { format.getString("key1") } throws NullPointerException("Missing key")
        io.mockk.every { format.getString("key2") } returns ""
        io.mockk.every { format.getString("key3") } returns "1/100"

        val result = MetadataExtractor.getStringFromKeys(format, "key1", "key2", "key3")
        assertEquals("1/100", result)
    }

    @Test
    fun `getIntFromKeys returns first valid integer`() {
        val format = io.mockk.mockk<android.media.MediaFormat>(relaxed = true)
        io.mockk.every { format.getInteger("key1") } throws ClassCastException("Wrong type")
        io.mockk.every { format.getInteger("key2") } returns 400

        val result = MetadataExtractor.getIntFromKeys(format, "key1", "key2")
        assertEquals(400, result)
    }

    @Test
    fun `getFloatFromKeys falls back to string parsing if getFloat throws`() {
        val format = io.mockk.mockk<android.media.MediaFormat>(relaxed = true)
        io.mockk.every { format.getFloat("key1") } throws ClassCastException("Wrong type")
        io.mockk.every { format.getString("key1") } returns "2.8"

        val result = MetadataExtractor.getFloatFromKeys(format, "key1")
        assertEquals(2.8f, result!!, 0.001f)
    }

    @Test
    fun `benchmark getStringFromKeys execution`() {
        val format = io.mockk.mockk<android.media.MediaFormat>(relaxed = true)
        io.mockk.every { format.getString("invalid1") } throws NullPointerException()
        io.mockk.every { format.getString("invalid2") } throws NullPointerException()
        io.mockk.every { format.getString("validKey") } returns "1/500"

        // Warmup
        repeat(100) {
            MetadataExtractor.getStringFromKeys(format, "invalid1", "invalid2", "validKey")
        }

        val startTime = System.nanoTime()
        repeat(1_000) {
            MetadataExtractor.getStringFromKeys(format, "invalid1", "invalid2", "validKey")
        }
        val durationNs = System.nanoTime() - startTime
        println("getStringFromKeys 1k iterations took: ${durationNs / 1_000_000.0} ms")
    }

    @Test
    fun `enrichWithTrackFormat converts track fNumber and focalLength to Double correctly`() {
        val format = io.mockk.mockk<android.media.MediaFormat>(relaxed = true)
        io.mockk.every { format.getString(android.media.MediaFormat.KEY_MIME) } returns "video/avc"
        io.mockk.every { format.getFloat("f-number") } returns 1.8f
        io.mockk.every { format.getFloat("focal-length") } returns 4.25f

        val base = VideoMetadata(sourceFileName = "test.mp4")
        val enriched = MetadataExtractor.enrichWithTrackFormat(base, format)

        assertEquals(1.8, enriched.fNumber!!, 0.0001)
        assertEquals(4.25, enriched.focalLength!!, 0.0001)
    }

    @Test
    fun `enrichWithTrackFormat preserves base fNumber and focalLength when present`() {
        val format = io.mockk.mockk<android.media.MediaFormat>(relaxed = true)
        io.mockk.every { format.getString(android.media.MediaFormat.KEY_MIME) } returns "video/avc"
        io.mockk.every { format.getFloat("f-number") } returns 2.8f
        io.mockk.every { format.getFloat("focal-length") } returns 6.0f

        val base = VideoMetadata(sourceFileName = "test.mp4", fNumber = 1.4, focalLength = 3.5)
        val enriched = MetadataExtractor.enrichWithTrackFormat(base, format)

        assertEquals(1.4, enriched.fNumber!!, 0.0001)
        assertEquals(3.5, enriched.focalLength!!, 0.0001)
    }

    @Test
    fun `extractFromRetriever rejects MP4 1904 and Unix 1970 epoch sentinels`() {
        val uri = io.mockk.mockk<android.net.Uri>(relaxed = true)
        io.mockk.every { uri.lastPathSegment } returns "clip.mp4"

        for (sentinel in listOf("19040101T000000.000Z", "1904-01-01T00:00:00Z", "1970-01-01T00:00:00Z", "not-a-date")) {
            val retriever = io.mockk.mockk<android.media.MediaMetadataRetriever>(relaxed = true)
            io.mockk.every { retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE) } returns sentinel

            val metadata = MetadataExtractor.extractFromRetriever(retriever, uri)
            assertNull("Expected null dateTime for sentinel $sentinel", metadata.dateTime)
        }
    }

    @Test
    fun `extractFromRetriever preserves valid container creation dates`() {
        val uri = io.mockk.mockk<android.net.Uri>(relaxed = true)
        io.mockk.every { uri.lastPathSegment } returns "clip.mp4"

        val retriever = io.mockk.mockk<android.media.MediaMetadataRetriever>(relaxed = true)
        io.mockk.every { retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE) } returns "20260315T123045Z"

        val metadata = MetadataExtractor.extractFromRetriever(retriever, uri)
        assertEquals("2026-03-15T12:30:45Z", metadata.dateTime)
    }

    @Test
    fun `extract falls back to Photo Picker DATE_TAKEN when container date is 1904 sentinel`() {
        val expectedMillis = 1_773_577_845_000L // 2026-03-15T12:30:45Z
        val uri =
            io.mockk.mockk<android.net.Uri>(relaxed = true) {
                io.mockk.every { scheme } returns android.content.ContentResolver.SCHEME_CONTENT
                io.mockk.every { authority } returns android.provider.MediaStore.AUTHORITY
                io.mockk.every { lastPathSegment } returns "1000012345"
            }
        val cursor =
            io.mockk.mockk<android.database.Cursor>(relaxed = true) {
                io.mockk.every { moveToFirst() } returns true
                io.mockk.every { getColumnIndex(android.provider.MediaStore.Video.Media.DATE_TAKEN) } returns 0
                io.mockk.every { isNull(0) } returns false
                io.mockk.every { getLong(0) } returns expectedMillis
            }
        val resolver =
            io.mockk.mockk<android.content.ContentResolver>(relaxed = true) {
                io.mockk.every {
                    query(uri, match { it.contentEquals(arrayOf(android.provider.MediaStore.Video.Media.DATE_TAKEN)) }, null, null, null)
                } returns cursor
            }
        val context =
            io.mockk.mockk<android.content.Context>(relaxed = true) {
                io.mockk.every { contentResolver } returns resolver
            }
        val retriever =
            io.mockk.mockk<android.media.MediaMetadataRetriever>(relaxed = true) {
                io.mockk.every { extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE) } returns "19040101T000000.000Z"
            }
        val format = io.mockk.mockk<android.media.MediaFormat>(relaxed = true)

        val metadata = MetadataExtractor.extract(context, uri, retriever, format)
        assertEquals("2026-03-15T12:30:45Z", metadata.dateTime)
    }

    @Test
    fun `queryContentResolverCreationDate falls back to DATE_MODIFIED on MediaStore and COLUMN_LAST_MODIFIED on MediaDocumentsProvider`() {
        val expectedSec = 1_773_577_845L // 2026-03-15T12:30:45Z
        val expectedMillis = expectedSec * 1000L

        // 1. Multi-user MediaStore URI (0@media) with missing DATE_TAKEN -> uses DATE_MODIFIED (seconds)
        val mediaUri =
            io.mockk.mockk<android.net.Uri>(relaxed = true) {
                io.mockk.every { scheme } returns android.content.ContentResolver.SCHEME_CONTENT
                io.mockk.every { authority } returns "0@media"
            }
        val emptyTakenCursor =
            io.mockk.mockk<android.database.Cursor>(relaxed = true) {
                io.mockk.every { moveToFirst() } returns true
                io.mockk.every { getColumnIndex(android.provider.MediaStore.Video.Media.DATE_TAKEN) } returns 0
                io.mockk.every { isNull(0) } returns true
            }
        val modifiedCursor =
            io.mockk.mockk<android.database.Cursor>(relaxed = true) {
                io.mockk.every { moveToFirst() } returns true
                io.mockk.every { getColumnIndex(android.provider.MediaStore.MediaColumns.DATE_MODIFIED) } returns 0
                io.mockk.every { isNull(0) } returns false
                io.mockk.every { getLong(0) } returns expectedSec
            }
        val mediaResolver =
            io.mockk.mockk<android.content.ContentResolver>(relaxed = true) {
                io.mockk.every {
                    query(mediaUri, match { it.contentEquals(arrayOf(android.provider.MediaStore.Video.Media.DATE_TAKEN)) }, null, null, null)
                } returns emptyTakenCursor
                io.mockk.every {
                    query(mediaUri, match { it.contentEquals(arrayOf(android.provider.MediaStore.MediaColumns.DATE_MODIFIED)) }, null, null, null)
                } returns modifiedCursor
            }
        val mediaContext =
            io.mockk.mockk<android.content.Context>(relaxed = true) {
                io.mockk.every { contentResolver } returns mediaResolver
            }

        assertEquals("2026-03-15T12:30:45Z", MetadataExtractor.queryContentResolverCreationDate(mediaContext, mediaUri))

        // 2. SAF MediaDocumentsProvider URI where DATE_TAKEN throws IllegalArgumentException -> uses COLUMN_LAST_MODIFIED
        val docUri =
            io.mockk.mockk<android.net.Uri>(relaxed = true) {
                io.mockk.every { scheme } returns android.content.ContentResolver.SCHEME_CONTENT
                io.mockk.every { authority } returns "com.android.providers.media.documents"
            }
        val lastModifiedCursor =
            io.mockk.mockk<android.database.Cursor>(relaxed = true) {
                io.mockk.every { moveToFirst() } returns true
                io.mockk.every { getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED) } returns 0
                io.mockk.every { isNull(0) } returns false
                io.mockk.every { getLong(0) } returns expectedMillis
            }
        val docResolver =
            io.mockk.mockk<android.content.ContentResolver>(relaxed = true) {
                io.mockk.every {
                    query(docUri, match { it.contentEquals(arrayOf(android.provider.MediaStore.Video.Media.DATE_TAKEN)) }, null, null, null)
                } throws IllegalArgumentException("Invalid column datetaken")
                io.mockk.every {
                    query(docUri, match { it.contentEquals(arrayOf(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED)) }, null, null, null)
                } returns lastModifiedCursor
            }
        val docContext =
            io.mockk.mockk<android.content.Context>(relaxed = true) {
                io.mockk.every { contentResolver } returns docResolver
            }

        assertEquals("2026-03-15T12:30:45Z", MetadataExtractor.queryContentResolverCreationDate(docContext, docUri))
    }

    @Test
    fun `queryContentResolverCreationDate does not fabricate modified date for third-party FileProvider and rejects 1904 timestamps`() {
        val shareUri =
            io.mockk.mockk<android.net.Uri>(relaxed = true) {
                io.mockk.every { scheme } returns android.content.ContentResolver.SCHEME_CONTENT
                io.mockk.every { authority } returns "com.example.oemgallery.fileprovider"
            }
        val invalidTakenCursor =
            io.mockk.mockk<android.database.Cursor>(relaxed = true) {
                io.mockk.every { moveToFirst() } returns true
                io.mockk.every { getColumnIndex(android.provider.MediaStore.Video.Media.DATE_TAKEN) } returns 0
                io.mockk.every { isNull(0) } returns false
                io.mockk.every { getLong(0) } returns -2_082_844_800_000L // 1904-01-01
            }
        val resolver =
            io.mockk.mockk<android.content.ContentResolver>(relaxed = true) {
                io.mockk.every {
                    query(shareUri, match { it.contentEquals(arrayOf(android.provider.MediaStore.Video.Media.DATE_TAKEN)) }, null, null, null)
                } returns invalidTakenCursor
            }
        val context =
            io.mockk.mockk<android.content.Context>(relaxed = true) {
                io.mockk.every { contentResolver } returns resolver
            }

        assertNull(MetadataExtractor.queryContentResolverCreationDate(context, shareUri))
        io.mockk.verify(exactly = 0) {
            resolver.query(shareUri, match { it.contentEquals(arrayOf(android.provider.MediaStore.MediaColumns.DATE_MODIFIED)) }, any(), any(), any())
        }
        io.mockk.verify(exactly = 0) {
            resolver.query(shareUri, match { it.contentEquals(arrayOf(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED)) }, any(), any(), any())
        }
    }

    @Test
    fun `normalizeProviderTimestampMillis handles seconds millis and invalid sentinels`() {
        assertEquals(1_773_577_845_000L, MetadataExtractor.normalizeProviderTimestampMillis(1_773_577_845_000L, defaultInSeconds = false))
        assertEquals(1_773_577_845_000L, MetadataExtractor.normalizeProviderTimestampMillis(1_773_577_845L, defaultInSeconds = true))
        assertEquals(1_773_577_845_000L, MetadataExtractor.normalizeProviderTimestampMillis(1_773_577_845L, defaultInSeconds = false))
        assertEquals(1_773_577_845_000L, MetadataExtractor.normalizeProviderTimestampMillis(1_773_577_845_000L, defaultInSeconds = true))
        assertNull(MetadataExtractor.normalizeProviderTimestampMillis(0L, defaultInSeconds = false))
        assertNull(MetadataExtractor.normalizeProviderTimestampMillis(-2_082_844_800_000L, defaultInSeconds = false))
        assertNull(MetadataExtractor.normalizeProviderTimestampMillis(1_000L, defaultInSeconds = false))
    }

    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun `queryContentResolverCreationDate rethrows CancellationException`() {
        val uri =
            io.mockk.mockk<android.net.Uri>(relaxed = true) {
                io.mockk.every { scheme } returns android.content.ContentResolver.SCHEME_CONTENT
                io.mockk.every { authority } returns android.provider.MediaStore.AUTHORITY
            }
        val resolver =
            io.mockk.mockk<android.content.ContentResolver>(relaxed = true) {
                io.mockk.every {
                    query(uri, any(), null, null, null)
                } throws kotlinx.coroutines.CancellationException("cancelled")
            }
        val context =
            io.mockk.mockk<android.content.Context>(relaxed = true) {
                io.mockk.every { contentResolver } returns resolver
            }

        MetadataExtractor.queryContentResolverCreationDate(context, uri)
    }

    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun `extract rethrows CancellationException from retriever`() {
        val uri =
            io.mockk.mockk<android.net.Uri>(relaxed = true) {
                io.mockk.every { scheme } returns android.content.ContentResolver.SCHEME_CONTENT
            }
        val retriever =
            io.mockk.mockk<android.media.MediaMetadataRetriever>(relaxed = true) {
                io.mockk.every {
                    extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE)
                } throws kotlinx.coroutines.CancellationException("cancelled")
            }
        val context = io.mockk.mockk<android.content.Context>(relaxed = true)
        val mediaFormat = io.mockk.mockk<android.media.MediaFormat>(relaxed = true)

        MetadataExtractor.extract(context, uri, retriever, mediaFormat = mediaFormat)
    }

    @Test
    fun `extract prefers Android and Apple track make and model over AUTHOR and WRITER`() {
        val uri =
            io.mockk.mockk<android.net.Uri>(relaxed = true) {
                io.mockk.every { lastPathSegment } returns "camera_clip.mp4"
            }
        val context = io.mockk.mockk<android.content.Context>(relaxed = true)
        val retriever =
            io.mockk.mockk<android.media.MediaMetadataRetriever>(relaxed = true) {
                io.mockk.every { extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_AUTHOR) } returns "SomeCreator"
                io.mockk.every { extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_WRITER) } returns "SomeEditorApp"
                io.mockk.every { extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE) } returns "20260405T103000Z"
            }

        // Case 1: Android track keys
        val androidFormat =
            io.mockk.mockk<android.media.MediaFormat>(relaxed = true) {
                io.mockk.every { getString("com.android.manufacturer") } returns "Google"
                io.mockk.every { getString("com.android.model") } returns "Pixel 9 Pro"
            }
        val androidMeta = MetadataExtractor.extract(context, uri, retriever, androidFormat)
        assertEquals("Google", androidMeta.make)
        assertEquals("Pixel 9 Pro", androidMeta.model)

        // Case 2: Apple QuickTime track keys
        val appleFormat =
            io.mockk.mockk<android.media.MediaFormat>(relaxed = true) {
                io.mockk.every { getString("com.apple.quicktime.make") } returns "Apple"
                io.mockk.every { getString("com.apple.quicktime.model") } returns "iPhone 16 Pro"
            }
        val appleMeta = MetadataExtractor.extract(context, uri, retriever, appleFormat)
        assertEquals("Apple", appleMeta.make)
        assertEquals("iPhone 16 Pro", appleMeta.model)

        // Case 3: No track device keys -> AUTHOR/WRITER must NOT be mapped to make/model
        val emptyFormat = io.mockk.mockk<android.media.MediaFormat>(relaxed = true)
        val noDeviceMeta = MetadataExtractor.extract(context, uri, retriever, emptyFormat)
        assertNull(noDeviceMeta.make)
        assertNull(noDeviceMeta.model)
    }

    @Test
    fun `extract filters generic device placeholders such as Android and unknown`() {
        val format =
            io.mockk.mockk<android.media.MediaFormat>(relaxed = true) {
                io.mockk.every { getString("com.android.manufacturer") } returns "Android"
                io.mockk.every { getString("com.android.model") } returns "unknown"
            }
        val base = VideoMetadata(make = "generic", model = "Android")
        val enriched = MetadataExtractor.enrichWithTrackFormat(base, format)
        assertNull(enriched.make)
        assertNull(enriched.model)
    }

    @Test
    fun `extract prefers explicit track creation date with timezone over container UTC date`() {
        val uri =
            io.mockk.mockk<android.net.Uri>(relaxed = true) {
                io.mockk.every { lastPathSegment } returns "tokyo_trip.mov"
            }
        val context = io.mockk.mockk<android.content.Context>(relaxed = true)
        val retriever =
            io.mockk.mockk<android.media.MediaMetadataRetriever>(relaxed = true) {
                // Container mvhd date written at recording end in UTC
                io.mockk.every { extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE) } returns "20260405T103500Z"
            }
        val format =
            io.mockk.mockk<android.media.MediaFormat>(relaxed = true) {
                io.mockk.every { getString("com.apple.quicktime.creationdate") } returns "2026-04-05T19:30:00.450+09:00"
            }

        val metadata = MetadataExtractor.extract(context, uri, retriever, format)
        assertEquals("2026-04-05T19:30:00.450+09:00", metadata.dateTime)
    }

    @Test
    fun `extractSafeSourceFileName strips SAF volume prefixes, directory paths, and control characters`() {
        assertEquals("clip.mp4", MetadataExtractor.extractSafeSourceFileName("primary:DCIM/Private/clip.mp4"))
        assertEquals("clip.mp4", MetadataExtractor.extractSafeSourceFileName("1234-5678:Movies/Work/clip.mp4"))
        assertEquals("clip.mp4", MetadataExtractor.extractSafeSourceFileName("C:\\Users\\Private\\Videos\\clip.mp4"))
        assertEquals("clip.mp4", MetadataExtractor.extractSafeSourceFileName("Movies\\Work\\clip.mp4"))
        assertEquals("clip.mp4", MetadataExtractor.extractSafeSourceFileName("primary:DCIM/  clip\r\n\u0000\u007F.mp4  "))
        assertEquals("1000012345", MetadataExtractor.extractSafeSourceFileName("1000012345"))
        assertEquals("1000012345", MetadataExtractor.extractSafeSourceFileName("video:1000012345"))
        assertEquals("clip.mp4", MetadataExtractor.extractSafeSourceFileName("clip.mp4"))

        // Trailing slashes, empty segments, dot segments, control-only strings, and blanks return null
        assertNull(MetadataExtractor.extractSafeSourceFileName(null))
        assertNull(MetadataExtractor.extractSafeSourceFileName(""))
        assertNull(MetadataExtractor.extractSafeSourceFileName("   "))
        assertNull(MetadataExtractor.extractSafeSourceFileName("primary:"))
        assertNull(MetadataExtractor.extractSafeSourceFileName("primary:DCIM/Private/"))
        assertNull(MetadataExtractor.extractSafeSourceFileName("primary:DCIM\\Private\\"))
        assertNull(MetadataExtractor.extractSafeSourceFileName("///"))
        assertNull(MetadataExtractor.extractSafeSourceFileName("\\\\"))
        assertNull(MetadataExtractor.extractSafeSourceFileName("."))
        assertNull(MetadataExtractor.extractSafeSourceFileName(".."))
        assertNull(MetadataExtractor.extractSafeSourceFileName("primary:DCIM/."))
        assertNull(MetadataExtractor.extractSafeSourceFileName("primary:DCIM/.."))
        assertNull(MetadataExtractor.extractSafeSourceFileName("primary:DCIM/\u0000\n\r\u007F"))
    }

    @Test
    fun `extractFromRetriever strips SAF volume and directory path from sourceFileName`() {
        val safUri =
            io.mockk.mockk<android.net.Uri>(relaxed = true) {
                io.mockk.every { lastPathSegment } returns "primary:DCIM/Private/clip.mp4"
            }
        val retriever = io.mockk.mockk<android.media.MediaMetadataRetriever>(relaxed = true)

        val metadata = MetadataExtractor.extractFromRetriever(retriever, safUri)
        assertEquals("clip.mp4", metadata.sourceFileName)

        val dirOnlyUri =
            io.mockk.mockk<android.net.Uri>(relaxed = true) {
                io.mockk.every { lastPathSegment } returns "primary:DCIM/Private/"
            }
        val dirOnlyMetadata = MetadataExtractor.extractFromRetriever(retriever, dirOnlyUri)
        assertNull(dirOnlyMetadata.sourceFileName)
    }

    @Test
    fun `extract exception fallback branch strips SAF volume and directory path from sourceFileName`() {
        io.mockk.mockkObject(com.shangjin.frameecho.core.media.utils.LogUtils)
        try {
            io.mockk.every {
                com.shangjin.frameecho.core.media.utils.LogUtils
                    .e(any(), any(), any(), any())
            } returns Unit

            val safUri =
                io.mockk.mockk<android.net.Uri>(relaxed = true) {
                    io.mockk.every { scheme } returns android.content.ContentResolver.SCHEME_FILE
                    io.mockk.every { lastPathSegment } returns "1234-5678:Movies/Private/fallback_clip.mp4"
                }
            val context = io.mockk.mockk<android.content.Context>(relaxed = true)
            val retriever =
                io.mockk.mockk<android.media.MediaMetadataRetriever>(relaxed = true) {
                    io.mockk.every {
                        extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE)
                    } throws RuntimeException("retriever failed")
                }
            val format = io.mockk.mockk<android.media.MediaFormat>(relaxed = true)

            val metadata = MetadataExtractor.extract(context, safUri, retriever, format)
            assertEquals("fallback_clip.mp4", metadata.sourceFileName)

            val invalidUri =
                io.mockk.mockk<android.net.Uri>(relaxed = true) {
                    io.mockk.every { scheme } returns android.content.ContentResolver.SCHEME_FILE
                    io.mockk.every { lastPathSegment } returns "primary:DCIM/Private/.."
                }
            val invalidMetadata = MetadataExtractor.extract(context, invalidUri, retriever, format)
            assertNull(invalidMetadata.sourceFileName)
        } finally {
            io.mockk.unmockkObject(com.shangjin.frameecho.core.media.utils.LogUtils)
        }
    }
}
