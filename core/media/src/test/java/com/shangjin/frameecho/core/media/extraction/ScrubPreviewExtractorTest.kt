package com.shangjin.frameecho.core.media.extraction

import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScrubPreviewExtractorTest {

    private class FakePreviewSession(
        val uri: Uri,
        val shortSidePx: Int,
        val selector: MediaCodecSelector,
        private val onExtract: suspend (Long) -> Bitmap?
    ) : PreviewDecoderSession {
        val requestedPositions = mutableListOf<Long>()
        var closeCount: Int = 0
            private set

        override suspend fun extractFrame(positionMs: Long): Bitmap? {
            requestedPositions.add(positionMs)
            return onExtract(positionMs)
        }

        override fun close() {
            closeCount += 1
        }
    }

    @Test
    fun `prepare uses MediaCodecSelector DEFAULT and warmUp is idempotent at 0ms`() = runTest {
        val uri = mockk<Uri>()
        val warmBitmap = mockk<Bitmap>(relaxed = true)
        val scrubBitmap = mockk<Bitmap>(relaxed = true)
        val createdSessions = mutableListOf<FakePreviewSession>()

        val extractor = ScrubPreviewExtractor(
            previewShortSidePx = 360,
            sessionFactory = PreviewSessionFactory { targetUri, shortSidePx, selector ->
                FakePreviewSession(targetUri, shortSidePx, selector) { posMs ->
                    if (posMs == 0L) warmBitmap else scrubBitmap
                }.also { createdSessions.add(it) }
            }
        )

        extractor.prepare(uri)
        assertEquals(1, createdSessions.size)
        assertSame(uri, createdSessions.single().uri)
        assertEquals(360, createdSessions.single().shortSidePx)
        assertSame(MediaCodecSelector.DEFAULT, createdSessions.single().selector)

        extractor.warmUp()
        // Calling warmUp() repeatedly on an already-warmed session must not re-decode 0ms
        extractor.warmUp()
        assertEquals(listOf(0L), createdSessions.single().requestedPositions)

        val result = extractor.frameAt(4_200L)
        assertSame(scrubBitmap, result)
        assertEquals(listOf(0L, 4_200L), createdSessions.single().requestedPositions)

        extractor.release()
        assertEquals(1, createdSessions.single().closeCount)
    }

    @Test
    fun `hardware failure during warmUp rebuilds PREFER_SOFTWARE session and reuses it across drag`() = runTest {
        val uri = mockk<Uri>()
        val warmBitmap = mockk<Bitmap>(relaxed = true)
        val targetBitmap = mockk<Bitmap>(relaxed = true)
        val createdSessions = mutableListOf<FakePreviewSession>()

        val extractor = ScrubPreviewExtractor(
            sessionFactory = PreviewSessionFactory { targetUri, shortSidePx, selector ->
                FakePreviewSession(targetUri, shortSidePx, selector) { posMs ->
                    if (selector === MediaCodecSelector.DEFAULT) {
                        throw IllegalStateException("Hardware codec instance limit reached")
                    }
                    if (posMs == 0L) warmBitmap else targetBitmap
                }.also { createdSessions.add(it) }
            }
        )

        extractor.prepare(uri)
        extractor.warmUp()

        assertEquals(2, createdSessions.size)
        val hwSession = createdSessions[0]
        val swSession = createdSessions[1]
        assertSame(MediaCodecSelector.DEFAULT, hwSession.selector)
        assertEquals(1, hwSession.closeCount)
        assertEquals(listOf(0L), hwSession.requestedPositions)

        assertSame(MediaCodecSelector.PREFER_SOFTWARE, swSession.selector)
        assertEquals(0, swSession.closeCount)
        assertEquals(listOf(0L), swSession.requestedPositions)

        // Repeated prepare(sameUri) and subsequent frameAt() keep using the fallback SW session
        extractor.prepare(uri)
        assertEquals(2, createdSessions.size)
        assertSame(targetBitmap, extractor.frameAt(8_500L))
        assertEquals(listOf(0L, 8_500L), swSession.requestedPositions)
    }

    @Test
    fun `hardware failure during frameAt falls back once to PREFER_SOFTWARE and returns frame`() = runTest {
        val uri = mockk<Uri>()
        val fallbackBitmap = mockk<Bitmap>(relaxed = true)
        val createdSessions = mutableListOf<FakePreviewSession>()

        val extractor = ScrubPreviewExtractor(
            sessionFactory = PreviewSessionFactory { targetUri, shortSidePx, selector ->
                FakePreviewSession(targetUri, shortSidePx, selector) { _ ->
                    if (selector === MediaCodecSelector.DEFAULT) {
                        throw RuntimeException("MediaCodecVideoDecoderException")
                    }
                    fallbackBitmap
                }.also { createdSessions.add(it) }
            }
        )

        extractor.prepare(uri)
        val frame = extractor.frameAt(12_340L)

        assertSame(fallbackBitmap, frame)
        assertEquals(2, createdSessions.size)
        assertSame(MediaCodecSelector.DEFAULT, createdSessions[0].selector)
        assertEquals(1, createdSessions[0].closeCount)
        assertEquals(listOf(12_340L), createdSessions[0].requestedPositions)

        assertSame(MediaCodecSelector.PREFER_SOFTWARE, createdSessions[1].selector)
        assertEquals(0, createdSessions[1].closeCount)
        assertEquals(listOf(12_340L), createdSessions[1].requestedPositions)

        // Subsequent warmUp() after successful frameAt() is a no-op
        extractor.warmUp()
        assertEquals(listOf(12_340L), createdSessions[1].requestedPositions)
    }

    @Test
    fun `returns null safely and closes both sessions when hardware and software decoders both fail`() = runTest {
        val uri = mockk<Uri>()
        val createdSessions = mutableListOf<FakePreviewSession>()

        val extractor = ScrubPreviewExtractor(
            sessionFactory = PreviewSessionFactory { targetUri, shortSidePx, selector ->
                FakePreviewSession(targetUri, shortSidePx, selector) {
                    throw IllegalStateException("Unsupported profile on $selector")
                }.also { createdSessions.add(it) }
            }
        )

        extractor.prepare(uri)
        val frame = extractor.frameAt(3_000L)

        assertNull(frame)
        assertEquals(2, createdSessions.size)
        assertSame(MediaCodecSelector.DEFAULT, createdSessions[0].selector)
        assertEquals(1, createdSessions[0].closeCount)
        assertSame(MediaCodecSelector.PREFER_SOFTWARE, createdSessions[1].selector)
        assertEquals(1, createdSessions[1].closeCount)

        // Further frameAt calls within the same failed session short-circuit without thrashing codecs
        assertNull(extractor.frameAt(6_000L))
        assertEquals(2, createdSessions.size)
    }

    @Test
    fun `coroutine cancellation during warmUp does not trigger software fallback`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val uri = mockk<Uri>()
            val gate = CompletableDeferred<Bitmap?>()
            val createdSelectors = mutableListOf<MediaCodecSelector>()
            var cancelled = false

            val extractor = ScrubPreviewExtractor(
                sessionFactory = PreviewSessionFactory { targetUri, shortSidePx, selector ->
                    createdSelectors.add(selector)
                    FakePreviewSession(targetUri, shortSidePx, selector) {
                        try {
                            gate.await()
                        } catch (e: CancellationException) {
                            cancelled = true
                            throw e
                        }
                    }
                }
            )

            extractor.prepare(uri)
            val job = launch { extractor.warmUp() }
            runCurrent()
            assertEquals(listOf(MediaCodecSelector.DEFAULT), createdSelectors)

            job.cancel()
            runCurrent()
            assertTrue(cancelled)
            assertFalse(createdSelectors.contains(MediaCodecSelector.PREFER_SOFTWARE))
        }
    }

    @Test
    fun `switching URI resets codec selector back to MediaCodecSelector DEFAULT`() = runTest {
        val uri1 = mockk<Uri>()
        val uri2 = mockk<Uri>()
        val bitmap = mockk<Bitmap>(relaxed = true)
        val createdSessions = mutableListOf<FakePreviewSession>()

        val extractor = ScrubPreviewExtractor(
            sessionFactory = PreviewSessionFactory { targetUri, shortSidePx, selector ->
                FakePreviewSession(targetUri, shortSidePx, selector) {
                    if (targetUri === uri1 && selector === MediaCodecSelector.DEFAULT) {
                        throw RuntimeException("HW busy on uri1")
                    }
                    bitmap
                }.also { createdSessions.add(it) }
            }
        )

        extractor.prepare(uri1)
        assertSame(bitmap, extractor.frameAt(1_000L))
        assertEquals(
            listOf(MediaCodecSelector.DEFAULT, MediaCodecSelector.PREFER_SOFTWARE),
            createdSessions.map { it.selector }
        )

        extractor.prepare(uri2)
        assertEquals(1, createdSessions[1].closeCount)
        assertEquals(3, createdSessions.size)
        assertSame(MediaCodecSelector.DEFAULT, createdSessions[2].selector)
        assertSame(bitmap, extractor.frameAt(2_000L))
    }

    @Test
    fun `createMedia3PreviewExtractor configures Builder with setMediaCodecSelector and CLOSEST_SYNC`() {
        val className = "com.shangjin.frameecho.core.media.extraction.ScrubPreviewExtractorKt"
        val resourcePath = className.replace('.', '/') + ".class"
        val classUrl = ScrubPreviewExtractor::class.java.classLoader!!.getResource(resourcePath)
        assertNotNull("Compiled class not found: $resourcePath", classUrl)

        val javapBin = File(System.getProperty("java.home"), "bin/javap").let {
            if (it.exists()) it.absolutePath else "javap"
        }
        val command = if (classUrl!!.protocol == "jar") {
            val jarConn = classUrl.openConnection() as java.net.JarURLConnection
            val jarFile = File(jarConn.jarFileURL.toURI())
            listOf(javapBin, "-cp", jarFile.absolutePath, "-c", "-p", className)
        } else {
            listOf(javapBin, "-c", "-p", File(classUrl.toURI()).absolutePath)
        }
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val disassembly = process.inputStream.bufferedReader().readText()
        assertEquals("javap failed: $disassembly", 0, process.waitFor())

        assertTrue(
            "createMedia3PreviewExtractor must call Presentation.createForShortSide",
            disassembly.contains("Presentation.createForShortSide")
        )
        assertTrue(
            "createMedia3PreviewExtractor must configure SeekParameters.CLOSEST_SYNC",
            disassembly.contains("SeekParameters.CLOSEST_SYNC")
        )
        assertTrue(
            "createMedia3PreviewExtractor must pass MediaCodecSelector via Builder.setMediaCodecSelector",
            disassembly.contains("FrameExtractor\$Builder.setMediaCodecSelector")
        )
    }
}
