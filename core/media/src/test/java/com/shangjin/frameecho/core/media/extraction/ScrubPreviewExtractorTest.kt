package com.shangjin.frameecho.core.media.extraction

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.decoder.DecoderException
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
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
import java.io.File
import java.io.IOException
import androidx.media3.inspector.FrameExtractor as Media3FrameExtractor

@OptIn(ExperimentalCoroutinesApi::class)
class ScrubPreviewExtractorTest {
    private class FakePreviewSession(
        val uri: Uri,
        val shortSidePx: Int,
        val selector: MediaCodecSelector,
        private val onExtract: suspend (Long) -> Bitmap?,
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
    fun `prepare uses MediaCodecSelector DEFAULT and warmUp is idempotent at 0ms`() =
        runTest {
            val uri = mockk<Uri>()
            val warmBitmap = mockk<Bitmap>(relaxed = true)
            val scrubBitmap = mockk<Bitmap>(relaxed = true)
            val createdSessions = mutableListOf<FakePreviewSession>()

            val extractor =
                ScrubPreviewExtractor(
                    previewShortSidePx = 360,
                    sessionFactory =
                        PreviewSessionFactory { targetUri, shortSidePx, selector ->
                            FakePreviewSession(targetUri, shortSidePx, selector) { posMs ->
                                if (posMs == 0L) warmBitmap else scrubBitmap
                            }.also { createdSessions.add(it) }
                        },
                )

            assertTrue(extractor.isSessionUnavailable)
            extractor.prepare(uri)
            assertFalse(extractor.isSessionUnavailable)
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
            assertTrue(extractor.isSessionUnavailable)
            assertEquals(1, createdSessions.single().closeCount)
        }

    @Test
    fun `hardware failure during warmUp rebuilds PREFER_SOFTWARE session and reuses it across drag`() =
        runTest {
            val uri = mockk<Uri>()
            val warmBitmap = mockk<Bitmap>(relaxed = true)
            val targetBitmap = mockk<Bitmap>(relaxed = true)
            val createdSessions = mutableListOf<FakePreviewSession>()

            val extractor =
                ScrubPreviewExtractor(
                    sessionFactory =
                        PreviewSessionFactory { targetUri, shortSidePx, selector ->
                            FakePreviewSession(targetUri, shortSidePx, selector) { posMs ->
                                if (selector === MediaCodecSelector.DEFAULT) {
                                    throw DecoderException("Hardware codec instance limit reached")
                                }
                                if (posMs == 0L) warmBitmap else targetBitmap
                            }.also { createdSessions.add(it) }
                        },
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
    fun `hardware failure during frameAt falls back once to PREFER_SOFTWARE and returns frame`() =
        runTest {
            val uri = mockk<Uri>()
            val fallbackBitmap = mockk<Bitmap>(relaxed = true)
            val createdSessions = mutableListOf<FakePreviewSession>()

            val extractor =
                ScrubPreviewExtractor(
                    sessionFactory =
                        PreviewSessionFactory { targetUri, shortSidePx, selector ->
                            FakePreviewSession(targetUri, shortSidePx, selector) { _ ->
                                if (selector === MediaCodecSelector.DEFAULT) {
                                    throw DecoderException("MediaCodecVideoDecoderException")
                                }
                                fallbackBitmap
                            }.also { createdSessions.add(it) }
                        },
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
    fun `transient non-codec error retries hardware session without degrading to PREFER_SOFTWARE`() =
        runTest {
            val uri = mockk<Uri>()
            val recoveredBitmap = mockk<Bitmap>(relaxed = true)
            val createdSessions = mutableListOf<FakePreviewSession>()
            var attempts = 0

            val extractor =
                ScrubPreviewExtractor(
                    sessionFactory =
                        PreviewSessionFactory { targetUri, shortSidePx, selector ->
                            FakePreviewSession(targetUri, shortSidePx, selector) {
                                attempts += 1
                                if (attempts == 1) {
                                    throw IOException("Transient seek read error")
                                }
                                recoveredBitmap
                            }.also { createdSessions.add(it) }
                        },
                )

            extractor.prepare(uri)
            val firstFrame = extractor.frameAt(3_200L)
            val secondFrame = extractor.frameAt(6_400L)

            assertSame(recoveredBitmap, firstFrame)
            assertSame(recoveredBitmap, secondFrame)
            assertEquals(2, createdSessions.size)
            assertSame(MediaCodecSelector.DEFAULT, createdSessions[0].selector)
            assertEquals(1, createdSessions[0].closeCount)
            assertSame(MediaCodecSelector.DEFAULT, createdSessions[1].selector)
            assertEquals(0, createdSessions[1].closeCount)
            assertEquals(listOf(3_200L, 6_400L), createdSessions[1].requestedPositions)
            assertFalse(createdSessions.any { it.selector === MediaCodecSelector.PREFER_SOFTWARE })
        }

    private fun testPlaybackException(
        message: String,
        cause: Throwable?,
        errorCode: Int,
    ): PlaybackException =
        object : PlaybackException(
            message,
            cause,
            errorCode,
            mockk<Bundle>(relaxed = true),
            0L,
        ) {}

    @Test
    fun `isDecoderRelatedFailure distinguishes Media3 codec errors from transient IO and timeout errors`() {
        val decoderPlaybackException =
            testPlaybackException(
                "Decoder init failed",
                null,
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            )
        val frameProcessorPlaybackException =
            testPlaybackException(
                "GL shader failure",
                null,
                PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED,
            )
        val ioPlaybackException =
            testPlaybackException(
                "Source read failure",
                IOException("EIO"),
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            )
        val timeoutPlaybackException =
            testPlaybackException(
                "Player seek timed out",
                null,
                PlaybackException.ERROR_CODE_TIMEOUT,
            )

        assertTrue(isDecoderRelatedFailure(decoderPlaybackException))
        assertTrue(isDecoderRelatedFailure(frameProcessorPlaybackException))
        assertTrue(isDecoderRelatedFailure(RuntimeException(DecoderException("Nested codec error"))))
        assertFalse(isDecoderRelatedFailure(ioPlaybackException))
        assertFalse(isDecoderRelatedFailure(timeoutPlaybackException))
        assertFalse(isDecoderRelatedFailure(IOException("Transient file glitch")))
        assertFalse(isDecoderRelatedFailure(IllegalStateException("Transient seek state")))
    }

    @Test
    fun `returns null safely, records diagnostics, and marks session unavailable when both decoders fail`() =
        runTest {
            val uri = mockk<Uri>()
            val createdSessions = mutableListOf<FakePreviewSession>()
            val recordedDiagnostics = mutableListOf<Pair<String, Throwable>>()

            val extractor =
                ScrubPreviewExtractor(
                    sessionFactory =
                        PreviewSessionFactory { targetUri, shortSidePx, selector ->
                            FakePreviewSession(targetUri, shortSidePx, selector) {
                                throw DecoderException("Unsupported profile on $selector")
                            }.also { createdSessions.add(it) }
                        },
                    onTerminalFailure = { msg, err ->
                        recordedDiagnostics.add(msg to err)
                    },
                )

            extractor.prepare(uri)
            assertFalse(extractor.isSessionUnavailable)
            val frame = extractor.frameAt(3_000L)

            assertNull(frame)
            assertTrue(extractor.isSessionUnavailable)
            assertEquals(2, createdSessions.size)
            assertSame(MediaCodecSelector.DEFAULT, createdSessions[0].selector)
            assertEquals(1, createdSessions[0].closeCount)
            assertSame(MediaCodecSelector.PREFER_SOFTWARE, createdSessions[1].selector)
            assertEquals(1, createdSessions[1].closeCount)

            assertEquals(1, recordedDiagnostics.size)
            assertTrue(recordedDiagnostics.single().first.contains("3000ms"))
            assertTrue(recordedDiagnostics.single().second is DecoderException)
            assertEquals(
                1,
                recordedDiagnostics
                    .single()
                    .second.suppressed.size,
            )

            // Further frameAt calls on an unprepared session short-circuit until prepare() is called again
            assertNull(extractor.frameAt(6_000L))
            assertEquals(2, createdSessions.size)
        }

    @Test
    fun `in-flight warmUp is immediately superseded by frameAt without waiting for 0ms completion`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val uri = mockk<Uri>()
            val hungWarmUpGate = CompletableDeferred<Bitmap?>()
            val targetBitmap = mockk<Bitmap>(relaxed = true)
            val createdSessions = mutableListOf<FakePreviewSession>()
            var warmUpCancelled = false

            val extractor =
                ScrubPreviewExtractor(
                    sessionFactory =
                        PreviewSessionFactory { targetUri, shortSidePx, selector ->
                            FakePreviewSession(targetUri, shortSidePx, selector) { posMs ->
                                if (posMs == 0L) {
                                    try {
                                        hungWarmUpGate.await()
                                    } catch (e: CancellationException) {
                                        warmUpCancelled = true
                                        throw e
                                    }
                                } else {
                                    targetBitmap
                                }
                            }.also { createdSessions.add(it) }
                        },
                )

            extractor.prepare(uri)
            val warmJob = launch { extractor.warmUp() }
            runCurrent()
            assertEquals(listOf(0L), createdSessions.single().requestedPositions)
            assertTrue(warmJob.isActive)

            var extractedTarget: Bitmap? = null
            val targetJob =
                launch {
                    extractedTarget = extractor.frameAt(5_400L)
                }
            runCurrent()

            assertTrue(warmUpCancelled)
            assertTrue(warmJob.isCompleted)
            assertFalse(warmJob.isCancelled)
            assertTrue(targetJob.isCompleted)
            assertSame(targetBitmap, extractedTarget)
            assertEquals(1, createdSessions.size)
            assertEquals(listOf(0L, 5_400L), createdSessions.single().requestedPositions)
        }
    }

    @Test
    fun `coroutine cancellation during warmUp does not trigger software fallback`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val uri = mockk<Uri>()
            val gate = CompletableDeferred<Bitmap?>()
            val createdSelectors = mutableListOf<MediaCodecSelector>()
            var cancelled = false

            val extractor =
                ScrubPreviewExtractor(
                    sessionFactory =
                        PreviewSessionFactory { targetUri, shortSidePx, selector ->
                            createdSelectors.add(selector)
                            FakePreviewSession(targetUri, shortSidePx, selector) {
                                try {
                                    gate.await()
                                } catch (e: CancellationException) {
                                    cancelled = true
                                    throw e
                                }
                            }
                        },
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
    fun `switching URI resets codec selector back to MediaCodecSelector DEFAULT`() =
        runTest {
            val uri1 = mockk<Uri>()
            val uri2 = mockk<Uri>()
            val bitmap = mockk<Bitmap>(relaxed = true)
            val createdSessions = mutableListOf<FakePreviewSession>()

            val extractor =
                ScrubPreviewExtractor(
                    sessionFactory =
                        PreviewSessionFactory { targetUri, shortSidePx, selector ->
                            FakePreviewSession(targetUri, shortSidePx, selector) {
                                if (targetUri === uri1 && selector === MediaCodecSelector.DEFAULT) {
                                    throw DecoderException("HW busy on uri1")
                                }
                                bitmap
                            }.also { createdSessions.add(it) }
                        },
                )

            extractor.prepare(uri1)
            assertSame(bitmap, extractor.frameAt(1_000L))
            assertEquals(
                listOf(MediaCodecSelector.DEFAULT, MediaCodecSelector.PREFER_SOFTWARE),
                createdSessions.map { it.selector },
            )

            extractor.prepare(uri2)
            assertEquals(1, createdSessions[1].closeCount)
            assertEquals(3, createdSessions.size)
            assertSame(MediaCodecSelector.DEFAULT, createdSessions[2].selector)
            assertSame(bitmap, extractor.frameAt(2_000L))
        }

    @Test
    fun `cancelInFlight preempts both active warmUp and active frameAt without closing warm session`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val uri = mockk<Uri>()
            val warmGate = CompletableDeferred<Bitmap?>()
            val slowFrameGate = CompletableDeferred<Bitmap?>()
            val fastBitmap = mockk<Bitmap>(relaxed = true)
            val createdSessions = mutableListOf<FakePreviewSession>()
            var warmCancelled = false
            var slowFrameCancelled = false

            val extractor =
                ScrubPreviewExtractor(
                    sessionFactory =
                        PreviewSessionFactory { targetUri, shortSidePx, selector ->
                            FakePreviewSession(targetUri, shortSidePx, selector) { posMs ->
                                when (posMs) {
                                    0L ->
                                        try {
                                            warmGate.await()
                                        } catch (e: CancellationException) {
                                            warmCancelled = true
                                            throw e
                                        }
                                    9_000L ->
                                        try {
                                            slowFrameGate.await()
                                        } catch (e: CancellationException) {
                                            slowFrameCancelled = true
                                            throw e
                                        }
                                    else -> fastBitmap
                                }
                            }.also { createdSessions.add(it) }
                        },
                )

            extractor.prepare(uri)

            // 1) Preempt in-flight warmUp
            val warmJob = launch { extractor.warmUp() }
            runCurrent()
            assertTrue(warmJob.isActive)
            extractor.cancelInFlight()
            runCurrent()
            assertTrue(warmCancelled)
            assertTrue(warmJob.isCompleted)
            assertFalse(warmJob.isCancelled)
            assertFalse(extractor.isSessionUnavailable)
            assertEquals(0, createdSessions.single().closeCount)

            // 2) Preempt in-flight frameAt on drag release
            var preemptedResult: Bitmap? = fastBitmap
            val frameJob =
                launch {
                    preemptedResult = extractor.frameAt(9_000L)
                }
            runCurrent()
            assertTrue(frameJob.isActive)

            extractor.cancelInFlight()
            runCurrent()
            assertTrue(slowFrameCancelled)
            assertTrue(frameJob.isCompleted)
            assertFalse(frameJob.isCancelled)
            assertNull(preemptedResult)
            assertFalse(extractor.isSessionUnavailable)
            assertEquals(1, createdSessions.size)
            assertEquals(0, createdSessions.single().closeCount)

            // 3) Subsequent drag reuses the exact same warm hardware session immediately
            assertSame(fastBitmap, extractor.frameAt(12_500L))
            assertEquals(1, createdSessions.size)
            assertEquals(listOf(0L, 9_000L, 12_500L), createdSessions.single().requestedPositions)
        }
    }

    @Test
    fun `outer coroutine cancellation during frameAt rethrows CancellationException without software fallback`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val uri = mockk<Uri>()
            val gate = CompletableDeferred<Bitmap?>()
            val createdSelectors = mutableListOf<MediaCodecSelector>()

            val extractor =
                ScrubPreviewExtractor(
                    sessionFactory =
                        PreviewSessionFactory { targetUri, shortSidePx, selector ->
                            createdSelectors.add(selector)
                            FakePreviewSession(targetUri, shortSidePx, selector) {
                                gate.await()
                            }
                        },
                )

            extractor.prepare(uri)
            val callerJob =
                launch {
                    extractor.frameAt(4_000L)
                }
            runCurrent()
            assertTrue(callerJob.isActive)

            callerJob.cancel()
            runCurrent()
            assertTrue(callerJob.isCancelled)
            assertEquals(listOf(MediaCodecSelector.DEFAULT), createdSelectors)
            assertFalse(extractor.isSessionUnavailable)
        }
    }

