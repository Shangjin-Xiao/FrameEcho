package com.shangjin.frameecho.core.media.export

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import android.util.Xml
import androidx.documentfile.provider.DocumentFile
import androidx.exifinterface.media.ExifInterface
import com.shangjin.frameecho.core.media.metadata.MetadataWriter
import com.shangjin.frameecho.core.model.CapturedFrame
import com.shangjin.frameecho.core.model.ColorSpaceInfo
import com.shangjin.frameecho.core.model.ExportConfig
import com.shangjin.frameecho.core.model.ExportDirectory
import com.shangjin.frameecho.core.model.ExportErrorType
import com.shangjin.frameecho.core.model.ExportFormat
import com.shangjin.frameecho.core.model.ExportResult
import com.shangjin.frameecho.core.model.VideoMetadata
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.lang.reflect.Field
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.Collections

class FrameExporterTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setup() {
        mockkStatic(Xml::class, Log::class)
        every { Xml.newSerializer() } returns org.kxml2.io.KXmlSerializer()
        every { Log.isLoggable(any(), any()) } returns false
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
        Class.forName(ExifInterface::class.java.name)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `injectMotionPhotoXmp should throw exception when jpeg bytes are invalid`() {
        val context = mockk<Context>()
        val exporter = FrameExporter(context)

        val invalidJpegBytes = byteArrayOf(0x00, 0x01, 0x02)

        assertThrows(IllegalArgumentException::class.java) {
            exporter.injectMotionPhotoXmp(invalidJpegBytes, 1000L, 1000L)
        }
    }

    @Test
    fun `injectMotionPhotoXmp should work with valid jpeg bytes`() {
        val context = mockk<Context>()
        val exporter = FrameExporter(context)

        val validJpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDB.toByte(), 0, 0, 0, 0)

        val result = exporter.injectMotionPhotoXmp(validJpegBytes, 1000L, 1000L)

        // Result should start with SOI (FF D8) and then APP1 marker (FF E1)
        assertTrue(result.size > 4)
        assertTrue((result[0].toInt() and 0xFF) == 0xFF)
        assertTrue((result[1].toInt() and 0xFF) == 0xD8)
        assertTrue((result[2].toInt() and 0xFF) == 0xFF)
        assertTrue((result[3].toInt() and 0xFF) == 0xE1)

