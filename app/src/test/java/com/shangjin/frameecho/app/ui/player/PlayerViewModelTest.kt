package com.shangjin.frameecho.app.ui.player

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.media3.common.PlaybackException
import com.shangjin.frameecho.app.intent.InboundVideoError
import com.shangjin.frameecho.core.media.export.FrameExporter
import com.shangjin.frameecho.core.media.extraction.FrameExtractor
import com.shangjin.frameecho.core.media.extraction.ScrubPreviewExtractor
import com.shangjin.frameecho.core.media.extraction.ThumbnailCursor
import com.shangjin.frameecho.core.model.CapturedFrame
import com.shangjin.frameecho.core.model.ExportFormat
import com.shangjin.frameecho.core.model.ExportResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModelTest {
    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var viewModel: PlayerViewModel
    private lateinit var frameExtractor: FrameExtractor
    private lateinit var frameExporter: FrameExporter
    private lateinit var scrubPreviewExtractor: ScrubPreviewExtractor

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        frameExtractor = mockk(relaxed = true)
        frameExporter = mockk(relaxed = true)
        scrubPreviewExtractor = mockk(relaxed = true)
        viewModel = PlayerViewModel()
        viewModel.setDependenciesForTesting(frameExtractor, frameExporter) { scrubPreviewExtractor }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `requestThumbnail populates cache using batch extraction`() =
        runTest {
            // Arrange
            val uri = mockk<Uri>()
            val bitmap = mockk<Bitmap>(relaxed = true)
            val timestampUs = 0L
            val requestedTimestampsPerCall = mutableListOf<List<Long>>()

            coEvery {
                frameExtractor.extractThumbnails(any(), any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                val cursor = arg<ThumbnailCursor>(3)
                val timestamps = drainCursorTimestamps(cursor)
                requestedTimestampsPerCall.add(timestamps)
                // Keep the initial updateDuration-triggered extraction from populating slot 0,
                // so requestThumbnail(0) genuinely exercises the on-demand request path.
                if (requestedTimestampsPerCall.size >= 2) {
                    val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)
                    onChunk(listOf(timestampUs to bitmap))
                }
            }

            viewModel.setVideoUri(uri)
            viewModel.updateDuration(10000L)
            assertNull(viewModel.getThumbnail(0))

            // Act
            viewModel.requestThumbnail(0)

            // Assert
            val cachedBitmap = viewModel.getThumbnail(0)
            assertNotNull(cachedBitmap)
            assertEquals(2, requestedTimestampsPerCall.size)
            assertEquals(0L, requestedTimestampsPerCall.last().first())

            coVerify(exactly = 2) {
                frameExtractor.extractThumbnails(
                    uri,
                    PlayerViewModel.THUMBNAIL_WIDTH_PX,
                    any(),
                    any<ThumbnailCursor>(),
                    any(),
                )
            }
        }

    @Test
    fun `updateDuration triggers batch thumbnail loading`() =
        runTest {
            val uri = mockk<Uri>()
            viewModel.setVideoUri(uri)
            viewModel.updateDuration(10000L)

            coVerify(atLeast = 1) {
                frameExtractor.extractThumbnails(uri, any<Int>(), any(), any<ThumbnailCursor>(), any())
            }
        }

    @Test
    fun `requestThumbnail ignores out of range index`() =
        runTest {
            val uri = mockk<Uri>()
            viewModel.setVideoUri(uri)
            viewModel.updateDuration(10_000L)

            viewModel.requestThumbnail(-1)
            viewModel.requestThumbnail(PlayerViewModel.thumbnailCountForDuration(10_000L))

            // Only the initial updateDuration call should have triggered extraction
            coVerify(exactly = 1) {
                frameExtractor.extractThumbnails(uri, any<Int>(), any(), any<ThumbnailCursor>(), any())
            }
        }

    @Test
    fun `captureAndSave ignores concurrent calls`() =
        runTest {
            val uri = mockk<Uri>()
            val bitmap = mockk<Bitmap>(relaxed = true)
            val frame = mockk<CapturedFrame>(relaxed = true)

            coEvery { frameExtractor.extractFrameWithInfo(any(), any()) } coAnswers {
                delay(100)
                Pair(bitmap, frame)
            }

            viewModel.setVideoUri(uri)

            // Launch first capture
            val job1 = launch { viewModel.captureAndSave(false) }

            // Launch second capture immediately - should be ignored by the guard
            val job2 = launch { viewModel.captureAndSave(false) }

            advanceTimeBy(200)
            job1.join()
            job2.join()

            coVerify(exactly = 1) {
                frameExtractor.extractFrameWithInfo(any(), any())
            }
        }

    @Test
    fun `updatePosition updates playbackPositionMs without changing uiState reference and deduplicates`() =
        runTest {
            val initialUiState = viewModel.uiState.value
            val emissions = mutableListOf<Long>()
            val collectJob =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    viewModel.playbackPositionMs.collect { emissions.add(it) }
                }

            assertEquals(0L, viewModel.playbackPositionMs.value)

            viewModel.updatePosition(250L)
            viewModel.updatePosition(250L)
            viewModel.updatePosition(500L)
            viewModel.updatePosition(500L)
            viewModel.updatePosition(750L)

            assertEquals(750L, viewModel.playbackPositionMs.value)
            assertSame(initialUiState, viewModel.uiState.value)
            assertEquals(listOf(0L, 250L, 500L, 750L), emissions)

            collectJob.cancel()
        }

    @Test
    fun `clearVideoUri resets playbackPositionMs to zero and preserves quick settings`() =
        runTest {
            val uri = mockk<Uri>()
            viewModel.setVideoUri(uri)
            viewModel.setMuted(true)
            viewModel.updatePosition(14_250L)

            assertEquals(14_250L, viewModel.playbackPositionMs.value)

            viewModel.clearVideoUri()

            assertEquals(0L, viewModel.playbackPositionMs.value)
            assertNull(viewModel.uiState.value.videoUri)
            assertTrue(viewModel.uiState.value.isMuted)
        }

    @Test
    fun `captureAndSave extracts frame using exact playbackPositionMs in microseconds`() =
        runTest {
            val uri = mockk<Uri>()
            val bitmap = mockk<Bitmap>(relaxed = true)
            val frame = mockk<CapturedFrame>(relaxed = true)

            coEvery { frameExtractor.extractFrameWithInfo(uri, 8_765_000L) } returns Pair(bitmap, frame)

            viewModel.setVideoUri(uri)
            viewModel.updatePosition(8_765L)
            viewModel.captureAndSave(motionPhoto = false)

            coVerify(exactly = 1) {
                frameExtractor.extractFrameWithInfo(uri, 8_765_000L)
            }
        }

    @Test
    fun `non-zero playback position scans active viewport ascending then forward and backward monotonically`() =
        runTest {
            val uri = mockk<Uri>()
            val durationMs = 100_000L
            val currentPosMs = 50_000L
            val pulledTimestamps = mutableListOf<Long>()

            coEvery {
                frameExtractor.extractThumbnails(any(), any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                pulledTimestamps.addAll(drainCursorTimestamps(arg(3)))
            }

            viewModel.setVideoUri(uri)
            viewModel.updatePosition(currentPosMs)
            viewModel.updateDuration(durationMs)

            val totalCount = PlayerViewModel.thumbnailCountForDuration(durationMs)
            val denominator = (totalCount - 1).coerceAtLeast(1)
            val expectedAnchor = ((totalCount - 1) * (currentPosMs.toDouble() / durationMs)).roundToInt()

            val timestampToIndex =
                (0 until totalCount).associateBy { idx ->
                    ((durationMs * idx) / denominator) * 1000L
                }
            val requestedIndices = pulledTimestamps.map { timestampToIndex.getValue(it) }
            val expectedOrder =
                (expectedAnchor until totalCount).toList() +
                    ((expectedAnchor - 1) downTo 0).toList()
            assertEquals(totalCount, requestedIndices.size)
            assertEquals(expectedAnchor, requestedIndices.first())
            assertEquals(expectedOrder, requestedIndices)
        }

    @Test
    fun `requestThumbnail dynamically steers active cursor to requested slot without cancelling session`() =
        runTest {
            val uri = mockk<Uri>()
            val durationMs = 100_000L
            val waitForRequest = CompletableDeferred<Unit>()
            val pulledTimestamps = mutableListOf<Long>()
            var sessionCount = 0
            var sessionCancelled = false

            coEvery {
                frameExtractor.extractThumbnails(any(), any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                sessionCount += 1
                val cursor = arg<ThumbnailCursor>(3)
                try {
                    waitForRequest.await()
                    pulledTimestamps.addAll(drainCursorTimestamps(cursor))
                } catch (e: CancellationException) {
                    sessionCancelled = true
                    throw e
                }
            }

            viewModel.setVideoUri(uri)
            viewModel.updateDuration(durationMs)

            val targetSlot = 32
            viewModel.requestThumbnail(targetSlot)
            waitForRequest.complete(Unit)

            assertEquals("Must steer inside the single active session", 1, sessionCount)
            assertFalse(sessionCancelled)
            val totalCount = PlayerViewModel.thumbnailCountForDuration(durationMs)
            val denominator = (totalCount - 1).coerceAtLeast(1)
            val timestampToIndex =
                (0 until totalCount).associateBy { idx ->
                    ((durationMs * idx) / denominator) * 1000L
                }
            val requestedIndices = pulledTimestamps.map { timestampToIndex.getValue(it) }
            val expectedOrder =
                (targetSlot until totalCount).toList() +
                    ((targetSlot - 1) downTo 0).toList()
            assertEquals(targetSlot, requestedIndices.first())
            assertEquals(expectedOrder, requestedIndices)
        }

    @Test
    fun `first chunk thumbnails become visible before remaining offscreen chunks complete`() =
        runTest {
            val uri = mockk<Uri>()
            val durationMs = 900_000L // 15 min -> 150 thumbnails
            val allowRemainingChunks = CompletableDeferred<Unit>()

            coEvery {
                frameExtractor.extractThumbnails(any(), any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                val chunkSize = arg<Int>(2)
                val cursor = arg<ThumbnailCursor>(3)
                val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)

                val firstBatch = ArrayList<Pair<Long, Bitmap>>(chunkSize)
                repeat(chunkSize) {
                    val ts = cursor.nextTimestampUs(firstBatch.isNotEmpty())
                    firstBatch.add(ts to mockk(relaxed = true))
                }
                onChunk(firstBatch)

                allowRemainingChunks.await()

                val remaining = drainCursorTimestamps(cursor)
                remaining.chunked(chunkSize).forEach { chunkTs ->
                    onChunk(chunkTs.map { ts -> ts to mockk<Bitmap>(relaxed = true) })
                }
            }

            viewModel.setVideoUri(uri)
            viewModel.updateDuration(durationMs)

            // First 8 slots are immediately visible while remaining 142 slots are still in flight
            for (i in 0 until 8) {
                assertNotNull("Expected slot $i to be populated after first chunk", viewModel.getThumbnail(i))
            }
            for (i in 8 until 150) {
                assertNull("Expected offscreen slot $i to still be pending", viewModel.getThumbnail(i))
            }

            allowRemainingChunks.complete(Unit)

            for (i in 0 until 150) {
                assertNotNull("Expected slot $i to be populated after full stream", viewModel.getThumbnail(i))
            }
        }

    @Test
    fun `seekIntervalMs matches legacy rounding across all ranges and tie boundaries`() {
        fun legacySeekIntervalMs(durationMs: Long): Long {
            if (durationMs <= 0) return 1_000L
            val raw = (durationMs * 0.05).toLong()
            val nice = longArrayOf(1000, 2000, 5000, 10_000, 15_000, 20_000, 30_000)
            return nice
                .minByOrNull { kotlin.math.abs(it - raw) }!!
                .coerceIn(1_000L, 30_000L)
        }

        val testDurations =
            listOf(
                Long.MIN_VALUE,
                -5_000L,
                -1L,
                0L,
                1L,
                5_000L,
                20_000L,
                29_999L,
                30_000L, // raw = 1_500L -> tie between 1_000 and 2_000 -> 1_000L
                30_040L, // raw = 1_502L -> 2_000L
                60_000L, // raw = 3_000L -> 2_000L
                70_000L, // raw = 3_500L -> tie between 2_000 and 5_000 -> 2_000L
                70_040L, // raw = 3_502L -> 5_000L
                100_000L, // raw = 5_000L -> 5_000L
                150_000L, // raw = 7_500L -> tie between 5_000 and 10_000 -> 5_000L
                150_040L, // raw = 7_502L -> 10_000L
                250_000L, // raw = 12_500L -> tie between 10_000 and 15_000 -> 10_000L
                250_040L, // raw = 12_502L -> 15_000L
                350_000L, // raw = 17_500L -> tie between 15_000 and 20_000 -> 15_000L
                350_040L, // raw = 17_502L -> 20_000L
                500_000L, // raw = 25_000L -> tie between 20_000 and 30_000 -> 20_000L
                500_040L, // raw = 25_002L -> 30_000L
                600_000L,
                3_600_000L,
                Long.MAX_VALUE,
            )

        for (durationMs in testDurations) {
            val expected = legacySeekIntervalMs(durationMs)
            assertEquals(
                "Mismatch for durationMs=$durationMs",
                expected,
                PlayerViewModel.seekIntervalForDuration(durationMs),
            )
            assertEquals(
                "State property mismatch for durationMs=$durationMs",
                expected,
                PlayerUiState(durationMs = durationMs).seekIntervalMs,
            )
            assertEquals(
                "Copied state property mismatch for durationMs=$durationMs",
                expected,
                PlayerUiState().copy(durationMs = durationMs).seekIntervalMs,
            )
        }
    }

    @Test
    fun `setVideoUri and clearVideoUri immediately cancel active streaming job without recycling published bitmaps`() =
        runTest {
            for (cancelWithNewVideo in listOf(true, false)) {
                val localViewModel = PlayerViewModel()
                val localExtractor = mockk<FrameExtractor>(relaxed = true)
                localViewModel.setDependenciesForTesting(localExtractor, frameExporter)

                val uri1 = mockk<Uri>()
                val uri2 = mockk<Uri>()
                val publishedBitmaps = List(8) { mockk<Bitmap>(relaxed = true) }
                val hangGate = CompletableDeferred<Unit>()
                var wasCancelled = false

                coEvery {
                    localExtractor.extractThumbnails(uri1, any<Int>(), any(), any<ThumbnailCursor>(), any())
                } coAnswers {
                    val cursor = arg<ThumbnailCursor>(3)
                    val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)
                    val firstEight = List(8) { cursor.nextTimestampUs(it > 0) }
                    onChunk(firstEight.zip(publishedBitmaps))
                    try {
                        hangGate.await()
                    } catch (e: CancellationException) {
                        wasCancelled = true
                        throw e
                    }
                }

                localViewModel.setVideoUri(uri1)
                localViewModel.updateDuration(900_000L)
                assertNotNull(localViewModel.getThumbnail(0))

                if (cancelWithNewVideo) {
                    localViewModel.setVideoUri(uri2)
                } else {
                    localViewModel.clearVideoUri()
                }

                assertTrue("Expected streaming job to be cancelled immediately", wasCancelled)
                assertNull(localViewModel.getThumbnail(0))
                // Published bitmaps must not be eagerly recycled on video switch/clear (recycleBitmaps = false)
                publishedBitmaps.forEach { bmp ->
                    verify(exactly = 0) { bmp.recycle() }
                }
            }
        }

    @Test
    fun `seekIntervalMs bytecode contains no dynamic long array allocation and no Long boxing`() {
        val uiStateDisassembly =
            javapMethod(
                "com.shangjin.frameecho.app.ui.player.PlayerUiState",
                "getSeekIntervalMs",
            )
        assertFalse(
            "PlayerUiState.getSeekIntervalMs must not allocate long[]",
            uiStateDisassembly.contains("newarray"),
        )
        assertFalse(
            "PlayerUiState.getSeekIntervalMs must not box Long",
            uiStateDisassembly.contains("Long.valueOf"),
        )

        val companionDisassembly =
            javapMethod(
                "com.shangjin.frameecho.app.ui.player.PlayerViewModel\$Companion",
                "seekIntervalForDuration",
            )
        assertFalse(
            "seekIntervalForDuration must not allocate long[]",
            companionDisassembly.contains("newarray"),
        )
        assertFalse(
            "seekIntervalForDuration must not box Long",
            companionDisassembly.contains("Long.valueOf"),
        )
    }

    private fun javapMethod(
        className: String,
        methodName: String,
    ): String {
        val resourcePath = className.replace('.', '/') + ".class"
        val classUrl = PlayerViewModel::class.java.classLoader!!.getResource(resourcePath)
        assertNotNull("Compiled class not found: $resourcePath", classUrl)
        val javapBin =
            java.io.File(System.getProperty("java.home"), "bin/javap").let {
                if (it.exists()) it.absolutePath else "javap"
            }
        val command =
            if (classUrl!!.protocol == "jar") {
                val jarConn = classUrl.openConnection() as java.net.JarURLConnection
                val jarFile = java.io.File(jarConn.jarFileURL.toURI())
                listOf(javapBin, "-cp", jarFile.absolutePath, "-c", "-p", className)
            } else {
                listOf(javapBin, "-c", "-p", java.io.File(classUrl.toURI()).absolutePath)
            }
        val process =
            ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
        val fullOutput = process.inputStream.bufferedReader().readText()
        assertEquals("javap failed: $fullOutput", 0, process.waitFor())
        // Extract target method section
        val lines = fullOutput.lines()
        val startIdx = lines.indexOfFirst { it.contains(" $methodName(") }
        assertTrue("Method $methodName not found in $className", startIdx >= 0)
        val endIdx =
            (startIdx + 1 until lines.size).firstOrNull { idx ->
                val line = lines[idx]
                line == "}" || (line.startsWith("  ") && !line.startsWith("    ") && line.endsWith(";"))
            } ?: lines.size
        return lines.subList(startIdx, endIdx).joinToString("\n")
    }

    @Test
    fun `progressive 8-frame chunking cuts simulated virtual-time first viewport cache latency over 90 percent and reduces snapshot commits from 150 to 19`() {
        val standardDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(standardDispatcher)
        runTest(standardDispatcher) {
            val durationMs = 900_000L // 15 min -> 150 thumbnails
            val perFrameDecodeDelayMs = 20L
            val totalFrames = PlayerViewModel.thumbnailCountForDuration(durationMs)
            val maxSimulatedWaitMs = totalFrames * perFrameDecodeDelayMs * 2
            assertEquals(150, totalFrames)

            // Note: Measures deterministic virtual-time cache readiness under a simulated fixed
            // 20ms per-frame decode delay (not physical device codec/GPU rendering time) and
            // exact Compose Snapshot write/apply commit counts.

            // 1. Baseline simulation: monolithic 150-frame decode + per-key SnapshotStateMap writes
            val baselineMap: SnapshotStateMap<Int, Bitmap> = mutableStateMapOf()
            var baselineMapWrites = 0
            val baselineObserver =
                Snapshot.registerGlobalWriteObserver { obj ->
                    if (obj === baselineMap) {
                        baselineMapWrites += 1
                    }
                }
            val baselineStartMs = currentTime
            var baselineFirstViewportReadyMs = -1L
            try {
                val baselineJob =
                    launch {
                        val decoded = mutableListOf<Pair<Int, Bitmap>>()
                        for (i in 0 until totalFrames) {
                            delay(perFrameDecodeDelayMs)
                            decoded.add(i to mockk(relaxed = true))
                        }
                        for ((idx, bmp) in decoded) {
                            baselineMap[idx] = bmp
                        }
                    }
                while (baselineFirstViewportReadyMs < 0L &&
                    currentTime - baselineStartMs < maxSimulatedWaitMs
                ) {
                    advanceTimeBy(perFrameDecodeDelayMs)
                    runCurrent()
                    if ((0 until 8).all { baselineMap[it] != null }) {
                        baselineFirstViewportReadyMs = currentTime - baselineStartMs
                    }
                }
                assertTrue(
                    "Baseline viewport slots 0..7 were not populated within ${maxSimulatedWaitMs}ms",
                    baselineFirstViewportReadyMs >= 0L,
                )
                baselineJob.join()
            } finally {
                baselineObserver.dispose()
            }

            // 2. Optimized progressive mode: 8-frame chunks + atomic Snapshot.withMutableSnapshot slot commits
            val benchViewModel = PlayerViewModel()
            val benchExtractor = mockk<FrameExtractor>(relaxed = true)
            benchViewModel.setDependenciesForTesting(benchExtractor, frameExporter)
            val uri = mockk<Uri>()

            coEvery {
                benchExtractor.extractThumbnails(any(), any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                val chunkSize = arg<Int>(2)
                val cursor = arg<ThumbnailCursor>(3)
                val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)
                val pending = ArrayList<Pair<Long, Bitmap>>(chunkSize)
                while (true) {
                    val step = cursor.nextTimestampUs(pending.isNotEmpty())
                    if (step == ThumbnailCursor.END_OF_STREAM) break
                    if (step == ThumbnailCursor.FLUSH_PARTIAL_CHUNK) {
                        if (pending.isNotEmpty()) {
                            val emitted = pending.toList()
                            pending.clear()
                            onChunk(emitted)
                        }
                        continue
                    }
                    delay(perFrameDecodeDelayMs)
                    pending.add(step to mockk(relaxed = true))
                    if (pending.size >= chunkSize) {
                        val emitted = pending.toList()
                        pending.clear()
                        onChunk(emitted)
                    }
                }
                if (pending.isNotEmpty()) {
                    onChunk(pending.toList())
                }
            }

            // Record every per-slot StateObject owned by benchViewModel so we only count its commits
            val allSlotStateObjects = mutableSetOf<Any>()
            Snapshot.observe(readObserver = { allSlotStateObjects.add(it) }) {
                for (i in 0 until totalFrames) {
                    benchViewModel.getThumbnail(i)
                }
            }
            assertEquals(totalFrames, allSlotStateObjects.size)

            var progressiveSnapshotCommits = 0
            val progressiveObserver =
                Snapshot.registerApplyObserver { applied, _ ->
                    if (applied.any { it in allSlotStateObjects }) {
                        progressiveSnapshotCommits += 1
                    }
                }
            val progressiveStartMs = currentTime
            var progressiveFirstViewportReadyMs = -1L
            try {
                benchViewModel.setVideoUri(uri)
                benchViewModel.updateDuration(durationMs)
                runCurrent()

                while (progressiveFirstViewportReadyMs < 0L &&
                    currentTime - progressiveStartMs < maxSimulatedWaitMs
                ) {
                    advanceTimeBy(perFrameDecodeDelayMs)
                    runCurrent()
                    if ((0 until 8).all { benchViewModel.getThumbnail(it) != null }) {
                        progressiveFirstViewportReadyMs = currentTime - progressiveStartMs
                    }
                }
                assertTrue(
                    "Progressive viewport slots 0..7 were not populated within ${maxSimulatedWaitMs}ms",
                    progressiveFirstViewportReadyMs >= 0L,
                )
                advanceUntilIdle()
            } finally {
                progressiveObserver.dispose()
            }

            for (i in 0 until totalFrames) {
                assertNotNull(benchViewModel.getThumbnail(i))
            }

            // Baseline waits all 150 * 20ms = 3000ms; progressive waits 8 * 20ms = 160ms (94.67% faster)
            assertEquals(3_000L, baselineFirstViewportReadyMs)
            assertEquals(160L, progressiveFirstViewportReadyMs)
            val latencyReduction =
                (baselineFirstViewportReadyMs - progressiveFirstViewportReadyMs).toDouble() /
                    baselineFirstViewportReadyMs.toDouble()
            assertTrue(
                "Expected > 90% latency reduction, got ${latencyReduction * 100}%",
                latencyReduction > 0.90,
            )

            // Main-thread snapshot commits drop from 150 per-item writes to 19 atomic chunk commits
            assertEquals(150, baselineMapWrites)
            assertEquals(19, progressiveSnapshotCommits)
            assertTrue(progressiveSnapshotCommits <= 19)
        }
    }

    @Test
    fun `streaming 19 chunks isolates per-slot snapshot reads with zero offscreen invalidations for visible slots`() =
        runTest {
            val durationMs = 900_000L // 150 thumbnails -> 19 chunks (18 * 8 + 6)
            val totalFrames = PlayerViewModel.thumbnailCountForDuration(durationMs)
            assertEquals(150, totalFrames)

            val localViewModel = PlayerViewModel()
            val localExtractor = mockk<FrameExtractor>(relaxed = true)
            localViewModel.setDependenciesForTesting(localExtractor, frameExporter)
            val uri = mockk<Uri>()

            coEvery {
                localExtractor.extractThumbnails(any(), any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                val chunkSize = arg<Int>(2)
                val cursor = arg<ThumbnailCursor>(3)
                val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)
                val pending = ArrayList<Pair<Long, Bitmap>>(chunkSize)
                while (true) {
                    val step = cursor.nextTimestampUs(pending.isNotEmpty())
                    if (step == ThumbnailCursor.END_OF_STREAM) break
                    if (step == ThumbnailCursor.FLUSH_PARTIAL_CHUNK) {
                        if (pending.isNotEmpty()) {
                            val emitted = pending.toList()
                            pending.clear()
                            onChunk(emitted)
                        }
                        continue
                    }
                    pending.add(step to mockk(relaxed = true))
                    if (pending.size >= chunkSize) {
                        val emitted = pending.toList()
                        pending.clear()
                        onChunk(emitted)
                    }
                }
                if (pending.isNotEmpty()) {
                    onChunk(pending.toList())
                }
            }

            // Subscribe to each visible slot 0..7 independently via Snapshot.observe
            val visibleSlotStateObjects =
                Array(8) { slotIdx ->
                    val reads = mutableSetOf<Any>()
                    Snapshot.observe(readObserver = { reads.add(it) }) {
                        localViewModel.getThumbnail(slotIdx)
                    }
                    assertEquals("Slot $slotIdx must subscribe to exactly 1 StateObject", 1, reads.size)
                    reads.single()
                }
            assertEquals(
                "Visible slots 0..7 must each own a distinct per-slot StateObject",
                8,
                visibleSlotStateObjects.toSet().size,
            )

            val allSlotStateObjects = mutableSetOf<Any>()
            Snapshot.observe(readObserver = { allSlotStateObjects.add(it) }) {
                for (i in 0 until totalFrames) {
                    localViewModel.getThumbnail(i)
                }
            }

            var totalChunkCommits = 0
            val visibleSlotInvalidations = IntArray(8)
            var offscreenChunkVisibleInvalidations = 0
            val applyObserver =
                Snapshot.registerApplyObserver { applied, _ ->
                    if (applied.any { it in allSlotStateObjects }) {
                        totalChunkCommits += 1
                        val isOffscreenChunk = totalChunkCommits > 1
                        for (slotIdx in 0 until 8) {
                            if (visibleSlotStateObjects[slotIdx] in applied) {
                                visibleSlotInvalidations[slotIdx] += 1
                                if (isOffscreenChunk) {
                                    offscreenChunkVisibleInvalidations += 1
                                }
                            }
                        }
                    }
                }

            try {
                localViewModel.setVideoUri(uri)
                localViewModel.updateDuration(durationMs)
                advanceUntilIdle()
            } finally {
                applyObserver.dispose()
            }

            assertEquals("Expected 19 atomic chunk commits for 150 thumbnails", 19, totalChunkCommits)
            for (slotIdx in 0 until 8) {
                assertEquals(
                    "Visible slot $slotIdx must be invalidated exactly once (when its own chunk commits)",
                    1,
                    visibleSlotInvalidations[slotIdx],
                )
                assertNotNull(localViewModel.getThumbnail(slotIdx))
            }
            assertEquals(
                "Offscreen chunks 2..19 must trigger zero invalidations on visible slots 0..7",
                0,
                offscreenChunkVisibleInvalidations,
            )
        }

    @Test
    fun `getThumbnail returns null for out-of-bounds indices and onCleared clears slots before recycling shared bitmaps`() =
        runTest {
            val localViewModel = PlayerViewModel()
            val localExtractor = mockk<FrameExtractor>(relaxed = true)
            localViewModel.setDependenciesForTesting(localExtractor, frameExporter)
            val uri = mockk<Uri>()

            assertNull(localViewModel.getThumbnail(-1))
            assertNull(localViewModel.getThumbnail(PlayerViewModel.MAX_THUMBNAIL_COUNT))
            assertNull(localViewModel.getThumbnail(Int.MAX_VALUE))

            // Very short video (5ms) causes multiple slots to map to the same 0us timestamp and share a Bitmap
            var recycled = false
            var slotNullWhenRecycleCalled = false
            val sharedBitmap =
                mockk<Bitmap> {
                    every { isRecycled } answers { recycled }
                    every { recycle() } answers {
                        slotNullWhenRecycleCalled = (0 until 10).all { localViewModel.getThumbnail(it) == null }
                        recycled = true
                    }
                }
            coEvery {
                localExtractor.extractThumbnails(any(), any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                val cursor = arg<ThumbnailCursor>(3)
                val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)
                val step = cursor.nextTimestampUs(false)
                if (step >= 0L) {
                    onChunk(listOf(step to sharedBitmap))
                }
            }

            localViewModel.setVideoUri(uri)
            localViewModel.updateDuration(5L)
            advanceUntilIdle()

            assertEquals(sharedBitmap, localViewModel.getThumbnail(0))
            assertEquals(sharedBitmap, localViewModel.getThumbnail(1))

            localViewModel.onCleared()

            assertTrue("Slots must be cleared before Bitmap.recycle() executes", slotNullWhenRecycleCalled)
            verify(exactly = 1) { sharedBitmap.recycle() }
            assertNull(localViewModel.getThumbnail(0))
            assertNull(localViewModel.getThumbnail(1))
        }

    @Test
    fun `getThumbnail bytecode avoids Integer boxing and SnapshotStateMap lookup`() {
        val disassembly =
            javapMethod(
                "com.shangjin.frameecho.app.ui.player.PlayerViewModel",
                "getThumbnail",
            )
        assertFalse(
            "getThumbnail must not box Int index via Integer.valueOf",
            disassembly.contains("Integer.valueOf"),
        )
        assertFalse(
            "getThumbnail must not read SnapshotStateMap",
            disassembly.contains("SnapshotStateMap"),
        )
        assertTrue(
            "getThumbnail must index directly into the MutableState slot array",
            disassembly.contains("aaload") && disassembly.contains("MutableState.getValue"),
        )
    }

    @Test
    fun `unpublished chunk bitmaps in flight on background thread are released via releaseBitmap when cancelled`() {
        val standardDispatcher = StandardTestDispatcher()
        val workerDispatcher = StandardTestDispatcher(standardDispatcher.scheduler)
        Dispatchers.setMain(standardDispatcher)
        runTest(standardDispatcher) {
            val localViewModel = PlayerViewModel()
            val localExtractor = mockk<FrameExtractor>(relaxed = true)
            localViewModel.setDependenciesForTesting(localExtractor, frameExporter)

            val uri = mockk<Uri>()
            val unpublishedBitmaps = List(8) { mockk<Bitmap>(relaxed = true) }
            val chunkReadyOnWorker = CompletableDeferred<Unit>()
            val proceedToPublish = CompletableDeferred<Unit>()

            coEvery {
                localExtractor.extractThumbnails(uri, any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                val cursor = arg<ThumbnailCursor>(3)
                val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)
                val firstEight = List(8) { cursor.nextTimestampUs(it > 0) }
                withContext(workerDispatcher) {
                    chunkReadyOnWorker.complete(Unit)
                    withContext(NonCancellable) {
                        proceedToPublish.await()
                    }
                    onChunk(firstEight.zip(unpublishedBitmaps))
                }
            }

            localViewModel.setVideoUri(uri)
            localViewModel.updateDuration(900_000L)
            runCurrent()

            chunkReadyOnWorker.await()
            // Cancel on Main before the worker delivers the chunk back to Main
            localViewModel.clearVideoUri()
            proceedToPublish.complete(Unit)
            advanceUntilIdle()

            assertNull(localViewModel.getThumbnail(0))
            unpublishedBitmaps.forEach { bmp ->
                verify(exactly = 1) { localExtractor.releaseBitmap(bmp) }
            }
        }
    }

    @Test
    fun `requestThumbnail at distant slot during active stream steers single session without cancellation and flushes partial chunk`() =
        runTest {
            val uri = mockk<Uri>()
            val durationMs = 900_000L // 150 slots
            val totalCount = PlayerViewModel.thumbnailCountForDuration(durationMs)
            val denominator = (totalCount - 1).coerceAtLeast(1)
            val timestampToIndex =
                (0 until totalCount).associateBy { idx ->
                    ((durationMs * idx) / denominator) * 1000L
                }

            val allowFirstChunk = CompletableDeferred<Unit>()
            val pauseAfterPartialDecode = CompletableDeferred<Unit>()
            val resumeAfterJump = CompletableDeferred<Unit>()
            var streamCancelled = false
            var sessionsStarted = 0
            val decodedBitmaps = mutableListOf<Bitmap>()
            val pulledIndices = mutableListOf<Int>()
            val emittedChunkSizes = mutableListOf<Int>()

            coEvery {
                frameExtractor.extractThumbnails(uri, any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                sessionsStarted += 1
                val chunkSize = arg<Int>(2)
                val cursor = arg<ThumbnailCursor>(3)
                val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)
                val pending = ArrayList<Pair<Long, Bitmap>>(chunkSize)
                try {
                    allowFirstChunk.await()
                    while (true) {
                        val step = cursor.nextTimestampUs(pending.isNotEmpty())
                        if (step == ThumbnailCursor.END_OF_STREAM) break
                        if (step == ThumbnailCursor.FLUSH_PARTIAL_CHUNK) {
                            if (pending.isNotEmpty()) {
                                val chunk = pending.toList()
                                pending.clear()
                                emittedChunkSizes.add(chunk.size)
                                onChunk(chunk)
                            }
                            continue
                        }
                        val idx = timestampToIndex.getValue(step)
                        pulledIndices.add(idx)
                        val bmp =
                            mockk<Bitmap> {
                                every { isRecycled } returns false
                                every { recycle() } returns Unit
                            }
                        decodedBitmaps.add(bmp)
                        pending.add(step to bmp)
                        if (pending.size >= chunkSize) {
                            val chunk = pending.toList()
                            pending.clear()
                            emittedChunkSizes.add(chunk.size)
                            onChunk(chunk)
                        }
                        // After chunk 1 (slots 0..7) + 3 offscreen frames (slots 8..10) are in pending, pause for jump
                        if (pulledIndices.size == 11) {
                            pauseAfterPartialDecode.complete(Unit)
                            resumeAfterJump.await()
                        }
                    }
                    if (pending.isNotEmpty()) {
                        val chunk = pending.toList()
                        pending.clear()
                        emittedChunkSizes.add(chunk.size)
                        onChunk(chunk)
                    }
                } catch (e: CancellationException) {
                    streamCancelled = true
                    throw e
                }
            }

            viewModel.setVideoUri(uri)
            viewModel.updateDuration(durationMs)

            // Nearby uncached slot within initial window neither cancels nor triggers a cursor jump
            assertNull(viewModel.getThumbnail(7))
            viewModel.requestThumbnail(7)
            assertFalse(streamCancelled)
            assertEquals(1, sessionsStarted)

            allowFirstChunk.complete(Unit)
            pauseAfterPartialDecode.await()
            for (i in 0 until 8) {
                assertNotNull(viewModel.getThumbnail(i))
            }
            // Slots 8..10 are decoded in pendingChunk (not yet published)
            assertNull(viewModel.getThumbnail(8))

            // User jumps to distant slot 120 while stream 1 is still active with 3 frames in pendingChunk
            val distantAnchor = 120
            viewModel.requestThumbnail(distantAnchor)
            resumeAfterJump.complete(Unit)

            assertFalse("Same-video viewport jump must NEVER cancel the active session", streamCancelled)
            assertEquals("Must complete inside 1 underlying session", 1, sessionsStarted)
            // Partial chunk of 3 frames (slots 8..10) was flushed BEFORE decoding slot 120
            assertEquals(8, emittedChunkSizes[0])
            assertEquals(3, emittedChunkSizes[1])
            assertEquals(distantAnchor, pulledIndices[11])
            assertEquals((120..127).toList(), pulledIndices.subList(11, 19))
            assertEquals(150, pulledIndices.size)
            assertEquals(150, pulledIndices.toSet().size)
            for (i in 0 until 150) {
                assertNotNull("Expected slot $i cached", viewModel.getThumbnail(i))
            }
            decodedBitmaps.forEach { bmp ->
                verify(exactly = 0) { bmp.recycle() }
            }
        }

    @Test
    fun `distant viewport jump during in-flight frame decode keeps single session and steers on next pull`() {
        val standardDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(standardDispatcher)
        runTest(standardDispatcher) {
            val localViewModel = PlayerViewModel()
            val localExtractor = mockk<FrameExtractor>(relaxed = true)
            localViewModel.setDependenciesForTesting(localExtractor, frameExporter)

            val uri = mockk<Uri>()
            val durationMs = 900_000L
            val totalCount = PlayerViewModel.thumbnailCountForDuration(durationMs)
            val denominator = (totalCount - 1).coerceAtLeast(1)
            val timestampToIndex =
                (0 until totalCount).associateBy { idx ->
                    ((durationMs * idx) / denominator) * 1000L
                }

            val inFlightNativeDecodeEntered = CompletableDeferred<Unit>()
            val allowInFlightDecodeToFinish = CompletableDeferred<Unit>()
            var activeDecoderSessions = 0
            var maxConcurrentDecoderSessions = 0
            var startedSessions = 0

            coEvery {
                localExtractor.extractThumbnails(uri, any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                val chunkSize = arg<Int>(2)
                val cursor = arg<ThumbnailCursor>(3)
                val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)

                startedSessions += 1
                activeDecoderSessions += 1
                maxConcurrentDecoderSessions = maxOf(maxConcurrentDecoderSessions, activeDecoderSessions)
                val pending = ArrayList<Pair<Long, Bitmap>>(chunkSize)
                var decodedCount = 0
                try {
                    while (true) {
                        val step = cursor.nextTimestampUs(pending.isNotEmpty())
                        if (step == ThumbnailCursor.END_OF_STREAM) break
                        if (step == ThumbnailCursor.FLUSH_PARTIAL_CHUNK) {
                            if (pending.isNotEmpty()) {
                                val chunk = pending.toList()
                                pending.clear()
                                onChunk(chunk)
                            }
                            continue
                        }
                        if (decodedCount == 8) {
                            inFlightNativeDecodeEntered.complete(Unit)
                            allowInFlightDecodeToFinish.await()
                        }
                        decodedCount += 1
                        pending.add(step to mockk(relaxed = true))
                        if (pending.size >= chunkSize) {
                            val chunk = pending.toList()
                            pending.clear()
                            onChunk(chunk)
                        }
                    }
                    if (pending.isNotEmpty()) {
                        onChunk(pending.toList())
                    }
                } finally {
                    activeDecoderSessions -= 1
                }
            }

            localViewModel.setVideoUri(uri)
            localViewModel.updateDuration(durationMs)
            runCurrent()
            inFlightNativeDecodeEntered.await()

            val distantAnchor = 120
            localViewModel.requestThumbnail(distantAnchor)
            runCurrent()

            // Same single session remains active while frame 8 finishes decoding
            assertEquals(1, startedSessions)
            assertEquals(1, activeDecoderSessions)
            assertNull(localViewModel.getThumbnail(distantAnchor))

            allowInFlightDecodeToFinish.complete(Unit)
            advanceUntilIdle()

            assertEquals(1, startedSessions)
            assertEquals(0, activeDecoderSessions)
            assertEquals(1, maxConcurrentDecoderSessions)
            assertNotNull(localViewModel.getThumbnail(8)) // In-flight frame 8 flushed, not discarded!
            assertNotNull(localViewModel.getThumbnail(distantAnchor))
            for (i in 0 until totalCount) {
                assertNotNull(localViewModel.getThumbnail(i))
            }
            assertEquals(150, timestampToIndex.size)
        }
    }

    @Test
    fun `wide viewport initial mount merges 0 to 13 and 0 to 20 slots into ascending window with zero jumps or cancellations`() =
        runTest {
            for (lastVisibleSlot in listOf(13, 20)) {
                val localViewModel = PlayerViewModel()
                val localExtractor = mockk<FrameExtractor>(relaxed = true)
                localViewModel.setDependenciesForTesting(localExtractor, frameExporter)

                val uri = mockk<Uri>()
                val durationMs = 900_000L // 150 slots
                val totalCount = PlayerViewModel.thumbnailCountForDuration(durationMs)
                val denominator = (totalCount - 1).coerceAtLeast(1)
                val timestampToIndex =
                    (0 until totalCount).associateBy { idx ->
                        ((durationMs * idx) / denominator) * 1000L
                    }

                val mountDone = CompletableDeferred<Unit>()
                var sessionCount = 0
                var cancelledCount = 0
                var flushSignals = 0
                val extractedIndices = mutableListOf<Int>()

                coEvery {
                    localExtractor.extractThumbnails(uri, any<Int>(), any(), any<ThumbnailCursor>(), any())
                } coAnswers {
                    sessionCount += 1
                    val chunkSize = arg<Int>(2)
                    val cursor = arg<ThumbnailCursor>(3)
                    val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)
                    val pending = ArrayList<Pair<Long, Bitmap>>(chunkSize)
                    try {
                        mountDone.await()
                        while (true) {
                            val step = cursor.nextTimestampUs(pending.isNotEmpty())
                            if (step == ThumbnailCursor.END_OF_STREAM) break
                            if (step == ThumbnailCursor.FLUSH_PARTIAL_CHUNK) {
                                flushSignals += 1
                                if (pending.isNotEmpty()) {
                                    val chunk = pending.toList()
                                    pending.clear()
                                    onChunk(chunk)
                                }
                                continue
                            }
                            extractedIndices.add(timestampToIndex.getValue(step))
                            pending.add(step to mockk(relaxed = true))
                            if (pending.size >= chunkSize) {
                                val chunk = pending.toList()
                                pending.clear()
                                onChunk(chunk)
                            }
                        }
                        if (pending.isNotEmpty()) {
                            onChunk(pending.toList())
                        }
                    } catch (e: CancellationException) {
                        cancelledCount += 1
                        throw e
                    }
                }

                localViewModel.setVideoUri(uri)
                localViewModel.updateDuration(durationMs)
                // Simulate LazyRow mounting all visible 60.dp slots on 840.dp (0..13) or 1280.dp (0..20)
                for (slot in 0..lastVisibleSlot) {
                    localViewModel.requestThumbnail(slot)
                }
                mountDone.complete(Unit)

                assertEquals("Wide viewport (0..$lastVisibleSlot) must use exactly 1 session", 1, sessionCount)
                assertEquals("Wide viewport must never self-cancel at slot 8+", 0, cancelledCount)
                assertEquals("Contiguous wide viewport mount must not trigger partial-chunk jump flushes", 0, flushSignals)
                assertEquals(
                    "Visible slots 0..$lastVisibleSlot must decode in strict ascending order",
                    (0..lastVisibleSlot).toList(),
                    extractedIndices.take(lastVisibleSlot + 1),
                )
                assertEquals((0 until totalCount).toList(), extractedIndices)
                for (slot in 0 until totalCount) {
                    assertNotNull(localViewModel.getThumbnail(slot))
                }
            }
        }

    @Test
    fun `150-slot full-timeline continuous re-anchoring uses 1 session, zero cancellations, zero discarded bitmaps, and populates all 150 slots`() =
        runTest {
            val uri = mockk<Uri>()
            val durationMs = 900_000L // 150 slots
            val totalCount = PlayerViewModel.thumbnailCountForDuration(durationMs)
            assertEquals(150, totalCount)
            val denominator = (totalCount - 1).coerceAtLeast(1)
            val timestampToIndex =
                (0 until totalCount).associateBy { idx ->
                    ((durationMs * idx) / denominator) * 1000L
                }

            var sessionCount = 0
            var cancellations = 0
            var partialFlushCount = 0
            val decodedBitmaps = mutableListOf<Bitmap>()
            val pulledIndices = mutableListOf<Int>()
            // Jump across 18 distant anchors across the entire 150-slot timeline while partial chunks (3 frames) are buffered
            val scheduledAnchors = listOf(18, 42, 9, 67, 95, 31, 118, 143, 55, 83, 129, 14, 104, 76, 138, 25, 112, 60)
            val jumpSchedule = ArrayDeque(scheduledAnchors)
            val jumpOffsets = mutableListOf<Pair<Int, Int>>()

            coEvery {
                frameExtractor.extractThumbnails(uri, any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                sessionCount += 1
                val chunkSize = arg<Int>(2)
                val cursor = arg<ThumbnailCursor>(3)
                val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)
                val pending = ArrayList<Pair<Long, Bitmap>>(chunkSize)
                var sinceLastJump = 0
                try {
                    while (true) {
                        val step = cursor.nextTimestampUs(pending.isNotEmpty())
                        if (step == ThumbnailCursor.END_OF_STREAM) break
                        if (step == ThumbnailCursor.FLUSH_PARTIAL_CHUNK) {
                            partialFlushCount += 1
                            if (pending.isNotEmpty()) {
                                val chunk = pending.toList()
                                pending.clear()
                                onChunk(chunk)
                            }
                            continue
                        }
                        pulledIndices.add(timestampToIndex.getValue(step))
                        val bmp =
                            mockk<Bitmap> {
                                every { isRecycled } returns false
                                every { recycle() } returns Unit
                            }
                        decodedBitmaps.add(bmp)
                        pending.add(step to bmp)
                        sinceLastJump += 1
                        if (pending.size >= chunkSize) {
                            val chunk = pending.toList()
                            pending.clear()
                            onChunk(chunk)
                        }
                        // Every 3 decoded frames (mid-chunk!), jump to the next scheduled timeline region
                        if (sinceLastJump == 3 && jumpSchedule.isNotEmpty()) {
                            sinceLastJump = 0
                            val nextAnchor = jumpSchedule.removeFirst()
                            jumpOffsets.add(nextAnchor to pulledIndices.size)
                            viewModel.requestThumbnail(nextAnchor)
                        }
                    }
                    if (pending.isNotEmpty()) {
                        val chunk = pending.toList()
                        pending.clear()
                        onChunk(chunk)
                    }
                } catch (e: CancellationException) {
                    cancellations += 1
                    throw e
                }
            }

            viewModel.setVideoUri(uri)
            viewModel.updateDuration(durationMs)

            assertEquals(1, sessionCount)
            assertEquals(0, cancellations)
            assertEquals("Every scheduled mid-chunk re-anchor must flush the 3-frame partial chunk", scheduledAnchors.size, partialFlushCount)
            assertEquals("Each of the 150 slots must be decoded exactly once", 150, decodedBitmaps.size)
            assertEquals(150, pulledIndices.size)
            assertEquals(150, pulledIndices.toSet().size)
            org.junit.Assert.assertNotEquals(
                "Scheduled anchor jumps must steer extraction order rather than draining 0..149 sequentially",
                (0 until 150).toList(),
                pulledIndices,
            )
            assertEquals(listOf(0, 1, 2), pulledIndices.subList(0, 3))
            for ((anchor, offset) in jumpOffsets) {
                val expectedWindowStart = anchor.coerceAtMost(totalCount - FrameExtractor.DEFAULT_THUMBNAIL_CHUNK_SIZE)
                assertEquals(
                    "Re-anchor to $anchor at pull $offset must immediately steer next window start to $expectedWindowStart",
                    expectedWindowStart,
                    pulledIndices[offset],
                )
                assertTrue(
                    "Scheduled anchor $anchor must be decoded in the immediate 3-frame burst after re-anchoring",
                    anchor in pulledIndices.subList(offset, offset + 3),
                )
            }
            decodedBitmaps.forEach { bmp ->
                verify(exactly = 0) { bmp.recycle() }
            }
            verify(exactly = 0) { frameExtractor.releaseBitmap(any()) }
            for (slot in 0 until 150) {
                assertNotNull("Expected slot $slot populated after full re-anchoring tour", viewModel.getThumbnail(slot))
            }
        }

    @Test
    fun `midpoint anchor 75 trajectory scans visible window ascending then forward and backward with at most 2 reversals and under 300 slot span`() =
        runTest {
            val uri = mockk<Uri>()
            val durationMs = 900_000L // 150 slots
            val totalCount = PlayerViewModel.thumbnailCountForDuration(durationMs)
            assertEquals(150, totalCount)
            val denominator = (totalCount - 1).coerceAtLeast(1)
            val timestampToIndex =
                (0 until totalCount).associateBy { idx ->
                    ((durationMs * idx) / denominator) * 1000L
                }

            val extractedIndices = mutableListOf<Int>()
            coEvery {
                frameExtractor.extractThumbnails(uri, any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                val cursor = arg<ThumbnailCursor>(3)
                val timestamps = drainCursorTimestamps(cursor)
                extractedIndices.addAll(timestamps.map { timestampToIndex.getValue(it) })
            }

            // Position that resolves to exact midpoint anchor 75: ((149 * posMs / 900_000.0).roundToInt() == 75)
            val midpointPosMs = (durationMs * 75L) / denominator + 1L
            viewModel.setVideoUri(uri)
            viewModel.updatePosition(midpointPosMs)
            viewModel.updateDuration(durationMs)

            assertEquals(150, extractedIndices.size)
            assertEquals(75, extractedIndices.first())
            // 1. Visible viewport window (75..82) strictly ascending
            val visibleWindow = extractedIndices.take(FrameExtractor.DEFAULT_THUMBNAIL_CHUNK_SIZE)
            assertEquals((75..82).toList(), visibleWindow)
            // 2. Offscreen forward (83..149) strictly increasing, then offscreen backward (74 downTo 0) strictly decreasing
            val forwardPart = extractedIndices.subList(8, 75)
            val backwardPart = extractedIndices.subList(75, 150)
            assertEquals((83..149).toList(), forwardPart)
            assertEquals((74 downTo 0).toList(), backwardPart)

            var reversals = 0
            var lastDirection = 0
            var totalSlotDistance = 0
            for (i in 1 until extractedIndices.size) {
                val delta = extractedIndices[i] - extractedIndices[i - 1]
                totalSlotDistance += abs(delta)
                val dir =
                    when {
                        delta > 0 -> 1
                        delta < 0 -> -1
                        else -> 0
                    }
                if (dir != 0) {
                    if (lastDirection != 0 && dir != lastDirection) {
                        reversals += 1
                    }
                    lastDirection = dir
                }
            }

            assertTrue("Expected <= 2 direction reversals, got $reversals", reversals <= 2)
            assertTrue("Expected cumulative slot distance <= 297 (< 300), got $totalSlotDistance", totalSlotDistance <= 297)
        }

    @Test
    fun `coarse scrub preview suspends offscreen thumbnail pulls after flushing partial chunk and resumes at resting anchor on clearScrubPreview or lease expiry`() {
        val standardDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(standardDispatcher)
        runTest(standardDispatcher) {
            val localViewModel = PlayerViewModel()
            val localExtractor = mockk<FrameExtractor>(relaxed = true)
            val localScrubExtractor = mockk<ScrubPreviewExtractor>(relaxed = true)
            coEvery { localScrubExtractor.frameAt(any()) } returns mockk(relaxed = true)
            localViewModel.setDependenciesForTesting(localExtractor, frameExporter) {
                localScrubExtractor
            }

            val uri = mockk<Uri>()
            val durationMs = 900_000L // 150 slots
            val totalCount = PlayerViewModel.thumbnailCountForDuration(durationMs)
            val denominator = (totalCount - 1).coerceAtLeast(1)
            val timestampToIndex =
                (0 until totalCount).associateBy { idx ->
                    ((durationMs * idx) / denominator) * 1000L
                }

            val threeFramesDecoded = CompletableDeferred<Unit>()
            val allowScrubCheck = CompletableDeferred<Unit>()
            var sessionCount = 0
            var sessionClosed = false
            val pulledIndices = mutableListOf<Int>()

            coEvery {
                localExtractor.extractThumbnails(uri, any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                sessionCount += 1
                val chunkSize = arg<Int>(2)
                val cursor = arg<ThumbnailCursor>(3)
                val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)
                val pending = ArrayList<Pair<Long, Bitmap>>(chunkSize)
                try {
                    while (true) {
                        val step = cursor.nextTimestampUs(pending.isNotEmpty())
                        if (step == ThumbnailCursor.END_OF_STREAM) break
                        if (step == ThumbnailCursor.FLUSH_PARTIAL_CHUNK) {
                            if (pending.isNotEmpty()) {
                                val chunk = pending.toList()
                                pending.clear()
                                onChunk(chunk)
                            }
                            continue
                        }
                        pulledIndices.add(timestampToIndex.getValue(step))
                        pending.add(step to mockk(relaxed = true))
                        if (pending.size >= chunkSize) {
                            val chunk = pending.toList()
                            pending.clear()
                            onChunk(chunk)
                        }
                        if (pulledIndices.size == 3) {
                            threeFramesDecoded.complete(Unit)
                            allowScrubCheck.await()
                        }
                    }
                    if (pending.isNotEmpty()) {
                        onChunk(pending.toList())
                    }
                } finally {
                    sessionClosed = true
                }
            }

            localViewModel.setVideoUri(uri)
            localViewModel.updateDuration(durationMs)
            runCurrent()
            threeFramesDecoded.await()

            // Start coarse scrub and drag across multiple regions to resting anchor 90
            val restingAnchor = 90
            val restingPosMs = (durationMs * restingAnchor) / denominator
            localViewModel.beginScrubPreview()
            localViewModel.requestScrubPreview(200_000L)
            localViewModel.requestScrubPreview(restingPosMs)
            allowScrubCheck.complete(Unit)
            runCurrent()

            // Partial chunk of slots 0..2 was flushed BEFORE suspending, and cursor is now paused!
            assertEquals(listOf(0, 1, 2), pulledIndices)
            for (i in 0..2) {
                assertNotNull("Expected partial chunk slot $i flushed before suspending", localViewModel.getThumbnail(i))
            }
            assertFalse("Underlying thumbnail session must stay open while yielding to scrub preview", sessionClosed)
            assertEquals(1, sessionCount)

            // Renewing coarse scrub at t=150ms extends deadline from t=250ms to t=400ms
            advanceTimeBy(150L)
            localViewModel.requestScrubPreview(restingPosMs)
            runCurrent()
            assertEquals("Cursor must remain suspended during active coarse scrub", 3, pulledIndices.size)

            // Advance to t=300ms (past the original 250ms deadline, before the renewed 400ms deadline)
            advanceTimeBy(150L)
            runCurrent()
            assertEquals(
                "Renewed lease must keep cursor suspended past the original 250ms deadline",
                3,
                pulledIndices.size,
            )
            assertFalse(sessionClosed)

            // Finger settles and clearScrubPreview() runs -> immediately resumes on SAME session at resting anchor 90..97!
            localViewModel.clearScrubPreview()
            runCurrent()

            assertEquals(1, sessionCount)
            assertTrue(sessionClosed)
            assertEquals((90..97).toList(), pulledIndices.subList(3, 11))
            assertEquals(150, pulledIndices.size)
            for (i in 0 until totalCount) {
                assertNotNull(localViewModel.getThumbnail(i))
            }
        }
    }

    @Test
    fun `coarse scrub lease timeout respects renewal past original deadline and unblocks when renewed lease expires`() {
        val standardDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(standardDispatcher)
        runTest(standardDispatcher) {
            val localViewModel = PlayerViewModel()
            val localExtractor = mockk<FrameExtractor>(relaxed = true)
            val localScrubExtractor = mockk<ScrubPreviewExtractor>(relaxed = true)
            coEvery { localScrubExtractor.frameAt(any()) } returns mockk(relaxed = true)
            localViewModel.setDependenciesForTesting(localExtractor, frameExporter) {
                localScrubExtractor
            }

            val uri = mockk<Uri>()
            val durationMs = 900_000L
            var pulledCount = 0

            coEvery {
                localExtractor.extractThumbnails(uri, any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                val cursor = arg<ThumbnailCursor>(3)
                val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)
                while (true) {
                    val step = cursor.nextTimestampUs(false)
                    if (step == ThumbnailCursor.END_OF_STREAM) break
                    if (step == ThumbnailCursor.FLUSH_PARTIAL_CHUNK) continue
                    pulledCount += 1
                    onChunk(listOf(step to mockk(relaxed = true)))
                }
            }

            localViewModel.setVideoUri(uri)
            // Begin coarse scrub BEFORE first pull dispatches (initial deadline: t = 250ms)
            localViewModel.beginScrubPreview()
            localViewModel.updateDuration(durationMs)
            runCurrent()

            assertEquals("Must stay suspended before lease expires", 0, pulledCount)

            // Renew lease at t = 150ms -> new deadline is t = 150ms + 250ms = 400ms
            advanceTimeBy(150L)
            localViewModel.requestScrubPreview(300_000L)
            runCurrent()
            assertEquals(0, pulledCount)

            // Advance past original 250ms deadline to t = 300ms -> still paused
            advanceTimeBy(150L)
            runCurrent()
            assertEquals("Must stay suspended past original 250ms deadline after renewal", 0, pulledCount)

            // Advance to t = 399ms (1ms before renewed lease expires) -> still paused
            advanceTimeBy(PlayerViewModel.COARSE_SCRUB_LEASE_MS - 151L)
            runCurrent()
            assertEquals(0, pulledCount)

            // At t = 400ms renewed lease expiry, cursor automatically unblocks and finishes all 150 thumbnails
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(150, pulledCount)
        }
    }

    @Test
    fun `coarse scrubbing across uncached slots preserves scrub target priority when LazyRow requests surrounding and trailing visible slots`() {
        val standardDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(standardDispatcher)
        runTest(standardDispatcher) {
            val localViewModel = PlayerViewModel()
            val localExtractor = mockk<FrameExtractor>(relaxed = true)
            val localScrubExtractor = mockk<ScrubPreviewExtractor>(relaxed = true)
            coEvery { localScrubExtractor.frameAt(any()) } returns mockk(relaxed = true)
            localViewModel.setDependenciesForTesting(localExtractor, frameExporter) {
                localScrubExtractor
            }

            val uri = mockk<Uri>()
            val durationMs = 900_000L // 150 slots
            val totalCount = PlayerViewModel.thumbnailCountForDuration(durationMs)
            val denominator = (totalCount - 1).coerceAtLeast(1)
            val timestampToIndex =
                (0 until totalCount).associateBy { idx ->
                    ((durationMs * idx) / denominator) * 1000L
                }

            val initialPullDone = CompletableDeferred<Unit>()
            val allowScrubCheck = CompletableDeferred<Unit>()
            val pulledIndices = mutableListOf<Int>()

            coEvery {
                localExtractor.extractThumbnails(uri, any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                val chunkSize = arg<Int>(2)
                val cursor = arg<ThumbnailCursor>(3)
                val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)
                val pending = ArrayList<Pair<Long, Bitmap>>(chunkSize)
                while (true) {
                    val step = cursor.nextTimestampUs(pending.isNotEmpty())
                    if (step == ThumbnailCursor.END_OF_STREAM) break
                    if (step == ThumbnailCursor.FLUSH_PARTIAL_CHUNK) {
                        if (pending.isNotEmpty()) {
                            val chunk = pending.toList()
                            pending.clear()
                            onChunk(chunk)
                        }
                        continue
                    }
                    pulledIndices.add(timestampToIndex.getValue(step))
                    pending.add(step to mockk(relaxed = true))
                    if (pending.size >= chunkSize) {
                        val chunk = pending.toList()
                        pending.clear()
                        onChunk(chunk)
                    }
                    if (pulledIndices.size == 2) {
                        initialPullDone.complete(Unit)
                        allowScrubCheck.await()
                    }
                }
                if (pending.isNotEmpty()) {
                    onChunk(pending.toList())
                }
            }

            localViewModel.setVideoUri(uri)
            localViewModel.updateDuration(durationMs)
            runCurrent()
            initialPullDone.await()

            // Begin coarse scrubbing across slot 35 to final scrub target slot 90
            val scrubTarget = 90
            val scrubPosMs = (durationMs * scrubTarget) / denominator
            localViewModel.beginScrubPreview()
            localViewModel.requestScrubPreview((durationMs * 35) / denominator)
            // Simulate intermediate LazyRow items mounting around slot 35 while scrubbing
            for (slot in 29..42) {
                localViewModel.requestThumbnail(slot)
            }
            localViewModel.requestScrubPreview(scrubPosMs)
            // Simulate centered LazyRow mounting visible slots 83..100 around slot 90 plus a trailing edge slot
            for (slot in 83..100) {
                localViewModel.requestThumbnail(slot)
            }
            localViewModel.requestThumbnail(112)

            allowScrubCheck.complete(Unit)
            runCurrent()
            assertEquals(listOf(0, 1), pulledIndices)

            localViewModel.clearScrubPreview()
            runCurrent()

            // Extraction MUST resume directly at scrubTarget 90 and include merged contiguous right-side slots 90..100,
            // rather than being preempted by trailing edge slots 100 or 112!
            assertEquals(
                "Scrub target slot 90 must be the very first slot decoded upon resuming",
                scrubTarget,
                pulledIndices[2],
            )
            assertEquals((90..100).toList(), pulledIndices.subList(2, 13))
            assertEquals(150, pulledIndices.size)
            for (slot in 0 until totalCount) {
                assertNotNull(localViewModel.getThumbnail(slot))
            }
        }
    }

    @Test
    fun `updateDuration during active stream cancels stale extraction and restarts with updated timeline size`() =
        runTest {
            val uri = mockk<Uri>()
            val hangInitialStream = CompletableDeferred<Unit>()
            var initialStreamCancelled = false
            val requestedCounts = mutableListOf<Int>()

            coEvery {
                frameExtractor.extractThumbnails(uri, any<Int>(), any(), any<ThumbnailCursor>(), any())
            } coAnswers {
                val cursor = arg<ThumbnailCursor>(3)
                val onChunk = arg<suspend (List<Pair<Long, Bitmap>>) -> Unit>(4)
                val callIndex = requestedCounts.size + 1
                if (callIndex == 1) {
                    val firstFour = List(4) { cursor.nextTimestampUs(it > 0) }
                    requestedCounts.add(4 + drainCursorTimestamps(cursor).size)
                    onChunk(firstFour.map { ts -> ts to mockk(relaxed = true) })
                    try {
                        hangInitialStream.await()
                    } catch (e: CancellationException) {
                        initialStreamCancelled = true
                        throw e
                    }
                } else {
                    val timestamps = drainCursorTimestamps(cursor)
                    requestedCounts.add(timestamps.size)
                    onChunk(timestamps.map { ts -> ts to mockk(relaxed = true) })
                }
            }

            viewModel.setVideoUri(uri)
            viewModel.updateDuration(10_000L) // 15 thumbnails
            assertEquals(listOf(PlayerViewModel.thumbnailCountForDuration(10_000L)), requestedCounts)

            // Duration updates to 120_000L (54 thumbnails) while initial stream is still active
            val updatedDurationMs = 120_000L
            val expectedNewCount = PlayerViewModel.thumbnailCountForDuration(updatedDurationMs)
            viewModel.updateDuration(updatedDurationMs)

            assertTrue("Expected stale duration stream to be cancelled", initialStreamCancelled)
            assertEquals(2, requestedCounts.size)
            assertEquals(expectedNewCount, requestedCounts.last())
            for (i in 0 until expectedNewCount) {
                assertNotNull("Expected slot $i populated for updated duration", viewModel.getThumbnail(i))
            }
        }

    private suspend fun drainCursorTimestamps(cursor: ThumbnailCursor): List<Long> {
        val result = mutableListOf<Long>()
        while (true) {
            val step = cursor.nextTimestampUs(false)
            if (step == ThumbnailCursor.END_OF_STREAM) break
            if (step == ThumbnailCursor.FLUSH_PARTIAL_CHUNK) continue
            result.add(step)
        }
        return result
    }

    @Test
    fun `onExternalVideoReceived marks session as external and preserves external flag across setVideoUri until clearVideoUri`() =
        runTest {
            val initialInAppUri = mockk<Uri>()
            val externalUri = mockk<Uri>()
            val nextInAppUri = mockk<Uri>()

            viewModel.setVideoUri(initialInAppUri)
            viewModel.updatePosition(12_000L)
            viewModel.updateDuration(60_000L)
            assertFalse(viewModel.uiState.value.isExternalSession)

            // Warm switch via external Intent resets position/duration and marks external session
            viewModel.onExternalVideoReceived(externalUri)
            assertSame(externalUri, viewModel.uiState.value.videoUri)
            assertTrue(viewModel.uiState.value.isExternalSession)
            assertEquals(0L, viewModel.playbackPositionMs.value)
            assertEquals(0L, viewModel.uiState.value.durationMs)
            assertNull(viewModel.uiState.value.pendingExternalVideoUri)

            // Switching videos via top-bar picker during an external session preserves the external return contract
            viewModel.setVideoUri(nextInAppUri)
            assertSame(nextInAppUri, viewModel.uiState.value.videoUri)
            assertTrue(viewModel.uiState.value.isExternalSession)

            // Ending the session via clearVideoUri resets isExternalSession
            viewModel.clearVideoUri()
            assertNull(viewModel.uiState.value.videoUri)
            assertFalse(viewModel.uiState.value.isExternalSession)
        }

    @Test
    fun `onExternalVideoReceived during ongoing export stages URI without cancelling export and supports keep or immediate replace`() =
        runTest {
            val originalUri = mockk<Uri>()
            val stagedExternalUri1 = mockk<Uri>()
            val stagedExternalUri2 = mockk<Uri>()
            val bitmap = mockk<Bitmap>(relaxed = true)
            val frame = mockk<CapturedFrame>(relaxed = true)
            val exportGate = CompletableDeferred<ExportResult>()
            var exportCancelled = false

            coEvery { frameExtractor.extractFrameWithInfo(originalUri, any()) } returns Pair(bitmap, frame)
            coEvery { frameExporter.exportMotionPhoto(originalUri, bitmap, frame, any(), any()) } coAnswers {
                try {
                    exportGate.await()
                } catch (e: CancellationException) {
                    exportCancelled = true
                    throw e
                }
            }

            viewModel.setVideoUri(originalUri)
            viewModel.captureAndSave(motionPhoto = true)
            assertTrue(viewModel.uiState.value.isExporting)

            // External video arrives while export is active -> staged, NOT cancelled
            viewModel.onExternalVideoReceived(stagedExternalUri1)
            assertFalse(exportCancelled)
            assertTrue(viewModel.uiState.value.isExporting)
            assertSame(originalUri, viewModel.uiState.value.videoUri)
            assertSame(stagedExternalUri1, viewModel.uiState.value.pendingExternalVideoUri)

            // User chooses "Keep Current" -> clears staged URI and keeps export running
            viewModel.dismissPendingExternalVideo()
            assertNull(viewModel.uiState.value.pendingExternalVideoUri)
            assertFalse(exportCancelled)
            assertTrue(viewModel.uiState.value.isExporting)
            assertSame(originalUri, viewModel.uiState.value.videoUri)

            // Another external video arrives and user confirms "Switch Now" -> cancels export and switches
            viewModel.onExternalVideoReceived(stagedExternalUri2)
            assertSame(stagedExternalUri2, viewModel.uiState.value.pendingExternalVideoUri)

            viewModel.confirmReplaceWithExternalVideo()
            assertTrue("Expected ongoing export to be cancelled only upon explicit confirmation", exportCancelled)
            assertSame(stagedExternalUri2, viewModel.uiState.value.videoUri)
            assertTrue(viewModel.uiState.value.isExternalSession)
            assertNull(viewModel.uiState.value.pendingExternalVideoUri)
            assertFalse(viewModel.uiState.value.isExporting)
        }

    @Test
    fun `switchToExternalVideoAfterExport waits for active export completion before loading staged external video`() =
        runTest {
            val originalUri = mockk<Uri>()
            val stagedExternalUri = mockk<Uri>()
            val bitmap = mockk<Bitmap>(relaxed = true)
            val frame = mockk<CapturedFrame>(relaxed = true)
            val finishExport = CompletableDeferred<ExportResult>()
            val successResult =
                ExportResult.Success(
                    outputPath = "content://media/external/images/media/99",
                    format = ExportFormat.JPEG,
                    width = 1920,
                    height = 1080,
                    fileSizeBytes = 1024L,
                )

            coEvery { frameExtractor.extractFrameWithInfo(originalUri, any()) } returns Pair(bitmap, frame)
            coEvery { frameExporter.exportStaticFrame(bitmap, frame, any(), any()) } coAnswers {
                finishExport.await()
            }

            viewModel.setVideoUri(originalUri)
            viewModel.captureAndSave(motionPhoto = false)
            assertTrue(viewModel.uiState.value.isExporting)

            viewModel.onExternalVideoReceived(stagedExternalUri)
            viewModel.switchToExternalVideoAfterExport()

            // Dialog is dismissed while export continues on original video
            assertTrue(viewModel.uiState.value.deferPendingExternalSwitchUntilExportEnds)
            assertSame(originalUri, viewModel.uiState.value.videoUri)
            assertTrue(viewModel.uiState.value.isExporting)

            // Once export completes, ViewModel preserves exportResult and automatically loads staged video
            finishExport.complete(successResult)
            assertFalse(viewModel.uiState.value.isExporting)
            assertSame(stagedExternalUri, viewModel.uiState.value.videoUri)
            assertTrue(viewModel.uiState.value.isExternalSession)
            assertNull(viewModel.uiState.value.pendingExternalVideoUri)
            assertFalse(viewModel.uiState.value.deferPendingExternalSwitchUntilExportEnds)
            assertEquals(successResult, viewModel.uiState.value.exportResult)
        }

    @Test
    fun `onExternalVideoError surfaces localized error types without clobbering existing video`() =
        runTest {
            val existingUri = mockk<Uri>()
            viewModel.setVideoUri(existingUri)

            viewModel.onExternalVideoError(InboundVideoError.UNSUPPORTED_FORMAT)
            assertEquals(PlayerError.UnsupportedVideoFormat, viewModel.uiState.value.error)
            assertSame(existingUri, viewModel.uiState.value.videoUri)
            assertFalse(viewModel.uiState.value.isExternalSession)

            viewModel.clearError()
            viewModel.onExternalVideoError(InboundVideoError.ACCESS_FAILED)
            assertEquals(PlayerError.ExternalVideoAccessFailed, viewModel.uiState.value.error)
            assertSame(existingUri, viewModel.uiState.value.videoUri)
            assertFalse(viewModel.uiState.value.isExternalSession)
        }

    @Test
    fun `onExternalVideoError on empty state marks external session for one-tap return and clears error when picking local video`() =
        runTest {
            val localUri = mockk<Uri>()

            viewModel.onExternalVideoError(InboundVideoError.ACCESS_FAILED)
            assertNull(viewModel.uiState.value.videoUri)
            assertEquals(PlayerError.ExternalVideoAccessFailed, viewModel.uiState.value.error)
            assertTrue(viewModel.uiState.value.isExternalSession)

            // Selecting a valid local video clears the error and enters playback while preserving return-to-caller
            viewModel.setVideoUri(localUri)
            assertSame(localUri, viewModel.uiState.value.videoUri)
            assertNull(viewModel.uiState.value.error)
            assertTrue(viewModel.uiState.value.isExternalSession)

            // Exiting session clears external state
            viewModel.clearVideoUri()
            assertNull(viewModel.uiState.value.videoUri)
            assertFalse(viewModel.uiState.value.isExternalSession)
        }

    @Test
    fun `tryClearVideoSession rejects exit while capture or export is active without canceling export`() =
        runTest {
            val uri = mockk<Uri>()
            val bitmap = mockk<Bitmap>(relaxed = true)
            val previewBitmap = mockk<Bitmap>(relaxed = true)
            val capturedFrame = mockk<CapturedFrame>(relaxed = true)
            val finishExport = CompletableDeferred<ExportResult>()
            val successResult =
                ExportResult.Success(
                    outputPath = "content://media/external/images/media/42",
                    width = 1920,
                    height = 1080,
                    fileSizeBytes = 123_456L,
                    format = ExportFormat.JPEG,
                )

            coEvery { frameExtractor.extractFrameWithInfo(uri, any()) } returns (bitmap to capturedFrame)
            coEvery { frameExtractor.createPreviewThumbnail(bitmap, any()) } returns previewBitmap
            coEvery { frameExporter.exportStaticFrame(bitmap, capturedFrame, any(), any()) } coAnswers {
                finishExport.await()
            }

            viewModel.onExternalVideoReceived(uri)
            viewModel.captureAndSave(motionPhoto = false)
            assertTrue(viewModel.uiState.value.isExporting)

            var beforeClearInvoked = false
            val exitResult =
                viewModel.tryClearVideoSession {
                    beforeClearInvoked = true
                }

            assertNull(exitResult)
            assertFalse(beforeClearInvoked)
            assertSame(uri, viewModel.uiState.value.videoUri)
            assertTrue(viewModel.uiState.value.isExporting)
            assertTrue(viewModel.uiState.value.isExternalSession)

            // Export completes cleanly after rejected back press
            finishExport.complete(successResult)
            assertFalse(viewModel.uiState.value.isExporting)
            assertEquals(successResult, viewModel.uiState.value.exportResult)

            // Once idle, exit succeeds and reports external session
            val idleExitResult =
                viewModel.tryClearVideoSession {
                    beforeClearInvoked = true
                }
            assertEquals(true, idleExitResult)
            assertTrue(beforeClearInvoked)
            assertNull(viewModel.uiState.value.videoUri)
            assertFalse(viewModel.uiState.value.isExternalSession)
        }

    @Test
    fun `tryClearVideoSession returns false for idle in-app session`() =
        runTest {
            val uri = mockk<Uri>()
            viewModel.setVideoUri(uri)

            var beforeClearInvoked = false
            val exitResult =
                viewModel.tryClearVideoSession {
                    beforeClearInvoked = true
                }

            assertEquals(false, exitResult)
            assertTrue(beforeClearInvoked)
            assertNull(viewModel.uiState.value.videoUri)
            assertFalse(viewModel.uiState.value.isExternalSession)
        }

    @Test
    fun `video session transitions and clearVideoUri invalidate FrameExtractor metadata cache`() =
        runTest {
            val uri = mockk<Uri>()
            viewModel.setVideoUri(uri)
            verify(exactly = 1) { frameExtractor.invalidateCache() }

            // Re-importing the exact same URI (e.g. edited in place externally) invalidates cache again
            viewModel.onExternalVideoReceived(uri)
            verify(exactly = 2) { frameExtractor.invalidateCache() }

            viewModel.clearVideoUri()
            verify(exactly = 3) { frameExtractor.invalidateCache() }
        }

    @Test
    fun `switchToExternalVideoAfterExport preserves capture and export failures when switching to staged video`() =
        runTest {
            val originalUri = mockk<Uri>()
            val stagedUri1 = mockk<Uri>()
            val stagedUri2 = mockk<Uri>()
            val stagedUri3 = mockk<Uri>()
            val bitmap = mockk<Bitmap>(relaxed = true)
            val frame = mockk<CapturedFrame>(relaxed = true)

            // 1. Capture fails (returns null) after "After Export" was selected
            val captureGate = CompletableDeferred<Pair<Bitmap, CapturedFrame>?>()
            coEvery { frameExtractor.extractFrameWithInfo(originalUri, any()) } coAnswers {
                captureGate.await()
            }
            viewModel.setVideoUri(originalUri)
            viewModel.captureAndSave(motionPhoto = false)
            viewModel.onExternalVideoReceived(stagedUri1)
            viewModel.switchToExternalVideoAfterExport()

            captureGate.complete(null)
            assertSame(stagedUri1, viewModel.uiState.value.videoUri)
            assertEquals(PlayerError.CaptureFailed, viewModel.uiState.value.error)

            // 2. Export throws SecurityException after "After Export" was selected
            val permissionGate = CompletableDeferred<ExportResult>()
            coEvery { frameExtractor.extractFrameWithInfo(stagedUri1, any()) } returns Pair(bitmap, frame)
            coEvery { frameExporter.exportStaticFrame(bitmap, frame, any(), any()) } coAnswers {
                permissionGate.await()
            }
            viewModel.captureAndSave(motionPhoto = false)
            viewModel.onExternalVideoReceived(stagedUri2)
            viewModel.switchToExternalVideoAfterExport()

            permissionGate.completeExceptionally(SecurityException("URI grant expired"))
            assertSame(stagedUri2, viewModel.uiState.value.videoUri)
            assertEquals(PlayerError.PermissionDenied, viewModel.uiState.value.error)

            // 3. Export throws generic Exception after "After Export" was selected
            val exportFailGate = CompletableDeferred<ExportResult>()
            coEvery { frameExtractor.extractFrameWithInfo(stagedUri2, any()) } returns Pair(bitmap, frame)
            coEvery { frameExporter.exportStaticFrame(bitmap, frame, any(), any()) } coAnswers {
                exportFailGate.await()
            }
            viewModel.captureAndSave(motionPhoto = false)
            viewModel.onExternalVideoReceived(stagedUri3)
            viewModel.switchToExternalVideoAfterExport()

            exportFailGate.completeExceptionally(IllegalStateException("Storage full"))
            assertSame(stagedUri3, viewModel.uiState.value.videoUri)
            assertEquals(PlayerError.ExportFailed("Storage full"), viewModel.uiState.value.error)
        }

    @Test
    fun `onPlaybackError maps corrupt container, unsupported codec, and access errors to localized PlayerError`() =
        runTest {
            val externalUri = mockk<Uri>()
            val inAppUri = mockk<Uri>()

            // No-op when no active video URI is loaded
            viewModel.onPlaybackError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)
            assertNull(viewModel.uiState.value.error)

            // External video session: corrupt container / decoder failure -> UnsupportedVideoFormat
            viewModel.onExternalVideoReceived(externalUri)
            viewModel.setPlaying(true)
            viewModel.onPlaybackError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)
            assertFalse(viewModel.uiState.value.isPlaying)
            assertEquals(PlayerError.UnsupportedVideoFormat, viewModel.uiState.value.error)

            viewModel.clearError()
            viewModel.onPlaybackError(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED)
            assertEquals(PlayerError.UnsupportedVideoFormat, viewModel.uiState.value.error)

            // External video session: permission / file missing -> ExternalVideoAccessFailed
            viewModel.clearError()
            viewModel.onPlaybackError(PlaybackException.ERROR_CODE_IO_NO_PERMISSION)
            assertEquals(PlayerError.ExternalVideoAccessFailed, viewModel.uiState.value.error)

            viewModel.clearError()
            viewModel.onPlaybackError(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
            assertEquals(PlayerError.ExternalVideoAccessFailed, viewModel.uiState.value.error)

            // In-app session: SecurityException cause -> PermissionDenied
            viewModel.clearVideoUri()
            viewModel.setVideoUri(inAppUri)
            viewModel.onPlaybackError(
                PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                RuntimeException("Wrapper", SecurityException("Revoked")),
            )
            assertEquals(PlayerError.PermissionDenied, viewModel.uiState.value.error)
        }

    @Test
    fun `clearExportResult consumes transient snackbar event while retaining lastExportSuccess and preview thumbnail`() =
        runTest {
            val uri = mockk<Uri>()
            val fullBitmap = mockk<Bitmap>(relaxed = true)
            val previewBitmap = mockk<Bitmap>(relaxed = true)
            val frame = mockk<CapturedFrame>(relaxed = true)
            val exportedSuccess =
                ExportResult.Success(
                    outputPath = "content://media/external/images/media/512",
                    width = 3840,
                    height = 2160,
                    fileSizeBytes = 2_048_000L,
                    format = ExportFormat.JPEG,
                    isMotionPhoto = true,
                )

            coEvery { frameExtractor.extractFrameWithInfo(uri, any()) } returns Pair(fullBitmap, frame)
            coEvery { frameExtractor.createPreviewThumbnail(fullBitmap, any()) } returns previewBitmap
            coEvery { frameExporter.exportMotionPhoto(uri, fullBitmap, frame, any(), any()) } returns exportedSuccess

            viewModel.setVideoUri(uri)
            viewModel.captureAndSave(motionPhoto = true)

            assertEquals(exportedSuccess, viewModel.uiState.value.exportResult)
            assertEquals(exportedSuccess, viewModel.uiState.value.lastExportSuccess)
            assertSame(previewBitmap, viewModel.uiState.value.capturedPreviewBitmap)
            assertSame(frame, viewModel.uiState.value.capturedFrame)
            assertTrue(viewModel.uiState.value.isCapturedMotionPhoto)

            // Simulate 4s Snackbar dismissal consuming transient exportResult
            viewModel.clearExportResult()

            assertNull(viewModel.uiState.value.exportResult)
            assertEquals(exportedSuccess, viewModel.uiState.value.lastExportSuccess)
            assertSame(previewBitmap, viewModel.uiState.value.capturedPreviewBitmap)
            assertSame(frame, viewModel.uiState.value.capturedFrame)
            assertTrue(viewModel.uiState.value.isCapturedMotionPhoto)
            verify(exactly = 0) { previewBitmap.recycle() }
        }

    @Test
    fun `in-progress second capture clears stale lastExportSuccess until new export finishes and never recycles preview bitmaps`() =
        runTest {
            val uri = mockk<Uri>()
            val bitmap1 = mockk<Bitmap>(relaxed = true)
            val preview1 = mockk<Bitmap>(relaxed = true)
            val frame1 = mockk<CapturedFrame>(relaxed = true)
            val success1 =
                ExportResult.Success(
                    outputPath = "content://media/external/images/media/101",
                    width = 1920,
                    height = 1080,
                    fileSizeBytes = 500_000L,
                    format = ExportFormat.JPEG,
                    isMotionPhoto = false,
                )

            val bitmap2 = mockk<Bitmap>(relaxed = true)
            val preview2 = mockk<Bitmap>(relaxed = true)
            val frame2 = mockk<CapturedFrame>(relaxed = true)
            val exportGate2 = CompletableDeferred<ExportResult>()
            val success2 =
                ExportResult.Success(
                    outputPath = "content://media/external/images/media/102",
                    width = 1920,
                    height = 1080,
                    fileSizeBytes = 650_000L,
                    format = ExportFormat.JPEG,
                    isMotionPhoto = false,
                )

            // Frame 1 capture & export
            coEvery { frameExtractor.extractFrameWithInfo(uri, 1_000_000L) } returns Pair(bitmap1, frame1)
            coEvery { frameExtractor.createPreviewThumbnail(bitmap1, any()) } returns preview1
            coEvery { frameExporter.exportStaticFrame(bitmap1, frame1, any(), any()) } returns success1

            viewModel.setVideoUri(uri)
            viewModel.updatePosition(1_000L)
            viewModel.captureAndSave(motionPhoto = false)
            viewModel.clearExportResult()
            assertEquals(success1, viewModel.uiState.value.lastExportSuccess)
            assertSame(preview1, viewModel.uiState.value.capturedPreviewBitmap)

            // Frame 2 capture starts and suspends during export
            coEvery { frameExtractor.extractFrameWithInfo(uri, 5_000_000L) } returns Pair(bitmap2, frame2)
            coEvery { frameExtractor.createPreviewThumbnail(bitmap2, any()) } returns preview2
            coEvery { frameExporter.exportStaticFrame(bitmap2, frame2, any(), any()) } coAnswers {
                exportGate2.await()
            }

            viewModel.updatePosition(5_000L)
            viewModel.captureAndSave(motionPhoto = false)

            // While Frame 2 is exporting: preview2 is shown, isExporting is true, and stale success1 is cleared
            assertTrue(viewModel.uiState.value.isExporting)
            assertSame(preview2, viewModel.uiState.value.capturedPreviewBitmap)
            assertSame(frame2, viewModel.uiState.value.capturedFrame)
            assertNull(viewModel.uiState.value.lastExportSuccess)
            // Old full-res bitmap1 is released, while old UI preview1 is left to GC (never explicitly recycled)
            verify(exactly = 1) { frameExtractor.releaseBitmap(bitmap1) }
            verify(exactly = 0) { preview1.recycle() }
            verify(exactly = 0) { frameExtractor.releaseBitmap(preview1) }

            // Complete Frame 2 export -> lastExportSuccess activates immediately with new URI
            exportGate2.complete(success2)
            assertFalse(viewModel.uiState.value.isExporting)
            assertEquals(success2, viewModel.uiState.value.lastExportSuccess)
            assertSame(preview2, viewModel.uiState.value.capturedPreviewBitmap)
        }

    @Test
    fun `video switch and clearVideoUri reset lastExportSuccess and capturedPreviewBitmap without recycling preview`() =
        runTest {
            val uri1 = mockk<Uri>()
            val uri2 = mockk<Uri>()
            val externalUri = mockk<Uri>()
            val fullBitmap = mockk<Bitmap>(relaxed = true)
            val previewBitmap = mockk<Bitmap>(relaxed = true)
            val frame = mockk<CapturedFrame>(relaxed = true)
            val exportedSuccess =
                ExportResult.Success(
                    outputPath = "content://media/external/images/media/777",
                    width = 1920,
                    height = 1080,
                    fileSizeBytes = 800_000L,
                    format = ExportFormat.JPEG,
                    isMotionPhoto = true,
                )

            coEvery { frameExtractor.extractFrameWithInfo(any(), any()) } returns Pair(fullBitmap, frame)
            coEvery { frameExtractor.createPreviewThumbnail(fullBitmap, any()) } returns previewBitmap
            coEvery { frameExporter.exportMotionPhoto(any(), fullBitmap, frame, any(), any()) } returns exportedSuccess

            // 1. Switch via setVideoUri clears persistent export state & preview
            viewModel.setVideoUri(uri1)
            viewModel.captureAndSave(motionPhoto = true)
            viewModel.clearExportResult()
            assertNotNull(viewModel.uiState.value.lastExportSuccess)
            assertSame(previewBitmap, viewModel.uiState.value.capturedPreviewBitmap)

            viewModel.setVideoUri(uri2)
            assertNull(viewModel.uiState.value.lastExportSuccess)
            assertNull(viewModel.uiState.value.capturedPreviewBitmap)
            assertNull(viewModel.uiState.value.capturedFrame)
            assertFalse(viewModel.uiState.value.isCapturedMotionPhoto)
            verify(exactly = 0) { previewBitmap.recycle() }

            // 2. Switch via external video Intent clears persistent export state & preview
            val fullBitmap2 = mockk<Bitmap>(relaxed = true)
            val previewBitmap2 = mockk<Bitmap>(relaxed = true)
            coEvery { frameExtractor.extractFrameWithInfo(uri2, any()) } returns Pair(fullBitmap2, frame)
            coEvery { frameExtractor.createPreviewThumbnail(fullBitmap2, any()) } returns previewBitmap2
            coEvery { frameExporter.exportStaticFrame(fullBitmap2, frame, any(), any()) } returns exportedSuccess.copy(isMotionPhoto = false)

            viewModel.captureAndSave(motionPhoto = false)
            assertNotNull(viewModel.uiState.value.lastExportSuccess)
            assertSame(previewBitmap2, viewModel.uiState.value.capturedPreviewBitmap)

            viewModel.onExternalVideoReceived(externalUri)
            assertNull(viewModel.uiState.value.lastExportSuccess)
            assertNull(viewModel.uiState.value.capturedPreviewBitmap)
            verify(exactly = 0) { previewBitmap2.recycle() }

            // 3. Return home via clearVideoUri clears persistent export state & preview
            val fullBitmap3 = mockk<Bitmap>(relaxed = true)
            val previewBitmap3 = mockk<Bitmap>(relaxed = true)
            coEvery { frameExtractor.extractFrameWithInfo(externalUri, any()) } returns Pair(fullBitmap3, frame)
            coEvery { frameExtractor.createPreviewThumbnail(fullBitmap3, any()) } returns previewBitmap3
            coEvery { frameExporter.exportStaticFrame(fullBitmap3, frame, any(), any()) } returns exportedSuccess

            viewModel.captureAndSave(motionPhoto = false)
            assertNotNull(viewModel.uiState.value.lastExportSuccess)
            assertSame(previewBitmap3, viewModel.uiState.value.capturedPreviewBitmap)

            viewModel.clearVideoUri()
            assertNull(viewModel.uiState.value.lastExportSuccess)
            assertNull(viewModel.uiState.value.capturedPreviewBitmap)
            assertNull(viewModel.uiState.value.capturedFrame)
            verify(exactly = 0) { previewBitmap3.recycle() }
        }

    @Test
    fun `captureAndSave releases FrameExtractor GPU session after idle timeout and resets timer on new capture`() {
        val standardDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(standardDispatcher)
        runTest(standardDispatcher) {
            val localViewModel = PlayerViewModel()
            val localExtractor = mockk<FrameExtractor>(relaxed = true)
            val localExporter = mockk<FrameExporter>(relaxed = true)
            localViewModel.setDependenciesForTesting(localExtractor, localExporter)

            val uri = mockk<Uri>()
            val bmp1 = mockk<Bitmap>(relaxed = true)
            val bmp2 = mockk<Bitmap>(relaxed = true)
            val frame = mockk<CapturedFrame>(relaxed = true)
            val success =
                ExportResult.Success(
                    outputPath = "content://media/external/images/media/55",
                    width = 3840,
                    height = 2160,
                    fileSizeBytes = 1024L,
                    format = ExportFormat.JPEG,
                )

            coEvery { localExtractor.extractFrameWithInfo(uri, 1_000_000L) } returns Pair(bmp1, frame)
            coEvery { localExtractor.extractFrameWithInfo(uri, 2_000_000L) } returns Pair(bmp2, frame)
            coEvery { localExtractor.createPreviewThumbnail(any(), any()) } returns mockk(relaxed = true)
            coEvery { localExporter.exportStaticFrame(any(), frame, any(), any()) } returns success

            localViewModel.setVideoUri(uri)
            localViewModel.updatePosition(1_000L)
            localViewModel.captureAndSave(motionPhoto = false)
            runCurrent()

            // Before 10s idle timeout, GPU session stays warm for back-to-back captures
            advanceTimeBy(PlayerViewModel.HDR_CAPTURE_IDLE_RELEASE_MS - 2_000L)
            runCurrent()
            verify(exactly = 0) { localExtractor.releaseSession() }

            // Second capture at 8s resets the 10s idle timer
            localViewModel.updatePosition(2_000L)
            localViewModel.captureAndSave(motionPhoto = false)
            runCurrent()

            advanceTimeBy(5_000L)
            runCurrent()
            verify(exactly = 0) { localExtractor.releaseSession() }

            // Completing full 10s idle window after second capture deterministically releases session
            advanceTimeBy(PlayerViewModel.HDR_CAPTURE_IDLE_RELEASE_MS - 5_000L)
            runCurrent()
            verify(exactly = 1) { localExtractor.releaseSession() }
        }
    }

    @Test
    fun `onCleared deterministically releases FrameExtractor GPU session`() =
        runTest {
            val uri = mockk<Uri>()
            viewModel.setVideoUri(uri)

            viewModel.onCleared()

            verify(atLeast = 1) { frameExtractor.releaseSession() }
        }

    @Test
    fun `beginScrubPreview prepares extractor and runs warmUp when no target frame is queued`() =
        runTest {
            val uri = mockk<Uri>()
            val previewBitmap = mockk<Bitmap>(relaxed = true)
            coEvery { scrubPreviewExtractor.frameAt(3_500L) } returns previewBitmap

            viewModel.setVideoUri(uri)
            viewModel.beginScrubPreview()

            verify(exactly = 1) { scrubPreviewExtractor.prepare(uri) }
            coVerify(exactly = 1) { scrubPreviewExtractor.warmUp() }
            coVerify(exactly = 0) { scrubPreviewExtractor.frameAt(any()) }

            viewModel.requestScrubPreview(3_500L)
            coVerify(exactly = 1) { scrubPreviewExtractor.warmUp() }
            coVerify(exactly = 1) { scrubPreviewExtractor.frameAt(3_500L) }
            assertSame(previewBitmap, viewModel.scrubPreview.value)
        }

    @Test
    fun `requestScrubPreview skips redundant warmUp when target timestamp is already queued`() =
        runTest {
            val uri = mockk<Uri>()
            val previewBitmap = mockk<Bitmap>(relaxed = true)
            coEvery { scrubPreviewExtractor.frameAt(6_000L) } returns previewBitmap

            viewModel.setVideoUri(uri)
            viewModel.requestScrubPreview(6_000L)

            verify(exactly = 1) { scrubPreviewExtractor.prepare(uri) }
            coVerify(exactly = 0) { scrubPreviewExtractor.warmUp() }
            coVerify(exactly = 1) { scrubPreviewExtractor.frameAt(6_000L) }
            assertSame(previewBitmap, viewModel.scrubPreview.value)
        }

    @Test
    fun `beginScrubPreview followed by queued request before worker dispatch skips warmUp`() {
        val standardDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(standardDispatcher)
        runTest(standardDispatcher) {
            val localViewModel = PlayerViewModel()
            val localScrubExtractor = mockk<ScrubPreviewExtractor>(relaxed = true)
            val previewBitmap = mockk<Bitmap>(relaxed = true)
            coEvery { localScrubExtractor.frameAt(7_500L) } returns previewBitmap
            localViewModel.setDependenciesForTesting(frameExtractor, frameExporter) {
                localScrubExtractor
            }

            val uri = mockk<Uri>()
            localViewModel.setVideoUri(uri)

            localViewModel.beginScrubPreview()
            localViewModel.requestScrubPreview(7_500L)
            runCurrent()

            verify(exactly = 1) { localScrubExtractor.prepare(uri) }
            coVerify(exactly = 0) { localScrubExtractor.warmUp() }
            coVerify(exactly = 1) { localScrubExtractor.frameAt(7_500L) }
            assertSame(previewBitmap, localViewModel.scrubPreview.value)
        }
    }

    @Test
    fun `press without drag releases scrub preview extractor after 10s idle timeout while active drag cancels timer`() {
        val standardDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(standardDispatcher)
        runTest(standardDispatcher) {
            val localViewModel = PlayerViewModel()
            val localScrubExtractor = mockk<ScrubPreviewExtractor>(relaxed = true)
            val previewBitmap = mockk<Bitmap>(relaxed = true)
            coEvery { localScrubExtractor.frameAt(4_000L) } returns previewBitmap
            localViewModel.setDependenciesForTesting(frameExtractor, frameExporter) {
                localScrubExtractor
            }

            val uri = mockk<Uri>()
            localViewModel.setVideoUri(uri)

            // 1. User taps/presses slider without dragging: warmUpScrubPreview runs and session releases after 10,000ms
            localViewModel.warmUpScrubPreview()
            runCurrent()
            coVerify(exactly = 1) { localScrubExtractor.warmUp() }
            verify(exactly = 0) { localScrubExtractor.release() }

            advanceTimeBy(PlayerViewModel.SCRUB_PREVIEW_IDLE_RELEASE_MS - 1L)
            runCurrent()
            verify(exactly = 0) { localScrubExtractor.release() }

            advanceTimeBy(1L)
            runCurrent()
            verify(atLeast = 1) { localScrubExtractor.release() }

            // 2. Press followed by confirmed drag cancels press-time idle timer until clearScrubPreview()
            val secondScrubExtractor = mockk<ScrubPreviewExtractor>(relaxed = true)
            coEvery { secondScrubExtractor.frameAt(4_000L) } returns previewBitmap
            localViewModel.setDependenciesForTesting(frameExtractor, frameExporter) {
                secondScrubExtractor
            }

            localViewModel.warmUpScrubPreview()
            runCurrent()
            advanceTimeBy(5_000L)
            runCurrent()

            // Confirmed drag starts and requests frame at 5s -> cancels the press-time 10s timer
            localViewModel.beginScrubPreview()
            localViewModel.requestScrubPreview(4_000L)
            runCurrent()
            assertSame(previewBitmap, localViewModel.scrubPreview.value)

            // 8s later (13s after press) while still dragging -> session must NOT be released
            advanceTimeBy(8_000L)
            runCurrent()
            verify(exactly = 0) { secondScrubExtractor.release() }

            // Drag finishes and exact seek settles -> clearScrubPreview() re-arms 10s idle timer
            localViewModel.clearScrubPreview()
            assertNull(localViewModel.scrubPreview.value)

            advanceTimeBy(PlayerViewModel.SCRUB_PREVIEW_IDLE_RELEASE_MS - 1L)
            runCurrent()
            verify(exactly = 0) { secondScrubExtractor.release() }

            advanceTimeBy(1L)
            runCurrent()
            verify(atLeast = 1) { secondScrubExtractor.release() }
        }
    }

    @Test
    fun `queued scrub target cancels hung warmUp and decodes target without waiting`() {
        val standardDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(standardDispatcher)
        runTest(standardDispatcher) {
            val localViewModel = PlayerViewModel()
            val localScrubExtractor = mockk<ScrubPreviewExtractor>(relaxed = true)
            val previewBitmap = mockk<Bitmap>(relaxed = true)
            val neverCompletingWarmUp = CompletableDeferred<Unit>()
            var warmUpCancelled = false

            coEvery { localScrubExtractor.warmUp() } coAnswers {
                try {
                    neverCompletingWarmUp.await()
                } catch (e: CancellationException) {
                    warmUpCancelled = true
                    throw e
                }
            }
            coEvery { localScrubExtractor.frameAt(9_200L) } returns previewBitmap
            localViewModel.setDependenciesForTesting(frameExtractor, frameExporter) {
                localScrubExtractor
            }

            val uri = mockk<Uri>()
            localViewModel.setVideoUri(uri)

            // Pointer-down starts warmUp, which hangs at 0ms
            localViewModel.warmUpScrubPreview()
            runCurrent()
            coVerify(exactly = 1) { localScrubExtractor.warmUp() }
            assertNull(localViewModel.scrubPreview.value)

            // Drag target arrives while warmUp is hung -> supersedes warmUp immediately
            localViewModel.beginScrubPreview()
            localViewModel.requestScrubPreview(9_200L)
            runCurrent()

            assertTrue(warmUpCancelled)
            verify(atLeast = 1) { localScrubExtractor.cancelWarmUp() }
            coVerify(exactly = 1) { localScrubExtractor.frameAt(9_200L) }
            assertSame(previewBitmap, localViewModel.scrubPreview.value)
        }
    }

    @Test
    fun `worker exits when extractor session becomes unavailable so later scrubs create a fresh extractor`() {
        val standardDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(standardDispatcher)
        runTest(standardDispatcher) {
            val localViewModel = PlayerViewModel()
            val brokenExtractor = mockk<ScrubPreviewExtractor>(relaxed = true)
            val healthyExtractor = mockk<ScrubPreviewExtractor>(relaxed = true)
            val recoveredBitmap = mockk<Bitmap>(relaxed = true)
            var sessionLost = false
            var factoryCalls = 0

            every { brokenExtractor.isSessionUnavailable } answers { sessionLost }
            coEvery { brokenExtractor.frameAt(2_000L) } answers {
                sessionLost = true
                null
            }
            every { healthyExtractor.isSessionUnavailable } returns false
            coEvery { healthyExtractor.frameAt(5_000L) } returns recoveredBitmap

            localViewModel.setDependenciesForTesting(frameExtractor, frameExporter) {
                factoryCalls += 1
                if (factoryCalls == 1) brokenExtractor else healthyExtractor
            }

            val uri = mockk<Uri>()
            localViewModel.setVideoUri(uri)

            // First scrub fails on both decode paths, leaving session unavailable -> worker ends & releases
            localViewModel.requestScrubPreview(2_000L)
            runCurrent()
            assertEquals(1, factoryCalls)
            assertNull(localViewModel.scrubPreview.value)
            verify(atLeast = 1) { brokenExtractor.release() }

            // Subsequent scrub starts a fresh worker and prepares healthyExtractor
            localViewModel.requestScrubPreview(5_000L)
            runCurrent()
            assertEquals(2, factoryCalls)
            verify(exactly = 1) { healthyExtractor.prepare(uri) }
            coVerify(exactly = 1) { healthyExtractor.frameAt(5_000L) }
            assertSame(recoveredBitmap, localViewModel.scrubPreview.value)
        }
    }

    @Test
    fun `setVideoUri resets playbackPositionMs to zero when loading a new video`() {
        val firstUri = mockk<Uri>()
        val secondUri = mockk<Uri>()

        viewModel.setVideoUri(firstUri)
        viewModel.updateDuration(30_000L)
        viewModel.updatePosition(18_500L)
        viewModel.setPlaying(true)
        assertEquals(18_500L, viewModel.playbackPositionMs.value)
        assertTrue(viewModel.uiState.value.isPlaying)

        viewModel.setVideoUri(secondUri)

        assertEquals(0L, viewModel.playbackPositionMs.value)
        assertEquals(secondUri, viewModel.uiState.value.videoUri)
        assertFalse(viewModel.uiState.value.isPlaying)
    }

    @Test
    fun `captureAndSave clamps EOF playback position to valid last-frame timestamp`() =
        runTest {
            val uri = mockk<Uri>()
            val bitmap = mockk<Bitmap>(relaxed = true)
            val frame = mockk<CapturedFrame>(relaxed = true)

            coEvery { frameExtractor.extractFrameWithInfo(uri, 9_999_999L) } returns Pair(bitmap, frame)

            viewModel.setVideoUri(uri)
            viewModel.updateDuration(10_000L)
            viewModel.updatePosition(10_000L)
            viewModel.captureAndSave(motionPhoto = false)

            coVerify(exactly = 1) {
                frameExtractor.extractFrameWithInfo(uri, 9_999_999L)
            }
        }
}