    @Test
    fun `cancelInFlight cancels underlying ListenableFuture returned by Media3 FrameExtractor`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            mockkStatic(MediaItem::class, Presentation::class, Log::class)
            try {
                every { Log.w(any(), any<String>()) } returns 0
                every { MediaItem.fromUri(any<Uri>()) } returns mockk(relaxed = true)
                every { Presentation.createForShortSide(any()) } returns mockk(relaxed = true)

                val future =
                    com.google.common.util.concurrent.SettableFuture
                        .create<androidx.media3.inspector.FrameExtractor.Frame>()
                val media3Extractor = mockk<androidx.media3.inspector.FrameExtractor>(relaxed = true)
                every { media3Extractor.getFrame(any()) } returns future

                val sessionFactory =
                    PreviewSessionFactory { _, _, _ ->
                        object : PreviewDecoderSession {
                            override suspend fun extractFrame(positionMs: Long): Bitmap? = media3Extractor.getFrame(positionMs).awaitFrameBitmap()

                            override fun close() {
                                media3Extractor.close()
                            }
                        }
                    }
                val extractor = ScrubPreviewExtractor(sessionFactory = sessionFactory)
                extractor.prepare(mockk<Uri>())

                var result: Bitmap? = mockk<Bitmap>(relaxed = true)
                val job =
                    launch {
                        result = extractor.frameAt(5_000L)
                    }
                runCurrent()
                assertFalse(future.isCancelled)

                extractor.cancelInFlight()
                runCurrent()
                assertTrue("cancelInFlight must cancel underlying ListenableFuture", future.isCancelled)
                assertNull(result)
                assertTrue(job.isCompleted)
            } finally {
                unmockkStatic(MediaItem::class, Presentation::class, Log::class)
            }
        }
    }

    @Test
    fun `createMedia3PreviewExtractor passes exact MediaCodecSelector argument and CLOSEST_SYNC to Builder`() {
        mockkStatic(MediaItem::class, Presentation::class, Log::class)
        mockkConstructor(Media3FrameExtractor.Builder::class)
        try {
            val context =
                mockk<Context>(relaxed = true) {
                    every { applicationInfo } returns ApplicationInfo()
                }
            val uri = mockk<Uri>()
            val fakeMediaItem = mockk<MediaItem>()
            val fakePresentation = mockk<Presentation>()
            val builtExtractor = mockk<Media3FrameExtractor>(relaxed = true)
            val effectsSlot = slot<List<Effect>>()
            val seekParamsSlot = slot<SeekParameters>()
            val capturedSelectors = mutableListOf<MediaCodecSelector>()

            every { Log.w(any(), any<String>()) } returns 0
            every { Log.w(any(), any<String>(), any()) } returns 0
            every { MediaItem.fromUri(uri) } returns fakeMediaItem
            every { Presentation.createForShortSide(360) } returns fakePresentation
            every { Presentation.createForShortSide(480) } returns fakePresentation
            every {
                anyConstructed<Media3FrameExtractor.Builder>().setEffects(capture(effectsSlot))
            } answers { self as Media3FrameExtractor.Builder }
            every {
                anyConstructed<Media3FrameExtractor.Builder>().setSeekParameters(capture(seekParamsSlot))
            } answers { self as Media3FrameExtractor.Builder }
            every {
                anyConstructed<Media3FrameExtractor.Builder>().setMediaCodecSelector(any())
            } answers {
                capturedSelectors.add(firstArg())
                self as Media3FrameExtractor.Builder
            }
            every { anyConstructed<Media3FrameExtractor.Builder>().build() } returns builtExtractor

            val customSelector = MediaCodecSelector { _, _, _ -> emptyList() }

            assertSame(
                builtExtractor,
                createMedia3PreviewExtractor(context, uri, 360, MediaCodecSelector.DEFAULT),
            )
            assertSame(MediaCodecSelector.DEFAULT, capturedSelectors.last())
            assertSame(SeekParameters.CLOSEST_SYNC, seekParamsSlot.captured)
            assertEquals(listOf<Effect>(fakePresentation), effectsSlot.captured)

            assertSame(
                builtExtractor,
                createMedia3PreviewExtractor(context, uri, 360, MediaCodecSelector.PREFER_SOFTWARE),
            )
            assertSame(MediaCodecSelector.PREFER_SOFTWARE, capturedSelectors.last())

            assertSame(
                builtExtractor,
                createMedia3PreviewExtractor(context, uri, 360, customSelector),
            )
            assertSame(customSelector, capturedSelectors.last())

            // Public Context constructor must wire MediaCodecSelector.DEFAULT on prepare(uri)
            val publicExtractor = ScrubPreviewExtractor(context, 480)
            publicExtractor.prepare(uri)
            assertSame(MediaCodecSelector.DEFAULT, capturedSelectors.last())
            verify { Presentation.createForShortSide(480) }
        } finally {
            unmockkConstructor(Media3FrameExtractor.Builder::class)
            unmockkStatic(MediaItem::class, Presentation::class, Log::class)
        }

        // Also verify compiled bytecode forwards parameter slot #3 (mediaCodecSelector)
        val className = "com.shangjin.frameecho.core.media.extraction.ScrubPreviewExtractorKt"
        val resourcePath = className.replace('.', '/') + ".class"
        val classUrl = ScrubPreviewExtractor::class.java.classLoader!!.getResource(resourcePath)
        assertNotNull("Compiled class not found: $resourcePath", classUrl)

        val javapBin =
            File(System.getProperty("java.home"), "bin/javap").let {
                if (it.exists()) it.absolutePath else "javap"
            }
        val command =
            if (classUrl!!.protocol == "jar") {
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
            "createMedia3PreviewExtractor must load mediaCodecSelector argument (aload_3) before setMediaCodecSelector",
            Regex("aload_3\\s+\\d+:\\s+invokevirtual.*FrameExtractor\\\$Builder\\.setMediaCodecSelector")
                .containsMatchIn(disassembly),
        )
    }
}