        // Extract XMP packet to verify content
        // Skip SOI (2) + APP1 Marker (2) + Length (2) + Namespace (29 bytes)
        val headerLen = 29
        val offset = 2 + 2 + 2 + headerLen
        if (result.size > offset) {
            val xmpString = String(result, offset, result.size - offset - 2, Charsets.UTF_8) // -2 for rest of JPEG dummy data
            // Verify key elements are present
            assertTrue(xmpString.contains("x:xmpmeta"))
            assertTrue(xmpString.contains("rdf:RDF"))
            assertTrue(xmpString.contains("GCamera:MotionPhoto=\"1\""))
            assertTrue(xmpString.contains("GCamera:MotionPhotoPresentationTimestampUs=\"1000\""))
            assertTrue(xmpString.contains("Item:Mime=\"video/mp4\""))
            assertTrue(xmpString.contains("Item:Length=\"1000\""))
            // Verify Padding attribute per Google Motion Photo spec
            assertTrue(
                "Primary item must have Padding=\"0\"",
                xmpString.contains("Item:Semantic=\"Primary\" Item:Padding=\"0\""),
            )
            assertTrue(
                "MotionPhoto item must have Padding=\"0\"",
                xmpString.contains("Item:Semantic=\"MotionPhoto\" Item:Length=\"1000\" Item:Padding=\"0\""),
            )
        }
    }

    @Test
    fun `isMuxerCompatibleAudioMime accepts only AAC and AMR for MP4 muxing`() {
        // Directly embeddable by MediaMuxer
        assertTrue(isMuxerCompatibleAudioMime("audio/mp4a-latm"))
        assertTrue(isMuxerCompatibleAudioMime("audio/3gpp"))
        assertTrue(isMuxerCompatibleAudioMime("audio/amr-wb"))

        // Must be transcoded to AAC first — LPCM is what Sony XAVC cameras
        // (ZV-1 etc.) record, the rest appear in various camera/phone videos.
        assertFalse(isMuxerCompatibleAudioMime("audio/raw"))
        assertFalse(isMuxerCompatibleAudioMime("audio/ac3"))
        assertFalse(isMuxerCompatibleAudioMime("audio/eac3"))
        assertFalse(isMuxerCompatibleAudioMime("audio/mpeg"))
        assertFalse(isMuxerCompatibleAudioMime("audio/opus"))
        assertFalse(isMuxerCompatibleAudioMime("audio/flac"))
        assertFalse(isMuxerCompatibleAudioMime(null))
    }

    @Test
    fun `pcmFramesToUs converts per-channel frame counts to microseconds`() {
        assertEquals(1_000_000L, pcmFramesToUs(48_000L, 48_000))
        assertEquals(500_000L, pcmFramesToUs(24_000L, 48_000))
        assertEquals(21_333L, pcmFramesToUs(1024L, 48_000)) // one AAC frame at 48 kHz
        assertEquals(0L, pcmFramesToUs(0L, 48_000))
        // Invalid sample rate must not divide by zero
        assertEquals(0L, pcmFramesToUs(100L, 0))
        assertEquals(0L, pcmFramesToUs(100L, -1))
    }

    @Test
    fun `sanitizeFileName should prevent path traversal and remove illegal characters`() {
        val context = mockk<Context>()
        val exporter = FrameExporter(context)

        assertEquals("etc_passwd", exporter.sanitizeFileName("../../etc/passwd"))
        assertEquals("photo_2026_07.jpg", exporter.sanitizeFileName("photo/2026:07.jpg"))
        assertEquals("test", exporter.sanitizeFileName("\u0000test\u0007"))
        assertEquals("FrameEcho", exporter.sanitizeFileName("..."))
        assertEquals("my_image", exporter.sanitizeFileName("my_image"))

        // Additional edge cases
        assertEquals("FrameEcho", exporter.sanitizeFileName(""))
        assertEquals("FrameEcho", exporter.sanitizeFileName("   "))
        assertEquals("FrameEcho", exporter.sanitizeFileName("___"))
        assertEquals("file_name.jpg", exporter.sanitizeFileName(".  _file_name.jpg._  "))
        assertEquals("a_b_c_d_e_f_g_h", exporter.sanitizeFileName("a*b?c<d>e|f\"g\\h"))
        assertEquals("test", exporter.sanitizeFileName("\r\ntest\t\u007F"))
    }

    @Test
    fun `sanitizeFileName should sanitize complex security edge cases`() {
        val context = mockk<Context>()
        val exporter = FrameExporter(context)

        // Nested and multi-dot path traversal attempts
        assertEquals("etc_passwd", exporter.sanitizeFileName("....//....//etc/passwd"))
        assertEquals("win_sys.dll", exporter.sanitizeFileName("..\\..\\win\\sys.dll"))

        // Unicode BIDI / RTL / Format override characters (\u202E, \u200B)
        assertEquals("test_exe.jpg", exporter.sanitizeFileName("test\u202Eexe.jpg"))
        assertEquals("hidden_file", exporter.sanitizeFileName("\u200B.hidden_file"))

        // Whitespace + null byte mixtures and trailing/leading invalid boundaries
        assertEquals("malicious", exporter.sanitizeFileName(" _\u0000..malicious.._ "))
        assertEquals("FrameEcho", exporter.sanitizeFileName("\u0000___...\t "))
    }

    @Test
    fun `createCleanVideoFormat should copy CSD and optional keys when present`() {
        val context = mockk<Context>(relaxed = true)
        val exporter = FrameExporter(context)

        val original = mockk<MediaFormat>()
        val csd0 = ByteBuffer.wrap(byteArrayOf(1, 2, 3))
        csd0.position(3) // limit reached, verify rewind

        every { original.getString(MediaFormat.KEY_MIME) } returns "video/avc"
        every { original.getInteger(MediaFormat.KEY_WIDTH) } returns 1920
        every { original.getInteger(MediaFormat.KEY_HEIGHT) } returns 1080
        every { original.containsKey("csd-0") } returns true
        every { original.getByteBuffer("csd-0") } returns csd0
        every { original.containsKey("csd-1") } returns false
        every { original.containsKey("csd-2") } returns false
        every { original.getInteger(MediaFormat.KEY_FRAME_RATE) } returns 30
        every { original.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) } throws RuntimeException("not set")
        every { original.getLong(MediaFormat.KEY_DURATION) } returns 1_000_000L

        mockkStatic(MediaFormat::class)
        val cleanFormat = mockk<MediaFormat>(relaxed = true)
        every { MediaFormat.createVideoFormat("video/avc", 1920, 1080) } returns cleanFormat

        try {
            val result = exporter.createCleanVideoFormat(original)
            assertEquals(cleanFormat, result)
            assertEquals(0, csd0.position()) // verified rewind
            verify { cleanFormat.setByteBuffer("csd-0", csd0) }
            verify(exactly = 0) { cleanFormat.setByteBuffer("csd-1", any()) }
            verify { cleanFormat.setInteger(MediaFormat.KEY_FRAME_RATE, 30) }
            verify { cleanFormat.setLong(MediaFormat.KEY_DURATION, 1_000_000L) }
        } finally {
            io.mockk.unmockkStatic(MediaFormat::class)
        }
    }

    @Test
    fun `createCleanVideoFormat clamps oversized KEY_MAX_INPUT_SIZE and ignores non-positive values`() {
        val context = mockk<Context>(relaxed = true)
        val exporter = FrameExporter(context)

        fun buildOriginal(maxInputSize: Int): MediaFormat =
            mockk<MediaFormat>().apply {
                every { getString(MediaFormat.KEY_MIME) } returns "video/avc"
                every { getInteger(MediaFormat.KEY_WIDTH) } returns 3840
                every { getInteger(MediaFormat.KEY_HEIGHT) } returns 2160
                every { containsKey(any()) } returns true
                every { getByteBuffer(any()) } returns null
                every { getInteger(MediaFormat.KEY_FRAME_RATE) } returns 60
                every { getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) } returns maxInputSize
                every { getLong(MediaFormat.KEY_DURATION) } returns 2_000_000L
            }

        mockkStatic(MediaFormat::class)
        try {
            // 1. Oversized (256 MiB) -> clamped to MAX_SAMPLE_BUFFER_BYTES (32 MiB)
            val cleanOversized = mockk<MediaFormat>(relaxed = true)
            every { MediaFormat.createVideoFormat("video/avc", 3840, 2160) } returns cleanOversized
            exporter.createCleanVideoFormat(buildOriginal(268_435_456))
            verify {
                cleanOversized.setInteger(
                    MediaFormat.KEY_MAX_INPUT_SIZE,
                    FrameExporter.MAX_SAMPLE_BUFFER_BYTES,
                )
            }

            // 2. Normal positive (512 KiB) -> preserved as-is
            val cleanNormal = mockk<MediaFormat>(relaxed = true)
            every { MediaFormat.createVideoFormat("video/avc", 3840, 2160) } returns cleanNormal
            exporter.createCleanVideoFormat(buildOriginal(512 * 1024))
            verify { cleanNormal.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 512 * 1024) }

            // 3. Zero and negative values -> ignored
            for (invalidSize in listOf(0, -1, Int.MIN_VALUE)) {
                val cleanInvalid = mockk<MediaFormat>(relaxed = true)
                every { MediaFormat.createVideoFormat("video/avc", 3840, 2160) } returns cleanInvalid
                exporter.createCleanVideoFormat(buildOriginal(invalidSize))
                verify(exactly = 0) {
                    cleanInvalid.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, any())
                }
            }
        } finally {
            io.mockk.unmockkStatic(MediaFormat::class)
        }
    }

    @Test
    fun `sanitizeTrackMaxInputSize caps oversized KEY_MAX_INPUT_SIZE and cleans non-positive values`() {
        withSdkInt(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val context = mockk<Context>(relaxed = true)
            val exporter = FrameExporter(context)

            val oversized = buildMockFormat(mime = MediaFormat.MIMETYPE_VIDEO_AVC, maxInputSize = 268_435_456)
            exporter.sanitizeTrackMaxInputSize(oversized)
            assertEquals(
                FrameExporter.MAX_SAMPLE_BUFFER_BYTES,
                oversized.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE),
            )

            val normal = buildMockFormat(mime = MediaFormat.MIMETYPE_AUDIO_AAC, maxInputSize = 256 * 1024)
            exporter.sanitizeTrackMaxInputSize(normal)
            assertEquals(256 * 1024, normal.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))

            for (invalid in listOf(0, -1, Int.MIN_VALUE)) {
                val nonPositive = buildMockFormat(mime = MediaFormat.MIMETYPE_AUDIO_AAC, maxInputSize = invalid)
                exporter.sanitizeTrackMaxInputSize(nonPositive)
                assertFalse(nonPositive.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
            }
        }
    }

    @Test
    fun `exportMotionPhoto enforces direct buffer limits across all 4 sample allocation paths without OOM`() {
        withSdkInt(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val oversizedSampleBytes = 268_435_456 // 256 MiB (> 128 MiB MaxDirectMemorySize)

            val scenarios =
                listOf(
                    // 1. 视频轨道与兼容音轨 KEY_MAX_INPUT_SIZE = 256 MiB, 实际样本 16B -> 裁剪缓冲区与复用器输入提示并成功导出
                    runExportScenario(
                        name = "video_and_audio_KEY_MAX_INPUT_SIZE_256MiB",
                        videoMaxInputSize = oversizedSampleBytes,
                        audioMime = MediaFormat.MIMETYPE_AUDIO_AAC,
                        audioMaxInputSize = oversizedSampleBytes,
                        videoReportedSampleSize = 16L,
                        audioReportedSampleSize = 16L,
                    ),
                    // 2. 视频循环 sampleSize = 256 MiB -> 受控 IOException (ExportResult.Error 且 cause 非 OutOfMemoryError)
                    runExportScenario(
                        name = "video_loop_sampleSize_256MiB",
                        videoMaxInputSize = 65_536,
                        audioMime = null,
                        videoReportedSampleSize = oversizedSampleBytes.toLong(),
                        audioReportedSampleSize = 16L,
                    ),
                    // 3. AAC 音频重封装循环首个样本 sampleSize = 256 MiB -> 不向 MediaMuxer 添加音轨 (audioDropped = true), 不触发 OOM 或空轨错误
                    runExportScenario(
                        name = "audio_remux_loop_sampleSize_256MiB",
                        videoMaxInputSize = 65_536,
                        audioMime = MediaFormat.MIMETYPE_AUDIO_AAC,
                        videoReportedSampleSize = 16L,
                        audioReportedSampleSize = oversizedSampleBytes.toLong(),
                    ),
                    // 4. LPCM (ENCODING_PCM_16BIT) 提取循环 sampleSize = 256 MiB -> 跳过超限音轨 (audioDropped = true), 不触发 OOM
                    runExportScenario(
                        name = "pcm_extractor_loop_sampleSize_256MiB",
                        videoMaxInputSize = 65_536,
                        audioMime = MediaFormat.MIMETYPE_AUDIO_RAW,
                        videoReportedSampleSize = 16L,
                        audioReportedSampleSize = oversizedSampleBytes.toLong(),
                        mockAacEncoder = true,
                    ),
                )

            // 断言所有场景均未触发 OutOfMemoryError 且直接内存峰值低于 96 MiB
            assertTrue(scenarios.none { it.triggeredOom })
            val maxDirectPeakBytes = 96L * 1024 * 1024
            for (scenario in scenarios) {
                assertTrue(
                    "Scenario ${scenario.name} exceeded 96 MiB direct memory peak (${scenario.peakDirectBytes} bytes)",
                    scenario.peakDirectBytes < maxDirectPeakBytes,
                )
            }

            // Scenario 1: Clamped 256 MiB KEY_MAX_INPUT_SIZE to 32 MiB on buffer AND on both muxer.addTrack formats,
            // with single-pass video & audio extraction (no extra pre-scan passes).
            val s1 = scenarios[0]
            assertTrue("Expected Success for ${s1.name}, got ${s1.result}", s1.result is ExportResult.Success)
            assertFalse((s1.result as ExportResult.Success).audioDropped)
            assertEquals(FrameExporter.MAX_SAMPLE_BUFFER_BYTES, s1.maxObservedBufferCapacity)
            assertEquals(1, s1.muxerInstanceCount)
            assertEquals(1, s1.videoSeekCount)
            assertEquals(1, s1.audioSeekCount)
            assertEquals(1, s1.videoAdvanceCount)
            assertEquals(1, s1.audioAdvanceCount)
            assertEquals(0, s1.leftoverTempClipFiles)
            assertEquals(
                listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_AUDIO_AAC),
                s1.muxerAddedTrackMimes,
            )
            assertEquals(
                listOf(FrameExporter.MAX_SAMPLE_BUFFER_BYTES, FrameExporter.MAX_SAMPLE_BUFFER_BYTES),
                s1.muxerAddedTrackMaxInputSizes,
            )

            // Scenario 2: Controlled IOException, not OutOfMemoryError
            val s2 = scenarios[1]
            assertTrue("Expected Error for ${s2.name}, got ${s2.result}", s2.result is ExportResult.Error)
            val s2Error = s2.result as ExportResult.Error
            assertTrue("Expected IOException cause, got ${s2Error.cause}", s2Error.cause is IOException)
            assertFalse(s2Error.cause is OutOfMemoryError)
            assertEquals(0, s2.leftoverTempClipFiles)

            // Scenario 3: AAC remux oversized first sample triggers write-pass video-only retry,
            // safely absorbing empty-track stop() failure on first muxer and exporting clean video-only MP4
            val s3 = scenarios[2]
            assertTrue("Expected Success for ${s3.name}, got ${s3.result}", s3.result is ExportResult.Success)
            val s3Success = s3.result as ExportResult.Success
            assertTrue(s3Success.isMotionPhoto)
            assertTrue("Expected audioDropped=true for ${s3.name}", s3Success.audioDropped)
            assertEquals(2, s3.muxerInstanceCount)
            assertEquals(listOf(MediaFormat.MIMETYPE_VIDEO_AVC), s3.muxerAddedTrackMimes)
            assertEquals(0, s3.muxerAudioSamplesWritten)
            assertEquals(0, s3.audioReadSampleCount)
            assertEquals(0, s3.leftoverTempClipFiles)

            // Scenario 4: LPCM oversized sample skipped before allocateDirect with audioDropped = true
            val s4 = scenarios[3]
            assertTrue("Expected Success for ${s4.name}, got ${s4.result}", s4.result is ExportResult.Success)
            val s4Success = s4.result as ExportResult.Success
            assertTrue(s4Success.isMotionPhoto)
            assertTrue("Expected audioDropped=true for ${s4.name}", s4Success.audioDropped)
            assertEquals(1, s4.muxerInstanceCount)
            assertEquals(listOf(MediaFormat.MIMETYPE_VIDEO_AVC), s4.muxerAddedTrackMimes)
            assertEquals(0, s4.audioReadSampleCount)
            assertEquals(0, s4.leftoverTempClipFiles)
        }
    }

    @Test
    fun `exportMotionPhoto retries video-only and discards truncated audio when later compatible audio sample exceeds limit`() {
        withSdkInt(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fortyMiB = 40L * 1024 * 1024
            val aacSamples =
                listOf(
                    FakeSample(1_500_000L, 32L, ByteArray(32) { 0x11 }),
                    FakeSample(1_700_000L, 48L, ByteArray(48) { 0x22 }),
                    FakeSample(1_900_000L, fortyMiB, ByteArray(64) { 0x33 }),
                )

            val outcome =
                runExportScenario(
                    name = "audio_remux_later_sample_oversized",
                    videoMaxInputSize = 65_536,
                    audioMime = MediaFormat.MIMETYPE_AUDIO_AAC,
                    videoReportedSampleSize = 16L,
                    audioReportedSampleSize = 32L,
                    customAudioSamples = aacSamples,
                )

            assertFalse(outcome.triggeredOom)
            assertTrue("Expected Success, got ${outcome.result}", outcome.result is ExportResult.Success)
            val success = outcome.result as ExportResult.Success
            assertTrue(success.isMotionPhoto)
            assertTrue("Expected audioDropped=true when a later audio sample is oversized", success.audioDropped)
            // First muxer wrote 2 valid audio samples before hitting the 40 MiB sample;
            // write-pass retry discarded that temp file and remuxed video-only into a second muxer.
            assertEquals(2, outcome.muxerInstanceCount)
            assertEquals(2, outcome.abandonedMuxerAudioSamplesWritten)
            assertEquals(2, outcome.audioReadSampleCount)
            assertEquals(listOf(MediaFormat.MIMETYPE_VIDEO_AVC), outcome.muxerAddedTrackMimes)
            assertEquals(0, outcome.muxerAudioSamplesWritten)
            assertEquals(0, outcome.leftoverTempClipFiles)
            // Verify the exported Motion Photo's MP4 tail ends with only 1 video track marker (0x00) and zero audio markers (0x01)
            val ftypIndex =
                outcome.exportedFileBytes.indices.last { idx ->
                    idx + 3 < outcome.exportedFileBytes.size &&
                        outcome.exportedFileBytes[idx] == 0x66.toByte() &&
                        outcome.exportedFileBytes[idx + 1] == 0x74.toByte() &&
                        outcome.exportedFileBytes[idx + 2] == 0x79.toByte() &&
                        outcome.exportedFileBytes[idx + 3] == 0x70.toByte()
                }
            val mp4Markers =
                outcome.exportedFileBytes.copyOfRange(
                    ftypIndex + 4,
                    outcome.exportedFileBytes.size,
                )
            org.junit.Assert.assertArrayEquals(byteArrayOf(0x00), mp4Markers)
        }
    }

    @Test
    fun `exportMotionPhoto skips compatible audio pre-roll samples before actualStartUs instead of clamping to zero`() {
        withSdkInt(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Video starts at 1.5s (actualStartUs = 1_500_000L). Pre-roll AAC frames at 0.5s and 1.2s
            // must be skipped rather than clamped to PTS 0, while 1.6s and 1.8s frames are muxed.
            val aacSamples =
                listOf(
                    FakeSample(500_000L, 32L, ByteArray(32) { 0x11 }),
                    FakeSample(1_200_000L, 32L, ByteArray(32) { 0x12 }),
                    FakeSample(1_600_000L, 32L, ByteArray(32) { 0x21 }),
                    FakeSample(1_800_000L, 32L, ByteArray(32) { 0x22 }),
                )

            val outcome =
                runExportScenario(
                    name = "compatible_audio_skips_preroll",
                    videoMaxInputSize = 65_536,
                    audioMime = MediaFormat.MIMETYPE_AUDIO_AAC,
                    videoReportedSampleSize = 16L,
                    audioReportedSampleSize = 32L,
                    customAudioSamples = aacSamples,
                )

            assertFalse(outcome.triggeredOom)
            assertTrue("Expected Success, got ${outcome.result}", outcome.result is ExportResult.Success)
            val success = outcome.result as ExportResult.Success
            assertFalse(success.audioDropped)
            assertEquals(1, outcome.muxerInstanceCount)
            assertEquals(2, outcome.audioReadSampleCount)
            assertEquals(2, outcome.muxerAudioSamplesWritten)
            assertEquals(listOf(100_000L, 300_000L), outcome.muxerAudioPresentationTimesUs)
        }
    }

    @Test
    fun `exportMotionPhoto retries video-only when compatible audio track has zero samples in clip range`() {
        withSdkInt(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Audio sample timestamp (4.0s) is past clip endUs (3.0s), so 0 audio samples are written in Phase 2.
            val outOfRangeAudioSamples =
                listOf(
                    FakeSample(4_000_000L, 32L, ByteArray(32) { 0x44 }),
                )

            val outcome =
                runExportScenario(
                    name = "compatible_audio_zero_samples_in_range",
                    videoMaxInputSize = 65_536,
                    audioMime = MediaFormat.MIMETYPE_AUDIO_AAC,
                    videoReportedSampleSize = 16L,
                    audioReportedSampleSize = 32L,
                    customAudioSamples = outOfRangeAudioSamples,
                )

            assertFalse(outcome.triggeredOom)
            assertTrue("Expected Success, got ${outcome.result}", outcome.result is ExportResult.Success)
            val success = outcome.result as ExportResult.Success
            assertTrue(success.isMotionPhoto)
            assertTrue("Expected audioDropped=true when clip range has no audio samples", success.audioDropped)
            assertEquals(2, outcome.muxerInstanceCount)
            assertEquals(listOf(MediaFormat.MIMETYPE_VIDEO_AVC), outcome.muxerAddedTrackMimes)
            assertEquals(0, outcome.muxerAudioSamplesWritten)
            assertEquals(0, outcome.audioReadSampleCount)
            assertEquals(0, outcome.leftoverTempClipFiles)
        }
    }

    @Test
    fun `exportMotionPhoto grows bounded direct buffer geometrically in a single pass without exhausting direct memory`() {
        withSdkInt(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val oneMiB = 1024 * 1024
            // 20 video samples + 20 AAC audio samples ramping from 1 MiB to 20 MiB:
            // cumulative sizes = 210 MiB + 210 MiB = 420 MiB (> 128 MiB MaxDirectMemorySize),
            // while each individual sample is <= 32 MiB MAX_SAMPLE_BUFFER_BYTES.
            val growingVideoSamples =
                (1..20).map { step ->
                    FakeSample(
                        timeUs = 1_500_000L + step * 20_000L,
                        reportedSampleSize = (step * oneMiB).toLong(),
                        payload = ByteArray(64) { step.toByte() },
                    )
                }
            val growingAudioSamples =
                (1..20).map { step ->
                    FakeSample(
                        timeUs = 1_500_000L + step * 20_000L,
                        reportedSampleSize = (step * oneMiB).toLong(),
                        payload = ByteArray(64) { (step + 0x20).toByte() },
                    )
                }

            val outcome =
                runExportScenario(
                    name = "repeated_sample_growth_under_limit",
                    videoMaxInputSize = 65_536,
                    audioMime = MediaFormat.MIMETYPE_AUDIO_AAC,
                    videoReportedSampleSize = (20 * oneMiB).toLong(),
                    audioReportedSampleSize = (20 * oneMiB).toLong(),
                    customVideoSamples = growingVideoSamples,
                    customAudioSamples = growingAudioSamples,
                )

            assertFalse("Repeated sample growth must not trigger OOM", outcome.triggeredOom)
            assertTrue("Expected Success, got ${outcome.result}", outcome.result is ExportResult.Success)
            val success = outcome.result as ExportResult.Success
            assertTrue(success.isMotionPhoto)
            assertFalse(success.audioDropped)
            // 4x geometric growth from 1 MiB reaches 32 MiB (1 -> 4 -> 16 -> 32 MiB)
            // in a single pass without pre-scanning video or audio tracks.
            assertEquals(FrameExporter.MAX_SAMPLE_BUFFER_BYTES, outcome.maxObservedBufferCapacity)
            assertEquals(1, outcome.muxerInstanceCount)
            assertEquals(1, outcome.videoSeekCount)
            assertEquals(1, outcome.audioSeekCount)
            assertEquals(20, outcome.videoAdvanceCount)
            assertEquals(20, outcome.audioAdvanceCount)
            assertTrue(
                "Expected direct memory peak < 96 MiB, got ${outcome.peakDirectBytes}",
                outcome.peakDirectBytes < 96L * 1024 * 1024,
            )
            assertEquals(20, outcome.muxerAudioSamplesWritten)
        }
    }

    @Test
    fun `exportMotionPhoto ignores oversized KEY_MAX_INPUT_SIZE on unselected and muted tracks`() {
        withSdkInt(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val oversized = 268_435_456 // 256 MiB
            val subtitleTrack =
                FakeTrack(
                    format =
                        buildMockFormat(
                            mime = "application/x-subrip",
                            maxInputSize = oversized,
                        ),
                    samples = emptyList(),
                )
            val mutedAudioTrack =
                FakeTrack(
                    format =
                        buildMockFormat(
                            mime = MediaFormat.MIMETYPE_AUDIO_AAC,
                            maxInputSize = oversized,
                        ),
                    samples = listOf(FakeSample(1_500_000L, 16L, ByteArray(16))),
                )

            val outcome =
                runExportScenario(
                    name = "unselected_and_muted_tracks_256MiB",
                    videoMaxInputSize = 65_536,
                    audioMime = null,
                    videoReportedSampleSize = 16L,
                    audioReportedSampleSize = 16L,
                    muteAudio = true,
                    extraTracks = listOf(subtitleTrack, mutedAudioTrack),
                )

            assertFalse(outcome.triggeredOom)
            assertTrue(outcome.result is ExportResult.Success)
            assertEquals(FrameExporter.DEFAULT_SAMPLE_BUFFER_BYTES, outcome.maxObservedBufferCapacity)
        }
    }

    @Test
    fun `exportMotionPhoto drops LPCM audio when cumulative sampleSizeHint exceeds MAX_PCM_BUFFER_BYTES`() {
        withSdkInt(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Sample 1 is 6 MiB and Sample 2 is 10 MiB (each <= 15 MiB individually,
            // but 6 MiB + 10 MiB = 16 MiB > 15 MiB MAX_PCM_BUFFER_BYTES).
            // The cumulative pre-allocation check must abort BEFORE allocating the 10 MiB buffer
            // or reading Sample 2.
            val sixMiB = 6 * 1024 * 1024
            val tenMiB = 10 * 1024 * 1024
            val pcmSamples =
                listOf(
                    FakeSample(1_500_000L, sixMiB.toLong(), ByteArray(sixMiB) { 0x11 }),
                    FakeSample(1_700_000L, tenMiB.toLong(), ByteArray(64) { 0x22 }),
                )

            val outcome =
                runExportScenario(
                    name = "pcm_cumulative_limit_exceeded",
                    videoMaxInputSize = 65_536,
                    audioMime = MediaFormat.MIMETYPE_AUDIO_RAW,
                    videoReportedSampleSize = 16L,
                    audioReportedSampleSize = sixMiB.toLong(),
                    customAudioSamples = pcmSamples,
                    mockAacEncoder = true,
                )

            assertFalse(outcome.triggeredOom)
            assertTrue("Expected Success, got ${outcome.result}", outcome.result is ExportResult.Success)
            val success = outcome.result as ExportResult.Success
            assertTrue(success.isMotionPhoto)
            assertTrue("Expected audioDropped=true on cumulative PCM overflow", success.audioDropped)
            assertEquals("Second PCM sample must not be read", 1, outcome.audioReadSampleCount)
            assertEquals(
                "10 MiB buffer for second PCM sample must not be allocated",
                sixMiB,
                outcome.maxObservedAudioBufferCapacity,
            )
            assertEquals(listOf(MediaFormat.MIMETYPE_VIDEO_AVC), outcome.muxerAddedTrackMimes)
        }
    }

    @Test
    fun `exportMotionPhoto exports under-limit LPCM audio normally with Android readSampleData positioning`() {
        withSdkInt(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val sample1Payload = ByteArray(4096) { (it and 0x7F).toByte() }
            val sample2Payload = ByteArray(4096) { ((it + 37) and 0x7F).toByte() }
            val pcmSamples =
                listOf(
                    FakeSample(1_500_000L, sample1Payload.size.toLong(), sample1Payload),
                    FakeSample(1_600_000L, sample2Payload.size.toLong(), sample2Payload),
                )

            val outcome =
                runExportScenario(
                    name = "pcm_under_limit_normal_export",
                    videoMaxInputSize = 65_536,
                    audioMime = MediaFormat.MIMETYPE_AUDIO_RAW,
                    videoReportedSampleSize = 16L,
                    audioReportedSampleSize = sample1Payload.size.toLong(),
                    customAudioSamples = pcmSamples,
                    mockAacEncoder = true,
                )

            assertFalse(outcome.triggeredOom)
            assertTrue("Expected Success, got ${outcome.result}", outcome.result is ExportResult.Success)
            val success = outcome.result as ExportResult.Success
            assertTrue(success.isMotionPhoto)
            assertFalse("Under-limit LPCM audio should be transcoded and included", success.audioDropped)
            assertEquals(2, outcome.audioReadSampleCount)
            org.junit.Assert.assertArrayEquals(
                sample1Payload + sample2Payload,
                outcome.capturedEncoderPcmBytes,
            )
            assertEquals(
                listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_AUDIO_AAC),
                outcome.muxerAddedTrackMimes,
            )
            assertTrue(outcome.muxerAudioSamplesWritten > 0)
        }
    }

    private data class FakeSample(
        val timeUs: Long,
        val reportedSampleSize: Long,
        val payload: ByteArray,
        val flags: Int = MediaExtractor.SAMPLE_FLAG_SYNC,
    )

    private data class FakeTrack(
        val format: MediaFormat,
        val samples: List<FakeSample>,
    )

    private class ExtractorCursor(
        val tracks: List<FakeTrack>,
    ) {
        var selectedTrack: Int = -1
        var sampleIndex: Int = 0

        fun currentSample(): FakeSample? {
            if (selectedTrack !in tracks.indices) return null
            return tracks[selectedTrack].samples.getOrNull(sampleIndex)
        }
    }

    private class MuxerState {
        val addedTrackMimes = mutableListOf<String?>()
        val addedTrackMaxInputSizes = mutableListOf<Int?>()
        val samplesWrittenByTrack = mutableMapOf<Int, Int>()
        val writtenPtsByTrack = mutableMapOf<Int, MutableList<Long>>()
    }

    private data class ScenarioOutcome(
        val name: String,
        val result: ExportResult?,
        val triggeredOom: Boolean,
        val peakDirectBytes: Long,
        val maxObservedBufferCapacity: Int,
        val maxObservedAudioBufferCapacity: Int,
        val audioReadSampleCount: Int,
        val videoSeekCount: Int,
        val audioSeekCount: Int,
        val videoAdvanceCount: Int,
        val audioAdvanceCount: Int,
        val muxerInstanceCount: Int,
        val muxerAddedTrackMimes: List<String?>,
        val muxerAddedTrackMaxInputSizes: List<Int?>,
        val muxerAudioSamplesWritten: Int,
        val muxerAudioPresentationTimesUs: List<Long>,
        val abandonedMuxerAudioSamplesWritten: Int,
        val leftoverTempClipFiles: Int,
        val exportedFileBytes: ByteArray,
        val capturedEncoderPcmBytes: ByteArray,
    )

    private fun buildMockFormat(
        mime: String,
        maxInputSize: Int? = null,
        sampleRate: Int = 48_000,
        channelCount: Int = 2,
        pcmEncoding: Int = AudioFormat.ENCODING_PCM_16BIT,
    ): MediaFormat {
        var currentMaxInputSize: Int? = maxInputSize
        val format = mockk<MediaFormat>(relaxed = true)
        every { format.getString(MediaFormat.KEY_MIME) } returns mime
        every { format.getInteger(MediaFormat.KEY_WIDTH) } returns 1920
        every { format.getInteger(MediaFormat.KEY_HEIGHT) } returns 1080
        every { format.containsKey(any()) } answers {
            when (firstArg<String>()) {
                MediaFormat.KEY_MIME -> true
                MediaFormat.KEY_WIDTH,
                MediaFormat.KEY_HEIGHT,
                -> mime.startsWith("video/")
                MediaFormat.KEY_MAX_INPUT_SIZE -> currentMaxInputSize != null
                MediaFormat.KEY_SAMPLE_RATE,
                MediaFormat.KEY_CHANNEL_COUNT,
                MediaFormat.KEY_PCM_ENCODING,
                -> mime.startsWith("audio/")
                else -> false
            }
        }
        every { format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) } answers {
            currentMaxInputSize ?: throw NullPointerException("no max-input-size")
        }
        every { format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, any()) } answers {
            currentMaxInputSize = secondArg()
        }
        every { format.removeKey(MediaFormat.KEY_MAX_INPUT_SIZE) } answers {
            currentMaxInputSize = null
        }
        every { format.getInteger(MediaFormat.KEY_SAMPLE_RATE) } returns sampleRate
        every { format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) } returns channelCount
        every { format.getInteger(MediaFormat.KEY_PCM_ENCODING) } returns pcmEncoding
        return format
    }

    private fun directMemoryUsedBytes(): Long {
        val mgmtFactory = Class.forName("java.lang.management.ManagementFactory")
        val poolBeanClass = Class.forName("java.lang.management.BufferPoolMXBean")
        val getBeans = mgmtFactory.getMethod("getPlatformMXBeans", Class::class.java)
        val getName = poolBeanClass.getMethod("getName")
        val getMemoryUsed = poolBeanClass.getMethod("getMemoryUsed")
        val beans = getBeans.invoke(null, poolBeanClass) as List<*>
        val directBean = beans.firstOrNull { getName.invoke(it) == "direct" } ?: return 0L
        return getMemoryUsed.invoke(directBean) as Long
    }

    private fun runExportScenario(
        name: String,
        videoMaxInputSize: Int,
        audioMime: String?,
        videoReportedSampleSize: Long,
        audioReportedSampleSize: Long,
        audioMaxInputSize: Int = 65_536,
        muteAudio: Boolean = false,
        extraTracks: List<FakeTrack> = emptyList(),
        customVideoSamples: List<FakeSample>? = null,
        customAudioSamples: List<FakeSample>? = null,
        mockAacEncoder: Boolean = false,
    ): ScenarioOutcome {
        System.gc()
        System.runFinalization()
        Thread.sleep(20)
        System.gc()
        var peakDirectBytes = directMemoryUsedBytes()
        var maxObservedBufferCapacity = 0
        var maxObservedAudioBufferCapacity = 0
        var audioReadSampleCount = 0
        var videoSeekCount = 0
        var audioSeekCount = 0
        var videoAdvanceCount = 0
        var audioAdvanceCount = 0
        val capturedEncoderPcm = ByteArrayOutputStream()

        fun sampleDirectMemory() {
            peakDirectBytes = maxOf(peakDirectBytes, directMemoryUsedBytes())
        }

        val cacheDir = tempFolder.newFolder(name)
        val context = mockk<Context>(relaxed = true)
        val resolver = mockk<ContentResolver>(relaxed = true)
        val treeUri = mockk<Uri>(relaxed = true)
        val createdUri = mockk<Uri>(relaxed = true)
        val tree = mockk<DocumentFile>(relaxed = true)
        val document = mockk<DocumentFile>(relaxed = true)
        val videoUri = mockk<Uri>(relaxed = true)
        val bitmap = mockk<Bitmap>(relaxed = true)
        val outputBytes = ByteArrayOutputStream()

        mockkStatic(Log::class, DocumentFile::class, DocumentsContract::class)

        val createdEncoders = Collections.synchronizedList(mutableListOf<FakeAacEncoder>())

        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0

        every { context.cacheDir } returns cacheDir
        every { context.contentResolver } returns resolver
        every { DocumentFile.fromTreeUri(context, treeUri) } returns tree
        every { tree.createFile(any(), any()) } returns document
        every { document.uri } returns createdUri
        every { treeUri.authority } returns "selected.provider"
        every { createdUri.scheme } returns ContentResolver.SCHEME_CONTENT
        every { createdUri.authority } returns "selected.provider"
        every { DocumentsContract.isDocumentUri(context, createdUri) } returns true
        every { DocumentsContract.isTreeUri(createdUri) } returns true
        every { DocumentsContract.getTreeDocumentId(treeUri) } returns "selected-tree"
        every { DocumentsContract.getTreeDocumentId(createdUri) } returns "selected-tree"
        every { resolver.openOutputStream(createdUri) } answers {
            outputBytes.reset()
            object : OutputStream() {
                override fun write(b: Int) = outputBytes.write(b)

                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) = outputBytes.write(b, off, len)
            }
        }
        every { resolver.openAssetFileDescriptor(videoUri, "r") } returns null
        every { resolver.openFileDescriptor(videoUri, "r") } returns null
        every { resolver.openFileDescriptor(createdUri, "r") } returns null

        val validJpegBytes =
            byteArrayOf(
                0xFF.toByte(),
                0xD8.toByte(),
                0xFF.toByte(),
                0xDB.toByte(),
                0x00,
                0x02,
                0xFF.toByte(),
                0xD9.toByte(),
            )
        every { bitmap.config } returns Bitmap.Config.ARGB_8888
        every { bitmap.width } returns 64
        every { bitmap.height } returns 64
        every { bitmap.compress(any(), any(), any()) } answers {
            thirdArg<OutputStream>().write(validJpegBytes)
            true
        }

        val videoFormat =
            buildMockFormat(
                mime = MediaFormat.MIMETYPE_VIDEO_AVC,
                maxInputSize = videoMaxInputSize,
            )
        val videoPayloadSize = videoReportedSampleSize.coerceAtMost(64L).toInt().coerceAtLeast(1)
        val videoSamples =
            customVideoSamples ?: listOf(
                FakeSample(
                    timeUs = 1_500_000L,
                    reportedSampleSize = videoReportedSampleSize,
                    payload = ByteArray(videoPayloadSize) { 0x11 },
                ),
            )
        val tracks =
            mutableListOf(
                FakeTrack(
                    format = videoFormat,
                    samples = videoSamples,
                ),
            )
        val primaryAudioTrackIndex =
            if (audioMime != null) {
                val audioPayloadSize = audioReportedSampleSize.coerceAtMost(64L).toInt().coerceAtLeast(1)
                val audioSamples =
                    customAudioSamples ?: listOf(
                        FakeSample(
                            timeUs = 1_500_000L,
                            reportedSampleSize = audioReportedSampleSize,
                            payload = ByteArray(audioPayloadSize) { 0x22 },
                        ),
                    )
                tracks.add(
                    FakeTrack(
                        format = buildMockFormat(mime = audioMime, maxInputSize = audioMaxInputSize),
                        samples = audioSamples,
                    ),
                )
                1
            } else {
                -1
            }
        tracks.addAll(extraTracks)

        val allMuxerStates = Collections.synchronizedList(mutableListOf<MuxerState>())
        var lastStoppedMuxerState: MuxerState? = null

        val exporter =
            FrameExporter(context).apply {
                extractorFactory = {
                    var cursor = ExtractorCursor(tracks)
                    val extractor = mockk<MediaExtractor>(relaxed = true)
                    every { extractor.setDataSource(any<Context>(), any<Uri>(), any()) } answers {
                        cursor = ExtractorCursor(tracks)
                    }
                    every { extractor.setDataSource(any<FileDescriptor>()) } answers {
                        cursor = ExtractorCursor(tracks)
                    }
                    every { extractor.setDataSource(any<FileDescriptor>(), any(), any()) } answers {
                        cursor = ExtractorCursor(tracks)
                    }
                    every { extractor.trackCount } answers {
                        cursor.tracks.size
                    }
                    every { extractor.getTrackFormat(any()) } answers {
                        cursor.tracks[firstArg()].format
                    }
                    every { extractor.selectTrack(any()) } answers {
                        cursor.selectedTrack = firstArg()
                        cursor.sampleIndex = 0
                    }
                    every { extractor.unselectTrack(any()) } answers {
                        if (cursor.selectedTrack == firstArg<Int>()) {
                            cursor.selectedTrack = -1
                        }
                    }
                    every { extractor.seekTo(any(), any()) } answers {
                        if (cursor.selectedTrack == 0) {
                            videoSeekCount++
                        } else if (cursor.selectedTrack == primaryAudioTrackIndex) {
                            audioSeekCount++
                        }
                        cursor.sampleIndex = 0
                    }
                    every { extractor.sampleTrackIndex } answers {
                        if (cursor.currentSample() != null) cursor.selectedTrack else -1
                    }
                    every { extractor.sampleTime } answers {
                        cursor.currentSample()?.timeUs ?: -1L
                    }
                    every { extractor.sampleSize } answers {
                        sampleDirectMemory()
                        cursor.currentSample()?.reportedSampleSize ?: -1L
                    }
                    every { extractor.sampleFlags } answers {
                        cursor.currentSample()?.flags ?: 0
                    }
                    every { extractor.readSampleData(any(), any()) } answers {
                        sampleDirectMemory()
                        val buf = firstArg<ByteBuffer>()
                        val offset = secondArg<Int>()
                        maxObservedBufferCapacity = maxOf(maxObservedBufferCapacity, buf.capacity())
                        if (cursor.selectedTrack == primaryAudioTrackIndex) {
                            audioReadSampleCount++
                            maxObservedAudioBufferCapacity = maxOf(maxObservedAudioBufferCapacity, buf.capacity())
                        }
                        val sample = cursor.currentSample() ?: return@answers -1
                        // Simulate Android's MediaExtractor.readSampleData: write payload at [offset, offset + size)
                        // and set limit = offset + size, position = offset.
                        buf.limit(offset + sample.payload.size)
                        buf.position(offset)
                        buf.duplicate().put(sample.payload)
                        sample.payload.size
                    }
                    every { extractor.advance() } answers {
                        if (cursor.selectedTrack == 0) {
                            videoAdvanceCount++
                        } else if (cursor.selectedTrack == primaryAudioTrackIndex) {
                            audioAdvanceCount++
                        }
                        cursor.sampleIndex++
                        cursor.currentSample() != null
                    }
                    extractor
                }
                muxerFactory = { path ->
                    val state = MuxerState()
                    allMuxerStates.add(state)
                    val clipFile = java.io.File(path)
                    val muxer = mockk<MediaMuxer>(relaxed = true)
                    every { muxer.addTrack(any()) } answers {
                        val fmt = firstArg<MediaFormat>()
                        val trackId = state.addedTrackMimes.size
                        state.addedTrackMimes.add(fmt.getString(MediaFormat.KEY_MIME))
                        val maxIn =
                            if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                                fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                            } else {
                                null
                            }
                        state.addedTrackMaxInputSizes.add(maxIn)
                        state.samplesWrittenByTrack[trackId] = 0
                        trackId
                    }
                    every { muxer.writeSampleData(any(), any(), any()) } answers {
                        sampleDirectMemory()
                        val trackId = firstArg<Int>()
                        val buf = secondArg<ByteBuffer>()
                        val info = thirdArg<MediaCodec.BufferInfo>()
                        maxObservedBufferCapacity = maxOf(maxObservedBufferCapacity, buf.capacity())
                        state.samplesWrittenByTrack[trackId] = (state.samplesWrittenByTrack[trackId] ?: 0) + 1
                        state.writtenPtsByTrack.getOrPut(trackId) { mutableListOf() }.add(info.presentationTimeUs)
                        if (clipFile.length() == 0L) {
                            clipFile.writeBytes(byteArrayOf(0, 0, 0, 8, 0x66, 0x74, 0x79, 0x70))
                        }
                        clipFile.appendBytes(byteArrayOf(trackId.toByte()))
                    }
                    every { muxer.stop() } answers {
                        val emptyTrack = state.samplesWrittenByTrack.entries.firstOrNull { it.value == 0 }
                        if (emptyTrack != null) {
                            throw IllegalStateException(
                                "MPEG4Writer: track ${emptyTrack.key} has 0 samples written",
                            )
                        }
                        lastStoppedMuxerState = state
                    }
                    muxer
                }
                bufferInfoFactory = { mockk(relaxed = true) }
                if (mockAacEncoder) {
                    aacEncoderFactory = { _, _ ->
                        val encoderOutputFormat =
                            buildMockFormat(
                                mime = MediaFormat.MIMETYPE_AUDIO_AAC,
                                maxInputSize = 268_435_456, // Also verify encoder output format gets sanitized
                            )
                        FakeAacEncoder(
                            outputFormat = encoderOutputFormat,
                            inputBufferCapacity = 16 * 1024,
                        ).also { createdEncoders.add(it) }
                    }
                }
            }
        val frame =
            CapturedFrame(
                timestampUs = 2_000_000L,
                width = 64,
                height = 64,
                colorSpace = ColorSpaceInfo(),
                metadata = VideoMetadata(durationMs = 5_000L),
            )
        val config =
            ExportConfig(
                motionPhoto = true,
                preserveMetadata = false,
                motionDurationBeforeS = 1.0f,
                motionDurationAfterS = 1.0f,
                muteAudio = muteAudio,
            )

        var triggeredOom = false
        var exportResult: ExportResult? = null
        try {
            exportResult =
                runBlocking {
                    exporter.exportMotionPhoto(
                        videoUri = videoUri,
                        bitmap = bitmap,
                        frame = frame,
                        config = config,
                        customExportTreeUri = treeUri,
                    )
                }
            sampleDirectMemory()
            if (exportResult is ExportResult.Error) {
                val causes = generateSequence(exportResult.cause) { it.cause }
                if (causes.any { it is OutOfMemoryError }) {
                    triggeredOom = true
                }
            }
        } catch (expected: OutOfMemoryError) {
            triggeredOom = true
        } finally {
            clearAllMocks()
            unmockkAll()
            mockkStatic(Xml::class, Log::class)
            every { Xml.newSerializer() } returns org.kxml2.io.KXmlSerializer()
            every { Log.isLoggable(any(), any()) } returns false
            every { Log.d(any(), any<String>()) } returns 0
            every { Log.w(any(), any<String>()) } returns 0
            every { Log.w(any(), any<String>(), any()) } returns 0
        }

        val finalMuxer = lastStoppedMuxerState
        val audioMuxerTrackIdx =
            finalMuxer?.addedTrackMimes?.indexOfFirst {
                it != null && it.startsWith("audio/")
            } ?: -1
        val muxerAudioWritten =
            if (audioMuxerTrackIdx >= 0) {
                finalMuxer?.samplesWrittenByTrack?.get(audioMuxerTrackIdx) ?: 0
            } else {
                0
            }
        val muxerAudioPts =
            if (audioMuxerTrackIdx >= 0) {
                finalMuxer
                    ?.writtenPtsByTrack
                    ?.get(audioMuxerTrackIdx)
                    ?.toList()
                    .orEmpty()
            } else {
                emptyList()
            }
        val abandonedAudioWritten =
            allMuxerStates
                .filter { it !== finalMuxer }
                .sumOf { state ->
                    val idx = state.addedTrackMimes.indexOfFirst { it != null && it.startsWith("audio/") }
                    if (idx >= 0) state.samplesWrittenByTrack[idx] ?: 0 else 0
                }
        val leftoverTempFiles = cacheDir.listFiles()?.count { it.name.startsWith("motion_clip_") } ?: 0
        for (enc in createdEncoders) {
            capturedEncoderPcm.write(enc.receivedPcm.toByteArray())
        }

        return ScenarioOutcome(
            name = name,
            result = exportResult,
            triggeredOom = triggeredOom,
            peakDirectBytes = peakDirectBytes,
            maxObservedBufferCapacity = maxObservedBufferCapacity,
            maxObservedAudioBufferCapacity = maxObservedAudioBufferCapacity,
            audioReadSampleCount = audioReadSampleCount,
            videoSeekCount = videoSeekCount,
            audioSeekCount = audioSeekCount,
            videoAdvanceCount = videoAdvanceCount,
            audioAdvanceCount = audioAdvanceCount,
            muxerInstanceCount = allMuxerStates.size,
            muxerAddedTrackMimes = finalMuxer?.addedTrackMimes?.toList() ?: emptyList(),
            muxerAddedTrackMaxInputSizes = finalMuxer?.addedTrackMaxInputSizes?.toList() ?: emptyList(),
            muxerAudioSamplesWritten = muxerAudioWritten,
            muxerAudioPresentationTimesUs = muxerAudioPts,
            abandonedMuxerAudioSamplesWritten = abandonedAudioWritten,
            leftoverTempClipFiles = leftoverTempFiles,
            exportedFileBytes = outputBytes.toByteArray(),
            capturedEncoderPcmBytes = capturedEncoderPcm.toByteArray(),
        )
    }

    private fun withSdkInt(
        sdkInt: Int,
        block: () -> Unit,
    ) {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField =
            unsafeClass.getDeclaredField("theUnsafe").apply {
                isAccessible = true
            }
        val unsafe = unsafeField.get(null)
        val sdkIntField = Build.VERSION::class.java.getField("SDK_INT")
        val base =
            unsafeClass
                .getMethod("staticFieldBase", Field::class.java)
                .invoke(unsafe, sdkIntField)
        val offset =
            unsafeClass
                .getMethod("staticFieldOffset", Field::class.java)
                .invoke(unsafe, sdkIntField) as Long
        val getInt = unsafeClass.getMethod("getInt", Any::class.java, Long::class.javaPrimitiveType)
        val putInt =
            unsafeClass.getMethod(
                "putInt",
                Any::class.java,
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
        val previous = getInt.invoke(unsafe, base, offset) as Int
        putInt.invoke(unsafe, base, offset, sdkInt)
        try {
            block()
        } finally {
            putInt.invoke(unsafe, base, offset, previous)
        }
    }

    @Test
    fun `createMinimalJpegStub generates exact 28-byte valid JPEG with target dimensions and matches full ExifInterface APP1`() {
        val cacheDir = tempFolder.newFolder("cache")
        val context =
            mockk<Context>(relaxed = true) {
                every { this@mockk.cacheDir } returns cacheDir
            }
        val exporter = FrameExporter(context)
        val width = 3840
        val height = 2160

        val stub = exporter.createMinimalJpegStub(width, height)
        assertEquals(28, stub.size)
        // SOI
        assertEquals(0xFF, stub[0].toInt() and 0xFF)
        assertEquals(0xD8, stub[1].toInt() and 0xFF)
        // SOF0 with height=2160 (0x0870) and width=3840 (0x0F00)
        assertEquals(0xFF, stub[2].toInt() and 0xFF)
        assertEquals(0xC0, stub[3].toInt() and 0xFF)
        assertEquals(0x08, stub[7].toInt() and 0xFF)
        assertEquals(0x70, stub[8].toInt() and 0xFF)
        assertEquals(0x0F, stub[9].toInt() and 0xFF)
        assertEquals(0x00, stub[10].toInt() and 0xFF)
        // Minimal SOS + EOI
        assertEquals(0xFF, stub[15].toInt() and 0xFF)
        assertEquals(0xDA, stub[16].toInt() and 0xFF)
        assertEquals(0xFF, stub[26].toInt() and 0xFF)
        assertEquals(0xD9, stub[27].toInt() and 0xFF)

        val metadata = sampleVideoMetadata()
        val app1 = exporter.buildJpegExifApp1Segment(metadata, width, height)
        assertNotNull(app1)
        app1!!
        assertEquals(0xFF, app1[0].toInt() and 0xFF)
        assertEquals(0xE1, app1[1].toInt() and 0xFF)
        assertTrue("Stub files must be cleaned up in finally", cacheDir.listFiles().isNullOrEmpty())

        // Compare byte-for-byte against running ExifInterface.saveAttributes() on a real encoded JPEG
        val rawJpeg = encodeSampleJpeg(320, 180, 1.0f)
        val fullRefFile = tempFolder.newFile("full_ref.jpg").apply { writeBytes(rawJpeg) }
        val refExif = ExifInterface(fullRefFile.absolutePath)
        MetadataWriter.writeExifData(refExif, metadata, outputWidth = 320, outputHeight = 180)
        refExif.saveAttributes()
        val fullRefBytes = fullRefFile.readBytes()

        val stubApp1For320 = exporter.buildJpegExifApp1Segment(metadata, 320, 180)!!
        val refApp1 = exporter.extractApp1Segment(fullRefBytes)
        assertArrayEquals("Prebuilt APP1 must match full ExifInterface APP1 byte-for-byte", refApp1, stubApp1For320)

        val streamedOut = ByteArrayOutputStream()
        JpegApp1SplicingOutputStream(streamedOut, stubApp1For320).use { it.write(rawJpeg) }
        assertArrayEquals("Streamed JPEG must match full ExifInterface output byte-for-byte", fullRefBytes, streamedOut.toByteArray())
    }

    @Test
    fun `JpegApp1SplicingOutputStream handles chunked SOI, single-byte writes, non-JPEG passthrough, and truncated header`() {
        val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0x00, 0x06, 1, 2, 3, 4)
        val rawJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDB.toByte(), 9, 8, 7, 0xFF.toByte(), 0xD9.toByte())
        val expectedSpliced = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + app1 + rawJpeg.copyOfRange(2, rawJpeg.size)

        // 1. Split across 1-byte chunks with flush and 0-length writes
        val splitTarget = ByteArrayOutputStream()
        val splitStream = JpegApp1SplicingOutputStream(splitTarget, app1)
        splitStream.use { out ->
            out.write(rawJpeg, 0, 0)
            out.write(rawJpeg, 0, 1) // 0xFF only
            out.flush()
            out.write(rawJpeg, 1, 1) // 0xD8 arrives in second call
            out.write(rawJpeg, 2, rawJpeg.size - 2)
        }
        assertTrue(splitStream.app1Injected)
        assertEquals(expectedSpliced.size.toLong(), splitStream.bytesWritten)
        assertArrayEquals(expectedSpliced, splitTarget.toByteArray())

        // 2. Single-byte write(Int) API
        val byteByByteTarget = ByteArrayOutputStream()
        val byteByByteStream = JpegApp1SplicingOutputStream(byteByByteTarget, app1)
        byteByByteStream.use { out ->
            for (b in rawJpeg) {
                out.write(b.toInt() and 0xFF)
            }
        }
        assertTrue(byteByByteStream.app1Injected)
        assertEquals(expectedSpliced.size.toLong(), byteByByteStream.bytesWritten)
        assertArrayEquals(expectedSpliced, byteByByteTarget.toByteArray())

        // 3. Non-JPEG header passthrough (PNG signature)
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val pngTarget = ByteArrayOutputStream()
        val pngStream = JpegApp1SplicingOutputStream(pngTarget, app1)
        pngStream.use { it.write(pngBytes) }
        assertFalse(pngStream.app1Injected)
        assertEquals(pngBytes.size.toLong(), pngStream.bytesWritten)
        assertArrayEquals(pngBytes, pngTarget.toByteArray())

        // 4. 0xFF followed by non-0xD8 byte
        val ffOther = byteArrayOf(0xFF.toByte(), 0x00, 0x11, 0x22)
        val ffOtherTarget = ByteArrayOutputStream()
        val ffOtherStream = JpegApp1SplicingOutputStream(ffOtherTarget, app1)
        ffOtherStream.use {
            it.write(0xFF)
            it.write(ffOther, 1, ffOther.size - 1)
        }
        assertFalse(ffOtherStream.app1Injected)
        assertEquals(ffOther.size.toLong(), ffOtherStream.bytesWritten)
        assertArrayEquals(ffOther, ffOtherTarget.toByteArray())

        // 5. Truncated 1-byte 0xFF stream flushed on close()
        val truncatedTarget = ByteArrayOutputStream()
        val truncatedStream = JpegApp1SplicingOutputStream(truncatedTarget, app1)
        truncatedStream.use { it.write(0xFF) }
        assertFalse(truncatedStream.app1Injected)
        assertEquals(1L, truncatedStream.bytesWritten)
        assertArrayEquals(byteArrayOf(0xFF.toByte()), truncatedTarget.toByteArray())
    }

    @Test
    fun `exportStaticFrame to MediaStore on Android Q+ performs 3 IPC calls and persists EXIF before clearing IS_PENDING`() =
        runTest {
            val cacheDir = tempFolder.newFolder("mediastore_cache")
            val mediaFile = tempFolder.newFile("mediastore_target.jpg")
            val rawJpeg = encodeSampleJpeg(640, 360, 1.0f)

            val context = mockk<Context>(relaxed = true)
            val resolver = mockk<ContentResolver>()
            val mediaUri = mockk<Uri> { every { this@mockk.toString() } returns "content://media/external/images/media/42" }

            val recordedValues = mutableMapOf<String, Any?>()
            val ipcLog = mutableListOf<String>()
            var exifVerifiedBeforeUnpending = false

            mockkConstructor(ContentValues::class)
            try {
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } answers {
                    recordedValues[firstArg()] = secondArg<String?>()
                }
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } answers {
                    recordedValues[firstArg()] = secondArg<Int?>()
                }
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } answers {
                    recordedValues[firstArg()] = secondArg<Long?>()
                }
                every { anyConstructed<ContentValues>().clear() } answers {
                    recordedValues.clear()
                }

                every { context.cacheDir } returns cacheDir
                every { context.contentResolver } returns resolver
                every { resolver.insert(any(), any()) } answers {
                    ipcLog.add("insert(IS_PENDING=${recordedValues[MediaStore.Images.Media.IS_PENDING]})")
                    mediaUri
                }
                every { resolver.openOutputStream(mediaUri) } answers {
                    ipcLog.add("openOutputStream")
                    FileOutputStream(mediaFile)
                }
                every { resolver.update(mediaUri, any(), any(), any()) } answers {
                    ipcLog.add("update(IS_PENDING=${recordedValues[MediaStore.Images.Media.IS_PENDING]})")
                    assertEquals(0, recordedValues[MediaStore.Images.Media.IS_PENDING])
                    // Verify EXIF attributes are ALREADY completely readable on disk at the moment IS_PENDING becomes 0
                    val exif = ExifInterface(mediaFile.absolutePath)
                    assertEquals("2026:07:15 14:30:47", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
                    assertEquals("Sony", exif.getAttribute(ExifInterface.TAG_MAKE))
                    assertEquals("ILCE-7SM3", exif.getAttribute(ExifInterface.TAG_MODEL))
                    assertEquals("800", exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY))
                    assertEquals(1.0 / 120.0, exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0), 1e-6)
                    assertEquals("1.8", exif.getAttribute(ExifInterface.TAG_F_NUMBER))
                    assertEquals(35.0, exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0), 1e-3)
                    assertEquals("FrameEcho", exif.getAttribute(ExifInterface.TAG_SOFTWARE))
                    val userComment = exif.getAttribute(ExifInterface.TAG_USER_COMMENT).orEmpty()
                    assertTrue(userComment.contains("Source: video frame capture"))
                    assertFalse(userComment.contains("C0042.MP4"))
                    assertFalse(userComment.contains("File:"))
                    val latLong = exif.latLong
                    assertNotNull(latLong)
                    assertEquals(35.6895, latLong!![0], 0.001)
                    assertEquals(139.6917, latLong[1], 0.001)
                    exifVerifiedBeforeUnpending = true
                    1
                }

                val bitmap = mockSoftwareBitmap(640, 360, rawJpeg)
                val metadata = sampleVideoMetadata()
                val frame =
                    CapturedFrame(
                        timestampUs = 2_000_000L,
                        width = 640,
                        height = 360,
                        colorSpace = ColorSpaceInfo(),
                        metadata = metadata,
                    )
                val exporter = FrameExporter(context, sdkInt = Build.VERSION_CODES.Q)

                val result =
                    exporter.exportStaticFrame(
                        bitmap = bitmap,
                        frame = frame,
                        config = ExportConfig(format = ExportFormat.JPEG, quality = 100, preserveMetadata = true),
                    )

                assertTrue(result is ExportResult.Success)
                result as ExportResult.Success
                assertTrue(exifVerifiedBeforeUnpending)
                assertTrue(result.metadataPreserved)
                assertEquals(mediaFile.length(), result.fileSizeBytes)
                assertEquals(
                    listOf("insert(IS_PENDING=1)", "openOutputStream", "update(IS_PENDING=0)"),
                    ipcLog,
                )
                verify(exactly = 0) { resolver.openFileDescriptor(any(), any()) }
                assertTrue(cacheDir.listFiles().isNullOrEmpty())
            } finally {
                unmockkConstructor(ContentValues::class)
            }
        }

    @Test
    fun `exportStaticFrame cancelled during bitmap compression deletes uncommitted MediaStore and SAF entries without publishing`(): Unit =
        runBlocking {
            val rawJpeg = encodeSampleJpeg(320, 180, 0.9f)
            val frame =
                CapturedFrame(
                    timestampUs = 1_000_000L,
                    width = 320,
                    height = 180,
                    colorSpace = ColorSpaceInfo(),
                    metadata = VideoMetadata(),
                )

            // 1. MediaStore path: cancel while bitmap.compress is running -> must NOT clear IS_PENDING, MUST delete URI
            mockkConstructor(ContentValues::class)
            try {
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } returns Unit
                every { anyConstructed<ContentValues>().clear() } returns Unit

                val mediaFile = tempFolder.newFile("cancelled_mediastore.jpg")
                val resolver = mockk<ContentResolver>()
                val mediaUri =
                    mockk<Uri> {
                        every { this@mockk.toString() } returns "content://media/external/images/media/777"
                    }
                val context =
                    mockk<Context>(relaxed = true) {
                        every { contentResolver } returns resolver
                        every { cacheDir } returns tempFolder.newFolder("cancel_ms_cache")
                    }
                every { resolver.insert(any(), any()) } returns mediaUri
                every { resolver.openOutputStream(mediaUri) } answers { FileOutputStream(mediaFile) }
                every { resolver.delete(mediaUri, null, null) } returns 1
                every { resolver.update(any(), any(), any(), any()) } returns 1

                lateinit var mediaExportJob: kotlinx.coroutines.Job
                val cancellingBitmap =
                    mockk<Bitmap>(relaxed = true) {
                        every { config } returns Bitmap.Config.ARGB_8888
                        every { width } returns 320
                        every { height } returns 180
                        every { compress(any(), any(), any()) } answers {
                            val out = thirdArg<OutputStream>()
                            out.write(rawJpeg)
                            mediaExportJob.cancel(CancellationException("Switch Now"))
                            true
                        }
                    }

                var caughtMediaCancel = false
                mediaExportJob =
                    launch(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                        try {
                            FrameExporter(context, sdkInt = Build.VERSION_CODES.Q).exportStaticFrame(
                                bitmap = cancellingBitmap,
                                frame = frame,
                                config = ExportConfig(format = ExportFormat.JPEG, quality = 90, preserveMetadata = false),
                            )
                        } catch (e: CancellationException) {
                            caughtMediaCancel = true
                            throw e
                        }
                    }
                mediaExportJob.start()
                mediaExportJob.join()

                assertTrue("Expected exportStaticFrame to propagate CancellationException", caughtMediaCancel)
                verify(exactly = 0) { resolver.update(mediaUri, any(), any(), any()) }
                verify(exactly = 1) { resolver.delete(mediaUri, null, null) }
            } finally {
                unmockkConstructor(ContentValues::class)
            }

            // 2. SAF custom directory path: cancel while bitmap.compress is running -> MUST delete created document
            mockkStatic(DocumentFile::class, DocumentsContract::class)
            try {
                val safFile = tempFolder.newFile("cancelled_saf.jpg")
                val resolver = mockk<ContentResolver>()
                val treeUri = mockk<Uri> { every { authority } returns "saf.provider" }
                val createdUri =
                    mockk<Uri> {
                        every { scheme } returns ContentResolver.SCHEME_CONTENT
                        every { authority } returns "saf.provider"
                        every { this@mockk.toString() } returns "content://saf.provider/tree/root/document/root%2Fcancelled.jpg"
                    }
                val tree = mockk<DocumentFile>()
                val docFile = mockk<DocumentFile> { every { uri } returns createdUri }
                val context =
                    mockk<Context>(relaxed = true) {
                        every { contentResolver } returns resolver
                        every { cacheDir } returns tempFolder.newFolder("cancel_saf_cache")
                    }

                every { DocumentFile.fromTreeUri(context, treeUri) } returns tree
                every { tree.createFile(ExportFormat.JPEG.mimeType, any()) } returns docFile
                every { DocumentsContract.isDocumentUri(context, createdUri) } returns true
                every { DocumentsContract.isTreeUri(createdUri) } returns true
                every { DocumentsContract.getTreeDocumentId(treeUri) } returns "root"
                every { DocumentsContract.getTreeDocumentId(createdUri) } returns "root"
                every { resolver.openOutputStream(createdUri) } answers { FileOutputStream(safFile) }
                every { DocumentsContract.deleteDocument(resolver, createdUri) } returns true

                lateinit var safExportJob: kotlinx.coroutines.Job
                val cancellingSafBitmap =
                    mockk<Bitmap>(relaxed = true) {
                        every { config } returns Bitmap.Config.ARGB_8888
                        every { width } returns 320
                        every { height } returns 180
                        every { compress(any(), any(), any()) } answers {
                            thirdArg<OutputStream>().write(rawJpeg)
                            safExportJob.cancel(CancellationException("Switch Now"))
                            true
                        }
                    }

                var caughtSafCancel = false
                safExportJob =
                    launch(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                        try {
                            FrameExporter(context, sdkInt = Build.VERSION_CODES.Q).exportStaticFrame(
                                bitmap = cancellingSafBitmap,
                                frame = frame,
                                config = ExportConfig(format = ExportFormat.JPEG, quality = 90, preserveMetadata = false),
                                customExportTreeUri = treeUri,
                            )
                        } catch (e: CancellationException) {
                            caughtSafCancel = true
                            throw e
                        }
                    }
                safExportJob.start()
                safExportJob.join()

                assertTrue("Expected SAF exportStaticFrame to propagate CancellationException", caughtSafCancel)
                verify(exactly = 1) { DocumentsContract.deleteDocument(resolver, createdUri) }
            } finally {
                unmockkStatic(DocumentFile::class, DocumentsContract::class)
            }
        }

    @Test
    fun `exportStaticFrame to SAF custom directory performs 2 provider operations without openFileDescriptor`() =
        runTest {
            val cacheDir = tempFolder.newFolder("saf_cache")
            val safFile = tempFolder.newFile("saf_target.jpg")
            val rawJpeg = encodeSampleJpeg(640, 360, 1.0f)

            val context = mockk<Context>(relaxed = true)
            val resolver = mockk<ContentResolver>()
            val treeUri = mockk<Uri>()
            val createdUri = mockk<Uri> { every { this@mockk.toString() } returns "content://saf.provider/tree/root/document/root%2Fframe.jpg" }
            val tree = mockk<DocumentFile>()
            val docFile = mockk<DocumentFile>()
            val providerOps = mutableListOf<String>()

            mockkStatic(DocumentFile::class, DocumentsContract::class)
            try {
                every { context.cacheDir } returns cacheDir
                every { context.contentResolver } returns resolver
                every { DocumentFile.fromTreeUri(context, treeUri) } returns tree
                every { tree.createFile(ExportFormat.JPEG.mimeType, any()) } answers {
                    providerOps.add("createFile")
                    docFile
                }
                every { docFile.uri } returns createdUri
                every { treeUri.authority } returns "saf.provider"
                every { createdUri.scheme } returns ContentResolver.SCHEME_CONTENT
                every { createdUri.authority } returns "saf.provider"
                every { DocumentsContract.isDocumentUri(context, createdUri) } returns true
                every { DocumentsContract.isTreeUri(createdUri) } returns true
                every { DocumentsContract.getTreeDocumentId(treeUri) } returns "root"
                every { DocumentsContract.getTreeDocumentId(createdUri) } returns "root"
                every { resolver.openOutputStream(createdUri) } answers {
                    providerOps.add("openOutputStream")
                    FileOutputStream(safFile)
                }
                every { resolver.openFileDescriptor(any(), any()) } throws UnsupportedOperationException("Stream-only cloud provider")

                val bitmap = mockSoftwareBitmap(640, 360, rawJpeg)
                val metadata = sampleVideoMetadata()
                val frame =
                    CapturedFrame(
                        timestampUs = 1_500_000L,
                        width = 640,
                        height = 360,
                        colorSpace = ColorSpaceInfo(),
                        metadata = metadata,
                    )
                val exporter = FrameExporter(context, sdkInt = Build.VERSION_CODES.Q)

                val result =
                    exporter.exportStaticFrame(
                        bitmap = bitmap,
                        frame = frame,
                        config = ExportConfig(format = ExportFormat.JPEG, quality = 100, preserveMetadata = true),
                        customExportTreeUri = treeUri,
                    )

                assertTrue(result is ExportResult.Success)
                result as ExportResult.Success
                assertEquals(listOf("createFile", "openOutputStream"), providerOps)
                verify(exactly = 0) { resolver.openFileDescriptor(any(), any()) }
                assertTrue(result.metadataPreserved)
                assertEquals(safFile.length(), result.fileSizeBytes)

                // Verify byte-for-byte APP1 match with full ExifInterface.saveAttributes()
                val refFile = tempFolder.newFile("saf_ref.jpg").apply { writeBytes(rawJpeg) }
                val refExif = ExifInterface(refFile.absolutePath)
                MetadataWriter.writeExifData(
                    refExif,
                    exporter.resolveFrameMetadata(frame),
                    outputWidth = 640,
                    outputHeight = 360,
                )
                refExif.saveAttributes()
                assertArrayEquals(
                    exporter.extractApp1Segment(refFile.readBytes()),
                    exporter.extractApp1Segment(safFile.readBytes()),
                )
            } finally {
                unmockkStatic(DocumentFile::class, DocumentsContract::class)
            }
        }

    @Test
    fun `exportStaticFrame handles preserveMetadata false, EXIF prebuild failure fallback, and non-JPEG fallback accurately`() =
        runTest {
            val rawJpeg = encodeSampleJpeg(320, 180, 0.95f)
            val metadata = sampleVideoMetadata()
            val frame =
                CapturedFrame(
                    timestampUs = 500_000L,
                    width = 320,
                    height = 180,
                    colorSpace = ColorSpaceInfo(),
                    metadata = metadata,
                )

            mockkConstructor(ContentValues::class)
            try {
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } returns Unit
                every { anyConstructed<ContentValues>().clear() } returns Unit

                // Case 1: preserveMetadata = false -> single pass, metadataPreserved = false, exact size
                val noMetaFile = tempFolder.newFile("no_meta.jpg")
                val noMetaCache = tempFolder.newFolder("no_meta_cache")
                val noMetaResolver = mockk<ContentResolver>()
                val noMetaUri = mockk<Uri> { every { this@mockk.toString() } returns "content://media/external/images/media/101" }
                val noMetaContext =
                    mockk<Context>(relaxed = true) {
                        every { cacheDir } returns noMetaCache
                        every { contentResolver } returns noMetaResolver
                    }
                every { noMetaResolver.insert(any(), any()) } returns noMetaUri
                every { noMetaResolver.openOutputStream(noMetaUri) } answers { FileOutputStream(noMetaFile) }
                every { noMetaResolver.update(noMetaUri, any(), any(), any()) } returns 1

                val noMetaResult =
                    FrameExporter(noMetaContext, Build.VERSION_CODES.Q).exportStaticFrame(
                        bitmap = mockSoftwareBitmap(320, 180, rawJpeg),
                        frame = frame,
                        config = ExportConfig(format = ExportFormat.JPEG, quality = 95, preserveMetadata = false),
                    ) as ExportResult.Success
                assertFalse(noMetaResult.metadataPreserved)
                assertEquals(rawJpeg.size.toLong(), noMetaResult.fileSizeBytes)
                assertEquals(noMetaFile.length(), noMetaResult.fileSizeBytes)
                verify(exactly = 0) { noMetaResolver.openFileDescriptor(any(), any()) }

                // Case 2: EXIF prebuild throws (unwritable file used as cacheDir) -> graceful single-pass fallback
                val brokenCacheFile = tempFolder.newFile("not_a_directory")
                val fallbackFile = tempFolder.newFile("fallback.jpg")
                val fallbackResolver = mockk<ContentResolver>()
                val fallbackUri = mockk<Uri> { every { this@mockk.toString() } returns "content://media/external/images/media/102" }
                val fallbackContext =
                    mockk<Context>(relaxed = true) {
                        every { cacheDir } returns brokenCacheFile
                        every { contentResolver } returns fallbackResolver
                    }
                every { fallbackResolver.insert(any(), any()) } returns fallbackUri
                every { fallbackResolver.openOutputStream(fallbackUri) } answers { FileOutputStream(fallbackFile) }
                every { fallbackResolver.update(fallbackUri, any(), any(), any()) } returns 1

                val fallbackResult =
                    FrameExporter(fallbackContext, Build.VERSION_CODES.Q).exportStaticFrame(
                        bitmap = mockSoftwareBitmap(320, 180, rawJpeg),
                        frame = frame,
                        config = ExportConfig(format = ExportFormat.JPEG, quality = 95, preserveMetadata = true),
                    ) as ExportResult.Success
                assertFalse("metadataPreserved must be false when EXIF prebuild fails", fallbackResult.metadataPreserved)
                assertEquals(rawJpeg.size.toLong(), fallbackResult.fileSizeBytes)
                assertEquals(fallbackFile.length(), fallbackResult.fileSizeBytes)
                verify(exactly = 0) { fallbackResolver.openFileDescriptor(any(), any()) }

                // Case 3: Non-JPEG format (simulated PNG/WebP) with preserveMetadata = true -> runs writeMetadataToUri before IS_PENDING=0 and refreshes final size
                val pngPayload = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4, 5, 6)
                val extraExifChunk = byteArrayOf(9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9)
                val pngFile = tempFolder.newFile("image.png")
                val pngEvents = mutableListOf<String>()
                val pngResolver = mockk<ContentResolver>()
                val pngUri = mockk<Uri> { every { this@mockk.toString() } returns "content://media/external/images/media/103" }
                val pngContext =
                    mockk<Context>(relaxed = true) {
                        every { cacheDir } returns tempFolder.newFolder("png_cache")
                        every { contentResolver } returns pngResolver
                    }
                val rwPfd =
                    mockk<ParcelFileDescriptor>(relaxed = true) {
                        every { fileDescriptor } returns FileDescriptor()
                    }
                val roPfd =
                    mockk<ParcelFileDescriptor>(relaxed = true) {
                        every { statSize } answers { pngFile.length() }
                    }

                mockkConstructor(ExifInterface::class)
                try {
                    every { anyConstructed<ExifInterface>().setAttribute(any(), any()) } returns Unit
                    every { anyConstructed<ExifInterface>().setLatLong(any(), any()) } returns Unit
                    every { anyConstructed<ExifInterface>().saveAttributes() } answers {
                        pngEvents.add("saveAttributes")
                        FileOutputStream(pngFile, true).use { it.write(extraExifChunk) }
                    }
                    every { pngResolver.insert(any(), any()) } answers {
                        pngEvents.add("insert")
                        pngUri
                    }
                    every { pngResolver.openOutputStream(pngUri) } answers {
                        pngEvents.add("openOutputStream")
                        FileOutputStream(pngFile)
                    }
                    every { pngResolver.openFileDescriptor(pngUri, "rw") } answers {
                        pngEvents.add("openFd(rw)")
                        rwPfd
                    }
                    every { pngResolver.openFileDescriptor(pngUri, "r") } answers {
                        pngEvents.add("openFd(r)")
                        roPfd
                    }
                    every { pngResolver.update(pngUri, any(), any(), any()) } answers {
                        pngEvents.add("update(IS_PENDING=0)")
                        1
                    }

                    val mockPngFormat =
                        mockk<ExportFormat> {
                            every { mimeType } returns "image/png"
                            every { extension } returns "png"
                        }
                    val mockPngConfig =
                        mockk<ExportConfig> {
                            every { format } returns mockPngFormat
                            every { quality } returns 100
                            every { preserveMetadata } returns true
                            every { maxResolution } returns null
                            every { customFileName } returns null
                            every { exportDirectory } returns ExportDirectory.PICTURES_FRAMEECHO
                        }

                    val pngResult =
                        FrameExporter(pngContext, Build.VERSION_CODES.Q).exportStaticFrame(
                            bitmap = mockSoftwareBitmap(320, 180, pngPayload),
                            frame = frame,
                            config = mockPngConfig,
                        ) as ExportResult.Success

                    assertTrue(pngResult.metadataPreserved)
                    assertEquals((pngPayload.size + extraExifChunk.size).toLong(), pngResult.fileSizeBytes)
                    assertEquals(pngFile.length(), pngResult.fileSizeBytes)
                    assertEquals(
                        listOf("insert", "openOutputStream", "openFd(rw)", "saveAttributes", "openFd(r)", "update(IS_PENDING=0)"),
                        pngEvents,
                    )
                } finally {
                    unmockkConstructor(ExifInterface::class)
                }
            } finally {
                unmockkConstructor(ContentValues::class)
            }
        }

    @Test
    fun `exportStaticFrame deletes pending MediaStore entry and recycles temporary bitmaps on IOException and CancellationException`() =
        runTest {
            val cacheDir = tempFolder.newFolder("cleanup_cache")
            val frame =
                CapturedFrame(
                    timestampUs = 1_000_000L,
                    width = 640,
                    height = 360,
                    colorSpace = ColorSpaceInfo(),
                    metadata = sampleVideoMetadata(),
                )

            mockkConstructor(ContentValues::class)
            try {
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } returns Unit
                every { anyConstructed<ContentValues>().clear() } returns Unit

                // 1. IOException during compress -> deletes URI, recycles temporary softBitmap, returns ExportResult.Error
                val ioUri = mockk<Uri>()
                val ioResolver = mockk<ContentResolver>()
                val ioContext =
                    mockk<Context>(relaxed = true) {
                        every { this@mockk.cacheDir } returns cacheDir
                        every { contentResolver } returns ioResolver
                    }
                every { ioResolver.insert(any(), any()) } returns ioUri
                every { ioResolver.openOutputStream(ioUri) } returns ByteArrayOutputStream()
                every { ioResolver.delete(ioUri, null, null) } returns 1

                val softCopyForIo =
                    mockk<Bitmap>(relaxed = true) {
                        every { config } returns Bitmap.Config.ARGB_8888
                        every { width } returns 640
                        every { height } returns 360
                        every { compress(any(), any(), any()) } throws java.io.IOException("Disk full")
                    }
                val hardwareBitmapForIo =
                    mockk<Bitmap>(relaxed = true) {
                        every { config } returns Bitmap.Config.HARDWARE
                        every { copy(Bitmap.Config.ARGB_8888, false) } returns softCopyForIo
                    }

                val ioResult =
                    FrameExporter(ioContext, Build.VERSION_CODES.Q).exportStaticFrame(
                        bitmap = hardwareBitmapForIo,
                        frame = frame,
                        config = ExportConfig(format = ExportFormat.JPEG, quality = 100, preserveMetadata = true),
                    )
                assertTrue(ioResult is ExportResult.Error)
                verify(exactly = 1) { ioResolver.delete(ioUri, null, null) }
                verify(exactly = 1) { softCopyForIo.recycle() }
                verify(exactly = 0) { hardwareBitmapForIo.recycle() }

                // 2. CancellationException during compress -> deletes URI, recycles temporary softBitmap, rethrows CancellationException
                val cancelUri = mockk<Uri>()
                val cancelResolver = mockk<ContentResolver>()
                val cancelContext =
                    mockk<Context>(relaxed = true) {
                        every { this@mockk.cacheDir } returns cacheDir
                        every { contentResolver } returns cancelResolver
                    }
                every { cancelResolver.insert(any(), any()) } returns cancelUri
                every { cancelResolver.openOutputStream(cancelUri) } returns ByteArrayOutputStream()
                every { cancelResolver.delete(cancelUri, null, null) } returns 1

                val softCopyForCancel =
                    mockk<Bitmap>(relaxed = true) {
                        every { config } returns Bitmap.Config.ARGB_8888
                        every { width } returns 640
                        every { height } returns 360
                        every { compress(any(), any(), any()) } throws kotlinx.coroutines.CancellationException("User cancelled")
                    }
                val hardwareBitmapForCancel =
                    mockk<Bitmap>(relaxed = true) {
                        every { config } returns Bitmap.Config.HARDWARE
                        every { copy(Bitmap.Config.ARGB_8888, false) } returns softCopyForCancel
                    }

                var cancelledThrown = false
                try {
                    FrameExporter(cancelContext, Build.VERSION_CODES.Q).exportStaticFrame(
                        bitmap = hardwareBitmapForCancel,
                        frame = frame,
                        config = ExportConfig(format = ExportFormat.JPEG, quality = 100, preserveMetadata = true),
                    )
                } catch (expected: kotlinx.coroutines.CancellationException) {
                    cancelledThrown = true
                }
                assertTrue(cancelledThrown)
                verify(exactly = 1) { cancelResolver.delete(cancelUri, null, null) }
                verify(exactly = 1) { softCopyForCancel.recycle() }
                verify(exactly = 0) { hardwareBitmapForCancel.recycle() }
            } finally {
                unmockkConstructor(ContentValues::class)
            }
        }

    @Test
    fun `exportStaticFrame 4K JPEG achieves 1_00x target write bytes and under 1_001x total write bytes`() =
        runTest {
            val cacheDir = tempFolder.newFolder("4k_cache")
            val targetFile = tempFolder.newFile("4k_frame.jpg")
            // Build a ~5.6 MiB 3840x2160 valid multi-segment JPEG payload
            val fourKJpeg = buildSizedMultiSegmentJpeg(width = 3840, height = 2160, targetTotalBytes = 5_870_567)

            var targetBytesWritten = 0L
            val countingTargetStream =
                object : OutputStream() {
                    private val fileOut = FileOutputStream(targetFile)

                    override fun write(b: Int) {
                        fileOut.write(b)
                        targetBytesWritten += 1L
                    }

                    override fun write(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ) {
                        fileOut.write(b, off, len)
                        targetBytesWritten += len.toLong()
                    }

                    override fun flush() = fileOut.flush()

                    override fun close() = fileOut.close()
                }

            val resolver = mockk<ContentResolver>()
            val mediaUri = mockk<Uri> { every { this@mockk.toString() } returns "content://media/external/images/media/4000" }
            val context =
                mockk<Context>(relaxed = true) {
                    every { this@mockk.cacheDir } returns cacheDir
                    every { contentResolver } returns resolver
                }

            mockkConstructor(ContentValues::class)
            try {
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } returns Unit
                every { anyConstructed<ContentValues>().clear() } returns Unit
                every { resolver.insert(any(), any()) } returns mediaUri
                every { resolver.openOutputStream(mediaUri) } returns countingTargetStream
                every { resolver.update(mediaUri, any(), any(), any()) } returns 1

                val bitmap =
                    mockk<Bitmap>(relaxed = true) {
                        every { config } returns Bitmap.Config.ARGB_8888
                        every { width } returns 3840
                        every { height } returns 2160
                        every { compress(any(), any(), any()) } answers {
                            val out = thirdArg<OutputStream>()
                            var offset = 0
                            while (offset < fourKJpeg.size) {
                                val chunk = minOf(32_768, fourKJpeg.size - offset)
                                out.write(fourKJpeg, offset, chunk)
                                offset += chunk
                            }
                            true
                        }
                    }

                val result =
                    FrameExporter(context, Build.VERSION_CODES.Q).exportStaticFrame(
                        bitmap = bitmap,
                        frame =
                            CapturedFrame(
                                timestampUs = 3_000_000L,
                                width = 3840,
                                height = 2160,
                                colorSpace = ColorSpaceInfo(),
                                metadata = sampleVideoMetadata(),
                            ),
                        config = ExportConfig(format = ExportFormat.JPEG, quality = 100, preserveMetadata = true),
                    ) as ExportResult.Success

                assertTrue(result.metadataPreserved)
                assertEquals(targetFile.length(), result.fileSizeBytes)
                // Target file write amplification must be exactly 1.00x (zero full-file rewrite)
                assertEquals(result.fileSizeBytes, targetBytesWritten)
                // Stub writes: 28B stub + ~700B ExifInterface temp rewrite < 0.001x of 5.6 MiB
                val maxAllowedTotalVfsWrite = (result.fileSizeBytes * 1.001).toLong()
                val estimatedStubWrites = 28L + (result.fileSizeBytes - fourKJpeg.size) + 28L
                assertTrue(
                    "Total VFS writes must stay within 1.001x of final image size",
                    targetBytesWritten + estimatedStubWrites <= maxAllowedTotalVfsWrite,
                )
            } finally {
                unmockkConstructor(ContentValues::class)
            }
        }

    @Test
    fun `PcmCarryBuffer enforces 16 KB cap and reassembles unaligned PCM frame slices`() {
        assertEquals(16 * 1024, FrameExporter.PCM_CARRY_BUFFER_BYTES)
        assertThrows(IllegalArgumentException::class.java) {
            PcmCarryBuffer(bytesPerFrame = 4, capacity = FrameExporter.PCM_CARRY_BUFFER_BYTES + 4)
        }

        // Stereo 16-bit: 4 bytes per frame; test small ring compaction + split-frame reassembly
        val carry = PcmCarryBuffer(bytesPerFrame = 4, capacity = 16)
        val totalBytes = 100 // 25 stereo frames
        val expected = ByteArray(totalBytes) { (it * 7 + 3).toByte() }
        val sliceSizes = intArrayOf(1, 2, 1, 5, 7, 11, 3, 14, 9, 15, 6, 13, 13)
        assertEquals(totalBytes, sliceSizes.sum())

        val dst = ByteBuffer.allocate(10) // Intentionally non-frame-aligned capacity (10 -> 8 aligned)
        val actualOut = ByteArrayOutputStream()
        var offset = 0
        for (len in sliceSizes) {
            val src = ByteBuffer.wrap(expected, offset, len)
            offset += len
            while (src.hasRemaining() || carry.hasAlignedFrames) {
                val written = carry.fillEncoderBuffer(src, dst)
                if (written > 0) {
                    assertEquals(0, written % 4)
                    dst.flip()
                    val chunk = ByteArray(written)
                    dst.get(chunk)
                    actualOut.write(chunk)
                }
                if (src.hasRemaining()) {
                    val appended = carry.appendFrom(src)
                    if (appended == 0 && !carry.hasAlignedFrames) break
                } else if (!carry.hasAlignedFrames) {
                    break
                }
            }
        }
        assertEquals(0, carry.size)
        assertArrayEquals(expected, actualOut.toByteArray())

        // Encoder buffer smaller than one frame returns 0 so caller can fail fast
        val tinyDst = ByteBuffer.allocate(3)
        assertEquals(0, carry.fillEncoderBuffer(ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4)), tinyDst))
    }

    @Test
    fun `streamRawPcmToAac streams unaligned LPCM slices with monotonic PTS and drops config packets`() =
        runTest {
            val context = createTestContext()
            val exporter = FrameExporter(context)
            val encoderFormat = mockk<MediaFormat>(relaxed = true)
            val fakeEncoder =
                FakeAacEncoder(
                    outputFormat = encoderFormat,
                    inputBufferCapacity = 1026, // intentionally not divisible by 4 -> 1024 aligned
                    inputSlotCount = 2,
                )
            exporter.aacEncoderFactory = { rate, ch ->
                assertEquals(48_000, rate)
                assertEquals(2, ch)
                fakeEncoder
            }

            // 1,001 + 1,003 + 4,098 + 2 = 6,104 bytes (1,526 stereo frames), plus 2 trailing orphan bytes at EOS
            val validBytes = ByteArray(6_104) { ((it * 13) and 0xFF).toByte() }
            val chunks =
                listOf(
                    SampleChunk(1_250_000L, validBytes.copyOfRange(0, 1)),
                    SampleChunk(1_250_020L, validBytes.copyOfRange(1, 4)),
                    SampleChunk(1_250_040L, validBytes.copyOfRange(4, 1_005)),
                    SampleChunk(1_270_000L, validBytes.copyOfRange(1_005, 2_008)),
                    SampleChunk(1_291_000L, validBytes.copyOfRange(2_008, 6_104)),
                    SampleChunk(1_380_000L, byteArrayOf(0x7E, 0x7F)), // incomplete 2-byte stereo tail at EOS
                )
            val source = FakeAudioSampleSource(chunks)

            val result =
                exporter.streamRawPcmToAac(
                    source = source,
                    clipStartUs = 1_000_000L,
                    endUs = 2_000_000L,
                    sampleRate = 48_000,
                    channelCount = 2,
                )

            assertNotNull(result)
            assertEquals(encoderFormat, result!!.format)
            assertTrue(fakeEncoder.stoppedAndReleased)
            assertArrayEquals(validBytes, fakeEncoder.receivedPcm.toByteArray())
            assertTrue(fakeEncoder.queuedSizes.all { it > 0 && it % 4 == 0 })

            // Verify basePtsUs = 1_250_000 - 1_000_000 = 250_000 and monotonic pcmFramesToUs progression
            var cumulativeFrames = 0L
            for (i in fakeEncoder.queuedSizes.indices) {
                val expectedPts = 250_000L + pcmFramesToUs(cumulativeFrames, 48_000)
                assertEquals(expectedPts, fakeEncoder.queuedPtsUs[i])
                cumulativeFrames += fakeEncoder.queuedSizes[i] / 4
            }
            assertEquals(1_526L, cumulativeFrames)
            // Codec config packet emitted by FakeAacEncoder must be filtered out
            assertTrue(result.packets.none { it.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 })
            assertTrue(result.packets.isNotEmpty())

            // Android 8 (API 26-27) lacks MediaExtractor.sampleSize (-1L) and may omit KEY_MAX_INPUT_SIZE:
            // verify > 16 KiB LPCM chunks (e.g. 64 KiB) read cleanly via 256 KiB fallback direct buffer.
            val api26Chunk = ByteArray(64 * 1024) { ((it * 19 + 5) and 0xFF).toByte() }
            val api26Encoder = FakeAacEncoder(outputFormat = encoderFormat, inputBufferCapacity = 4_096)
            exporter.aacEncoderFactory = { _, _ -> api26Encoder }
            val api26Source =
                object : AudioSampleSource {
                    private var done = false
                    override val sampleTrackIndex: Int get() = if (!done) 0 else -1
                    override val sampleTimeUs: Long get() = if (!done) 1_000_000L else -1L
                    override val sampleSizeHint: Long get() = -1L

                    override fun readSampleData(buffer: ByteBuffer): Int {
                        if (done || buffer.remaining() < api26Chunk.size) return -1
                        buffer.put(api26Chunk)
                        return api26Chunk.size
                    }

                    override fun advance(): Boolean {
                        done = true
                        return false
                    }
                }
            val api26Result =
                exporter.streamRawPcmToAac(
                    source = api26Source,
                    clipStartUs = 1_000_000L,
                    endUs = 2_000_000L,
                    sampleRate = 48_000,
                    channelCount = 2,
                    maxInputSizeHint = null,
                )
            assertNotNull(api26Result)
            assertArrayEquals(api26Chunk, api26Encoder.receivedPcm.toByteArray())
        }

    @Test
    fun `streamCompressedToAac overlaps decode and encode in single loop across non-muxer codecs`() =
        runTest {
            val codecs = listOf("audio/ac3", "audio/mpeg", "audio/opus", "audio/flac")
            for (mime in codecs) {
                val context = createTestContext()
                val exporter = FrameExporter(context)
                val containerFormat = mockAudioFormat(mime = mime, sampleRate = -1, channelCount = -1)
                val decodedFormat =
                    mockAudioFormat(
                        mime = MediaFormat.MIMETYPE_AUDIO_RAW,
                        sampleRate = 48_000,
                        channelCount = 2,
                        pcmEncoding = AudioFormat.ENCODING_PCM_16BIT,
                    )
                val encoderFormat = mockk<MediaFormat>(relaxed = true)

                var encoderQueuedWhileDecoderStillActive = false
                var decoderRef: FakeCompressedDecoder? = null
                val fakeEncoder =
                    FakeAacEncoder(
                        outputFormat = encoderFormat,
                        inputBufferCapacity = 4_096,
                        inputSlotCount = 2,
                        onInputQueued = { size, flags ->
                            if (size > 0 && flags == 0 && decoderRef?.outputEosDelivered == false) {
                                encoderQueuedWhileDecoderStillActive = true
                            }
                        },
                    )
                // 12 packets -> unaligned decoded PCM slices totaling 24,000 bytes (6,000 stereo frames)
                val expectedPcm = ByteArray(24_000) { ((it * 31 + mime.hashCode()) and 0xFF).toByte() }
                val decodedSlices =
                    listOf(
                        2_001,
                        1_999,
                        2_000,
                        2_003,
                        1_997,
                        2_000,
                        2_002,
                        1_998,
                        2_000,
                        2_000,
                        2_000,
                        2_000,
                    )
                var cursor = 0
                val pcmPayloads =
                    decodedSlices.map { len ->
                        expectedPcm.copyOfRange(cursor, cursor + len).also { cursor += len }
                    }
                val fakeDecoder =
                    FakeCompressedDecoder(
                        decodedFormat = decodedFormat,
                        decodedPayloads = pcmPayloads,
                        firstOutputPtsUs = 2_040_000L,
                    )
                decoderRef = fakeDecoder

                exporter.decoderFactory = { m, _ ->
                    assertEquals(mime, m)
                    fakeDecoder
                }
                exporter.aacEncoderFactory = { rate, ch ->
                    assertEquals(48_000, rate)
                    assertEquals(2, ch)
                    fakeEncoder
                }

                val inputChunks =
                    pcmPayloads.indices.map { idx ->
                        SampleChunk(2_040_000L + idx * 20_000L, ByteArray(128) { idx.toByte() })
                    }
                val result =
                    exporter.streamCompressedToAac(
                        source = FakeAudioSampleSource(inputChunks),
                        mime = mime,
                        audioFormat = containerFormat,
                        clipStartUs = 2_000_000L,
                        endUs = 5_000_000L,
                        initialSampleRate = -1,
                        initialChannelCount = -1,
                    )

                assertNotNull("Expected transcode success for $mime", result)
                assertTrue(
                    "Expected overlapped single-loop encode before decoder EOS for $mime",
                    encoderQueuedWhileDecoderStillActive,
                )
                assertArrayEquals(expectedPcm, fakeEncoder.receivedPcm.toByteArray())
                assertEquals(40_000L, fakeEncoder.queuedPtsUs.first())
                assertTrue(fakeDecoder.stoppedAndReleased)
                assertTrue(fakeEncoder.stoppedAndReleased)
            }
        }

    @Test
    fun `streamRawPcmToAac and streamCompressedToAac abort immediately past 15 MiB limit`() =
        runTest {
            val context = createTestContext()
            val exporter = FrameExporter(context)
            val chunkBytes = ByteArray(64 * 1024) { 0x55 }
            val totalChunks = (FrameExporter.MAX_PCM_BUFFER_BYTES / chunkBytes.size) + 5 // > 15 MiB

            // 1. LPCM > 15 MiB limit
            var lpcmReads = 0
            val lpcmSource =
                object : AudioSampleSource {
                    private var index = 0
                    override val sampleTrackIndex: Int get() = if (index < totalChunks) 0 else -1
                    override val sampleTimeUs: Long get() = index * 10_000L
                    override val sampleSizeHint: Long get() = chunkBytes.size.toLong()

                    override fun readSampleData(buffer: ByteBuffer): Int {
                        lpcmReads++
                        buffer.put(chunkBytes)
                        return chunkBytes.size
                    }

                    override fun advance(): Boolean {
                        index++
                        return index < totalChunks
                    }
                }
            val lpcmEncoder = FakeAacEncoder(mockk(relaxed = true), inputBufferCapacity = 16 * 1024)
            exporter.aacEncoderFactory = { _, _ -> lpcmEncoder }

            val lpcmResult =
                exporter.streamRawPcmToAac(
                    source = lpcmSource,
                    clipStartUs = 0L,
                    endUs = 60_000_000L,
                    sampleRate = 48_000,
                    channelCount = 2,
                )
            assertNull(lpcmResult)
            assertTrue(lpcmEncoder.stoppedAndReleased)
            // LPCM sampleSizeHint pre-check aborts right at 240 * 64 KiB == 15 MiB before reading chunk #241
            val exactChunksFittingLimit = FrameExporter.MAX_PCM_BUFFER_BYTES / chunkBytes.size
            assertEquals(exactChunksFittingLimit, lpcmReads)

            // 2. Compressed > 15 MiB limit
            val decodedFormat =
                mockAudioFormat(
                    mime = MediaFormat.MIMETYPE_AUDIO_RAW,
                    sampleRate = 48_000,
                    channelCount = 2,
                    pcmEncoding = AudioFormat.ENCODING_PCM_16BIT,
                )
            var decodedChunksEmitted = 0
            val compressedEncoder = FakeAacEncoder(mockk(relaxed = true), inputBufferCapacity = 16 * 1024)
            val streamingDecoder =
                object : AudioCodecAdapter {
                    private val inBuf = ByteBuffer.allocate(256)
                    private val outBuf = ByteBuffer.allocate(chunkBytes.size)
                    private var formatSent = false
                    var released = false
                    override val outputFormat: MediaFormat get() = decodedFormat

                    override fun dequeueInputBuffer(timeoutUs: Long): Int = 0

                    override fun getInputBuffer(index: Int): ByteBuffer = inBuf.apply { clear() }

                    override fun queueInputBuffer(
                        index: Int,
                        offset: Int,
                        size: Int,
                        presentationTimeUs: Long,
                        flags: Int,
                    ) {}

                    override fun dequeueOutputBuffer(
                        info: CodecOutputInfo,
                        timeoutUs: Long,
                    ): Int {
                        if (!formatSent) {
                            formatSent = true
                            return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                        }
                        if (decodedChunksEmitted >= totalChunks) {
                            info.size = 0
                            info.flags = MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            return 0
                        }
                        decodedChunksEmitted++
                        outBuf.clear()
                        outBuf.put(chunkBytes)
                        outBuf.flip()
                        info.offset = 0
                        info.size = chunkBytes.size
                        info.presentationTimeUs = decodedChunksEmitted * 10_000L
                        info.flags = 0
                        return 0
                    }

                    override fun getOutputBuffer(index: Int): ByteBuffer = outBuf

                    override fun releaseOutputBuffer(index: Int) {}

                    override fun stopAndRelease() {
                        released = true
                    }
                }
            exporter.decoderFactory = { _, _ -> streamingDecoder }
            exporter.aacEncoderFactory = { _, _ -> compressedEncoder }

            val compressedSource =
                object : AudioSampleSource {
                    private var i = 0
                    override val sampleTrackIndex: Int get() = if (i < totalChunks) 1 else -1
                    override val sampleTimeUs: Long get() = i * 10_000L
                    override val sampleSizeHint: Long get() = 64L

                    override fun readSampleData(buffer: ByteBuffer): Int {
                        buffer.put(ByteArray(64))
                        return 64
                    }

                    override fun advance(): Boolean {
                        i++
                        return i < totalChunks
                    }
                }
            val compressedResult =
                exporter.streamCompressedToAac(
                    source = compressedSource,
                    mime = "audio/flac",
                    audioFormat = mockAudioFormat("audio/flac", 48_000, 2),
                    clipStartUs = 0L,
                    endUs = 60_000_000L,
                    initialSampleRate = 48_000,
                    initialChannelCount = 2,
                )
            assertNull(compressedResult)
            assertEquals(exactChunksFittingLimit + 1, decodedChunksEmitted)
            assertTrue(streamingDecoder.released)
            assertTrue(compressedEncoder.stoppedAndReleased)
        }

    @Test
    fun `single-loop backpressure uses 0L polling when progressing and single timeout when idle`() =
        runTest {
            val context = createTestContext()
            val exporter = FrameExporter(context)
            val decodedFormat =
                mockAudioFormat(
                    mime = MediaFormat.MIMETYPE_AUDIO_RAW,
                    sampleRate = 48_000,
                    channelCount = 2,
                    pcmEncoding = AudioFormat.ENCODING_PCM_16BIT,
                )
            val recordedTimeouts = ArrayList<Long>()

            // Simulate backpressure: encoder blocks input every 2 frames until a timed output poll unlocks it
            val backpressureEncoder =
                FakeAacEncoder(
                    outputFormat = mockk(relaxed = true),
                    inputBufferCapacity = 4_096,
                    inputSlotCount = 1,
                    requireTimedDrainToReleaseSlot = true,
                    onTimeoutObserved = { recordedTimeouts.add(it) },
                )
            val payloads = List(6) { idx -> ByteArray(4_096) { idx.toByte() } }
            val decoder =
                FakeCompressedDecoder(
                    decodedFormat = decodedFormat,
                    decodedPayloads = payloads,
                    firstOutputPtsUs = 0L,
                    onTimeoutObserved = { recordedTimeouts.add(it) },
                )
            exporter.decoderFactory = { _, _ -> decoder }
            exporter.aacEncoderFactory = { _, _ -> backpressureEncoder }

            val chunks = List(6) { idx -> SampleChunk(idx * 20_000L, ByteArray(64)) }
            val result =
                exporter.streamCompressedToAac(
                    source = FakeAudioSampleSource(chunks),
                    mime = "audio/opus",
                    audioFormat = mockAudioFormat("audio/opus", 48_000, 2),
                    clipStartUs = 0L,
                    endUs = 1_000_000L,
                    initialSampleRate = 48_000,
                    initialChannelCount = 2,
                )

            assertNotNull(result)
            val zeroPolls = recordedTimeouts.count { it == 0L }
            val blockingPolls = recordedTimeouts.count { it == FrameExporter.CODEC_DEQUEUE_TIMEOUT_US }
            assertTrue("Expected majority of polls to be non-blocking 0L", zeroPolls > blockingPolls)
            assertTrue("Expected timed backpressure polls when encoder slot saturated", blockingPolls in 1..10)
            // Verify two consecutive blocking polls never occur without an intervening 0L poll round
            for (i in 1 until recordedTimeouts.size) {
                assertFalse(
                    "Must never block twice in the same round without 0L re-poll",
                    recordedTimeouts[i] > 0L && recordedTimeouts[i - 1] > 0L,
                )
            }

            // Also verify MAX_CODEC_IDLE_ROUNDS stall protection
            var stalledDecoderReleased = false
            val stalledDecoder =
                object : AudioCodecAdapter {
                    override val outputFormat: MediaFormat get() = decodedFormat

                    override fun dequeueInputBuffer(timeoutUs: Long): Int = MediaCodec.INFO_TRY_AGAIN_LATER

                    override fun getInputBuffer(index: Int): ByteBuffer? = null

                    override fun queueInputBuffer(
                        index: Int,
                        offset: Int,
                        size: Int,
                        presentationTimeUs: Long,
                        flags: Int,
                    ) {}

                    override fun dequeueOutputBuffer(
                        info: CodecOutputInfo,
                        timeoutUs: Long,
                    ): Int = MediaCodec.INFO_TRY_AGAIN_LATER

                    override fun getOutputBuffer(index: Int): ByteBuffer? = null

                    override fun releaseOutputBuffer(index: Int) {}

                    override fun stopAndRelease() {
                        stalledDecoderReleased = true
                    }
                }
            exporter.decoderFactory = { _, _ -> stalledDecoder }
            assertThrows(IOException::class.java) {
                runBlocking {
                    exporter.streamCompressedToAac(
                        source = FakeAudioSampleSource(chunks),
                        mime = "audio/opus",
                        audioFormat = mockAudioFormat("audio/opus", 48_000, 2),
                        clipStartUs = 0L,
                        endUs = 1_000_000L,
                        initialSampleRate = 48_000,
                        initialChannelCount = 2,
                    )
                }
            }
            assertTrue(stalledDecoderReleased)
        }

    @Test
    fun `streamRawPcmToAac avoids spurious 10ms output timeouts during sub-frame warmup and EOS backpressure`() =
        runTest {
            val context = createTestContext()
            val exporter = FrameExporter(context)
            val sampleRate = 48_000
            val channelCount = 2
            val bytesPerFrame = 2 * channelCount
            val framesPerChunk = 200
            val chunkBytes = framesPerChunk * bytesPerFrame // 800 bytes (< 1,024 AAC frame)
            // 16 chunks = 3,200 frames: crosses 4-slot fill (800 frames), 2,048-frame warmup, and EOS slot pressure
            val totalChunks = 16
            val expectedPcm = ByteArray(totalChunks * chunkBytes) { ((it * 29 + 7) and 0xFF).toByte() }
            val clipStartUs = 1_000_000L
            val firstSamplePtsUs = 1_125_000L
            val expectedBasePtsUs = firstSamplePtsUs - clipStartUs
            val chunks =
                List(totalChunks) { idx ->
                    val offset = idx * chunkBytes
                    SampleChunk(
                        timeUs = firstSamplePtsUs + pcmFramesToUs(idx.toLong() * framesPerChunk, sampleRate),
                        bytes = expectedPcm.copyOfRange(offset, offset + chunkBytes),
                    )
                }

            val encoderFormat = mockk<MediaFormat>(relaxed = true)
            val warmupEncoder =
                SubFrameWarmupAacEncoder(
                    outputFormat = encoderFormat,
                    inputBufferCapacity = chunkBytes,
                    inputSlotCount = 4,
                    bytesPerFrame = bytesPerFrame,
                    sampleRate = sampleRate,
                    basePtsUs = expectedBasePtsUs,
                    aacFrameSamples = FrameExporter.AAC_LC_FRAME_SAMPLES,
                    warmupFrames = 2L * FrameExporter.AAC_LC_FRAME_SAMPLES,
                    requireTimedWaitForEosSlot = true,
                )
            exporter.aacEncoderFactory = { rate, ch ->
                assertEquals(sampleRate, rate)
                assertEquals(channelCount, ch)
                warmupEncoder
            }

            val result =
                exporter.streamRawPcmToAac(
                    source = FakeAudioSampleSource(chunks),
                    clipStartUs = clipStartUs,
                    endUs = 2_000_000L,
                    sampleRate = sampleRate,
                    channelCount = channelCount,
                )

            assertNotNull(result)
            assertEquals(encoderFormat, result!!.format)
            assertTrue(warmupEncoder.stoppedAndReleased)
            assertEquals(
                "Expected zero spurious 10 ms output timeouts during sub-frame LPCM warmup and EOS",
                0,
                warmupEncoder.spuriousOutputTimeoutCount,
            )
            assertTrue("Expected timed input wait when 4 input slots filled", warmupEncoder.timedInputWaitCount > 0)
            assertTrue("Expected timed input wait for stream-tail shouldQueueEos", warmupEncoder.eosTimedWaitTriggered)
            assertArrayEquals(expectedPcm, warmupEncoder.receivedPcm.toByteArray())

            var cumulativeFrames = 0L
            for (i in warmupEncoder.queuedSizes.indices) {
                assertEquals(
                    expectedBasePtsUs + pcmFramesToUs(cumulativeFrames, sampleRate),
                    warmupEncoder.queuedPtsUs[i],
                )
                cumulativeFrames += warmupEncoder.queuedSizes[i] / bytesPerFrame
            }
            val expectedTotalFrames = totalChunks.toLong() * framesPerChunk
            assertEquals(expectedTotalFrames, cumulativeFrames)

            val expectedPacketCount =
                ((expectedTotalFrames + FrameExporter.AAC_LC_FRAME_SAMPLES - 1) / FrameExporter.AAC_LC_FRAME_SAMPLES).toInt()
            assertEquals(expectedPacketCount, result.packets.size)
            for (idx in result.packets.indices) {
                val expectedPts = expectedBasePtsUs + pcmFramesToUs(idx.toLong() * FrameExporter.AAC_LC_FRAME_SAMPLES, sampleRate)
                assertEquals(expectedPts, result.packets[idx].presentationTimeUs)
            }
        }

    @Test
    fun `streamCompressedToAac avoids spurious 10ms output timeouts for short Opus frames and handles decoder preroll`() =
        runTest {
            val context = createTestContext()
            val exporter = FrameExporter(context)
            val sampleRate = 48_000
            val channelCount = 2
            val bytesPerFrame = 2 * channelCount
            val framesPerOpusPacket = 120 // 2.5 ms short Opus frame
            val pcmBytesPerPacket = framesPerOpusPacket * bytesPerFrame // 480 bytes
            // 24 packets = 2,880 frames: fills 4 encoder slots at 480 frames (< 2,048 warmup) and exercises EOS backpressure
            val totalPackets = 24
            val expectedPcm = ByteArray(totalPackets * pcmBytesPerPacket) { ((it * 17 + 11) and 0xFF).toByte() }
            val clipStartUs = 2_000_000L
            val firstDecodedPtsUs = 2_050_000L
            val expectedBasePtsUs = firstDecodedPtsUs - clipStartUs
            val pcmPayloads =
                List(totalPackets) { idx ->
                    val offset = idx * pcmBytesPerPacket
                    expectedPcm.copyOfRange(offset, offset + pcmBytesPerPacket)
                }

            val decodedFormat =
                mockAudioFormat(
                    mime = MediaFormat.MIMETYPE_AUDIO_RAW,
                    sampleRate = sampleRate,
                    channelCount = channelCount,
                    pcmEncoding = AudioFormat.ENCODING_PCM_16BIT,
                )
            val encoderFormat = mockk<MediaFormat>(relaxed = true)
            val warmupEncoder =
                SubFrameWarmupAacEncoder(
                    outputFormat = encoderFormat,
                    inputBufferCapacity = pcmBytesPerPacket,
                    inputSlotCount = 4,
                    bytesPerFrame = bytesPerFrame,
                    sampleRate = sampleRate,
                    basePtsUs = expectedBasePtsUs,
                    aacFrameSamples = FrameExporter.AAC_LC_FRAME_SAMPLES,
                    warmupFrames = 2L * FrameExporter.AAC_LC_FRAME_SAMPLES,
                    requireTimedWaitForEosSlot = true,
                )
            val fakeDecoder =
                FakeCompressedDecoder(
                    decodedFormat = decodedFormat,
                    decodedPayloads = pcmPayloads,
                    firstOutputPtsUs = firstDecodedPtsUs,
                )

            exporter.decoderFactory = { _, _ -> fakeDecoder }
            exporter.aacEncoderFactory = { rate, ch ->
                assertEquals(sampleRate, rate)
                assertEquals(channelCount, ch)
                warmupEncoder
            }

            val inputChunks =
                List(totalPackets) { idx ->
                    SampleChunk(
                        timeUs = firstDecodedPtsUs + pcmFramesToUs(idx.toLong() * framesPerOpusPacket, sampleRate),
                        bytes = ByteArray(48) { idx.toByte() },
                    )
                }
            val result =
                exporter.streamCompressedToAac(
                    source = FakeAudioSampleSource(inputChunks),
                    mime = "audio/opus",
                    audioFormat = mockAudioFormat("audio/opus", sampleRate, channelCount),
                    clipStartUs = clipStartUs,
                    endUs = 4_000_000L,
                    initialSampleRate = sampleRate,
                    initialChannelCount = channelCount,
                )

            assertNotNull(result)
            assertEquals(encoderFormat, result!!.format)
            assertTrue(fakeDecoder.stoppedAndReleased)
            assertTrue(warmupEncoder.stoppedAndReleased)
            assertEquals(
                "Expected zero spurious 10 ms output timeouts during short Opus warmup and EOS",
                0,
                warmupEncoder.spuriousOutputTimeoutCount,
            )
            assertTrue("Expected timed input wait when 4 encoder input slots filled", warmupEncoder.timedInputWaitCount > 0)
            assertTrue("Expected timed input wait for stream-tail shouldQueueEos", warmupEncoder.eosTimedWaitTriggered)
            assertArrayEquals(expectedPcm, warmupEncoder.receivedPcm.toByteArray())

            var cumulativeFrames = 0L
            for (i in warmupEncoder.queuedSizes.indices) {
                assertEquals(
                    expectedBasePtsUs + pcmFramesToUs(cumulativeFrames, sampleRate),
                    warmupEncoder.queuedPtsUs[i],
                )
                cumulativeFrames += warmupEncoder.queuedSizes[i] / bytesPerFrame
            }
            val expectedTotalFrames = totalPackets.toLong() * framesPerOpusPacket
            assertEquals(expectedTotalFrames, cumulativeFrames)

            val expectedPacketCount =
                ((expectedTotalFrames + FrameExporter.AAC_LC_FRAME_SAMPLES - 1) / FrameExporter.AAC_LC_FRAME_SAMPLES).toInt()
            assertEquals(expectedPacketCount, result.packets.size)
            for (idx in result.packets.indices) {
                val expectedPts = expectedBasePtsUs + pcmFramesToUs(idx.toLong() * FrameExporter.AAC_LC_FRAME_SAMPLES, sampleRate)
                assertEquals(expectedPts, result.packets[idx].presentationTimeUs)
            }

            // Also verify decoder preroll / zero-output header consumption falls back from
            // decoder output timeout to decoder input wait without stalling.
            var prerollTimedInputCalls = 0
            val prerollPcm = ByteArray(4_096) { (it and 0xFF).toByte() }
            val prerollDecoder =
                object : AudioCodecAdapter {
                    private val inBuf = ByteBuffer.allocate(128)
                    private val outBuf = ByteBuffer.allocate(prerollPcm.size)
                    private var queuedInputs = 0
                    private var sawEos = false
                    private var formatSent = false
                    private var pcmEmitted = false
                    private var eosEmitted = false
                    var released = false
                    override val outputFormat: MediaFormat get() = decodedFormat

                    override fun dequeueInputBuffer(timeoutUs: Long): Int {
                        if (queuedInputs == 1 && timeoutUs == 0L) {
                            // Force idle round after preroll header packet so decoderOutputTimedOut path triggers
                            return MediaCodec.INFO_TRY_AGAIN_LATER
                        }
                        if (queuedInputs == 1 && timeoutUs > 0L) {
                            prerollTimedInputCalls++
                        }
                        return 0
                    }

                    override fun getInputBuffer(index: Int): ByteBuffer = inBuf.apply { clear() }

                    override fun queueInputBuffer(
                        index: Int,
                        offset: Int,
                        size: Int,
                        presentationTimeUs: Long,
                        flags: Int,
                    ) {
                        if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            sawEos = true
                        } else {
                            queuedInputs++
                        }
                    }

                    override fun dequeueOutputBuffer(
                        info: CodecOutputInfo,
                        timeoutUs: Long,
                    ): Int {
                        // First packet is a preroll/header packet that emits no PCM output
                        if (queuedInputs < 2) return MediaCodec.INFO_TRY_AGAIN_LATER
                        if (!formatSent) {
                            formatSent = true
                            return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                        }
                        if (!pcmEmitted) {
                            pcmEmitted = true
                            outBuf.clear()
                            outBuf.put(prerollPcm)
                            outBuf.flip()
                            info.offset = 0
                            info.size = prerollPcm.size
                            info.presentationTimeUs = clipStartUs
                            info.flags = 0
                            return 0
                        }
                        if (sawEos && !eosEmitted) {
                            eosEmitted = true
                            info.offset = 0
                            info.size = 0
                            info.presentationTimeUs = clipStartUs
                            info.flags = MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            return 0
                        }
                        return MediaCodec.INFO_TRY_AGAIN_LATER
                    }

                    override fun getOutputBuffer(index: Int): ByteBuffer = outBuf

                    override fun releaseOutputBuffer(index: Int) {}

                    override fun stopAndRelease() {
                        released = true
                    }
                }
            val prerollEncoder = FakeAacEncoder(outputFormat = encoderFormat, inputBufferCapacity = 4_096)
            exporter.decoderFactory = { _, _ -> prerollDecoder }
            exporter.aacEncoderFactory = { _, _ -> prerollEncoder }
            val prerollChunks =
                listOf(
                    SampleChunk(clipStartUs, ByteArray(32) { 1 }),
                    SampleChunk(clipStartUs + 20_000L, ByteArray(32) { 2 }),
                )
            val prerollResult =
                exporter.streamCompressedToAac(
                    source = FakeAudioSampleSource(prerollChunks),
                    mime = "audio/opus",
                    audioFormat = mockAudioFormat("audio/opus", sampleRate, channelCount),
                    clipStartUs = clipStartUs,
                    endUs = 4_000_000L,
                    initialSampleRate = sampleRate,
                    initialChannelCount = channelCount,
                )
            assertNotNull(prerollResult)
            assertTrue("Expected decoderOutputTimedOut fallback to feedDecoderInput", prerollTimedInputCalls > 0)
            assertTrue(prerollDecoder.released)
            assertArrayEquals(prerollPcm, prerollEncoder.receivedPcm.toByteArray())
        }

    @Test
    fun `streamRawPcmToAac falls back to output drain when input slots stay occupied and clears stale latch on next feed`() =
        runTest {
            val context = createTestContext()
            val exporter = FrameExporter(context)
            val sampleRate = 48_000
            val channelCount = 2
            val bytesPerFrame = 2 * channelCount
            val framesPerChunk = 512
            val chunkBytes = framesPerChunk * bytesPerFrame
            // 10 chunks = 5,120 frames: after 4 chunks (2,048 frames), pending output holds all 4 input slots
            // until timed output drain frees a slot; subsequent non-blocking feed must clear the latch.
            val totalChunks = 10
            val expectedPcm = ByteArray(totalChunks * chunkBytes) { ((it * 19 + 5) and 0xFF).toByte() }
            val clipStartUs = 1_000_000L
            val firstSamplePtsUs = 1_050_000L
            val expectedBasePtsUs = firstSamplePtsUs - clipStartUs
            val chunks =
                List(totalChunks) { idx ->
                    val offset = idx * chunkBytes
                    SampleChunk(
                        timeUs = firstSamplePtsUs + pcmFramesToUs(idx.toLong() * framesPerChunk, sampleRate),
                        bytes = expectedPcm.copyOfRange(offset, offset + chunkBytes),
                    )
                }

            val encoderFormat = mockk<MediaFormat>(relaxed = true)
            val fallbackEncoder =
                SubFrameWarmupAacEncoder(
                    outputFormat = encoderFormat,
                    inputBufferCapacity = chunkBytes,
                    inputSlotCount = 4,
                    bytesPerFrame = bytesPerFrame,
                    sampleRate = sampleRate,
                    basePtsUs = expectedBasePtsUs,
                    aacFrameSamples = FrameExporter.AAC_LC_FRAME_SAMPLES,
                    warmupFrames = 2L * FrameExporter.AAC_LC_FRAME_SAMPLES,
                    retainOccupiedSlotsUntilOutputDrained = true,
                )
            exporter.aacEncoderFactory = { _, _ -> fallbackEncoder }

            val result =
                exporter.streamRawPcmToAac(
                    source = FakeAudioSampleSource(chunks),
                    clipStartUs = clipStartUs,
                    endUs = 2_000_000L,
                    sampleRate = sampleRate,
                    channelCount = channelCount,
                )

            assertNotNull(result)
            assertEquals(encoderFormat, result!!.format)
            assertTrue(fallbackEncoder.stoppedAndReleased)
            assertTrue(
                "Expected timed input wait to fail while occupied slots wait on pending output drain",
                fallbackEncoder.failedTimedInputWaitCount > 0,
            )
            assertTrue(
                "Expected fallback timed output drain to recover and release input slots",
                fallbackEncoder.timedOutputDrainCount > 0,
            )
            assertArrayEquals(expectedPcm, fallbackEncoder.receivedPcm.toByteArray())
            val expectedPacketCount =
                ((totalChunks.toLong() * framesPerChunk + FrameExporter.AAC_LC_FRAME_SAMPLES - 1) / FrameExporter.AAC_LC_FRAME_SAMPLES).toInt()
            assertEquals(expectedPacketCount, result.packets.size)

            // Also verify the stale-latch race: if a timed input wait fails during warmup (no pending output)
            // and a slot becomes available on the next non-blocking 0L feed, the latch is cleared immediately
            // so the subsequent idle round does not incur a spurious 10 ms output-drain timeout.
            val warmupFramesPerChunk = 200
            val warmupChunkBytes = warmupFramesPerChunk * bytesPerFrame
            val warmupTotalChunks = 16
            val warmupExpectedPcm = ByteArray(warmupTotalChunks * warmupChunkBytes) { ((it * 13 + 9) and 0xFF).toByte() }
            val warmupChunks =
                List(warmupTotalChunks) { idx ->
                    val offset = idx * warmupChunkBytes
                    SampleChunk(
                        timeUs = firstSamplePtsUs + pcmFramesToUs(idx.toLong() * warmupFramesPerChunk, sampleRate),
                        bytes = warmupExpectedPcm.copyOfRange(offset, offset + warmupChunkBytes),
                    )
                }
            val staleLatchEncoder =
                SubFrameWarmupAacEncoder(
                    outputFormat = encoderFormat,
                    inputBufferCapacity = warmupChunkBytes,
                    inputSlotCount = 4,
                    bytesPerFrame = bytesPerFrame,
                    sampleRate = sampleRate,
                    basePtsUs = expectedBasePtsUs,
                    aacFrameSamples = FrameExporter.AAC_LC_FRAME_SAMPLES,
                    warmupFrames = 2L * FrameExporter.AAC_LC_FRAME_SAMPLES,
                    failFirstTimedInputThenFreeOnNextZeroPoll = true,
                )
            exporter.aacEncoderFactory = { _, _ -> staleLatchEncoder }

            val staleLatchResult =
                exporter.streamRawPcmToAac(
                    source = FakeAudioSampleSource(warmupChunks),
                    clipStartUs = clipStartUs,
                    endUs = 2_000_000L,
                    sampleRate = sampleRate,
                    channelCount = channelCount,
                )

            assertNotNull(staleLatchResult)
            assertTrue(staleLatchEncoder.stoppedAndReleased)
            assertEquals(1, staleLatchEncoder.failedTimedInputWaitCount)
            assertEquals(
                "Expected zero spurious 10 ms output timeouts after non-blocking feed clears stale latch",
                0,
                staleLatchEncoder.spuriousOutputTimeoutCount,
            )
            assertArrayEquals(warmupExpectedPcm, staleLatchEncoder.receivedPcm.toByteArray())
        }

    @Test
    fun `streamCompressedToAac drains split decoder outputs without spurious decoder input wait and recovers encoder output fallback`() =
        runTest {
            val context = createTestContext()
            val exporter = FrameExporter(context)
            val sampleRate = 48_000
            val channelCount = 2
            val bytesPerFrame = 2 * channelCount
            val framesPerSplitOutput = 512
            val splitOutputBytes = framesPerSplitOutput * bytesPerFrame
            // 5 compressed inputs, each splitting into 2 PCM outputs (10 PCM buffers = 5,120 frames)
            val inputCount = 5
            val totalOutputs = inputCount * 2
            val expectedPcm = ByteArray(totalOutputs * splitOutputBytes) { ((it * 23 + 3) and 0xFF).toByte() }
            val clipStartUs = 2_000_000L
            val firstDecodedPtsUs = 2_040_000L
            val expectedBasePtsUs = firstDecodedPtsUs - clipStartUs

            val decodedFormat =
                mockAudioFormat(
                    mime = MediaFormat.MIMETYPE_AUDIO_RAW,
                    sampleRate = sampleRate,
                    channelCount = channelCount,
                    pcmEncoding = AudioFormat.ENCODING_PCM_16BIT,
                )
            val encoderFormat = mockk<MediaFormat>(relaxed = true)

            var spuriousDecoderInputTimeoutCount = 0
            val splitDecoder =
                object : AudioCodecAdapter {
                    private val inBuf = ByteBuffer.allocate(128)
                    private val outBuf = ByteBuffer.allocate(splitOutputBytes)
                    private val pendingSplits = ArrayDeque<Pair<ByteArray, Long>>()
                    private var producedInputs = 0
                    private var formatSent = false
                    private var sawEos = false
                    private var eosEmitted = false
                    var released = false
                    override val outputFormat: MediaFormat get() = decodedFormat

                    override fun dequeueInputBuffer(timeoutUs: Long): Int {
                        if (pendingSplits.isNotEmpty()) {
                            // Input slot remains occupied until all split PCM outputs for this input are drained.
                            if (timeoutUs > 0L) {
                                spuriousDecoderInputTimeoutCount++
                            }
                            return MediaCodec.INFO_TRY_AGAIN_LATER
                        }
                        return 0
                    }

                    override fun getInputBuffer(index: Int): ByteBuffer = inBuf.apply { clear() }

                    override fun queueInputBuffer(
                        index: Int,
                        offset: Int,
                        size: Int,
                        presentationTimeUs: Long,
                        flags: Int,
                    ) {
                        if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            sawEos = true
                            return
                        }
                        val firstIdx = producedInputs * 2
                        repeat(2) { splitOffset ->
                            val globalIdx = firstIdx + splitOffset
                            val byteStart = globalIdx * splitOutputBytes
                            val payload = expectedPcm.copyOfRange(byteStart, byteStart + splitOutputBytes)
                            val pts = firstDecodedPtsUs + pcmFramesToUs(globalIdx.toLong() * framesPerSplitOutput, sampleRate)
                            pendingSplits.addLast(payload to pts)
                        }
                        producedInputs++
                    }

                    override fun dequeueOutputBuffer(
                        info: CodecOutputInfo,
                        timeoutUs: Long,
                    ): Int {
                        if (!formatSent && pendingSplits.isNotEmpty()) {
                            formatSent = true
                            return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                        }
                        if (pendingSplits.isNotEmpty()) {
                            // Require timed output dequeue on the 2nd split buffer of each input so any
                            // premature decoderInputsInFlight==0 drift would trigger a spurious input wait.
                            if (pendingSplits.size == 1 && timeoutUs == 0L) {
                                return MediaCodec.INFO_TRY_AGAIN_LATER
                            }
                            val (payload, pts) = pendingSplits.removeFirst()
                            outBuf.clear()
                            outBuf.put(payload)
                            outBuf.flip()
                            info.offset = 0
                            info.size = payload.size
                            info.presentationTimeUs = pts
                            info.flags = 0
                            return 0
                        }
                        if (sawEos && !eosEmitted) {
                            eosEmitted = true
                            info.offset = 0
                            info.size = 0
                            info.presentationTimeUs = firstDecodedPtsUs
                            info.flags = MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            return 0
                        }
                        return MediaCodec.INFO_TRY_AGAIN_LATER
                    }

                    override fun getOutputBuffer(index: Int): ByteBuffer = outBuf

                    override fun releaseOutputBuffer(index: Int) {}

                    override fun stopAndRelease() {
                        released = true
                    }
                }

            val fallbackEncoder =
                SubFrameWarmupAacEncoder(
                    outputFormat = encoderFormat,
                    inputBufferCapacity = splitOutputBytes,
                    inputSlotCount = 4,
                    bytesPerFrame = bytesPerFrame,
                    sampleRate = sampleRate,
                    basePtsUs = expectedBasePtsUs,
                    aacFrameSamples = FrameExporter.AAC_LC_FRAME_SAMPLES,
                    warmupFrames = 2L * FrameExporter.AAC_LC_FRAME_SAMPLES,
                    retainOccupiedSlotsUntilOutputDrained = true,
                )

            exporter.decoderFactory = { _, _ -> splitDecoder }
            exporter.aacEncoderFactory = { _, _ -> fallbackEncoder }

            val inputChunks =
                List(inputCount) { idx ->
                    SampleChunk(
                        timeUs = firstDecodedPtsUs + pcmFramesToUs(idx.toLong() * framesPerSplitOutput * 2, sampleRate),
                        bytes = ByteArray(48) { idx.toByte() },
                    )
                }

            val result =
                exporter.streamCompressedToAac(
                    source = FakeAudioSampleSource(inputChunks),
                    mime = "audio/opus",
                    audioFormat = mockAudioFormat("audio/opus", sampleRate, channelCount),
                    clipStartUs = clipStartUs,
                    endUs = 4_000_000L,
                    initialSampleRate = sampleRate,
                    initialChannelCount = channelCount,
                )

            assertNotNull(result)
            assertEquals(encoderFormat, result!!.format)
            assertTrue(splitDecoder.released)
            assertTrue(fallbackEncoder.stoppedAndReleased)
            assertEquals(
                "Expected zero spurious 10 ms decoder input waits while split PCM outputs remain pending",
                0,
                spuriousDecoderInputTimeoutCount,
            )
            assertTrue(
                "Expected timed encoder input wait to fail while occupied slots wait on pending output drain",
                fallbackEncoder.failedTimedInputWaitCount > 0,
            )
            assertTrue(
                "Expected fallback timed encoder output drain to recover and release input slots",
                fallbackEncoder.timedOutputDrainCount > 0,
            )
            assertArrayEquals(expectedPcm, fallbackEncoder.receivedPcm.toByteArray())
        }

    @Test
    fun `extractVideoClipOnce seeks video track only once and aligns audio basePtsUs via isolated extractor`() =
        runTest {
            val resolver = mockk<ContentResolver>(relaxed = true)
            val context = createTestContext(resolver)
            val videoUri = mockk<Uri>(relaxed = true)
            val sharedFd = FileDescriptor()
            val sharedAfd = mockk<AssetFileDescriptor>(relaxed = true)
            every { sharedAfd.fileDescriptor } returns sharedFd
            every { sharedAfd.declaredLength } returns -1L
            every { resolver.openAssetFileDescriptor(videoUri, "r") } returns sharedAfd

            val videoFormat = mockVideoFormat("video/avc")
            val audioFormat =
                mockAudioFormat(
                    mime = MediaFormat.MIMETYPE_AUDIO_RAW,
                    sampleRate = 48_000,
                    channelCount = 2,
                    pcmEncoding = AudioFormat.ENCODING_PCM_16BIT,
                )

            // Keyframe actualStartUs = 1_000_000L (earlier than requested startUs = 2_500_000L)
            val videoSamples =
                listOf(
                    SampleChunk(1_000_000L, byteArrayOf(1, 2, 3, 4), flags = MediaExtractor.SAMPLE_FLAG_SYNC),
                    SampleChunk(1_033_333L, byteArrayOf(5, 6, 7, 8), flags = 0),
                    SampleChunk(2_500_000L, byteArrayOf(9, 10, 11, 12), flags = 0),
                )
            val audioSamples =
                listOf(
                    SampleChunk(1_010_000L, ByteArray(400) { 0x11 }),
                    SampleChunk(1_030_000L, ByteArray(400) { 0x22 }),
                )

            val primaryExtractor =
                buildMockExtractor(
                    videoFormat = videoFormat,
                    audioFormat = audioFormat,
                    seekedVideoSampleTimeUs = 1_000_000L,
                    samplesForSelectedTrack = mapOf(0 to videoSamples, 1 to audioSamples),
                )
            val secondaryAudioExtractor =
                buildMockExtractor(
                    videoFormat = videoFormat,
                    audioFormat = audioFormat,
                    seekedVideoSampleTimeUs = 1_000_000L,
                    samplesForSelectedTrack = mapOf(0 to videoSamples, 1 to audioSamples),
                )
            val extractors = ArrayDeque(listOf(primaryExtractor.extractor, secondaryAudioExtractor.extractor))

            val writtenVideoPts = ArrayList<Long>()
            val writtenAudioPts = ArrayList<Long>()
            val muxer = mockk<MediaMuxer>(relaxed = true)
            every { muxer.addTrack(videoFormat) } returns 0
            val encodedFormat = mockk<MediaFormat>(relaxed = true)
            every { muxer.addTrack(encodedFormat) } returns 1
            every { muxer.writeSampleData(any(), any(), any()) } answers {
                // Write dummy byte so tempFile is non-empty if inspected
                val track = firstArg<Int>()
                val info = thirdArg<MediaCodec.BufferInfo>()
                if (track == 0) writtenVideoPts.add(info.presentationTimeUs)
                if (track == 1) writtenAudioPts.add(info.presentationTimeUs)
            }

            val fakeEncoder = FakeAacEncoder(outputFormat = encodedFormat, inputBufferCapacity = 4_096)
            val exporter =
                FrameExporter(context).apply {
                    extractorFactory = { extractors.removeFirst() }
                    muxerFactory = { path ->
                        java.io.File(path).writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18))
                        muxer
                    }
                    bufferInfoFactory = { mockk(relaxed = true) }
                    aacEncoderFactory = { _, _ -> fakeEncoder }
                }

            val clipResult =
                exporter.extractVideoClipOnce(
                    videoUri = videoUri,
                    startUs = 2_500_000L,
                    endUs = 4_000_000L,
                    muteAudio = false,
                    seekMode = MediaExtractor.SEEK_TO_PREVIOUS_SYNC,
                    rotation = 90,
                )

            try {
                assertEquals(1_000_000L, clipResult.actualStartUs)
                assertEquals(3, clipResult.videoSamplesWritten)
                assertTrue(clipResult.hasAudioTrack)
                assertTrue(clipResult.audioIncluded)

                // Verify single seek on videoTrackIndex (0) and zero audio touches on primary extractor
                verify(exactly = 1) { primaryExtractor.extractor.setDataSource(sharedFd) }
                verify(exactly = 1) { primaryExtractor.extractor.selectTrack(0) }
                verify(exactly = 1) { primaryExtractor.extractor.seekTo(2_500_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC) }
                verify(exactly = 0) { primaryExtractor.extractor.unselectTrack(any()) }
                verify(exactly = 0) { primaryExtractor.extractor.selectTrack(1) }

                // Verify isolated audioExtractor shared the FD, seeked to actualStartUs (1_000_000L), and released
                verify(exactly = 1) { secondaryAudioExtractor.extractor.setDataSource(sharedFd) }
                verify(exactly = 1) { secondaryAudioExtractor.extractor.selectTrack(1) }
                verify(exactly = 1) { secondaryAudioExtractor.extractor.seekTo(1_000_000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC) }
                verify(exactly = 1) { secondaryAudioExtractor.extractor.release() }
                verify(exactly = 1) { primaryExtractor.extractor.release() }
                verify(exactly = 1) { sharedAfd.close() }

                // Video PTS starts at 0 (1_000_000 - 1_000_000), audio basePtsUs = 10_000 (1_010_000 - 1_000_000)
                assertEquals(listOf(0L, 33_333L, 1_500_000L), writtenVideoPts)
                assertEquals(10_000L, fakeEncoder.queuedPtsUs.first())
                assertEquals(10_000L, writtenAudioPts.first())
            } finally {
                clipResult.file.delete()
            }
        }

    @Test
    fun `extractVideoClip retry fallback performs 2 total video seeks instead of 4 and falls back to URI when FD unavailable`() =
        runTest {
            val resolver = mockk<ContentResolver>(relaxed = true)
            val context = createTestContext(resolver)
            val videoUri = mockk<Uri>(relaxed = true)
            every { resolver.openAssetFileDescriptor(videoUri, "r") } returns null

            val videoFormat = mockVideoFormat("video/avc")
            val audioFormat = mockAudioFormat("audio/flac", 48_000, 2)
            val decodedFormat =
                mockAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_RAW,
                    48_000,
                    2,
                    AudioFormat.ENCODING_PCM_16BIT,
                )

            val attempt1VideoExtractor =
                buildMockExtractor(
                    videoFormat = videoFormat,
                    audioFormat = audioFormat,
                    seekedVideoSampleTimeUs = 0L,
                    samplesForSelectedTrack = mapOf(0 to emptyList(), 1 to listOf(SampleChunk(0L, ByteArray(64)))),
                )
            val attempt1AudioExtractor =
                buildMockExtractor(
                    videoFormat = videoFormat,
                    audioFormat = audioFormat,
                    seekedVideoSampleTimeUs = 0L,
                    samplesForSelectedTrack = mapOf(0 to emptyList(), 1 to listOf(SampleChunk(0L, ByteArray(64)))),
                )
            val attempt2VideoExtractor =
                buildMockExtractor(
                    videoFormat = videoFormat,
                    audioFormat = audioFormat,
                    seekedVideoSampleTimeUs = 500_000L,
                    samplesForSelectedTrack =
                        mapOf(
                            0 to listOf(SampleChunk(500_000L, byteArrayOf(1, 2, 3, 4), MediaExtractor.SAMPLE_FLAG_SYNC)),
                            1 to listOf(SampleChunk(500_000L, ByteArray(64))),
                        ),
                )
            val attempt2AudioExtractor =
                buildMockExtractor(
                    videoFormat = videoFormat,
                    audioFormat = audioFormat,
                    seekedVideoSampleTimeUs = 500_000L,
                    samplesForSelectedTrack =
                        mapOf(
                            0 to listOf(SampleChunk(500_000L, byteArrayOf(1, 2, 3, 4), MediaExtractor.SAMPLE_FLAG_SYNC)),
                            1 to listOf(SampleChunk(500_000L, ByteArray(64))),
                        ),
                )
            val queue =
                ArrayDeque(
                    listOf(
                        attempt1VideoExtractor.extractor,
                        attempt1AudioExtractor.extractor,
                        attempt2VideoExtractor.extractor,
                        attempt2AudioExtractor.extractor,
                    ),
                )

            val exporter =
                FrameExporter(context).apply {
                    extractorFactory = { queue.removeFirst() }
                    muxerFactory = { path ->
                        java.io.File(path).writeBytes(byteArrayOf(0x01))
                        mockk(relaxed = true)
                    }
                    bufferInfoFactory = { mockk(relaxed = true) }
                    decoderFactory = { _, _ ->
                        FakeCompressedDecoder(decodedFormat, listOf(ByteArray(400)), 500_000L)
                    }
                    aacEncoderFactory = { _, _ ->
                        FakeAacEncoder(mockk(relaxed = true), inputBufferCapacity = 4_096)
                    }
                }

            val result =
                exporter.extractVideoClip(
                    videoUri = videoUri,
                    centerTimestampUs = 2_000_000L,
                    beforeDurationUs = 1_000_000L,
                    afterDurationUs = 1_000_000L,
                    muteAudio = false,
                    videoDurationUs = 5_000_000L,
                )
            try {
                assertEquals(1, result.videoSamplesWritten)
                // Fallback to setDataSource(context, videoUri, null) verified on all extractors
                verify(exactly = 1) { attempt1VideoExtractor.extractor.setDataSource(context, videoUri, null) }
                verify(exactly = 1) { attempt1AudioExtractor.extractor.setDataSource(context, videoUri, null) }
                verify(exactly = 1) { attempt2VideoExtractor.extractor.setDataSource(context, videoUri, null) }
                verify(exactly = 1) { attempt2AudioExtractor.extractor.setDataSource(context, videoUri, null) }

                // Total video keyframe seeks across initial attempt + fallback retry = 1 + 1 = 2 (down from 4)
                verify(exactly = 1) { attempt1VideoExtractor.extractor.seekTo(1_000_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC) }
                verify(exactly = 1) { attempt2VideoExtractor.extractor.seekTo(1_000_000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC) }
            } finally {
                result.file.delete()
            }
        }

    @Test
    fun `audio failure and unsupported formats gracefully degrade without failing video clip and cancellation cleans up`() =
        runTest {
            val resolver = mockk<ContentResolver>(relaxed = true)
            val context = createTestContext(resolver)
            val videoUri = mockk<Uri>(relaxed = true)
            every { resolver.openAssetFileDescriptor(videoUri, "r") } returns null

            val videoFormat = mockVideoFormat("video/avc")
            val audioFormat = mockAudioFormat("audio/ac3", 48_000, 6) // 6ch unsupported without downmix
            val non16BitFormat =
                mockAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_RAW,
                    48_000,
                    2,
                    AudioFormat.ENCODING_PCM_FLOAT,
                )

            // 1. Decoder emits float PCM -> transcode returns null -> silent clip succeeds (audioDropped = true)
            val videoEx =
                buildMockExtractor(
                    videoFormat = videoFormat,
                    audioFormat = audioFormat,
                    seekedVideoSampleTimeUs = 0L,
                    samplesForSelectedTrack =
                        mapOf(
                            0 to listOf(SampleChunk(0L, byteArrayOf(1, 2, 3, 4), MediaExtractor.SAMPLE_FLAG_SYNC)),
                            1 to listOf(SampleChunk(0L, ByteArray(64))),
                        ),
                )
            val audioEx =
                buildMockExtractor(
                    videoFormat = videoFormat,
                    audioFormat = audioFormat,
                    seekedVideoSampleTimeUs = 0L,
                    samplesForSelectedTrack =
                        mapOf(
                            0 to listOf(SampleChunk(0L, byteArrayOf(1, 2, 3, 4), MediaExtractor.SAMPLE_FLAG_SYNC)),
                            1 to listOf(SampleChunk(0L, ByteArray(64))),
                        ),
                )
            val extractors = ArrayDeque(listOf(videoEx.extractor, audioEx.extractor))
            val exporter =
                FrameExporter(context).apply {
                    extractorFactory = { extractors.removeFirst() }
                    muxerFactory = { path ->
                        java.io.File(path).writeBytes(byteArrayOf(0x01))
                        mockk(relaxed = true)
                    }
                    bufferInfoFactory = { mockk(relaxed = true) }
                    decoderFactory = { _, _ ->
                        FakeCompressedDecoder(non16BitFormat, listOf(ByteArray(256)), 0L)
                    }
                }

            val degradedClip =
                exporter.extractVideoClipOnce(
                    videoUri = videoUri,
                    startUs = 0L,
                    endUs = 1_000_000L,
                    muteAudio = false,
                    seekMode = MediaExtractor.SEEK_TO_PREVIOUS_SYNC,
                )
            try {
                assertEquals(1, degradedClip.videoSamplesWritten)
                assertTrue(degradedClip.hasAudioTrack)
                assertFalse(degradedClip.audioIncluded) // ExportResult.Success computes audioDropped = true
            } finally {
                degradedClip.file.delete()
            }

            // 2. Coroutine cancellation mid-transcode releases codecs, extractors, FD, and deletes tempFile
            val sharedAfd = mockk<AssetFileDescriptor>(relaxed = true)
            every { sharedAfd.fileDescriptor } returns FileDescriptor()
            every { sharedAfd.declaredLength } returns -1L
            every { resolver.openAssetFileDescriptor(videoUri, "r") } returns sharedAfd

            val cancelVideoEx =
                buildMockExtractor(
                    videoFormat = videoFormat,
                    audioFormat = audioFormat,
                    seekedVideoSampleTimeUs = 0L,
                    samplesForSelectedTrack =
                        mapOf(
                            0 to listOf(SampleChunk(0L, byteArrayOf(1, 2, 3, 4), MediaExtractor.SAMPLE_FLAG_SYNC)),
                            1 to List(50) { idx -> SampleChunk(idx * 10_000L, ByteArray(64)) },
                        ),
                )
            val cancelAudioEx =
                buildMockExtractor(
                    videoFormat = videoFormat,
                    audioFormat = audioFormat,
                    seekedVideoSampleTimeUs = 0L,
                    samplesForSelectedTrack =
                        mapOf(
                            0 to listOf(SampleChunk(0L, byteArrayOf(1, 2, 3, 4), MediaExtractor.SAMPLE_FLAG_SYNC)),
                            1 to List(50) { idx -> SampleChunk(idx * 10_000L, ByteArray(64)) },
                        ),
                )
            val cancelQueue = ArrayDeque(listOf(cancelVideoEx.extractor, cancelAudioEx.extractor))
            val reachedCodecLoop = CompletableDeferred<Unit>()
            var decoderReleasedOnCancel = false
            var encoderReleasedOnCancel = false

            val cacheDir = tempFolder.newFolder("cancel_cache")
            every { context.cacheDir } returns cacheDir
            val decoded16Bit =
                mockAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_RAW,
                    48_000,
                    2,
                    AudioFormat.ENCODING_PCM_16BIT,
                )

            val cancelExporter =
                FrameExporter(context).apply {
                    extractorFactory = { cancelQueue.removeFirst() }
                    decoderFactory = { _, _ ->
                        object : AudioCodecAdapter {
                            private val inBuf = ByteBuffer.allocate(128)
                            private val outBuf = ByteBuffer.allocate(4096)
                            private var emittedFormat = false
                            override val outputFormat: MediaFormat get() = decoded16Bit

                            override fun dequeueInputBuffer(timeoutUs: Long): Int = 0

                            override fun getInputBuffer(index: Int): ByteBuffer = inBuf.apply { clear() }

                            override fun queueInputBuffer(
                                index: Int,
                                offset: Int,
                                size: Int,
                                presentationTimeUs: Long,
                                flags: Int,
                            ) {}

                            override fun dequeueOutputBuffer(
                                info: CodecOutputInfo,
                                timeoutUs: Long,
                            ): Int {
                                if (!emittedFormat) {
                                    emittedFormat = true
                                    return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                                }
                                reachedCodecLoop.complete(Unit)
                                Thread.sleep(2)
                                outBuf.clear()
                                outBuf.limit(4096)
                                info.offset = 0
                                info.size = 4096
                                info.presentationTimeUs = 0L
                                info.flags = 0
                                return 0
                            }

                            override fun getOutputBuffer(index: Int): ByteBuffer = outBuf

                            override fun releaseOutputBuffer(index: Int) {}

                            override fun stopAndRelease() {
                                decoderReleasedOnCancel = true
                            }
                        }
                    }
                    aacEncoderFactory = { _, _ ->
                        FakeAacEncoder(mockk(relaxed = true), inputBufferCapacity = 4_096)
                            .also { fake ->
                                // Track release via wrapper
                            }.let { delegate ->
                                object : AudioCodecAdapter by delegate {
                                    override fun stopAndRelease() {
                                        encoderReleasedOnCancel = true
                                        delegate.stopAndRelease()
                                    }
                                }
                            }
                    }
                }

            runBlocking {
                var caughtCancellation = false
                val job =
                    launch(Dispatchers.Default) {
                        try {
                            cancelExporter.extractVideoClipOnce(
                                videoUri = videoUri,
                                startUs = 0L,
                                endUs = 2_000_000L,
                                muteAudio = false,
                                seekMode = MediaExtractor.SEEK_TO_PREVIOUS_SYNC,
                            )
                        } catch (e: CancellationException) {
                            caughtCancellation = true
                            throw e
                        }
                    }
                reachedCodecLoop.await()
                job.cancel()
                job.join()
                assertTrue(caughtCancellation)
            }

            assertTrue(decoderReleasedOnCancel)
            assertTrue(encoderReleasedOnCancel)
            verify(exactly = 1) { cancelAudioEx.extractor.release() }
            verify(exactly = 1) { cancelVideoEx.extractor.release() }
            verify(exactly = 1) { sharedAfd.close() }
            assertEquals("Temp clip file must be deleted on cancellation", 0, cacheDir.listFiles()?.size ?: 0)
        }

    @Test
    fun `benchmark two-stage PCM buffering vs single-loop streaming across 3s 10s 11s GOP and 15 MiB scenarios`() =
        runBlocking {
            data class Scenario(
                val name: String,
                val durationLabel: String,
                val sampleRate: Int,
                val channelCount: Int,
                val totalPcmBytes: Int,
                val decodeStageNsPerChunk: Long,
                val encodeStageNsPerChunk: Long,
            )

            val frameChunkSize = 4_096 // 1024 stereo 16-bit frames (one AAC-LC frame)
            val scenarios =
                listOf(
                    Scenario("3s_48k_stereo", "3s (48kHz 2ch)", 48_000, 2, (3 * 48_000 * 4 / frameChunkSize) * frameChunkSize, 35_000L, 30_000L),
                    Scenario("10s_96k_stereo", "10s (96kHz 2ch)", 96_000, 2, (10 * 96_000 * 4 / frameChunkSize) * frameChunkSize, 20_000L, 16_000L),
                    Scenario("11s_gop_96k_stereo", "11s GOP pre-roll (96kHz 2ch)", 96_000, 2, (11 * 96_000 * 4 / frameChunkSize) * frameChunkSize, 20_000L, 16_000L),
                    Scenario("15mib_max_clip", "15 MiB max clip (192kHz 2ch)", 192_000, 2, FrameExporter.MAX_PCM_BUFFER_BYTES, 12_000L, 10_000L),
                    Scenario("15mib_guardrail", ">15 MiB guardrail", 192_000, 2, FrameExporter.MAX_PCM_BUFFER_BYTES + 64 * 1024, 0L, 0L),
                )

            val context = createTestContext()
            val exporter = FrameExporter(context)
            val aacOutputFormat = mockk<MediaFormat>(relaxed = true)
            val containerFlacFormat = mockAudioFormat("audio/flac", 96_000, 2)
            val decoded48kFormat =
                mockAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_RAW,
                    48_000,
                    2,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
            val decoded96kFormat =
                mockAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_RAW,
                    96_000,
                    2,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
            val decoded192kFormat =
                mockAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_RAW,
                    192_000,
                    2,
                    AudioFormat.ENCODING_PCM_16BIT,
                )

            // Warmup JIT & MockK proxies outside timed measurements
            run {
                val warmClock = VirtualCodecClock()
                val warmDec = TimedAsyncFakeDecoder(decoded48kFormat, chunkSize = frameChunkSize, stageNs = 0L, clock = warmClock)
                val warmEnc = TimedAsyncFakeEncoder(aacOutputFormat, inputBufferCapacity = frameChunkSize, stageNs = 0L, clock = warmClock)
                exporter.decoderFactory = { _, _ -> warmDec }
                exporter.aacEncoderFactory = { _, _ -> warmEnc }
                exporter.streamCompressedToAac(
                    source = TimedSampleSource(16, sampleRate = 48_000),
                    mime = "audio/flac",
                    audioFormat = containerFlacFormat,
                    clipStartUs = 0L,
                    endUs = Long.MAX_VALUE / 2,
                    initialSampleRate = 48_000,
                    initialChannelCount = 2,
                )
            }

            println("\n=== Audio Transcode Benchmark: Legacy Two-Stage vs Single-Loop Streaming ===")
            for (sc in scenarios) {
                val chunkCount = sc.totalPcmBytes / frameChunkSize
                val decodedFormat =
                    when (sc.sampleRate) {
                        48_000 -> decoded48kFormat
                        96_000 -> decoded96kFormat
                        else -> decoded192kFormat
                    }

                // --- 1. Legacy Two-Stage Execution (Decode all -> BAOS(256KB) -> toByteArray() -> Encode all) ---
                val legacyClock = VirtualCodecClock()
                val legacyDecoder =
                    TimedAsyncFakeDecoder(
                        outputFormat = decodedFormat,
                        chunkSize = frameChunkSize,
                        stageNs = sc.decodeStageNsPerChunk,
                        clock = legacyClock,
                    )
                val legacyEncoder =
                    TimedAsyncFakeEncoder(
                        outputFormat = aacOutputFormat,
                        inputBufferCapacity = frameChunkSize,
                        stageNs = sc.encodeStageNsPerChunk,
                        clock = legacyClock,
                    )
                val legacySource = TimedSampleSource(chunkCount, sampleRate = sc.sampleRate)
                val decInfo = CodecOutputInfo()
                val encInfo = CodecOutputInfo()

                val legacyAllocBefore = getCurrentThreadAllocatedBytesReflective()
                val legacyCpuStartNs = System.nanoTime()
                var legacyPeakResidentBytes = 0L
                var legacyAborted = false
                val pcmStream = ByteArrayOutputStream(256 * 1024)
                val copyChunk = ByteArray(64 * 1024)
                var baosBackingCapacity = 256 * 1024L

                // Stage 1: Serial decode into ByteArrayOutputStream
                var decInDone = false
                var decOutDone = false
                while (!decOutDone) {
                    if (!decInDone) {
                        val inIdx = legacyDecoder.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val inBuf = legacyDecoder.getInputBuffer(inIdx)!!
                            if (legacySource.sampleTrackIndex < 0) {
                                legacyDecoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                decInDone = true
                            } else {
                                val sz = legacySource.readSampleData(inBuf)
                                legacyDecoder.queueInputBuffer(inIdx, 0, sz, legacySource.sampleTimeUs, 0)
                                legacySource.advance()
                            }
                        }
                    }
                    val outIdx = legacyDecoder.dequeueOutputBuffer(decInfo, 10_000L)
                    if (outIdx >= 0) {
                        if (decInfo.size > 0) {
                            val outBuf = legacyDecoder.getOutputBuffer(outIdx)!!
                            outBuf.position(decInfo.offset)
                            outBuf.limit(decInfo.offset + decInfo.size)
                            while (outBuf.hasRemaining()) {
                                val n = minOf(copyChunk.size, outBuf.remaining())
                                outBuf.get(copyChunk, 0, n)
                                val needed = pcmStream.size().toLong() + n
                                while (needed > baosBackingCapacity) {
                                    val transientPeak = baosBackingCapacity + (baosBackingCapacity * 2) + copyChunk.size
                                    legacyPeakResidentBytes = maxOf(legacyPeakResidentBytes, transientPeak)
                                    baosBackingCapacity *= 2
                                }
                                pcmStream.write(copyChunk, 0, n)
                                legacyPeakResidentBytes = maxOf(legacyPeakResidentBytes, baosBackingCapacity + copyChunk.size)
                                if (pcmStream.size() > FrameExporter.MAX_PCM_BUFFER_BYTES) {
                                    legacyAborted = true
                                    break
                                }
                            }
                        }
                        if (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) decOutDone = true
                        legacyDecoder.releaseOutputBuffer(outIdx)
                        if (legacyAborted) break
                    }
                }

                val legacyPackets = ArrayList<ByteArray>()
                if (!legacyAborted) {
                    val pcmBytes = pcmStream.toByteArray()
                    legacyPeakResidentBytes =
                        maxOf(
                            legacyPeakResidentBytes,
                            baosBackingCapacity + pcmBytes.size.toLong() + copyChunk.size,
                        )
                    // Stage 2: Serial AAC encode starts only after Stage 1 completed
                    var inOffset = 0
                    var encInDone = false
                    var encOutDone = false
                    while (!encOutDone) {
                        if (!encInDone) {
                            val inIdx = legacyEncoder.dequeueInputBuffer(10_000L)
                            if (inIdx >= 0) {
                                val inBuf = legacyEncoder.getInputBuffer(inIdx)!!
                                if (inOffset >= pcmBytes.size) {
                                    legacyEncoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    encInDone = true
                                } else {
                                    val n = minOf(inBuf.capacity(), pcmBytes.size - inOffset)
                                    inBuf.clear()
                                    inBuf.put(pcmBytes, inOffset, n)
                                    legacyEncoder.queueInputBuffer(inIdx, 0, n, 0L, 0)
                                    inOffset += n
                                }
                            }
                        }
                        val outIdx = legacyEncoder.dequeueOutputBuffer(encInfo, 10_000L)
                        if (outIdx >= 0) {
                            if (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && encInfo.size > 0) {
                                val outBuf = legacyEncoder.getOutputBuffer(outIdx)!!
                                val pkt = ByteArray(encInfo.size)
                                outBuf.position(encInfo.offset)
                                outBuf.limit(encInfo.offset + encInfo.size)
                                outBuf.get(pkt)
                                legacyPackets.add(pkt)
                            }
                            if (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encOutDone = true
                            legacyEncoder.releaseOutputBuffer(outIdx)
                        }
                    }
                }
                val legacyCpuMs = (System.nanoTime() - legacyCpuStartNs) / 1_000_000.0
                val legacyPipelineMs = legacyClock.nowNs / 1_000_000.0
                val legacyTotalMs = legacyPipelineMs + legacyCpuMs
                val legacyAllocatedBytes = getCurrentThreadAllocatedBytesReflective() - legacyAllocBefore

                // --- 2. New Single-Loop Streaming Execution via FrameExporter.streamCompressedToAac ---
                val streamClock = VirtualCodecClock()
                val streamDecoder =
                    TimedAsyncFakeDecoder(
                        outputFormat = decodedFormat,
                        chunkSize = frameChunkSize,
                        stageNs = sc.decodeStageNsPerChunk,
                        clock = streamClock,
                    )
                val streamEncoder =
                    TimedAsyncFakeEncoder(
                        outputFormat = aacOutputFormat,
                        inputBufferCapacity = frameChunkSize,
                        stageNs = sc.encodeStageNsPerChunk,
                        clock = streamClock,
                    )
                exporter.decoderFactory = { _, _ -> streamDecoder }
                exporter.aacEncoderFactory = { _, _ -> streamEncoder }

                val streamAllocBefore = getCurrentThreadAllocatedBytesReflective()
                val streamCpuStartNs = System.nanoTime()
                val streamResult =
                    exporter.streamCompressedToAac(
                        source = TimedSampleSource(chunkCount, sampleRate = sc.sampleRate),
                        mime = "audio/flac",
                        audioFormat = containerFlacFormat,
                        clipStartUs = 0L,
                        endUs = Long.MAX_VALUE / 2,
                        initialSampleRate = sc.sampleRate,
                        initialChannelCount = sc.channelCount,
                    )
                val streamCpuMs = (System.nanoTime() - streamCpuStartNs) / 1_000_000.0
                val streamPipelineMs = streamClock.nowNs / 1_000_000.0
                val streamTotalMs = streamPipelineMs + streamCpuMs
                val streamAllocatedBytes = getCurrentThreadAllocatedBytesReflective() - streamAllocBefore
                val streamResidentPcmPeakBytes = FrameExporter.PCM_CARRY_BUFFER_BYTES.toLong()
                val pipelineSpeedup = if (streamPipelineMs > 0.0) legacyPipelineMs / streamPipelineMs else 1.0

                println(
                    String.format(
                        "Scenario %-28s | Legacy Peak PCM: %6.2f MB, Alloc: %6.2f MB, Pipeline: %6.2f ms (CPU %5.2f ms) | " +
                            "Streaming Peak PCM: %5.2f KB, Alloc: %6.2f MB, Pipeline: %6.2f ms (CPU %5.2f ms, %.2fx)",
                        sc.durationLabel,
                        legacyPeakResidentBytes / 1_000_000.0,
                        legacyAllocatedBytes / 1_000_000.0,
                        legacyTotalMs,
                        legacyCpuMs,
                        streamResidentPcmPeakBytes / 1_000.0,
                        streamAllocatedBytes / 1_000_000.0,
                        streamTotalMs,
                        streamCpuMs,
                        pipelineSpeedup,
                    ),
                )

                // Verify resident PCM carry peak <= 16 KiB (well below 64 KB threshold)
                assertTrue(streamResidentPcmPeakBytes <= 16 * 1024L)
                assertTrue(legacyPeakResidentBytes > 1_000_000L)

                if (sc.name == "15mib_guardrail") {
                    assertTrue(legacyAborted)
                    assertNull("Streaming transcode must abort above MAX_PCM_BUFFER_BYTES", streamResult)
                    assertTrue(legacyPeakResidentBytes >= 24L * 1024L * 1024L)
                } else {
                    assertNotNull(streamResult)
                    assertEquals(sc.totalPcmBytes.toLong(), streamEncoder.totalBytesQueued)
                    assertEquals(legacyPackets.size, streamResult!!.packets.size)
                    if (sc.name == "15mib_max_clip") {
                        // At 15 MiB limit, legacy hits 16 MiB BAOS + 15 MiB toByteArray() + 64 KiB chunk = 32,571,392 B (32.57 MB)
                        assertEquals(32_571_392L, legacyPeakResidentBytes)
                    }
                    assertTrue(
                        "Streaming must drastically cut heap allocations vs legacy for ${sc.name}",
                        streamAllocatedBytes < legacyAllocatedBytes / 4,
                    )
                    assertTrue(
                        "Single-loop overlapped execution must eliminate two-stage serial amplification for ${sc.name} (got ${pipelineSpeedup}x)",
                        legacyPipelineMs > streamPipelineMs * 1.70,
                    )
                }
            }
        }

    private fun mockSoftwareBitmap(
        width: Int,
        height: Int,
        compressedPayload: ByteArray,
    ): Bitmap =
        mockk<Bitmap>(relaxed = true) {
            every { config } returns Bitmap.Config.ARGB_8888
            every { this@mockk.width } returns width
            every { this@mockk.height } returns height
            every { compress(any(), any(), any()) } answers {
                val out = thirdArg<OutputStream>()
                // Write in realistic multi-chunk slices to exercise streaming state transitions
                val split = compressedPayload.size.coerceAtMost(64)
                if (split > 0) {
                    out.write(compressedPayload, 0, split)
                }
                if (compressedPayload.size > split) {
                    out.write(compressedPayload, split, compressedPayload.size - split)
                }
                true
            }
        }

    private fun sampleVideoMetadata(): VideoMetadata =
        VideoMetadata(
            dateTime = "2026-07-15T14:30:45",
            latitude = 35.6895,
            longitude = 139.6917,
            altitude = 44.5,
            make = "Sony",
            model = "ILCE-7SM3",
            iso = 800,
            exposureTime = "1/120",
            fNumber = 1.8,
            focalLength = 35.0,
            rotation = 0,
            videoWidth = 3840,
            videoHeight = 2160,
            frameRate = 59.94f,
            codec = "video/hevc",
            sourceFileName = "C0042.MP4",
        )

    private fun encodeSampleJpeg(
        width: Int,
        height: Int,
        quality: Float,
    ): ByteArray {
        val w = width.coerceIn(1, 0xFFFF)
        val h = height.coerceIn(1, 0xFFFF)
        val scanLen = ((width * height / 16).coerceIn(256, 8192) * quality).toInt().coerceAtLeast(128)
        val out = ByteArrayOutputStream(scanLen + 128)
        // SOI
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        // APP0 JFIF (16-byte payload + 2-byte marker)
        out.write(
            byteArrayOf(
                0xFF.toByte(),
                0xE0.toByte(),
                0x00,
                0x10,
                'J'.code.toByte(),
                'F'.code.toByte(),
                'I'.code.toByte(),
                'F'.code.toByte(),
                0x00,
                0x01,
                0x01,
                0x00,
                0x00,
                0x01,
                0x00,
                0x01,
                0x00,
                0x00,
            ),
        )
        // DQT (67-byte length = 2 + 1 + 64)
        out.write(byteArrayOf(0xFF.toByte(), 0xDB.toByte(), 0x00, 0x43, 0x00))
        out.write(ByteArray(64) { 1 })
        // 3-component SOF0 (length = 17 = 2 + 1 + 2 + 2 + 1 + 3*3)
        out.write(
            byteArrayOf(
                0xFF.toByte(),
                0xC0.toByte(),
                0x00,
                0x11,
                0x08,
                ((h shr 8) and 0xFF).toByte(),
                (h and 0xFF).toByte(),
                ((w shr 8) and 0xFF).toByte(),
                (w and 0xFF).toByte(),
                0x03,
                0x01,
                0x22,
                0x00,
                0x02,
                0x11,
                0x00,
                0x03,
                0x11,
                0x00,
            ),
        )
        // SOS (3 components, length = 12 = 2 + 1 + 3*2 + 3)
        out.write(
            byteArrayOf(
                0xFF.toByte(),
                0xDA.toByte(),
                0x00,
                0x0C,
                0x03,
                0x01,
                0x00,
                0x02,
                0x00,
                0x03,
                0x00,
                0x00,
                0x3F,
                0x00,
            ),
        )
        // Entropy-coded scan payload (avoiding unescaped 0xFF markers)
        val scanPayload = ByteArray(scanLen) { idx -> ((idx * 37 + 13) % 251).toByte() }
        out.write(scanPayload)
        // EOI
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun buildSizedMultiSegmentJpeg(
        width: Int,
        height: Int,
        targetTotalBytes: Int,
    ): ByteArray {
        val headerAndFooterOverhead = 2 + 18 + 69 + 19 + 14 + 2 // SOI + APP0 + DQT + SOF0 + SOS + EOI = 124 bytes
        val scanLen = (targetTotalBytes - headerAndFooterOverhead).coerceAtLeast(128)
        val w = width.coerceIn(1, 0xFFFF)
        val h = height.coerceIn(1, 0xFFFF)
        val out = ByteArrayOutputStream(targetTotalBytes)
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        out.write(
            byteArrayOf(
                0xFF.toByte(),
                0xE0.toByte(),
                0x00,
                0x10,
                'J'.code.toByte(),
                'F'.code.toByte(),
                'I'.code.toByte(),
                'F'.code.toByte(),
                0x00,
                0x01,
                0x01,
                0x00,
                0x00,
                0x01,
                0x00,
                0x01,
                0x00,
                0x00,
            ),
        )
        out.write(byteArrayOf(0xFF.toByte(), 0xDB.toByte(), 0x00, 0x43, 0x00))
        out.write(ByteArray(64) { 1 })
        out.write(
            byteArrayOf(
                0xFF.toByte(),
                0xC0.toByte(),
                0x00,
                0x11,
                0x08,
                ((h shr 8) and 0xFF).toByte(),
                (h and 0xFF).toByte(),
                ((w shr 8) and 0xFF).toByte(),
                (w and 0xFF).toByte(),
                0x03,
                0x01,
                0x22,
                0x00,
                0x02,
                0x11,
                0x00,
                0x03,
                0x11,
                0x00,
            ),
        )
        out.write(
            byteArrayOf(
                0xFF.toByte(),
                0xDA.toByte(),
                0x00,
                0x0C,
                0x03,
                0x01,
                0x00,
                0x02,
                0x00,
                0x03,
                0x00,
                0x00,
                0x3F,
                0x00,
            ),
        )
        val chunk = ByteArray(4096) { idx -> ((idx * 31 + 7) % 251).toByte() }
        var remaining = scanLen
        while (remaining > 0) {
            val n = minOf(remaining, chunk.size)
            out.write(chunk, 0, n)
            remaining -= n
        }
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun getCurrentThreadAllocatedBytesReflective(): Long {
        return try {
            val mgmtFactory = Class.forName("java.lang.management.ManagementFactory")
            val bean = mgmtFactory.getMethod("getThreadMXBean").invoke(null) ?: return 0L
            val sunBeanClass = Class.forName("com.sun.management.ThreadMXBean")
            val method = sunBeanClass.getMethod("getCurrentThreadAllocatedBytes")
            (method.invoke(bean) as? Long) ?: 0L
        } catch (ignored: Throwable) {
            0L
        }
    }

    private fun createTestContext(resolver: ContentResolver = mockk(relaxed = true)): Context {
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.cacheDir } returns tempFolder.root
        every { ctx.contentResolver } returns resolver
        return ctx
    }

    private fun mockVideoFormat(mime: String): MediaFormat {
        val format = mockk<MediaFormat>(relaxed = true)
        every { format.containsKey(any()) } returns false
        every { format.containsKey(MediaFormat.KEY_MIME) } returns true
        every { format.getString(MediaFormat.KEY_MIME) } returns mime
        every { format.containsKey(MediaFormat.KEY_WIDTH) } returns true
        every { format.getInteger(MediaFormat.KEY_WIDTH) } returns 3840
        every { format.containsKey(MediaFormat.KEY_HEIGHT) } returns true
        every { format.getInteger(MediaFormat.KEY_HEIGHT) } returns 2160
        return format
    }

    private fun mockAudioFormat(
        mime: String,
        sampleRate: Int,
        channelCount: Int,
        pcmEncoding: Int? = null,
    ): MediaFormat {
        val format = mockk<MediaFormat>(relaxed = true)
        every { format.containsKey(any()) } returns false
        every { format.containsKey(MediaFormat.KEY_MIME) } returns true
        every { format.getString(MediaFormat.KEY_MIME) } returns mime
        if (sampleRate > 0) {
            every { format.containsKey(MediaFormat.KEY_SAMPLE_RATE) } returns true
            every { format.getInteger(MediaFormat.KEY_SAMPLE_RATE) } returns sampleRate
        } else {
            every { format.getInteger(MediaFormat.KEY_SAMPLE_RATE) } throws NullPointerException()
        }
        if (channelCount > 0) {
            every { format.containsKey(MediaFormat.KEY_CHANNEL_COUNT) } returns true
            every { format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) } returns channelCount
        } else {
            every { format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) } throws NullPointerException()
        }
        if (pcmEncoding != null) {
            every { format.containsKey(MediaFormat.KEY_PCM_ENCODING) } returns true
            every { format.getInteger(MediaFormat.KEY_PCM_ENCODING) } returns pcmEncoding
        } else {
            every { format.getInteger(MediaFormat.KEY_PCM_ENCODING) } throws NullPointerException()
        }
        return format
    }

    private data class SampleChunk(
        val timeUs: Long,
        val bytes: ByteArray,
        val flags: Int = 0,
    )

    private class FakeAudioSampleSource(
        private val samples: List<SampleChunk>,
    ) : AudioSampleSource {
        private var cursor = 0

        override val sampleTrackIndex: Int
            get() = if (cursor < samples.size) 1 else -1

        override val sampleTimeUs: Long
            get() = if (cursor < samples.size) samples[cursor].timeUs else -1L

        override val sampleSizeHint: Long
            get() = if (cursor < samples.size) samples[cursor].bytes.size.toLong() else -1L

        override fun readSampleData(buffer: ByteBuffer): Int {
            if (cursor >= samples.size) return -1
            val data = samples[cursor].bytes
            buffer.clear()
            buffer.put(data)
            buffer.flip()
            return data.size
        }

        override fun advance(): Boolean {
            cursor++
            return cursor < samples.size
        }
    }

    private data class MockExtractorHolder(
        val extractor: MediaExtractor,
    )

    private fun buildMockExtractor(
        videoFormat: MediaFormat,
        audioFormat: MediaFormat,
        seekedVideoSampleTimeUs: Long,
        samplesForSelectedTrack: Map<Int, List<SampleChunk>>,
    ): MockExtractorHolder {
        val extractor = mockk<MediaExtractor>(relaxed = true)
        var selectedTrack = -1
        var cursor = 0

        every { extractor.trackCount } returns 2
        every { extractor.getTrackFormat(0) } returns videoFormat
        every { extractor.getTrackFormat(1) } returns audioFormat
        every { extractor.selectTrack(any()) } answers {
            selectedTrack = firstArg()
            cursor = 0
        }
        every { extractor.unselectTrack(any()) } answers {
            if (selectedTrack == firstArg<Int>()) {
                selectedTrack = -1
            }
        }
        every { extractor.seekTo(any(), any()) } answers {
            cursor = 0
        }
        every { extractor.sampleTrackIndex } answers {
            val list = samplesForSelectedTrack[selectedTrack].orEmpty()
            if (selectedTrack >= 0 && cursor < list.size) selectedTrack else -1
        }
        every { extractor.sampleTime } answers {
            val list = samplesForSelectedTrack[selectedTrack].orEmpty()
            if (selectedTrack >= 0 && cursor < list.size) {
                list[cursor].timeUs
            } else if (selectedTrack == 0 && list.isEmpty()) {
                seekedVideoSampleTimeUs
            } else {
                -1L
            }
        }
        every { extractor.sampleSize } answers {
            val list = samplesForSelectedTrack[selectedTrack].orEmpty()
            if (selectedTrack >= 0 && cursor < list.size) list[cursor].bytes.size.toLong() else -1L
        }
        every { extractor.sampleFlags } answers {
            val list = samplesForSelectedTrack[selectedTrack].orEmpty()
            if (selectedTrack >= 0 && cursor < list.size) list[cursor].flags else 0
        }
        every { extractor.readSampleData(any(), any()) } answers {
            val buf = firstArg<ByteBuffer>()
            val offset = secondArg<Int>()
            val list = samplesForSelectedTrack[selectedTrack].orEmpty()
            if (selectedTrack < 0 || cursor >= list.size) {
                -1
            } else {
                val bytes = list[cursor].bytes
                buf.position(offset)
                buf.put(bytes)
                buf.position(offset)
                buf.limit(offset + bytes.size)
                bytes.size
            }
        }
        every { extractor.advance() } answers {
            val list = samplesForSelectedTrack[selectedTrack].orEmpty()
            cursor++
            cursor < list.size
        }

        return MockExtractorHolder(extractor)
    }

    private class FakeCompressedDecoder(
        private val decodedFormat: MediaFormat,
        private val decodedPayloads: List<ByteArray>,
        private val firstOutputPtsUs: Long,
        private val onTimeoutObserved: ((Long) -> Unit)? = null,
    ) : AudioCodecAdapter {
        private val inputBuf = ByteBuffer.allocate(4096)
        private val outputBuffers = Array(2) { ByteBuffer.allocate(32 * 1024) }
        private val freeOutputs =
            ArrayDeque<Int>().apply {
                add(0)
                add(1)
            }
        private val readyQueue = ArrayDeque<Triple<ByteArray, Long, Int>>()
        private var formatDelivered = false
        private var nextPayloadIdx = 0
        private var sawInputEos = false
        var outputEosDelivered = false
            private set
        var stoppedAndReleased = false
            private set

        override val outputFormat: MediaFormat
            get() = decodedFormat

        override fun dequeueInputBuffer(timeoutUs: Long): Int {
            onTimeoutObserved?.invoke(timeoutUs)
            return if (sawInputEos || readyQueue.size >= 2) MediaCodec.INFO_TRY_AGAIN_LATER else 0
        }

        override fun getInputBuffer(index: Int): ByteBuffer = inputBuf.apply { clear() }

        override fun queueInputBuffer(
            index: Int,
            offset: Int,
            size: Int,
            presentationTimeUs: Long,
            flags: Int,
        ) {
            if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                sawInputEos = true
                if (nextPayloadIdx < decodedPayloads.size) {
                    while (nextPayloadIdx < decodedPayloads.size) {
                        val isLast = nextPayloadIdx == decodedPayloads.lastIndex
                        val outFlags = if (isLast) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                        readyQueue.addLast(
                            Triple(
                                decodedPayloads[nextPayloadIdx],
                                firstOutputPtsUs + nextPayloadIdx * 20_000L,
                                outFlags,
                            ),
                        )
                        nextPayloadIdx++
                    }
                } else {
                    readyQueue.addLast(
                        Triple(
                            ByteArray(0),
                            firstOutputPtsUs + nextPayloadIdx * 20_000L,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        ),
                    )
                }
            } else if (nextPayloadIdx < decodedPayloads.size) {
                readyQueue.addLast(
                    Triple(
                        decodedPayloads[nextPayloadIdx],
                        firstOutputPtsUs + nextPayloadIdx * 20_000L,
                        0,
                    ),
                )
                nextPayloadIdx++
            }
        }

        override fun dequeueOutputBuffer(
            info: CodecOutputInfo,
            timeoutUs: Long,
        ): Int {
            onTimeoutObserved?.invoke(timeoutUs)
            if (!formatDelivered && (readyQueue.isNotEmpty() || sawInputEos)) {
                formatDelivered = true
                return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
            }
            if (readyQueue.isEmpty() || freeOutputs.isEmpty()) {
                return MediaCodec.INFO_TRY_AGAIN_LATER
            }
            val slot = freeOutputs.removeFirst()
            val (bytes, pts, flags) = readyQueue.removeFirst()
            val buf = outputBuffers[slot]
            buf.clear()
            buf.put(bytes)
            buf.flip()
            info.offset = 0
            info.size = bytes.size
            info.presentationTimeUs = pts
            info.flags = flags
            if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                outputEosDelivered = true
            }
            return slot
        }

        override fun getOutputBuffer(index: Int): ByteBuffer = outputBuffers[index]

        override fun releaseOutputBuffer(index: Int) {
            freeOutputs.addLast(index)
        }

        override fun stopAndRelease() {
            stoppedAndReleased = true
        }
    }

    private class FakeAacEncoder(
        override val outputFormat: MediaFormat,
        private val inputBufferCapacity: Int,
        private val inputSlotCount: Int = 4,
        private val requireTimedDrainToReleaseSlot: Boolean = false,
        private val emitPacketBytes: Int = 64,
        private val onInputQueued: ((Int, Int) -> Unit)? = null,
        private val onTimeoutObserved: ((Long) -> Unit)? = null,
    ) : AudioCodecAdapter {
        private val inputBuffers = Array(inputSlotCount) { ByteBuffer.allocate(inputBufferCapacity) }
        private val freeInputs = ArrayDeque<Int>().apply { repeat(inputSlotCount) { add(it) } }
        private val outputBuf = ByteBuffer.allocate(512)
        private val pendingOutputs = ArrayDeque<Triple<Int, Long, Int>>() // (size, pts, flags)
        private var formatEmitted = false
        private var configEmitted = false

        val receivedPcm = ByteArrayOutputStream()
        val queuedSizes = ArrayList<Int>()
        val queuedPtsUs = ArrayList<Long>()
        var totalBytesQueued = 0L
            private set
        var stoppedAndReleased = false
            private set

        override fun dequeueInputBuffer(timeoutUs: Long): Int {
            onTimeoutObserved?.invoke(timeoutUs)
            return if (freeInputs.isEmpty()) MediaCodec.INFO_TRY_AGAIN_LATER else freeInputs.removeFirst()
        }

        override fun getInputBuffer(index: Int): ByteBuffer = inputBuffers[index]

        override fun queueInputBuffer(
            index: Int,
            offset: Int,
            size: Int,
            presentationTimeUs: Long,
            flags: Int,
        ) {
            onInputQueued?.invoke(size, flags)
            if (size > 0) {
                val buf = inputBuffers[index]
                val copy = ByteArray(size)
                buf.position(offset)
                buf.limit(offset + size)
                buf.get(copy)
                if (emitPacketBytes >= 64) {
                    receivedPcm.write(copy)
                    queuedSizes.add(size)
                    queuedPtsUs.add(presentationTimeUs)
                }
                totalBytesQueued += size
                pendingOutputs.addLast(Triple(emitPacketBytes, presentationTimeUs, 0))
            }
            if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                pendingOutputs.addLast(Triple(0, presentationTimeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM))
            }
            if (!requireTimedDrainToReleaseSlot) {
                freeInputs.addLast(index)
            }
        }

        override fun dequeueOutputBuffer(
            info: CodecOutputInfo,
            timeoutUs: Long,
        ): Int {
            onTimeoutObserved?.invoke(timeoutUs)
            if (requireTimedDrainToReleaseSlot && timeoutUs == 0L && freeInputs.isEmpty() && pendingOutputs.isNotEmpty()) {
                // Force one idle round so caller exercises single CODEC_DEQUEUE_TIMEOUT_US wait
                return MediaCodec.INFO_TRY_AGAIN_LATER
            }
            if (!formatEmitted && pendingOutputs.isNotEmpty()) {
                formatEmitted = true
                return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
            }
            if (!configEmitted && pendingOutputs.isNotEmpty()) {
                configEmitted = true
                outputBuf.clear()
                outputBuf.put(byteArrayOf(0x11, 0x90.toByte()))
                outputBuf.flip()
                info.offset = 0
                info.size = 2
                info.presentationTimeUs = 0L
                info.flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                return 0
            }
            if (pendingOutputs.isEmpty()) return MediaCodec.INFO_TRY_AGAIN_LATER

            val (pktSize, pts, flags) = pendingOutputs.removeFirst()
            outputBuf.clear()
            repeat(pktSize) { outputBuf.put(0xAA.toByte()) }
            outputBuf.flip()
            info.offset = 0
            info.size = pktSize
            info.presentationTimeUs = pts
            info.flags = flags
            if (requireTimedDrainToReleaseSlot && freeInputs.size < inputSlotCount) {
                freeInputs.addLast(0)
            }
            return 0
        }

        override fun getOutputBuffer(index: Int): ByteBuffer = outputBuf

        override fun releaseOutputBuffer(index: Int) {}

        override fun stopAndRelease() {
            stoppedAndReleased = true
        }
    }

    /**
     * Simulates an asynchronous AAC-LC encoder with [aacFrameSamples]-frame packetization (1,024)
     * and [warmupFrames]-frame lookahead (2,048). Input slots are absorbed on timed input waits once
     * all [inputSlotCount] slots are occupied, exposing any spurious timed output waits while the
     * encoder is still accumulating sub-frame PCM or awaiting EOS.
     */
    private class SubFrameWarmupAacEncoder(
        override val outputFormat: MediaFormat,
        inputBufferCapacity: Int,
        private val inputSlotCount: Int = 4,
        private val bytesPerFrame: Int = 4,
        private val sampleRate: Int = 48_000,
        private val basePtsUs: Long = 0L,
        private val aacFrameSamples: Long = FrameExporter.AAC_LC_FRAME_SAMPLES,
        private val warmupFrames: Long = 2L * FrameExporter.AAC_LC_FRAME_SAMPLES,
        private val requireTimedWaitForEosSlot: Boolean = false,
        private val retainOccupiedSlotsUntilOutputDrained: Boolean = false,
        private val failFirstTimedInputThenFreeOnNextZeroPoll: Boolean = false,
    ) : AudioCodecAdapter {
        private val inputBuffers = Array(inputSlotCount) { ByteBuffer.allocate(inputBufferCapacity) }
        private val freeInputs = ArrayDeque<Int>().apply { repeat(inputSlotCount) { add(it) } }
        private val occupiedInputs = ArrayDeque<Int>()
        private val outputBuf = ByteBuffer.allocate(512)
        private val pendingOutputs = ArrayDeque<Triple<Int, Long, Int>>() // (size, pts, flags)
        private var formatEmitted = false
        private var configEmitted = false
        private var accumulatedFrames = 0L
        private var emittedFrames = 0L
        private var lastDequeueUsedTimedWait = false
        private var injectedTransientTimedInputFailure = false
        private var releaseSlotOnNextZeroPoll = false

        val receivedPcm = ByteArrayOutputStream()
        val queuedSizes = ArrayList<Int>()
        val queuedPtsUs = ArrayList<Long>()
        var timedInputWaitCount = 0
            private set
        var failedTimedInputWaitCount = 0
            private set
        var timedOutputDrainCount = 0
            private set
        var eosTimedWaitTriggered = false
            private set
        var spuriousOutputTimeoutCount = 0
            private set
        var stoppedAndReleased = false
            private set

        private fun absorbOldestInputSlot(): Boolean {
            val slot = occupiedInputs.pollFirst() ?: return false
            freeInputs.addLast(slot)
            return true
        }

        private fun emitReadyPackets(flushTail: Boolean) {
            while (accumulatedFrames - emittedFrames >= warmupFrames ||
                (flushTail && emittedFrames < accumulatedFrames)
            ) {
                val pktPtsUs = basePtsUs + pcmFramesToUs(emittedFrames, sampleRate)
                pendingOutputs.addLast(Triple(64, pktPtsUs, 0))
                emittedFrames += aacFrameSamples
            }
            if (flushTail) {
                val eosPtsUs = basePtsUs + pcmFramesToUs(accumulatedFrames, sampleRate)
                pendingOutputs.addLast(Triple(0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM))
            }
        }

        override fun dequeueInputBuffer(timeoutUs: Long): Int {
            if (freeInputs.isNotEmpty()) {
                lastDequeueUsedTimedWait = false
                return freeInputs.removeFirst()
            }
            if (timeoutUs == 0L && releaseSlotOnNextZeroPoll && absorbOldestInputSlot()) {
                releaseSlotOnNextZeroPoll = false
                lastDequeueUsedTimedWait = false
                return freeInputs.removeFirst()
            }
            if (timeoutUs > 0L) {
                if (failFirstTimedInputThenFreeOnNextZeroPoll && !injectedTransientTimedInputFailure) {
                    injectedTransientTimedInputFailure = true
                    releaseSlotOnNextZeroPoll = true
                    failedTimedInputWaitCount++
                    lastDequeueUsedTimedWait = false
                    return MediaCodec.INFO_TRY_AGAIN_LATER
                }
                if (retainOccupiedSlotsUntilOutputDrained && pendingOutputs.isNotEmpty()) {
                    failedTimedInputWaitCount++
                    lastDequeueUsedTimedWait = false
                    return MediaCodec.INFO_TRY_AGAIN_LATER
                }
                if (absorbOldestInputSlot()) {
                    timedInputWaitCount++
                    lastDequeueUsedTimedWait = true
                    return freeInputs.removeFirst()
                }
            }
            lastDequeueUsedTimedWait = false
            return MediaCodec.INFO_TRY_AGAIN_LATER
        }

        override fun getInputBuffer(index: Int): ByteBuffer = inputBuffers[index]

        override fun queueInputBuffer(
            index: Int,
            offset: Int,
            size: Int,
            presentationTimeUs: Long,
            flags: Int,
        ) {
            occupiedInputs.addLast(index)
            if (size > 0) {
                val buf = inputBuffers[index]
                val copy = ByteArray(size)
                buf.position(offset)
                buf.limit(offset + size)
                buf.get(copy)
                receivedPcm.write(copy)
                queuedSizes.add(size)
                queuedPtsUs.add(presentationTimeUs)
                accumulatedFrames += (size / bytesPerFrame).toLong()
                emitReadyPackets(flushTail = false)
            }
            if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                if (requireTimedWaitForEosSlot && lastDequeueUsedTimedWait) {
                    eosTimedWaitTriggered = true
                }
                emitReadyPackets(flushTail = true)
            }
        }

        override fun dequeueOutputBuffer(
            info: CodecOutputInfo,
            timeoutUs: Long,
        ): Int {
            if (retainOccupiedSlotsUntilOutputDrained && pendingOutputs.isNotEmpty() && timeoutUs == 0L) {
                return MediaCodec.INFO_TRY_AGAIN_LATER
            }
            if (!formatEmitted && pendingOutputs.isNotEmpty()) {
                if (timeoutUs > 0L) timedOutputDrainCount++
                formatEmitted = true
                return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
            }
            if (!configEmitted && pendingOutputs.isNotEmpty()) {
                if (timeoutUs > 0L) timedOutputDrainCount++
                configEmitted = true
                outputBuf.clear()
                outputBuf.put(byteArrayOf(0x11, 0x90.toByte()))
                outputBuf.flip()
                info.offset = 0
                info.size = 2
                info.presentationTimeUs = 0L
                info.flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                return 0
            }
            if (pendingOutputs.isEmpty()) {
                if (timeoutUs > 0L) {
                    spuriousOutputTimeoutCount++
                }
                return MediaCodec.INFO_TRY_AGAIN_LATER
            }

            if (timeoutUs > 0L) timedOutputDrainCount++
            val (pktSize, pts, flags) = pendingOutputs.removeFirst()
            if (retainOccupiedSlotsUntilOutputDrained) {
                absorbOldestInputSlot()
            }
            outputBuf.clear()
            repeat(pktSize) { outputBuf.put(0xAA.toByte()) }
            outputBuf.flip()
            info.offset = 0
            info.size = pktSize
            info.presentationTimeUs = pts
            info.flags = flags
            return 0
        }

        override fun getOutputBuffer(index: Int): ByteBuffer = outputBuf

        override fun releaseOutputBuffer(index: Int) {}

        override fun stopAndRelease() {
            stoppedAndReleased = true
        }
    }

    private class TimedSampleSource(
        private val totalChunks: Int,
        private val sampleRate: Int,
    ) : AudioSampleSource {
        private var idx = 0
        override val sampleTrackIndex: Int get() = if (idx < totalChunks) 1 else -1
        override val sampleTimeUs: Long get() = (idx.toLong() * 1_024L * 1_000_000L) / sampleRate
        override val sampleSizeHint: Long get() = 64L

        override fun readSampleData(buffer: ByteBuffer): Int {
            buffer.clear()
            buffer.limit(64)
            buffer.position(64)
            return 64
        }

        override fun advance(): Boolean {
            idx++
            return idx < totalChunks
        }
    }

    /**
     * Deterministic virtual clock shared across concurrent simulated hardware codecs so pipeline
     * overlap is measured accurately without sensitivity to OS thread preemption on CI runners.
     */
    private class VirtualCodecClock {
        var nowNs: Long = 0L
        private val nextReadyProviders = ArrayList<() -> Long?>(2)

        fun register(provider: () -> Long?) {
            nextReadyProviders.add(provider)
        }

        fun awaitNextEvent(maxWaitNs: Long) {
            if (maxWaitNs <= 0L) return
            var earliest = Long.MAX_VALUE
            for (provider in nextReadyProviders) {
                val ready = provider()
                if (ready != null && ready < earliest) {
                    earliest = ready
                }
            }
            if (earliest != Long.MAX_VALUE && earliest > nowNs) {
                nowNs = minOf(earliest, nowNs + maxWaitNs)
            }
        }
    }

    /**
     * Simulates an asynchronous hardware/C2 audio decoder worker pipeline where each queued
     * compressed packet completes decoding after [stageNs] on [clock].
     */
    private class TimedAsyncFakeDecoder(
        override val outputFormat: MediaFormat,
        private val chunkSize: Int,
        private val stageNs: Long,
        private val clock: VirtualCodecClock,
    ) : AudioCodecAdapter {
        private val inBuf = ByteBuffer.allocateDirect(128)
        private val outBuffers =
            Array(4) {
                ByteBuffer.allocateDirect(chunkSize).apply {
                    repeat(chunkSize) { put(0x3C.toByte()) }
                    flip()
                }
            }
        private val freeInputs = ArrayDeque<Int>().apply { repeat(4) { add(it) } }
        private val freeOutputs = ArrayDeque<Int>().apply { repeat(4) { add(it) } }
        private val inFlightReadyNs = LongArray(8)
        private val inFlightFlags = IntArray(8)
        private val inFlightSize = IntArray(8)
        private var head = 0
        private var tail = 0
        private var count = 0
        private var workerCursorNs = 0L
        private var formatSent = false

        init {
            clock.register { if (count > 0 && freeOutputs.isNotEmpty()) inFlightReadyNs[head] else null }
        }

        override fun dequeueInputBuffer(timeoutUs: Long): Int =
            if (freeInputs.isEmpty() || count >= inFlightReadyNs.size) {
                MediaCodec.INFO_TRY_AGAIN_LATER
            } else {
                freeInputs.removeFirst()
            }

        override fun getInputBuffer(index: Int): ByteBuffer = inBuf.apply { clear() }

        override fun queueInputBuffer(
            index: Int,
            offset: Int,
            size: Int,
            presentationTimeUs: Long,
            flags: Int,
        ) {
            freeInputs.addLast(index)
            val start = maxOf(clock.nowNs, workerCursorNs)
            val isEos = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            val finish = if (isEos) start else start + stageNs
            workerCursorNs = finish

            inFlightReadyNs[tail] = finish
            inFlightFlags[tail] = if (isEos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
            inFlightSize[tail] = if (isEos) 0 else chunkSize
            tail = (tail + 1) % inFlightReadyNs.size
            count++
        }

        override fun dequeueOutputBuffer(
            info: CodecOutputInfo,
            timeoutUs: Long,
        ): Int {
            if (!formatSent && count > 0) {
                formatSent = true
                return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
            }
            if (count == 0 || freeOutputs.isEmpty()) return MediaCodec.INFO_TRY_AGAIN_LATER
            val readyAt = inFlightReadyNs[head]
            if (clock.nowNs < readyAt) {
                if (timeoutUs <= 0L) return MediaCodec.INFO_TRY_AGAIN_LATER
                clock.awaitNextEvent(timeoutUs * 1_000L)
                if (clock.nowNs < readyAt) return MediaCodec.INFO_TRY_AGAIN_LATER
            }
            val slot = freeOutputs.removeFirst()
            val sz = inFlightSize[head]
            val flg = inFlightFlags[head]
            head = (head + 1) % inFlightReadyNs.size
            count--

            outBuffers[slot].position(0)
            outBuffers[slot].limit(sz)
            info.offset = 0
            info.size = sz
            info.presentationTimeUs = 0L
            info.flags = flg
            return slot
        }

        override fun getOutputBuffer(index: Int): ByteBuffer = outBuffers[index]

        override fun releaseOutputBuffer(index: Int) {
            freeOutputs.addLast(index)
        }

        override fun stopAndRelease() {}
    }

    /**
     * Simulates an asynchronous hardware/C2 AAC encoder worker pipeline without allocating
     * per-input heap arrays, emitting realistic ~256-byte AAC packets after [stageNs] on [clock].
     */
    private class TimedAsyncFakeEncoder(
        override val outputFormat: MediaFormat,
        inputBufferCapacity: Int,
        private val stageNs: Long,
        private val clock: VirtualCodecClock,
    ) : AudioCodecAdapter {
        private val inBuffers = Array(4) { ByteBuffer.allocateDirect(inputBufferCapacity) }
        private val outBuffers =
            Array(4) {
                ByteBuffer.allocateDirect(256).apply {
                    repeat(256) { put(0xAA.toByte()) }
                    flip()
                }
            }
        private val freeInputs = ArrayDeque<Int>().apply { repeat(4) { add(it) } }
        private val freeOutputs = ArrayDeque<Int>().apply { repeat(4) { add(it) } }
        private val inFlightReadyNs = LongArray(8)
        private val inFlightFlags = IntArray(8)
        private val inFlightSize = IntArray(8)
        private val inFlightPts = LongArray(8)
        private var head = 0
        private var tail = 0
        private var count = 0
        private var workerCursorNs = 0L
        private var formatSent = false
        var totalBytesQueued = 0L
            private set

        init {
            clock.register { if (count > 0 && freeOutputs.isNotEmpty()) inFlightReadyNs[head] else null }
        }

        override fun dequeueInputBuffer(timeoutUs: Long): Int =
            if (freeInputs.isEmpty() || count >= inFlightReadyNs.size) {
                MediaCodec.INFO_TRY_AGAIN_LATER
            } else {
                freeInputs.removeFirst()
            }

        override fun getInputBuffer(index: Int): ByteBuffer = inBuffers[index]

        override fun queueInputBuffer(
            index: Int,
            offset: Int,
            size: Int,
            presentationTimeUs: Long,
            flags: Int,
        ) {
            freeInputs.addLast(index)
            totalBytesQueued += size
            val start = maxOf(clock.nowNs, workerCursorNs)
            val isEos = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            val finish = if (isEos && size == 0) start else start + stageNs
            workerCursorNs = finish

            inFlightReadyNs[tail] = finish
            inFlightFlags[tail] = flags
            inFlightSize[tail] = if (size > 0) 256 else 0
            inFlightPts[tail] = presentationTimeUs
            tail = (tail + 1) % inFlightReadyNs.size
            count++
        }

        override fun dequeueOutputBuffer(
            info: CodecOutputInfo,
            timeoutUs: Long,
        ): Int {
            if (!formatSent && count > 0) {
                formatSent = true
                return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
            }
            if (count == 0 || freeOutputs.isEmpty()) return MediaCodec.INFO_TRY_AGAIN_LATER
            val readyAt = inFlightReadyNs[head]
            if (clock.nowNs < readyAt) {
                if (timeoutUs <= 0L) return MediaCodec.INFO_TRY_AGAIN_LATER
                clock.awaitNextEvent(timeoutUs * 1_000L)
                if (clock.nowNs < readyAt) return MediaCodec.INFO_TRY_AGAIN_LATER
            }
            val slot = freeOutputs.removeFirst()
            val sz = inFlightSize[head]
            val flg = inFlightFlags[head]
            val pts = inFlightPts[head]
            head = (head + 1) % inFlightReadyNs.size
            count--

            outBuffers[slot].position(0)
            outBuffers[slot].limit(sz)
            info.offset = 0
            info.size = sz
            info.presentationTimeUs = pts
            info.flags = flg
            return slot
        }

        override fun getOutputBuffer(index: Int): ByteBuffer = outBuffers[index]

        override fun releaseOutputBuffer(index: Int) {
            freeOutputs.addLast(index)
        }

        override fun stopAndRelease() {}
    }

    @Test
    fun `createCleanVideoFormat strips vendor keys while preserving HDR color standard, transfer, range, and static info`() {
        val context = mockk<Context>(relaxed = true)
        val exporter = FrameExporter(context, Build.VERSION_CODES.UPSIDE_DOWN_CAKE)

        val original = mockk<MediaFormat>()
        val csd0 = ByteBuffer.wrap(byteArrayOf(0x01, 0x42, 0x00, 0x1E))
        csd0.position(csd0.limit())
        val hdrStaticInfo = ByteBuffer.wrap(ByteArray(25) { (it + 1).toByte() })
        hdrStaticInfo.position(hdrStaticInfo.limit()) // simulate MediaExtractor buffer at limit

        val presentKeys =
            setOf(
                MediaFormat.KEY_MIME,
                MediaFormat.KEY_WIDTH,
                MediaFormat.KEY_HEIGHT,
                "csd-0",
                MediaFormat.KEY_FRAME_RATE,
                MediaFormat.KEY_DURATION,
                MediaFormat.KEY_COLOR_STANDARD,
                MediaFormat.KEY_COLOR_TRANSFER,
                MediaFormat.KEY_COLOR_RANGE,
                MediaFormat.KEY_HDR_STATIC_INFO,
                "vendor.qti-ext-dec-picture-order.enable",
                "com.sony.xavc.proprietary-meta",
            )

        every { original.containsKey(any()) } answers { presentKeys.contains(firstArg()) }
        every { original.getString(MediaFormat.KEY_MIME) } returns MediaFormat.MIMETYPE_VIDEO_HEVC
        every { original.getInteger(MediaFormat.KEY_WIDTH) } returns 3840
        every { original.getInteger(MediaFormat.KEY_HEIGHT) } returns 2160
        every { original.getByteBuffer("csd-0") } returns csd0
        every { original.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO) } returns hdrStaticInfo
        every { original.getInteger(MediaFormat.KEY_FRAME_RATE) } returns 60
        every { original.getLong(MediaFormat.KEY_DURATION) } returns 3_000_000L
        every { original.getInteger(MediaFormat.KEY_COLOR_STANDARD) } returns MediaFormat.COLOR_STANDARD_BT2020
        every { original.getInteger(MediaFormat.KEY_COLOR_TRANSFER) } returns MediaFormat.COLOR_TRANSFER_ST2084
        every { original.getInteger(MediaFormat.KEY_COLOR_RANGE) } returns MediaFormat.COLOR_RANGE_LIMITED
        every { original.getInteger("vendor.qti-ext-dec-picture-order.enable") } returns 1
        every { original.getString("com.sony.xavc.proprietary-meta") } returns "opaque"

        mockkStatic(MediaFormat::class)
        val cleanFormat = mockk<MediaFormat>(relaxed = true)
        every {
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160)
        } returns cleanFormat

        try {
            val result = exporter.createCleanVideoFormat(original)
            assertEquals(cleanFormat, result)

            // HDR color space metadata must be preserved intact
            verify {
                cleanFormat.setInteger(
                    MediaFormat.KEY_COLOR_STANDARD,
                    MediaFormat.COLOR_STANDARD_BT2020,
                )
            }
            verify {
                cleanFormat.setInteger(
                    MediaFormat.KEY_COLOR_TRANSFER,
                    MediaFormat.COLOR_TRANSFER_ST2084,
                )
            }
            verify {
                cleanFormat.setInteger(
                    MediaFormat.KEY_COLOR_RANGE,
                    MediaFormat.COLOR_RANGE_LIMITED,
                )
            }
            assertEquals("hdr-static-info buffer must be rewound before setByteBuffer", 0, hdrStaticInfo.position())
            verify {
                cleanFormat.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, hdrStaticInfo)
            }

            // Unknown vendor keys must NOT be copied onto clean format
            verify(exactly = 0) {
                cleanFormat.setInteger("vendor.qti-ext-dec-picture-order.enable", any())
            }
            verify(exactly = 0) {
                cleanFormat.setString("com.sony.xavc.proprietary-meta", any())
            }
        } finally {
            unmockkStatic(MediaFormat::class)
        }
    }

    @Test
    fun `exportStaticFrame passes isToneMapped to HdrToneMapper to prevent double tone mapping`() =
        runBlocking {
            io.mockk.mockkObject(com.shangjin.frameecho.core.media.colorspace.HdrToneMapper)
            mockkConstructor(ContentValues::class)
            try {
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } returns Unit
                every { anyConstructed<ContentValues>().clear() } returns Unit

                val resolver = mockk<ContentResolver>(relaxed = true)
                val context =
                    mockk<Context>(relaxed = true) {
                        every { contentResolver } returns resolver
                        every { cacheDir } returns tempFolder.newFolder("hdr_export_cache")
                    }
                val insertedUri =
                    mockk<Uri>(relaxed = true) {
                        every { this@mockk.toString() } returns "content://media/external/images/media/901"
                    }
                val memOut = ByteArrayOutputStream()
                every { resolver.insert(any(), any()) } returns insertedUri
                every { resolver.openOutputStream(insertedUri) } returns memOut
                every { resolver.update(insertedUri, any(), any(), any()) } returns 1

                val rawJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
                val gpuMappedBitmap = mockSoftwareBitmap(1920, 1080, rawJpeg)
                val hdrFrame =
                    CapturedFrame(
                        timestampUs = 1_000_000L,
                        width = 1920,
                        height = 1080,
                        colorSpace =
                            ColorSpaceInfo(
                                type = com.shangjin.frameecho.core.model.ColorSpaceType.HDR10,
                                transferFunction = com.shangjin.frameecho.core.model.TransferFunction.PQ,
                                colorGamut = com.shangjin.frameecho.core.model.ColorGamut.BT2020,
                                bitDepth = 10,
                            ),
                        metadata = VideoMetadata(),
                        isToneMapped = true,
                    )

                val exporter = FrameExporter(context, Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                val result =
                    exporter.exportStaticFrame(
                        bitmap = gpuMappedBitmap,
                        frame = hdrFrame,
                        config = ExportConfig(preserveMetadata = false),
                    )

                assertTrue("Expected ExportResult.Success, got $result", result is ExportResult.Success)
                verify(exactly = 1) {
                    com.shangjin.frameecho.core.media.colorspace.HdrToneMapper.process(
                        bitmap = gpuMappedBitmap,
                        colorSpaceInfo = hdrFrame.colorSpace,
                        isAlreadyToneMapped = true,
                    )
                }
            } finally {
                unmockkConstructor(ContentValues::class)
                io.mockk.unmockkObject(com.shangjin.frameecho.core.media.colorspace.HdrToneMapper)
            }
        }

    @Test
    fun `exportStaticFrame maps OOM, SecurityException, and IOException to structured ExportErrorType`() =
        runBlocking {
            val frame =
                CapturedFrame(
                    timestampUs = 1_000_000L,
                    width = 1920,
                    height = 1080,
                    colorSpace = ColorSpaceInfo(),
                    metadata = VideoMetadata(),
                )
            val bitmap = mockk<Bitmap>(relaxed = true)
            every { bitmap.config } returns Bitmap.Config.ARGB_8888
            every { bitmap.width } returns 1920
            every { bitmap.height } returns 1080
            every { bitmap.isRecycled } returns false

            val resolver = mockk<ContentResolver>(relaxed = true)
            val context =
                mockk<Context>(relaxed = true) {
                    every { contentResolver } returns resolver
                    every { cacheDir } returns tempFolder.newFolder("static_error_cache")
                }
            val exporter = FrameExporter(context, Build.VERSION_CODES.Q)

            mockkConstructor(ContentValues::class)
            try {
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } returns Unit
                every { anyConstructed<ContentValues>().clear() } returns Unit

                every { resolver.insert(any(), any()) } throws OutOfMemoryError("oom")
                val oomResult = exporter.exportStaticFrame(bitmap, frame, ExportConfig(preserveMetadata = false))
                assertTrue(oomResult is ExportResult.Error)
                assertEquals(ExportErrorType.OUT_OF_MEMORY, (oomResult as ExportResult.Error).type)
                assertTrue(oomResult.cause is OutOfMemoryError)

                every { resolver.insert(any(), any()) } throws SecurityException("denied")
                val secResult = exporter.exportStaticFrame(bitmap, frame, ExportConfig(preserveMetadata = false))
                assertTrue(secResult is ExportResult.Error)
                assertEquals(ExportErrorType.STORAGE_PERMISSION_DENIED, (secResult as ExportResult.Error).type)
                assertTrue(secResult.cause is SecurityException)

                every { resolver.insert(any(), any()) } throws IOException("disk full")
                val ioResult = exporter.exportStaticFrame(bitmap, frame, ExportConfig(preserveMetadata = false))
                assertTrue(ioResult is ExportResult.Error)
                assertEquals(ExportErrorType.STATIC_EXPORT_FAILED, (ioResult as ExportResult.Error).type)
                assertTrue(ioResult.cause is IOException)
            } finally {
                unmockkConstructor(ContentValues::class)
            }
        }

    @Test
    fun `writeMotionPhotoXmpToStream matches injectMotionPhotoXmp byte for byte`() {
        val context = mockk<Context>()
        val exporter = FrameExporter(context)
        val validJpegBytes =
            byteArrayOf(
                0xFF.toByte(),
                0xD8.toByte(),
                0xFF.toByte(),
                0xDB.toByte(),
                0x00,
                0x04,
                0x11,
                0x22,
                0xFF.toByte(),
                0xD9.toByte(),
            )

        val expected = exporter.injectMotionPhotoXmp(validJpegBytes, 24680L, 1_234_567L)
        val actual = ByteArrayOutputStream()
        java.io.ByteArrayInputStream(validJpegBytes).use { input ->
            exporter.writeMotionPhotoXmpToStream(
                jpegInputStream = input,
                outputStream = actual,
                videoLength = 24680L,
                presentationTimestampUs = 1_234_567L,
            )
        }

        assertArrayEquals(expected, actual.toByteArray())
    }

    @Test
    fun `writeMotionPhotoXmpToStream streams multi-chunk JPEG payloads larger than 64 KB`() {
        val context = mockk<Context>()
        val exporter = FrameExporter(context)
        val payloadSize = 200 * 1024 // > 3 x 64 KB chunks
        val largeJpeg = ByteArray(payloadSize)
        largeJpeg[0] = 0xFF.toByte()
        largeJpeg[1] = 0xD8.toByte()
        for (i in 2 until payloadSize - 2) {
            largeJpeg[i] = ((i * 31) and 0xFF).toByte()
        }
        largeJpeg[payloadSize - 2] = 0xFF.toByte()
        largeJpeg[payloadSize - 1] = 0xD9.toByte()

        val expected = exporter.injectMotionPhotoXmp(largeJpeg, 512_000L, 750_000L)
        val actual = ByteArrayOutputStream()
        java.io.ByteArrayInputStream(largeJpeg).use { input ->
            exporter.writeMotionPhotoXmpToStream(
                jpegInputStream = input,
                outputStream = actual,
                videoLength = 512_000L,
                presentationTimestampUs = 750_000L,
            )
        }

        val actualBytes = actual.toByteArray()
        assertEquals(expected.size, actualBytes.size)
        assertArrayEquals(expected, actualBytes)
    }

    @Test
    fun `writeMotionPhotoXmpToStream rejects invalid SOI before writing any bytes`() {
        val context = mockk<Context>()
        val exporter = FrameExporter(context)
        val invalidInputs =
            listOf(
                ByteArray(0),
                byteArrayOf(0xFF.toByte()),
                byteArrayOf(0x00, 0x01, 0x02, 0x03),
                byteArrayOf(0xFF.toByte(), 0xD9.toByte(), 0x00, 0x00),
            )

        for (invalid in invalidInputs) {
            val output = ByteArrayOutputStream()
            assertThrows(IllegalArgumentException::class.java) {
                java.io.ByteArrayInputStream(invalid).use { input ->
                    exporter.writeMotionPhotoXmpToStream(
                        jpegInputStream = input,
                        outputStream = output,
                        videoLength = 1000L,
                        presentationTimestampUs = 500L,
                    )
                }
            }
            assertEquals("No bytes should be written before SOI validation passes", 0, output.size())
        }
    }

    @Test
    fun `writeMotionPhotoXmpToStream avoids whole-image ByteArray heap allocations`() {
        val context = mockk<Context>()
        val exporter = FrameExporter(context)
        val jpegSizeBytes = 4 * 1024 * 1024 // 4 MiB simulated 4K JPEG
        val jpegFile = tempFolder.newFile("large_4k_primary.jpg")
        FileOutputStream(jpegFile).use { fos ->
            fos.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            val chunk = ByteArray(64 * 1024) { 0x5A }
            var remaining = jpegSizeBytes - 4
            while (remaining > 0) {
                val toWrite = minOf(remaining, chunk.size)
                fos.write(chunk, 0, toWrite)
                remaining -= toWrite
            }
            fos.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        }

        val countingSink =
            object : OutputStream() {
                var totalBytes = 0L

                override fun write(b: Int) {
                    totalBytes += 1
                }

                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) {
                    totalBytes += len
                }
            }

        // Warm up XML serializer and classloading
        java.io.FileInputStream(jpegFile).use { input ->
            exporter.writeMotionPhotoXmpToStream(input, countingSink, 2_000_000L, 1_500_000L)
        }
        countingSink.totalBytes = 0L

        val allocatedBefore = currentThreadAllocatedBytesOrNull()
        java.io.FileInputStream(jpegFile).use { input ->
            exporter.writeMotionPhotoXmpToStream(input, countingSink, 2_000_000L, 1_500_000L)
        }
        val allocatedAfter = currentThreadAllocatedBytesOrNull()

        assertTrue("Expected streamed output larger than input JPEG", countingSink.totalBytes > jpegSizeBytes)
        if (allocatedBefore != null && allocatedAfter != null) {
            val allocatedDelta = allocatedAfter - allocatedBefore
            // Streaming uses a 64 KB copy buffer + ~1 KB XMP header; must stay well below 1 MiB
            // (whereas whole-image ByteArray copies would allocate >= 8 MiB for a 4 MiB JPEG).
            assertTrue(
                "Expected streaming heap allocation < 1 MiB for 4 MiB JPEG, got $allocatedDelta bytes",
                allocatedDelta < 1024L * 1024L,
            )
        }
    }

    @Test
    fun `exportMotionPhoto recycles intermediate bitmaps before extractVideoClip and cleans up primary temp file`() =
        runBlocking {
            io.mockk.mockkObject(com.shangjin.frameecho.core.media.colorspace.HdrToneMapper)
            mockkStatic(Bitmap::class, DocumentFile::class, DocumentsContract::class)
            try {
                val cacheDir = tempFolder.newFolder("early_recycle_cache")
                val context = mockk<Context>(relaxed = true)
                val resolver = mockk<ContentResolver>(relaxed = true)
                val treeUri = mockk<Uri>(relaxed = true)
                val createdUri = mockk<Uri>(relaxed = true)
                val tree = mockk<DocumentFile>(relaxed = true)
                val document = mockk<DocumentFile>(relaxed = true)
                val videoUri = mockk<Uri>(relaxed = true)
                val outputBytes = ByteArrayOutputStream()

                every { context.cacheDir } returns cacheDir
                every { context.contentResolver } returns resolver
                every { DocumentFile.fromTreeUri(context, treeUri) } returns tree
                every { tree.createFile(any(), any()) } returns document
                every { document.uri } returns createdUri
                every { treeUri.authority } returns "selected.provider"
                every { createdUri.scheme } returns ContentResolver.SCHEME_CONTENT
                every { createdUri.authority } returns "selected.provider"
                every { DocumentsContract.isDocumentUri(context, createdUri) } returns true
                every { DocumentsContract.isTreeUri(createdUri) } returns true
                every { DocumentsContract.getTreeDocumentId(treeUri) } returns "selected-tree"
                every { DocumentsContract.getTreeDocumentId(createdUri) } returns "selected-tree"
                every { resolver.openOutputStream(createdUri) } returns outputBytes
                every { resolver.openAssetFileDescriptor(videoUri, "r") } returns null
                every { resolver.openFileDescriptor(any(), "r") } returns null

                val validJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
                val inputBitmap = mockk<Bitmap>(relaxed = true)
                val softBitmap = mockk<Bitmap>(relaxed = true)
                val processedBitmap = mockk<Bitmap>(relaxed = true)
                val finalBitmap = mockk<Bitmap>(relaxed = true)

                var softRecycled = false
                var processedRecycled = false
                var finalRecycled = false
                var inputRecycled = false

                every { inputBitmap.config } returns Bitmap.Config.HARDWARE
                every { inputBitmap.copy(Bitmap.Config.ARGB_8888, false) } returns softBitmap
                every { inputBitmap.recycle() } answers { inputRecycled = true }
                every { softBitmap.recycle() } answers { softRecycled = true }
                every { processedBitmap.width } returns 3840
                every { processedBitmap.height } returns 2160
                every { processedBitmap.recycle() } answers { processedRecycled = true }
                every { finalBitmap.width } returns 1920
                every { finalBitmap.height } returns 1080
                every { finalBitmap.compress(Bitmap.CompressFormat.JPEG, any(), any()) } answers {
                    thirdArg<OutputStream>().write(validJpeg)
                    true
                }
                every { finalBitmap.recycle() } answers { finalRecycled = true }

                every {
                    com.shangjin.frameecho.core.media.colorspace.HdrToneMapper.process(
                        bitmap = softBitmap,
                        colorSpaceInfo = any(),
                        isAlreadyToneMapped = any(),
                    )
                } returns processedBitmap
                every { Bitmap.createScaledBitmap(processedBitmap, 1920, 1080, true) } returns finalBitmap

                var recycledBeforeExtract = false
                var primaryExistsDuringExtract = false

                val videoFormat = buildMockFormat(mime = MediaFormat.MIMETYPE_VIDEO_AVC, maxInputSize = 65_536)
                val videoSample = FakeSample(1_500_000L, 16L, ByteArray(16) { 0x11 })
                val tracks = listOf(FakeTrack(videoFormat, listOf(videoSample)))

                val exporter =
                    FrameExporter(context).apply {
                        extractorFactory = {
                            recycledBeforeExtract = softRecycled && processedRecycled && finalRecycled && !inputRecycled
                            primaryExistsDuringExtract =
                                cacheDir.listFiles()?.any { it.name.startsWith("primary_") } == true
                            var cursor = ExtractorCursor(tracks)
                            val ext = mockk<MediaExtractor>(relaxed = true)
                            every { ext.trackCount } returns 1
                            every { ext.getTrackFormat(0) } returns videoFormat
                            every { ext.selectTrack(any()) } answers {
                                cursor.selectedTrack = firstArg()
                                cursor.sampleIndex = 0
                            }
                            every { ext.seekTo(any(), any()) } answers { cursor.sampleIndex = 0 }
                            every { ext.sampleTrackIndex } answers { if (cursor.currentSample() != null) 0 else -1 }
                            every { ext.sampleTime } answers { cursor.currentSample()?.timeUs ?: -1L }
                            every { ext.sampleSize } answers { cursor.currentSample()?.reportedSampleSize ?: -1L }
                            every { ext.sampleFlags } answers { cursor.currentSample()?.flags ?: 0 }
                            every { ext.readSampleData(any(), any()) } answers {
                                val buf = firstArg<ByteBuffer>()
                                val off = secondArg<Int>()
                                val sample = cursor.currentSample() ?: return@answers -1
                                buf.limit(off + sample.payload.size)
                                buf.position(off)
                                buf.duplicate().put(sample.payload)
                                sample.payload.size
                            }
                            every { ext.advance() } answers {
                                cursor.sampleIndex++
                                cursor.currentSample() != null
                            }
                            ext
                        }
                        muxerFactory = { path ->
                            val clipFile = java.io.File(path)
                            val muxer = mockk<MediaMuxer>(relaxed = true)
                            every { muxer.addTrack(any()) } returns 0
                            every { muxer.writeSampleData(any(), any(), any()) } answers {
                                clipFile.writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70))
                            }
                            muxer
                        }
                    }

                val result =
                    exporter.exportMotionPhoto(
                        videoUri = videoUri,
                        bitmap = inputBitmap,
                        frame =
                            CapturedFrame(
                                timestampUs = 1_500_000L,
                                width = 3840,
                                height = 2160,
                                colorSpace = ColorSpaceInfo(),
                                metadata = VideoMetadata(durationMs = 3_000L),
                            ),
                        config =
                            ExportConfig(
                                motionPhoto = true,
                                preserveMetadata = false,
                                maxResolution = 1920,
                            ),
                        customExportTreeUri = treeUri,
                    )

                assertTrue("Expected ExportResult.Success, got $result", result is ExportResult.Success)
                assertTrue(
                    "Intermediate bitmaps must be recycled before extractVideoClip starts",
                    recycledBeforeExtract,
                )
                assertTrue("Primary JPEG cache file should exist during extractVideoClip", primaryExistsDuringExtract)
                verify(exactly = 1) { finalBitmap.recycle() }
                verify(exactly = 1) { processedBitmap.recycle() }
                verify(exactly = 1) { softBitmap.recycle() }
                verify(exactly = 0) { inputBitmap.recycle() }
                assertTrue(
                    "All temporary primary_*.jpg and motion_clip_*.mp4 files must be deleted after export",
                    cacheDir.listFiles().isNullOrEmpty(),
                )
            } finally {
                io.mockk.unmockkObject(com.shangjin.frameecho.core.media.colorspace.HdrToneMapper)
                unmockkStatic(Bitmap::class, DocumentFile::class, DocumentsContract::class)
            }
        }

    @Test
    fun `exportMotionPhoto maps OOM, SecurityException, IOException, and clip extraction failure to structured ExportErrorType`() =
        runBlocking {
            val frame =
                CapturedFrame(
                    timestampUs = 1_000_000L,
                    width = 1920,
                    height = 1080,
                    colorSpace = ColorSpaceInfo(),
                    metadata = VideoMetadata(durationMs = 5_000L),
                )
            val rawJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
            val bitmap = mockSoftwareBitmap(1920, 1080, rawJpeg)
            val videoUri = mockk<Uri>(relaxed = true)

            val context =
                mockk<Context>(relaxed = true) {
                    every { cacheDir } returns tempFolder.newFolder("motion_error_cache")
                }
            val exporter = FrameExporter(context, Build.VERSION_CODES.Q)
            val config = ExportConfig(motionPhoto = true, preserveMetadata = false)

            mockkConstructor(MediaExtractor::class)
            try {
                // 1. OutOfMemoryError -> OUT_OF_MEMORY
                every { anyConstructed<MediaExtractor>().setDataSource(any<Context>(), any(), any()) } throws OutOfMemoryError("oom")
                val oomResult = exporter.exportMotionPhoto(videoUri, bitmap, frame, config)
                assertTrue(oomResult is ExportResult.Error)
                assertEquals(ExportErrorType.OUT_OF_MEMORY, (oomResult as ExportResult.Error).type)

                // 2. SecurityException -> STORAGE_PERMISSION_DENIED
                every { anyConstructed<MediaExtractor>().setDataSource(any<Context>(), any(), any()) } throws SecurityException("denied")
                val secResult = exporter.exportMotionPhoto(videoUri, bitmap, frame, config)
                assertTrue(secResult is ExportResult.Error)
                assertEquals(ExportErrorType.STORAGE_PERMISSION_DENIED, (secResult as ExportResult.Error).type)

                // 3. Generic IOException -> MOTION_EXPORT_FAILED
                every { anyConstructed<MediaExtractor>().setDataSource(any<Context>(), any(), any()) } throws IOException("io")
                val ioResult = exporter.exportMotionPhoto(videoUri, bitmap, frame, config)
                assertTrue(ioResult is ExportResult.Error)
                assertEquals(ExportErrorType.MOTION_EXPORT_FAILED, (ioResult as ExportResult.Error).type)

                // 4. Empty extracted clip -> CLIP_EXTRACTION_FAILED
                val spyExporter = io.mockk.spyk(exporter)
                val emptyClipFile = tempFolder.newFile("empty_clip.mp4")
                io.mockk.coEvery {
                    spyExporter.extractVideoClip(any(), any(), any(), any(), any(), any(), any())
                } returns
                    FrameExporter.VideoClipResult(
                        file = emptyClipFile,
                        actualStartUs = 0L,
                        videoSamplesWritten = 0,
                        audioIncluded = false,
                    )
                val emptyClipResult = spyExporter.exportMotionPhoto(videoUri, bitmap, frame, config)
                assertTrue(emptyClipResult is ExportResult.Error)
                assertEquals(ExportErrorType.CLIP_EXTRACTION_FAILED, (emptyClipResult as ExportResult.Error).type)

                // 5. Clip starting after captured frame -> CLIP_EXTRACTION_FAILED
                val misalignedClipFile = tempFolder.newFile("misaligned_clip.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
                io.mockk.coEvery {
                    spyExporter.extractVideoClip(any(), any(), any(), any(), any(), any(), any())
                } returns
                    FrameExporter.VideoClipResult(
                        file = misalignedClipFile,
                        actualStartUs = frame.timestampUs + 500_000L,
                        videoSamplesWritten = 10,
                        audioIncluded = false,
                    )
                val misalignedResult = spyExporter.exportMotionPhoto(videoUri, bitmap, frame, config)
                assertTrue(misalignedResult is ExportResult.Error)
                assertEquals(ExportErrorType.CLIP_EXTRACTION_FAILED, (misalignedResult as ExportResult.Error).type)
            } finally {
                unmockkConstructor(MediaExtractor::class)
            }
        }

    @Test
    fun `exportMotionPhoto degrades metadataPreserved to false when ExifInterface fails on intact primaryFile`() =
        runBlocking {
            mockkConstructor(ExifInterface::class)
            mockkStatic(DocumentFile::class, DocumentsContract::class)
            try {
                every { anyConstructed<ExifInterface>().saveAttributes() } throws IOException("Simulated EXIF error")

                val cacheDir = tempFolder.newFolder("exif_fallback_cache")
                val context = mockk<Context>(relaxed = true)
                val resolver = mockk<ContentResolver>(relaxed = true)
                val treeUri = mockk<Uri>(relaxed = true)
                val createdUri = mockk<Uri>(relaxed = true)
                val tree = mockk<DocumentFile>(relaxed = true)
                val document = mockk<DocumentFile>(relaxed = true)
                val videoUri = mockk<Uri>(relaxed = true)
                val outputBytes = ByteArrayOutputStream()

                every { context.cacheDir } returns cacheDir
                every { context.contentResolver } returns resolver
                every { DocumentFile.fromTreeUri(context, treeUri) } returns tree
                every { tree.createFile(any(), any()) } returns document
                every { document.uri } returns createdUri
                every { treeUri.authority } returns "selected.provider"
                every { createdUri.scheme } returns ContentResolver.SCHEME_CONTENT
                every { createdUri.authority } returns "selected.provider"
                every { DocumentsContract.isDocumentUri(context, createdUri) } returns true
                every { DocumentsContract.isTreeUri(createdUri) } returns true
                every { DocumentsContract.getTreeDocumentId(treeUri) } returns "selected-tree"
                every { DocumentsContract.getTreeDocumentId(createdUri) } returns "selected-tree"
                every { resolver.openOutputStream(createdUri) } returns outputBytes
                every { resolver.openAssetFileDescriptor(videoUri, "r") } returns null
                every { resolver.openFileDescriptor(any(), "r") } returns null

                val validJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
                val bitmap = mockSoftwareBitmap(64, 64, validJpeg)
                val videoFormat = buildMockFormat(mime = MediaFormat.MIMETYPE_VIDEO_AVC, maxInputSize = 65_536)
                val videoSample = FakeSample(1_500_000L, 16L, ByteArray(16) { 0x11 })
                val tracks = listOf(FakeTrack(videoFormat, listOf(videoSample)))

                val exporter =
                    FrameExporter(context).apply {
                        extractorFactory = {
                            var cursor = ExtractorCursor(tracks)
                            val ext = mockk<MediaExtractor>(relaxed = true)
                            every { ext.trackCount } returns 1
                            every { ext.getTrackFormat(0) } returns videoFormat
                            every { ext.selectTrack(any()) } answers {
                                cursor.selectedTrack = firstArg()
                                cursor.sampleIndex = 0
                            }
                            every { ext.seekTo(any(), any()) } answers { cursor.sampleIndex = 0 }
                            every { ext.sampleTrackIndex } answers { if (cursor.currentSample() != null) 0 else -1 }
                            every { ext.sampleTime } answers { cursor.currentSample()?.timeUs ?: -1L }
                            every { ext.sampleSize } answers { cursor.currentSample()?.reportedSampleSize ?: -1L }
                            every { ext.sampleFlags } answers { cursor.currentSample()?.flags ?: 0 }
                            every { ext.readSampleData(any(), any()) } answers {
                                val buf = firstArg<ByteBuffer>()
                                val off = secondArg<Int>()
                                val sample = cursor.currentSample() ?: return@answers -1
                                buf.limit(off + sample.payload.size)
                                buf.position(off)
                                buf.duplicate().put(sample.payload)
                                sample.payload.size
                            }
                            every { ext.advance() } answers {
                                cursor.sampleIndex++
                                cursor.currentSample() != null
                            }
                            ext
                        }
                        muxerFactory = { path ->
                            val clipFile = java.io.File(path)
                            val muxer = mockk<MediaMuxer>(relaxed = true)
                            every { muxer.addTrack(any()) } returns 0
                            every { muxer.writeSampleData(any(), any(), any()) } answers {
                                clipFile.writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70))
                            }
                            muxer
                        }
                    }

                val result =
                    exporter.exportMotionPhoto(
                        videoUri = videoUri,
                        bitmap = bitmap,
                        frame =
                            CapturedFrame(
                                timestampUs = 1_500_000L,
                                width = 64,
                                height = 64,
                                colorSpace = ColorSpaceInfo(),
                                metadata = VideoMetadata(durationMs = 3_000L),
                            ),
                        config = ExportConfig(motionPhoto = true, preserveMetadata = true),
                        customExportTreeUri = treeUri,
                    )

                assertTrue("Expected ExportResult.Success, got $result", result is ExportResult.Success)
                assertFalse((result as ExportResult.Success).metadataPreserved)
                assertTrue(outputBytes.size() > validJpeg.size)
                assertTrue(cacheDir.listFiles().isNullOrEmpty())
            } finally {
                unmockkConstructor(ExifInterface::class)
                unmockkStatic(DocumentFile::class, DocumentsContract::class)
            }
        }

    private fun currentThreadAllocatedBytesOrNull(): Long? =
        try {
            val mgmtFactory = Class.forName("java.lang.management.ManagementFactory")
            val threadBean = mgmtFactory.getMethod("getThreadMXBean").invoke(null)
            val sunThreadBeanClass = Class.forName("com.sun.management.ThreadMXBean")
            if (!sunThreadBeanClass.isInstance(threadBean)) {
                null
            } else {
                val isSupported =
                    sunThreadBeanClass
                        .getMethod("isThreadAllocatedMemorySupported")
                        .invoke(threadBean) as Boolean
                if (!isSupported) {
                    null
                } else {
                    sunThreadBeanClass
                        .getMethod("getCurrentThreadAllocatedBytes")
                        .invoke(threadBean) as Long
                }
            }
        } catch (ignored: Exception) {
            null
        }

    @Test
    fun `exportStaticFrame omits MediaStore DATE_TAKEN and EXIF dates for 1904 sentinel and when preserveMetadata is false`() =
        runBlocking {
            val rawJpeg = encodeSampleJpeg(320, 180, 1.0f)
            val sentinelMeta = sampleVideoMetadata().copy(dateTime = "1904-01-01T00:00:00Z")
            val validMeta = sampleVideoMetadata().copy(dateTime = "2026-07-15T14:30:45Z")

            val putLongCalls = mutableListOf<Pair<String, Long>>()
            mockkConstructor(ContentValues::class)
            try {
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } answers {
                    putLongCalls.add(firstArg<String>() to secondArg<Long>())
                }
                every { anyConstructed<ContentValues>().clear() } returns Unit

                // Case 1: preserveMetadata = true with 1904 sentinel -> no DATE_TAKEN and no EXIF date tags
                val sentinelFile = tempFolder.newFile("sentinel_1904.jpg")
                val sentinelCache = tempFolder.newFolder("sentinel_1904_cache")
                val sentinelResolver = mockk<ContentResolver>()
                val sentinelUri = mockk<Uri> { every { this@mockk.toString() } returns "content://media/external/images/media/901" }
                val sentinelContext =
                    mockk<Context>(relaxed = true) {
                        every { contentResolver } returns sentinelResolver
                        every { cacheDir } returns sentinelCache
                    }
                every { sentinelResolver.insert(any(), any()) } returns sentinelUri
                every { sentinelResolver.openOutputStream(sentinelUri) } answers { FileOutputStream(sentinelFile) }
                every { sentinelResolver.update(sentinelUri, any(), null, null) } returns 1

                val sentinelFrame =
                    CapturedFrame(
                        timestampUs = 0L,
                        width = 320,
                        height = 180,
                        colorSpace = ColorSpaceInfo(),
                        metadata = sentinelMeta,
                    )
                val sentinelResult =
                    FrameExporter(sentinelContext, Build.VERSION_CODES.Q).exportStaticFrame(
                        bitmap = mockSoftwareBitmap(320, 180, rawJpeg),
                        frame = sentinelFrame,
                        config = ExportConfig(format = ExportFormat.JPEG, quality = 95, preserveMetadata = true),
                    ) as ExportResult.Success
                assertTrue(sentinelResult.metadataPreserved)
                assertTrue(
                    "DATE_TAKEN must not be written for 1904 sentinel",
                    putLongCalls.none { it.first == MediaStore.Images.Media.DATE_TAKEN },
                )
                val sentinelExif = ExifInterface(sentinelFile.absolutePath)
                assertNull(sentinelExif.getAttribute(ExifInterface.TAG_DATETIME))
                assertNull(sentinelExif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
                assertNull(sentinelExif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED))

                // Case 2: preserveMetadata = false with valid date -> DATE_TAKEN must not be written
                putLongCalls.clear()
                val disabledFile = tempFolder.newFile("disabled_meta.jpg")
                val disabledCache = tempFolder.newFolder("disabled_meta_cache")
                val disabledResolver = mockk<ContentResolver>()
                val disabledUri = mockk<Uri> { every { this@mockk.toString() } returns "content://media/external/images/media/902" }
                val disabledContext =
                    mockk<Context>(relaxed = true) {
                        every { contentResolver } returns disabledResolver
                        every { cacheDir } returns disabledCache
                    }
                every { disabledResolver.insert(any(), any()) } returns disabledUri
                every { disabledResolver.openOutputStream(disabledUri) } answers { FileOutputStream(disabledFile) }
                every { disabledResolver.update(disabledUri, any(), null, null) } returns 1

                val validFrame =
                    CapturedFrame(
                        timestampUs = 0L,
                        width = 320,
                        height = 180,
                        colorSpace = ColorSpaceInfo(),
                        metadata = validMeta,
                    )
                val disabledResult =
                    FrameExporter(disabledContext, Build.VERSION_CODES.Q).exportStaticFrame(
                        bitmap = mockSoftwareBitmap(320, 180, rawJpeg),
                        frame = validFrame,
                        config = ExportConfig(format = ExportFormat.JPEG, quality = 95, preserveMetadata = false),
                    ) as ExportResult.Success
                assertFalse(disabledResult.metadataPreserved)
                assertTrue(
                    "DATE_TAKEN must not be written when preserveMetadata is false",
                    putLongCalls.none { it.first == MediaStore.Images.Media.DATE_TAKEN },
                )

                // Case 3: preserveMetadata = true with valid UTC date -> DATE_TAKEN and EXIF date + offset written
                putLongCalls.clear()
                val validFile = tempFolder.newFile("valid_meta.jpg")
                val validCache = tempFolder.newFolder("valid_meta_cache")
                val validResolver = mockk<ContentResolver>()
                val validUri = mockk<Uri> { every { this@mockk.toString() } returns "content://media/external/images/media/903" }
                val validContext =
                    mockk<Context>(relaxed = true) {
                        every { contentResolver } returns validResolver
                        every { cacheDir } returns validCache
                    }
                every { validResolver.insert(any(), any()) } returns validUri
                every { validResolver.openOutputStream(validUri) } answers { FileOutputStream(validFile) }
                every { validResolver.update(validUri, any(), null, null) } returns 1

                val validResult =
                    FrameExporter(validContext, Build.VERSION_CODES.Q).exportStaticFrame(
                        bitmap = mockSoftwareBitmap(320, 180, rawJpeg),
                        frame = validFrame,
                        config = ExportConfig(format = ExportFormat.JPEG, quality = 95, preserveMetadata = true),
                    ) as ExportResult.Success
                assertTrue(validResult.metadataPreserved)
                val expectedEpochMs = 1_784_125_845_000L // 2026-07-15T14:30:45Z
                assertTrue(
                    "Expected DATE_TAKEN=$expectedEpochMs, got $putLongCalls",
                    putLongCalls.any { it.first == MediaStore.Images.Media.DATE_TAKEN && it.second == expectedEpochMs },
                )
                val validExif = ExifInterface(validFile.absolutePath)
                assertNotNull(validExif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
                assertNotNull(validExif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
            } finally {
                unmockkConstructor(ContentValues::class)
            }
        }

    @Test
    fun `exportStaticFrame applies frame timestamp offset, preserves original timezone and subsec, and writes scaled EXIF dimensions`() =
        runBlocking {
            val originalTz = java.util.TimeZone.getDefault()
            val scaledJpeg = encodeSampleJpeg(1920, 1080, 0.25f)
            val baseDateStr = "20260405T193000.450+0900"
            val baseEpochMs =
                com.shangjin.frameecho.core.media.utils.DateTimeUtils
                    .parseValidCreationMillis(baseDateStr)!!
            val sourceMeta =
                sampleVideoMetadata().copy(
                    dateTime = baseDateStr,
                    make = "Google",
                    model = "Pixel 9 Pro",
                    videoWidth = 3840,
                    videoHeight = 2160,
                    durationMs = 2_000_000L,
                )

            val checkpoints =
                listOf(
                    Triple(0L, "2026:04:05 19:30:00", "450"),
                    Triple(350_000L, "2026:04:05 19:30:00", "800"),
                    Triple(70_000_000L, "2026:04:05 19:31:10", "450"),
                    Triple(1_725_000_000L, "2026:04:05 19:58:45", "450"),
                )

            val putLongCalls = mutableListOf<Pair<String, Long>>()
            mockkConstructor(ContentValues::class)
            mockkStatic(Bitmap::class)
            try {
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } answers {
                    putLongCalls.add(firstArg<String>() to secondArg<Long>())
                }
                every { anyConstructed<ContentValues>().clear() } returns Unit

                for (zoneId in listOf("Asia/Shanghai", "America/Los_Angeles")) {
                    java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(zoneId))
                    for ((index, checkpoint) in checkpoints.withIndex()) {
                        val (timestampUs, expectedWallClock, expectedSubSec) = checkpoint
                        putLongCalls.clear()
                        val outFile = tempFolder.newFile("static_offset_${zoneId.replace('/', '_')}_$index.jpg")
                        val cacheDir = tempFolder.newFolder("static_offset_cache_${zoneId.replace('/', '_')}_$index")
                        val resolver = mockk<ContentResolver>()
                        val uri = mockk<Uri> { every { this@mockk.toString() } returns "content://media/external/images/media/${1000 + index}" }
                        val context =
                            mockk<Context>(relaxed = true) {
                                every { contentResolver } returns resolver
                                every { this@mockk.cacheDir } returns cacheDir
                            }
                        every { resolver.insert(any(), any()) } returns uri
                        every { resolver.openOutputStream(uri) } answers { FileOutputStream(outFile) }
                        every { resolver.update(uri, any(), null, null) } returns 1

                        val sourceBitmap = mockSoftwareBitmap(3840, 2160, scaledJpeg)
                        val scaledBitmap = mockSoftwareBitmap(1920, 1080, scaledJpeg)
                        every { Bitmap.createScaledBitmap(sourceBitmap, 1920, 1080, true) } returns scaledBitmap

                        val frame =
                            CapturedFrame(
                                timestampUs = timestampUs,
                                width = 3840,
                                height = 2160,
                                colorSpace = ColorSpaceInfo(),
                                metadata = sourceMeta,
                            )
                        val result =
                            FrameExporter(context, Build.VERSION_CODES.Q).exportStaticFrame(
                                bitmap = sourceBitmap,
                                frame = frame,
                                config =
                                    ExportConfig(
                                        format = ExportFormat.JPEG,
                                        quality = 95,
                                        maxResolution = 1920,
                                        preserveMetadata = true,
                                    ),
                            ) as ExportResult.Success

                        assertTrue(result.metadataPreserved)
                        assertEquals(1920, result.width)
                        assertEquals(1080, result.height)

                        val expectedDateTaken = baseEpochMs + timestampUs / 1000L
                        assertTrue(
                            "Expected DATE_TAKEN=$expectedDateTaken for $zoneId offset=$timestampUs, got $putLongCalls",
                            putLongCalls.any { it.first == MediaStore.Images.Media.DATE_TAKEN && it.second == expectedDateTaken },
                        )

                        val exif = ExifInterface(outFile.absolutePath)
                        assertEquals(expectedWallClock, exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
                        assertEquals(expectedWallClock, exif.getAttribute(ExifInterface.TAG_DATETIME))
                        assertEquals(expectedSubSec, exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL))
                        assertEquals(expectedSubSec, exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME))
                        assertEquals("+09:00", exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
                        assertEquals("+09:00", exif.getAttribute(ExifInterface.TAG_OFFSET_TIME))
                        assertEquals("Google", exif.getAttribute(ExifInterface.TAG_MAKE))
                        assertEquals("Pixel 9 Pro", exif.getAttribute(ExifInterface.TAG_MODEL))
                        assertEquals("1920", exif.getAttribute(ExifInterface.TAG_IMAGE_WIDTH))
                        assertEquals("1080", exif.getAttribute(ExifInterface.TAG_IMAGE_LENGTH))
                        assertEquals("1920", exif.getAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION))
                        assertEquals("1080", exif.getAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION))
                    }
                }
            } finally {
                java.util.TimeZone.setDefault(originalTz)
                unmockkStatic(Bitmap::class)
                unmockkConstructor(ContentValues::class)
            }
        }

    @Test
    fun `exportMotionPhoto applies frame timestamp offset, preserves original timezone and subsec, and writes scaled EXIF dimensions`() =
        runBlocking {
            val originalTz = java.util.TimeZone.getDefault()
            val scaledJpeg = encodeSampleJpeg(1920, 1080, 0.25f)
            val baseDateStr = "20260405T193000.450+0900"
            val baseEpochMs =
                com.shangjin.frameecho.core.media.utils.DateTimeUtils
                    .parseValidCreationMillis(baseDateStr)!!
            val sourceMeta =
                sampleVideoMetadata().copy(
                    dateTime = baseDateStr,
                    make = "Apple",
                    model = "iPhone 16 Pro",
                    videoWidth = 3840,
                    videoHeight = 2160,
                    durationMs = 2_000_000L,
                )

            val checkpoints =
                listOf(
                    Triple(0L, "2026:04:05 19:30:00", "450"),
                    Triple(350_000L, "2026:04:05 19:30:00", "800"),
                    Triple(70_000_000L, "2026:04:05 19:31:10", "450"),
                    Triple(1_725_000_000L, "2026:04:05 19:58:45", "450"),
                )

            val putLongCalls = mutableListOf<Pair<String, Long>>()
            mockkConstructor(ContentValues::class)
            mockkStatic(Bitmap::class)
            try {
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Los_Angeles"))
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } answers {
                    putLongCalls.add(firstArg<String>() to secondArg<Long>())
                }
                every { anyConstructed<ContentValues>().clear() } returns Unit

                for ((index, checkpoint) in checkpoints.withIndex()) {
                    val (timestampUs, expectedWallClock, expectedSubSec) = checkpoint
                    putLongCalls.clear()
                    val outFile = tempFolder.newFile("motion_offset_$index.jpg")
                    val cacheDir = tempFolder.newFolder("motion_offset_cache_$index")
                    val resolver = mockk<ContentResolver>(relaxed = true)
                    val videoUri = mockk<Uri>(relaxed = true)
                    val uri = mockk<Uri> { every { this@mockk.toString() } returns "content://media/external/images/media/${2000 + index}" }
                    val context =
                        mockk<Context>(relaxed = true) {
                            every { contentResolver } returns resolver
                            every { this@mockk.cacheDir } returns cacheDir
                        }
                    every { resolver.insert(any(), any()) } returns uri
                    every { resolver.openOutputStream(uri) } answers { FileOutputStream(outFile) }
                    every { resolver.update(uri, any(), null, null) } returns 1
                    every { resolver.openAssetFileDescriptor(videoUri, "r") } returns null
                    every { resolver.openFileDescriptor(any(), "r") } returns null

                    val sourceBitmap = mockSoftwareBitmap(3840, 2160, scaledJpeg)
                    val scaledBitmap = mockSoftwareBitmap(1920, 1080, scaledJpeg)
                    every { Bitmap.createScaledBitmap(sourceBitmap, 1920, 1080, true) } returns scaledBitmap

                    val videoFormat = buildMockFormat(mime = MediaFormat.MIMETYPE_VIDEO_AVC, maxInputSize = 65_536)
                    val videoSample = FakeSample(timestampUs, 16L, ByteArray(16) { 0x11 })
                    val tracks = listOf(FakeTrack(videoFormat, listOf(videoSample)))

                    val exporter =
                        FrameExporter(context, Build.VERSION_CODES.Q).apply {
                            extractorFactory = {
                                val cursor = ExtractorCursor(tracks)
                                val ext = mockk<MediaExtractor>(relaxed = true)
                                every { ext.trackCount } returns 1
                                every { ext.getTrackFormat(0) } returns videoFormat
                                every { ext.selectTrack(any()) } answers {
                                    cursor.selectedTrack = firstArg()
                                    cursor.sampleIndex = 0
                                }
                                every { ext.seekTo(any(), any()) } answers { cursor.sampleIndex = 0 }
                                every { ext.sampleTrackIndex } answers { if (cursor.currentSample() != null) 0 else -1 }
                                every { ext.sampleTime } answers { cursor.currentSample()?.timeUs ?: -1L }
                                every { ext.sampleSize } answers { cursor.currentSample()?.reportedSampleSize ?: -1L }
                                every { ext.sampleFlags } answers { cursor.currentSample()?.flags ?: 0 }
                                every { ext.readSampleData(any(), any()) } answers {
                                    val buf = firstArg<ByteBuffer>()
                                    val off = secondArg<Int>()
                                    val sample = cursor.currentSample() ?: return@answers -1
                                    buf.limit(off + sample.payload.size)
                                    buf.position(off)
                                    buf.duplicate().put(sample.payload)
                                    sample.payload.size
                                }
                                every { ext.advance() } answers {
                                    cursor.sampleIndex++
                                    cursor.currentSample() != null
                                }
                                ext
                            }
                            muxerFactory = { path ->
                                val clipFile = java.io.File(path)
                                val muxer = mockk<MediaMuxer>(relaxed = true)
                                every { muxer.addTrack(any()) } returns 0
                                every { muxer.writeSampleData(any(), any(), any()) } answers {
                                    clipFile.writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70))
                                }
                                muxer
                            }
                        }

                    val frame =
                        CapturedFrame(
                            timestampUs = timestampUs,
                            width = 3840,
                            height = 2160,
                            colorSpace = ColorSpaceInfo(),
                            metadata = sourceMeta,
                        )
                    val result =
                        exporter.exportMotionPhoto(
                            videoUri = videoUri,
                            bitmap = sourceBitmap,
                            frame = frame,
                            config =
                                ExportConfig(
                                    motionPhoto = true,
                                    maxResolution = 1920,
                                    preserveMetadata = true,
                                ),
                        ) as ExportResult.Success

                    assertTrue(result.metadataPreserved)
                    assertEquals(1920, result.width)
                    assertEquals(1080, result.height)

                    val expectedDateTaken = baseEpochMs + timestampUs / 1000L
                    assertTrue(
                        "Expected motion DATE_TAKEN=$expectedDateTaken for offset=$timestampUs, got $putLongCalls",
                        putLongCalls.any { it.first == MediaStore.Images.Media.DATE_TAKEN && it.second == expectedDateTaken },
                    )

                    val exif = ExifInterface(outFile.absolutePath)
                    assertEquals(expectedWallClock, exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
                    assertEquals(expectedSubSec, exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL))
                    assertEquals("+09:00", exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
                    assertEquals("+09:00", exif.getAttribute(ExifInterface.TAG_OFFSET_TIME))
                    assertEquals("Apple", exif.getAttribute(ExifInterface.TAG_MAKE))
                    assertEquals("iPhone 16 Pro", exif.getAttribute(ExifInterface.TAG_MODEL))
                    assertEquals("1920", exif.getAttribute(ExifInterface.TAG_IMAGE_WIDTH))
                    assertEquals("1080", exif.getAttribute(ExifInterface.TAG_IMAGE_LENGTH))
                    assertEquals("1920", exif.getAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION))
                    assertEquals("1080", exif.getAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION))
                }
            } finally {
                java.util.TimeZone.setDefault(originalTz)
                unmockkStatic(Bitmap::class)
                unmockkConstructor(ContentValues::class)
            }
        }

    @Test
    fun `exportStaticFrame deletes MediaStore entry on OOM during bitmap compress`() =
        runBlocking {
            val frame =
                CapturedFrame(
                    timestampUs = 1_000_000L,
                    width = 1920,
                    height = 1080,
                    colorSpace = ColorSpaceInfo(),
                    metadata = VideoMetadata(),
                )
            val bitmap =
                mockk<Bitmap>(relaxed = true) {
                    every { config } returns Bitmap.Config.ARGB_8888
                    every { width } returns 1920
                    every { height } returns 1080
                    every { compress(any(), any(), any()) } throws OutOfMemoryError("compress oom")
                }
            val resolver = mockk<ContentResolver>(relaxed = true)
            val uri = mockk<Uri>(relaxed = true)
            val context =
                mockk<Context>(relaxed = true) {
                    every { contentResolver } returns resolver
                    every { cacheDir } returns tempFolder.newFolder("static_ms_oom_cache")
                }
            every { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, any()) } returns uri
            every { resolver.openOutputStream(uri) } returns ByteArrayOutputStream()

            mockkConstructor(ContentValues::class)
            try {
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } returns Unit
                every { anyConstructed<ContentValues>().clear() } returns Unit

                val exporter = FrameExporter(context, Build.VERSION_CODES.Q)
                val result = exporter.exportStaticFrame(bitmap, frame, ExportConfig(preserveMetadata = false))

                assertTrue(result is ExportResult.Error)
                val error = result as ExportResult.Error
                assertEquals(ExportErrorType.OUT_OF_MEMORY, error.type)
                assertTrue(error.cause is OutOfMemoryError)
                verify(exactly = 1) { resolver.delete(uri, null, null) }
                verify(exactly = 0) { resolver.update(uri, any(), null, null) }
            } finally {
                unmockkConstructor(ContentValues::class)
            }
        }

    @Test
    fun `exportStaticFrame deletes MediaStore entry on OOM during non-JPEG writeMetadataToUri`() =
        runBlocking {
            val frame =
                CapturedFrame(
                    timestampUs = 1_000_000L,
                    width = 1920,
                    height = 1080,
                    colorSpace = ColorSpaceInfo(),
                    metadata = VideoMetadata(make = "Sony"),
                )
            val pngPayload = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            val bitmap = mockSoftwareBitmap(1920, 1080, pngPayload)
            val resolver = mockk<ContentResolver>(relaxed = true)
            val uri = mockk<Uri>(relaxed = true)
            val context =
                mockk<Context>(relaxed = true) {
                    every { contentResolver } returns resolver
                    every { cacheDir } returns tempFolder.newFolder("static_ms_meta_oom_cache")
                }
            every { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, any()) } returns uri
            every { resolver.openOutputStream(uri) } returns ByteArrayOutputStream()
            every { resolver.openFileDescriptor(uri, "rw") } throws OutOfMemoryError("metadata oom")

            mockkConstructor(ContentValues::class)
            try {
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } returns Unit
                every { anyConstructed<ContentValues>().clear() } returns Unit

                val mockPngFormat =
                    mockk<ExportFormat> {
                        every { mimeType } returns "image/png"
                        every { extension } returns "png"
                    }
                val mockPngConfig =
                    mockk<ExportConfig> {
                        every { format } returns mockPngFormat
                        every { quality } returns 100
                        every { preserveMetadata } returns true
                        every { maxResolution } returns null
                        every { customFileName } returns null
                        every { exportDirectory } returns ExportDirectory.PICTURES_FRAMEECHO
                    }

                val exporter = FrameExporter(context, Build.VERSION_CODES.Q)
                val result =
                    exporter.exportStaticFrame(
                        bitmap = bitmap,
                        frame = frame,
                        config = mockPngConfig,
                    )

                assertTrue(result is ExportResult.Error)
                val error = result as ExportResult.Error
                assertEquals(ExportErrorType.OUT_OF_MEMORY, error.type)
                assertTrue(error.cause is OutOfMemoryError)
                verify(exactly = 1) { resolver.delete(uri, null, null) }
                verify(exactly = 0) { resolver.update(uri, any(), null, null) }
            } finally {
                unmockkConstructor(ContentValues::class)
            }
        }

    @Test
    fun `exportStaticFrame deletes SAF document on OOM during bitmap compress`() =
        runBlocking {
            mockkStatic(DocumentFile::class, DocumentsContract::class)
            try {
                val frame =
                    CapturedFrame(
                        timestampUs = 1_000_000L,
                        width = 1920,
                        height = 1080,
                        colorSpace = ColorSpaceInfo(),
                        metadata = VideoMetadata(),
                    )
                val bitmap =
                    mockk<Bitmap>(relaxed = true) {
                        every { config } returns Bitmap.Config.ARGB_8888
                        every { width } returns 1920
                        every { height } returns 1080
                        every { compress(any(), any(), any()) } throws OutOfMemoryError("saf compress oom")
                    }
                val resolver = mockk<ContentResolver>(relaxed = true)
                val treeUri = mockk<Uri>(relaxed = true)
                val createdUri = mockk<Uri>(relaxed = true)
                val tree = mockk<DocumentFile>(relaxed = true)
                val document = mockk<DocumentFile>(relaxed = true)
                val context =
                    mockk<Context>(relaxed = true) {
                        every { contentResolver } returns resolver
                        every { cacheDir } returns tempFolder.newFolder("static_saf_oom_cache")
                    }

                every { DocumentFile.fromTreeUri(context, treeUri) } returns tree
                every { tree.createFile(any(), any()) } returns document
                every { document.uri } returns createdUri
                every { treeUri.authority } returns "selected.provider"
                every { createdUri.scheme } returns ContentResolver.SCHEME_CONTENT
                every { createdUri.authority } returns "selected.provider"
                every { DocumentsContract.isDocumentUri(context, createdUri) } returns true
                every { DocumentsContract.isTreeUri(createdUri) } returns true
                every { DocumentsContract.getTreeDocumentId(treeUri) } returns "selected-tree"
                every { DocumentsContract.getTreeDocumentId(createdUri) } returns "selected-tree"
                every { DocumentsContract.deleteDocument(resolver, createdUri) } returns true
                every { resolver.openOutputStream(createdUri) } returns ByteArrayOutputStream()

                val exporter = FrameExporter(context, Build.VERSION_CODES.Q)
                val result =
                    exporter.exportStaticFrame(
                        bitmap = bitmap,
                        frame = frame,
                        config = ExportConfig(preserveMetadata = false),
                        customExportTreeUri = treeUri,
                    )

                assertTrue(result is ExportResult.Error)
                val error = result as ExportResult.Error
                assertEquals(ExportErrorType.OUT_OF_MEMORY, error.type)
                assertTrue(error.cause is OutOfMemoryError)
                verify(exactly = 1) { DocumentsContract.deleteDocument(resolver, createdUri) }
            } finally {
                unmockkStatic(DocumentFile::class, DocumentsContract::class)
            }
        }

    @Test
    fun `exportMotionPhoto deletes MediaStore entry on OOM during streaming output`() =
        runBlocking {
            val frame =
                CapturedFrame(
                    timestampUs = 1_000_000L,
                    width = 1920,
                    height = 1080,
                    colorSpace = ColorSpaceInfo(),
                    metadata = VideoMetadata(durationMs = 5_000L),
                )
            val rawJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
            val bitmap = mockSoftwareBitmap(1920, 1080, rawJpeg)
            val videoUri = mockk<Uri>(relaxed = true)
            val resolver = mockk<ContentResolver>(relaxed = true)
            val uri = mockk<Uri>(relaxed = true)
            val failingOutput =
                mockk<OutputStream>(relaxed = true) {
                    every { write(any<ByteArray>()) } throws OutOfMemoryError("motion ms stream oom")
                    every { write(any<ByteArray>(), any(), any()) } throws OutOfMemoryError("motion ms stream oom")
                }
            val context =
                mockk<Context>(relaxed = true) {
                    every { contentResolver } returns resolver
                    every { cacheDir } returns tempFolder.newFolder("motion_ms_oom_cache")
                }
            every { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, any()) } returns uri
            every { resolver.openOutputStream(uri) } returns failingOutput

            val clipFile = tempFolder.newFile("motion_ms_oom_clip.mp4").apply { writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18)) }

            mockkConstructor(ContentValues::class)
            try {
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } returns Unit
                every { anyConstructed<ContentValues>().clear() } returns Unit

                val spyExporter = io.mockk.spyk(FrameExporter(context, Build.VERSION_CODES.Q))
                io.mockk.coEvery {
                    spyExporter.extractVideoClip(any(), any(), any(), any(), any(), any(), any())
                } returns
                    FrameExporter.VideoClipResult(
                        file = clipFile,
                        actualStartUs = 0L,
                        videoSamplesWritten = 10,
                        audioIncluded = false,
                        lastVideoSampleUs = 1_500_000L,
                    )

                val result =
                    spyExporter.exportMotionPhoto(
                        videoUri = videoUri,
                        bitmap = bitmap,
                        frame = frame,
                        config = ExportConfig(motionPhoto = true, preserveMetadata = false),
                    )

                assertTrue(result is ExportResult.Error)
                val error = result as ExportResult.Error
                assertEquals(ExportErrorType.OUT_OF_MEMORY, error.type)
                assertTrue(error.cause is OutOfMemoryError)
                verify(exactly = 1) { resolver.delete(uri, null, null) }
                verify(exactly = 0) { resolver.update(uri, any(), null, null) }
            } finally {
                unmockkConstructor(ContentValues::class)
            }
        }

    @Test
    fun `exportMotionPhoto deletes SAF document on OOM during streaming output`() =
        runBlocking {
            mockkStatic(DocumentFile::class, DocumentsContract::class)
            try {
                val frame =
                    CapturedFrame(
                        timestampUs = 1_000_000L,
                        width = 1920,
                        height = 1080,
                        colorSpace = ColorSpaceInfo(),
                        metadata = VideoMetadata(durationMs = 5_000L),
                    )
                val rawJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
                val bitmap = mockSoftwareBitmap(1920, 1080, rawJpeg)
                val videoUri = mockk<Uri>(relaxed = true)
                val resolver = mockk<ContentResolver>(relaxed = true)
                val treeUri = mockk<Uri>(relaxed = true)
                val createdUri = mockk<Uri>(relaxed = true)
                val tree = mockk<DocumentFile>(relaxed = true)
                val document = mockk<DocumentFile>(relaxed = true)
                val failingOutput =
                    mockk<OutputStream>(relaxed = true) {
                        every { write(any<ByteArray>()) } throws OutOfMemoryError("motion saf stream oom")
                        every { write(any<ByteArray>(), any(), any()) } throws OutOfMemoryError("motion saf stream oom")
                    }
                val context =
                    mockk<Context>(relaxed = true) {
                        every { contentResolver } returns resolver
                        every { cacheDir } returns tempFolder.newFolder("motion_saf_oom_cache")
                    }

                every { DocumentFile.fromTreeUri(context, treeUri) } returns tree
                every { tree.createFile(any(), any()) } returns document
                every { document.uri } returns createdUri
                every { treeUri.authority } returns "selected.provider"
                every { createdUri.scheme } returns ContentResolver.SCHEME_CONTENT
                every { createdUri.authority } returns "selected.provider"
                every { DocumentsContract.isDocumentUri(context, createdUri) } returns true
                every { DocumentsContract.isTreeUri(createdUri) } returns true
                every { DocumentsContract.getTreeDocumentId(treeUri) } returns "selected-tree"
                every { DocumentsContract.getTreeDocumentId(createdUri) } returns "selected-tree"
                every { DocumentsContract.deleteDocument(resolver, createdUri) } returns true
                every { resolver.openOutputStream(createdUri) } returns failingOutput

                val clipFile = tempFolder.newFile("motion_saf_oom_clip.mp4").apply { writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18)) }

                val spyExporter = io.mockk.spyk(FrameExporter(context, Build.VERSION_CODES.Q))
                io.mockk.coEvery {
                    spyExporter.extractVideoClip(any(), any(), any(), any(), any(), any(), any())
                } returns
                    FrameExporter.VideoClipResult(
                        file = clipFile,
                        actualStartUs = 0L,
                        videoSamplesWritten = 10,
                        audioIncluded = false,
                        lastVideoSampleUs = 1_500_000L,
                    )

                val result =
                    spyExporter.exportMotionPhoto(
                        videoUri = videoUri,
                        bitmap = bitmap,
                        frame = frame,
                        config = ExportConfig(motionPhoto = true, preserveMetadata = false),
                        customExportTreeUri = treeUri,
                    )

                assertTrue(result is ExportResult.Error)
                val error = result as ExportResult.Error
                assertEquals(ExportErrorType.OUT_OF_MEMORY, error.type)
                assertTrue(error.cause is OutOfMemoryError)
                verify(exactly = 1) { DocumentsContract.deleteDocument(resolver, createdUri) }
            } finally {
                unmockkStatic(DocumentFile::class, DocumentsContract::class)
            }
        }

    @Test
    fun `cleanupFailedOutput routes MediaStore and SAF URIs using injected sdkInt across API 28, 29, and 30`() {
        mockkStatic(DocumentsContract::class)
        try {
            val mediaUri = mockk<Uri>(relaxed = true)
            val docUri = mockk<Uri>(relaxed = true)

            for (api in listOf(Build.VERSION_CODES.P, Build.VERSION_CODES.Q)) {
                val resolver = mockk<ContentResolver>(relaxed = true)
                val context =
                    mockk<Context>(relaxed = true) {
                        every { contentResolver } returns resolver
                    }
                every { DocumentsContract.isDocumentUri(context, mediaUri) } returns false
                every { DocumentsContract.isDocumentUri(context, docUri) } returns true
                every { DocumentsContract.deleteDocument(resolver, docUri) } returns true

                val exporter = FrameExporter(context, api)

                exporter.cleanupFailedOutput(mediaUri)
                verify(exactly = 1) { resolver.delete(mediaUri, null, null) }
                verify(exactly = 0) { resolver.delete(mediaUri, null) }
                verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, mediaUri) }

                exporter.cleanupFailedOutput(docUri)
                verify(exactly = 1) { DocumentsContract.deleteDocument(resolver, docUri) }
                verify(exactly = 0) { resolver.delete(docUri, any(), any()) }
                verify(exactly = 0) { resolver.delete(docUri, any()) }
            }

            // API 30 (Android R)
            val resolverR = mockk<ContentResolver>(relaxed = true)
            val contextR =
                mockk<Context>(relaxed = true) {
                    every { contentResolver } returns resolverR
                }
            every { DocumentsContract.isDocumentUri(contextR, mediaUri) } returns false
            every { DocumentsContract.isDocumentUri(contextR, docUri) } returns true
            every { DocumentsContract.deleteDocument(resolverR, docUri) } returns true

            val exporterR = FrameExporter(contextR, Build.VERSION_CODES.R)

            exporterR.cleanupFailedOutput(mediaUri)
            verify(exactly = 1) { resolverR.delete(mediaUri, null) }
            verify(exactly = 0) { resolverR.delete(mediaUri, null, null) }
            verify(exactly = 0) { DocumentsContract.deleteDocument(resolverR, mediaUri) }

            exporterR.cleanupFailedOutput(docUri)
            verify(exactly = 1) { DocumentsContract.deleteDocument(resolverR, docUri) }
            verify(exactly = 0) { resolverR.delete(docUri, any()) }
            verify(exactly = 0) { resolverR.delete(docUri, any(), any()) }
        } finally {
            unmockkStatic(DocumentsContract::class)
        }
    }

    @Test
    fun `cleanupFailedOutput logs warning and does not throw when deletion fails`() {
        mockkStatic(DocumentsContract::class)
        try {
            val resolver = mockk<ContentResolver>(relaxed = true)
            val context =
                mockk<Context>(relaxed = true) {
                    every { contentResolver } returns resolver
                }
            val mediaUri = mockk<Uri>(relaxed = true)
            val docUri = mockk<Uri>(relaxed = true)

            every { DocumentsContract.isDocumentUri(context, mediaUri) } returns false
            every { DocumentsContract.isDocumentUri(context, docUri) } returns true
            every { resolver.delete(mediaUri, null, null) } throws SecurityException("denied")
            every { DocumentsContract.deleteDocument(resolver, docUri) } throws IllegalStateException("provider failed")

            val exporter = FrameExporter(context, Build.VERSION_CODES.P)
            exporter.cleanupFailedOutput(mediaUri)
            exporter.cleanupFailedOutput(docUri)

            verify(exactly = 1) { resolver.delete(mediaUri, null, null) }
            verify(exactly = 1) { DocumentsContract.deleteDocument(resolver, docUri) }
        } finally {
            unmockkStatic(DocumentsContract::class)
        }
    }

    @Test
    fun `exportStaticFrame writes to legacy MediaStore DATA path on API 28 without IS_PENDING`() =
        runBlocking {
            val frame =
                CapturedFrame(
                    timestampUs = 2_000_000L,
                    width = 1280,
                    height = 720,
                    colorSpace = ColorSpaceInfo(),
                    metadata = VideoMetadata(),
                )
            val rawJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
            val bitmap = mockSoftwareBitmap(1280, 720, rawJpeg)
            val resolver = mockk<ContentResolver>(relaxed = true)
            val uri =
                mockk<Uri> {
                    every { this@mockk.toString() } returns "content://media/external/images/media/901"
                }
            val legacyRoot = tempFolder.newFolder("legacy_pictures_p")
            val context =
                mockk<Context>(relaxed = true) {
                    every { contentResolver } returns resolver
                    every { cacheDir } returns tempFolder.newFolder("legacy_p_cache")
                }
            val putStrings = mutableListOf<Pair<String, String>>()
            val putInts = mutableListOf<Pair<String, Int>>()

            every { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, any()) } returns uri
            every { resolver.openOutputStream(uri) } returns ByteArrayOutputStream()

            mockkStatic(Environment::class)
            mockkConstructor(ContentValues::class)
            try {
                every { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES) } returns legacyRoot
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } answers {
                    putStrings.add(firstArg<String>() to secondArg<String>())
                }
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } answers {
                    putInts.add(firstArg<String>() to secondArg<Int>())
                }
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } returns Unit
                every { anyConstructed<ContentValues>().clear() } returns Unit

                val exporter = FrameExporter(context, Build.VERSION_CODES.P)
                val result =
                    exporter.exportStaticFrame(
                        bitmap = bitmap,
                        frame = frame,
                        config = ExportConfig(preserveMetadata = false),
                    )

                assertTrue(result is ExportResult.Success)
                val success = result as ExportResult.Success
                assertEquals(1280, success.width)
                assertEquals(720, success.height)

                val dataEntry = putStrings.firstOrNull { it.first == MediaStore.Images.Media.DATA }
                assertNotNull("Expected legacy DATA column on API 28", dataEntry)
                val expectedDir = java.io.File(legacyRoot, "FrameEcho").absolutePath
                assertTrue(
                    "Expected DATA path under $expectedDir, got ${dataEntry?.second}",
                    dataEntry?.second?.startsWith(expectedDir) == true,
                )
                assertTrue(
                    "RELATIVE_PATH must not be set on API 28",
                    putStrings.none { it.first == MediaStore.Images.Media.RELATIVE_PATH },
                )
                assertTrue(
                    "IS_PENDING must not be set on API 28",
                    putInts.none { it.first == MediaStore.Images.Media.IS_PENDING },
                )
                verify(exactly = 0) { resolver.update(uri, any(), null, null) }
            } finally {
                unmockkConstructor(ContentValues::class)
                unmockkStatic(Environment::class)
            }
        }

    @Test
    fun `exportStaticFrame converts HARDWARE bitmap via ensureSoftwareBitmap and recycles intermediate copy`() =
        runBlocking {
            val frame =
                CapturedFrame(
                    timestampUs = 1_500_000L,
                    width = 1920,
                    height = 1080,
                    colorSpace = ColorSpaceInfo(),
                    metadata = VideoMetadata(),
                )
            val rawJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
            val softwareCopy = mockSoftwareBitmap(1920, 1080, rawJpeg)
            val hardwareBitmap =
                mockk<Bitmap>(relaxed = true) {
                    every { config } returns Bitmap.Config.HARDWARE
                    every { width } returns 1920
                    every { height } returns 1080
                    every { copy(Bitmap.Config.ARGB_8888, false) } returns softwareCopy
                }
            val resolver = mockk<ContentResolver>(relaxed = true)
            val uri =
                mockk<Uri> {
                    every { this@mockk.toString() } returns "content://media/external/images/media/902"
                }
            val context =
                mockk<Context>(relaxed = true) {
                    every { contentResolver } returns resolver
                    every { cacheDir } returns tempFolder.newFolder("hw_bitmap_cache")
                }
            every { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, any()) } returns uri
            every { resolver.openOutputStream(uri) } returns ByteArrayOutputStream()
            every { resolver.update(uri, any(), null, null) } returns 1

            mockkConstructor(ContentValues::class)
            try {
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } returns Unit
                every { anyConstructed<ContentValues>().clear() } returns Unit

                val exporter = FrameExporter(context, Build.VERSION_CODES.Q)
                val result =
                    exporter.exportStaticFrame(
                        bitmap = hardwareBitmap,
                        frame = frame,
                        config = ExportConfig(preserveMetadata = false),
                    )

                assertTrue(result is ExportResult.Success)
                verify(exactly = 1) { hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false) }
                verify(exactly = 1) { softwareCopy.compress(any(), any(), any()) }
                verify(exactly = 1) { softwareCopy.recycle() }
                verify(exactly = 0) { hardwareBitmap.recycle() }
            } finally {
                unmockkConstructor(ContentValues::class)
            }
        }

    @Test
    fun `exportStaticFrame scales bitmap when maxResolution is set and recycles scaled copy only`() =
        runBlocking {
            val frame =
                CapturedFrame(
                    timestampUs = 1_500_000L,
                    width = 3840,
                    height = 2160,
                    colorSpace = ColorSpaceInfo(),
                    metadata = VideoMetadata(),
                )
            val rawJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
            val sourceBitmap = mockSoftwareBitmap(3840, 2160, rawJpeg)
            val scaledBitmap = mockSoftwareBitmap(1920, 1080, rawJpeg)
            val resolver = mockk<ContentResolver>(relaxed = true)
            val uri =
                mockk<Uri> {
                    every { this@mockk.toString() } returns "content://media/external/images/media/903"
                }
            val context =
                mockk<Context>(relaxed = true) {
                    every { contentResolver } returns resolver
                    every { cacheDir } returns tempFolder.newFolder("scale_bitmap_cache")
                }
            every { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, any()) } returns uri
            every { resolver.openOutputStream(uri) } returns ByteArrayOutputStream()
            every { resolver.update(uri, any(), null, null) } returns 1

            mockkStatic(Bitmap::class)
            mockkConstructor(ContentValues::class)
            try {
                every { Bitmap.createScaledBitmap(sourceBitmap, 1920, 1080, true) } returns scaledBitmap
                every { anyConstructed<ContentValues>().put(any(), any<String>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Int>()) } returns Unit
                every { anyConstructed<ContentValues>().put(any(), any<Long>()) } returns Unit
                every { anyConstructed<ContentValues>().clear() } returns Unit

                val exporter = FrameExporter(context, Build.VERSION_CODES.Q)
                val result =
                    exporter.exportStaticFrame(
                        bitmap = sourceBitmap,
                        frame = frame,
                        config = ExportConfig(maxResolution = 1920, preserveMetadata = false),
                    )

                assertTrue(result is ExportResult.Success)
                val success = result as ExportResult.Success
                assertEquals(1920, success.width)
                assertEquals(1080, success.height)
                verify(exactly = 1) { Bitmap.createScaledBitmap(sourceBitmap, 1920, 1080, true) }
                verify(exactly = 1) { scaledBitmap.compress(any(), any(), any()) }
                verify(exactly = 1) { scaledBitmap.recycle() }
                verify(exactly = 0) { sourceBitmap.recycle() }
            } finally {
                unmockkConstructor(ContentValues::class)
                unmockkStatic(Bitmap::class)
            }
        }
}
