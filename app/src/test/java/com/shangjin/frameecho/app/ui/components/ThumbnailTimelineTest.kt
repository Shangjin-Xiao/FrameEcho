package com.shangjin.frameecho.app.ui.components

import android.os.Trace
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.JarURLConnection
import kotlin.math.roundToInt

class ThumbnailTimelineTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testDeferredSelectionZeroRecompositionAcrossSlotTransitionsAndSnapshotFlowAutoScroll() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            mockkStatic(Trace::class)
            every { Trace.beginSection(any()) } just Runs
            every { Trace.endSection() } just Runs
            try {
                val thumbnailCount = 150
                val visibleCount = 8
                val positionFraction = mutableFloatStateOf(0f)
                var isScrubbing by mutableStateOf(false)

                var timelineRootCompositions = 0
                var timelineListCompositions = 0
                val itemWrapperCompositions = IntArray(visibleCount)
                val itemBodyCompositions = IntArray(visibleCount)
                val drawPhaseSelectedProviders = arrayOfNulls<() -> Boolean>(visibleCount)
                val autoScrollEvents = mutableListOf<Pair<Int, Boolean>>()

                val clock = BroadcastFrameClock()
                val recomposer = Recomposer(dispatcher + clock)
                val recomposerJob =
                    launch(dispatcher + clock) {
                        recomposer.runRecomposeAndApplyChanges()
                    }
                val composition = Composition(TimelineUnitApplier(), recomposer)

                composition.setContent {
                    DeferredTimelineHarness(
                        thumbnailCount = thumbnailCount,
                        visibleCount = visibleCount,
                        currentPositionFraction = { positionFraction.floatValue },
                        isScrubbing = isScrubbing,
                        onRootComposed = { timelineRootCompositions++ },
                        onListComposed = { timelineListCompositions++ },
                        onItemWrapperComposed = { idx -> itemWrapperCompositions[idx]++ },
                        onItemBodyComposed = { idx, isSelected ->
                            itemBodyCompositions[idx]++
                            drawPhaseSelectedProviders[idx] = isSelected
                        },
                        onAutoScroll = { targetIndex, scrubbing ->
                            autoScrollEvents.add(targetIndex to scrubbing)
                        },
                    )
                }

                // Initial mount: compositions run once, snapshotFlow emits initial index 0
                clock.sendFrame(1_000_000_000L)
                assertEquals(1, timelineRootCompositions)
                assertEquals(1, timelineListCompositions)
                for (i in 0 until visibleCount) {
                    assertEquals(1, itemWrapperCompositions[i])
                    assertEquals(1, itemBodyCompositions[i])
                    assertNotNull(drawPhaseSelectedProviders[i])
                    assertEquals(i == 0, drawPhaseSelectedProviders[i]!!.invoke())
                }
                assertEquals(listOf(0 to false), autoScrollEvents)

                // Begin scrubbing (toggling isScrubbing restarts LaunchedEffect and re-emits current index)
                isScrubbing = true
                Snapshot.sendApplyNotifications()
                clock.sendFrame(1_016_000_000L)

                val rootAfterScrubStart = timelineRootCompositions
                val listAfterScrubStart = timelineListCompositions
                val wrappersAfterScrubStart = itemWrapperCompositions.clone()
                val bodiesAfterScrubStart = itemBodyCompositions.clone()
                val scrollEventsBeforeDrag = autoScrollEvents.size

                // Scrub across all 149 slot transitions (slots 1..149)
                for (slot in 1 until thumbnailCount) {
                    positionFraction.floatValue = slot.toFloat() / (thumbnailCount - 1).toFloat()
                    Snapshot.sendApplyNotifications()
                    clock.sendFrame(2_000_000_000L + slot * 8_000_000L)

                    // Verify draw-phase selection state reflects the active slot accurately
                    for (i in 0 until visibleCount) {
                        assertEquals(i == slot, drawPhaseSelectedProviders[i]!!.invoke())
                    }
                }

                assertEquals(
                    "ThumbnailTimeline root must not recompose when crossing thumbnail slots",
                    0,
                    timelineRootCompositions - rootAfterScrubStart,
                )
                assertEquals(
                    "ThumbnailTimelineList must not recompose when crossing thumbnail slots",
                    0,
                    timelineListCompositions - listAfterScrubStart,
                )
                for (i in 0 until visibleCount) {
                    assertEquals(
                        "LazyRow item wrapper $i must not recompose when crossing thumbnail slots",
                        0,
                        itemWrapperCompositions[i] - wrappersAfterScrubStart[i],
                    )
                    assertEquals(
                        "ThumbnailItem body $i must not recompose when crossing thumbnail slots",
                        0,
                        itemBodyCompositions[i] - bodiesAfterScrubStart[i],
                    )
                }
                assertEquals(
                    "snapshotFlow must emit all 149 crossed slots during scrubbing",
                    149,
                    autoScrollEvents.size - scrollEventsBeforeDrag,
                )
                assertEquals(149 to true, autoScrollEvents.last())

                // Verify per-item derivedStateOf isolates draw-phase reads to affected items only
                val item0Reads = mutableSetOf<Any>()
                val item5Reads = mutableSetOf<Any>()
                Snapshot.observe(readObserver = { item0Reads.add(it) }) {
                    drawPhaseSelectedProviders[0]!!.invoke()
                }
                Snapshot.observe(readObserver = { item5Reads.add(it) }) {
                    drawPhaseSelectedProviders[5]!!.invoke()
                }
                assertFalse(
                    "Item 0 and Item 5 must each read their own isolated derivedStateOf",
                    item0Reads == item5Reads,
                )

                composition.dispose()
                recomposer.cancel()
                recomposerJob.join()
            } finally {
                unmockkStatic(Trace::class)
                Dispatchers.resetMain()
            }
        }

    @Test
    fun testCompiledThumbnailTimelineBytecodeScopeIsolationAndDrawPhaseBorder() {
        val timelineClass = "com.shangjin.frameecho.app.ui.components.ThumbnailTimelineKt"
        val mainDisassembly = javapClasses(listOf(timelineClass))

        // 1. ThumbnailTimeline root must NOT read selectedIndexState.value or invoke Function0 during composition
        val rootMethod =
            extractMethodSection(
                mainDisassembly,
                "public static final void ThumbnailTimeline(",
            )
        assertFalse(
            "ThumbnailTimeline root must not unpack State.getValue during composition",
            rootMethod.contains("State.getValue"),
        )
        assertFalse(
            "ThumbnailTimeline root must not invoke currentPositionFraction Function0 during composition",
            rootMethod.contains("Function0.invoke"),
        )
        assertTrue(
            "ThumbnailTimeline root must pass selectedIndexState as State to ThumbnailTimelineList",
            rootMethod.contains("ThumbnailTimelineList:(ILandroidx/compose/runtime/State;"),
        )

        // 2. ThumbnailTimelineList must accept State<Int>, resolve stringResource once, and never read State.getValue
        val listMethod =
            extractMethodSection(
                mainDisassembly,
                "private static final void ThumbnailTimelineList(",
            )
        assertTrue(
            "ThumbnailTimelineList must take State<Int> parameter instead of raw Int",
            listMethod.contains("androidx.compose.runtime.State"),
        )
        assertFalse(
            "ThumbnailTimelineList must not read State.getValue during composition",
            listMethod.contains("State.getValue"),
        )
        assertTrue(
            "ThumbnailTimelineList must resolve stringResource once at list level",
            listMethod.contains("StringResources_androidKt.stringResource"),
        )

        // 3. ThumbnailItem must defer border to drawWithCache, reuse static shape & contentDescription, and avoid Function0.invoke in composition
        val itemMethod =
            extractMethodSection(
                mainDisassembly,
                "private static final void ThumbnailItem(",
            )
        assertFalse(
            "ThumbnailItem must not use Modifier.border",
            itemMethod.contains("BorderKt.border"),
        )
        assertFalse(
            "ThumbnailItem must not allocate RoundedCornerShape per recomposition",
            itemMethod.contains("RoundedCornerShapeKt.RoundedCornerShape"),
        )
        assertFalse(
            "ThumbnailItem must not call stringResource per item recomposition",
            itemMethod.contains("StringResources_androidKt.stringResource"),
        )
        assertFalse(
            "ThumbnailItem composition body must not invoke isSelected Function0",
            itemMethod.contains("Function0.invoke"),
        )
        assertTrue(
            "ThumbnailItem must draw its border via Modifier.drawWithCache",
            itemMethod.contains("DrawModifierKt.drawWithCache"),
        )

        // 4. Inspect both ThumbnailTimelineKt static lambda methods and inner classes to verify:
        //    - LaunchedEffect uses snapshotFlow + collectLatest
        //    - LazyRow item composable closure uses derivedStateOf and never reads State.getValue directly
        //    - drawWithCache cache builder never invokes isSelected; only onDrawWithContent invokes it after drawContent()
        val innerClasses = listInnerClassNames(timelineClass)
        assertTrue("Expected inner classes for ThumbnailTimelineKt", innerClasses.isNotEmpty())
        val allClassDisassemblies =
            listOf(timelineClass to mainDisassembly) +
                splitByClass(javapClasses(innerClasses))

        var verifiedSnapshotFlowCollectLatest = false
        var verifiedLazyItemComposable = false
        var verifiedDrawWithCacheBuilder = false
        var verifiedOnDrawWithContent = false

        for ((classHeader, disassembly) in allClassDisassemblies) {
            if (disassembly.contains("SnapshotStateKt.snapshotFlow") &&
                disassembly.contains("FlowKt.collectLatest")
            ) {
                verifiedSnapshotFlowCollectLatest = true
            }

            // LazyRow item composable closure invokes ThumbnailItem
            if (disassembly.contains("ThumbnailTimelineKt.access\$ThumbnailItem") ||
                disassembly.contains("ThumbnailTimelineKt.ThumbnailItem")
            ) {
                for (line in disassembly.lines()) {
                    if (line.contains("invoke(") && line.contains("androidx.compose.runtime.Composer")) {
                        val section = extractMethodSection(disassembly, line.trim())
                        if (section.contains("ThumbnailItem")) {
                            verifiedLazyItemComposable = true
                            assertFalse(
                                "$classHeader LazyRow item composable must not read State.getValue directly",
                                section.contains("State.getValue"),
                            )
                            assertTrue(
                                "$classHeader LazyRow item composable must build per-item derivedStateOf",
                                section.contains("SnapshotStateKt.derivedStateOf"),
                            )
                        }
                    }
                }
            }

            // drawWithCache cache builder lambda (compiled as invokedynamic static method or inner class invoke)
            if (disassembly.contains("CacheDrawScope") && disassembly.contains("onDrawWithContent")) {
                for (line in disassembly.lines()) {
                    val trimmed = line.trim()
                    if (trimmed.contains("androidx.compose.ui.draw.CacheDrawScope)") &&
                        trimmed.contains("DrawResult")
                    ) {
                        val section = extractMethodSection(disassembly, trimmed)
                        if (section.contains("CacheDrawScope.onDrawWithContent")) {
                            verifiedDrawWithCacheBuilder = true
                            assertFalse(
                                "$classHeader drawWithCache builder must not invoke isSelected Function0 during cache build",
                                section.contains("Function0.invoke"),
                            )
                        }
                    }
                }
            }

            // onDrawWithContent draw lambda (compiled as invokedynamic static method or inner class invoke)
            if (disassembly.contains("ContentDrawScope.drawContent") &&
                disassembly.contains("drawRoundRect")
            ) {
                for (line in disassembly.lines()) {
                    val trimmed = line.trim()
                    if (trimmed.contains("androidx.compose.ui.graphics.drawscope.ContentDrawScope)")) {
                        val section = extractMethodSection(disassembly, trimmed)
                        if (section.contains("ContentDrawScope.drawContent") &&
                            section.contains("drawRoundRect")
                        ) {
                            verifiedOnDrawWithContent = true
                            val drawContentIdx = section.indexOf("ContentDrawScope.drawContent")
                            val isSelectedIdx = section.indexOf("Function0.invoke")
                            val drawRoundRectIdx = section.indexOf("drawRoundRect")
                            assertTrue(
                                "onDrawWithContent must invoke isSelected() after drawContent()",
                                drawContentIdx in 0 until isSelectedIdx,
                            )
                            assertTrue(
                                "onDrawWithContent must call drawRoundRect after reading isSelected()",
                                isSelectedIdx in 0 until drawRoundRectIdx,
                            )
                        }
                    }
                }
            }
        }

        assertTrue("Expected LaunchedEffect using snapshotFlow + collectLatest", verifiedSnapshotFlowCollectLatest)
        assertTrue("Expected LazyRow item composable using per-item derivedStateOf", verifiedLazyItemComposable)
        assertTrue("Expected drawWithCache cache builder without isSelected read", verifiedDrawWithCacheBuilder)
        assertTrue("Expected onDrawWithContent drawing border after drawContent()", verifiedOnDrawWithContent)
    }

    @Test
    fun testFormatThumbnailSeekDescriptionWithValidAndInvalidDurations() {
        val timeTemplate = "Seek to %1\$s"
        val indexTemplate = "Thumbnail %1\$d"

        assertEquals(
            "Seek to 0:00",
            formatThumbnailSeekDescription(0, 5, 40_000L, timeTemplate, indexTemplate),
        )
        assertEquals(
            "Seek to 0:20",
            formatThumbnailSeekDescription(2, 5, 40_000L, timeTemplate, indexTemplate),
        )
        assertEquals(
            "Seek to 0:40",
            formatThumbnailSeekDescription(4, 5, 40_000L, timeTemplate, indexTemplate),
        )
        // Single thumbnail falls back to 0:00 without dividing by zero
        assertEquals(
            "Seek to 0:00",
            formatThumbnailSeekDescription(0, 1, 12_000L, timeTemplate, indexTemplate),
        )
        // Zero / unknown duration falls back to 1-based index
        assertEquals(
            "Thumbnail 3",
            formatThumbnailSeekDescription(2, 5, 0L, timeTemplate, indexTemplate),
        )
    }

    private fun listInnerClassNames(outerClassName: String): List<String> {
        val outerResourcePath = outerClassName.replace('.', '/') + ".class"
        val classUrl = ThumbnailTimelineTest::class.java.classLoader!!.getResource(outerResourcePath)
        assertNotNull("Compiled class not found: $outerResourcePath", classUrl)
        val packagePath = outerClassName.substringBeforeLast('.').replace('.', '/')
        val simpleOuter = outerClassName.substringAfterLast('.')
        val prefix = "$simpleOuter$"
        return if (classUrl!!.protocol == "jar") {
            val jarConn = classUrl.openConnection() as JarURLConnection
            jarConn.jarFile
                .entries()
                .asSequence()
                .map { it.name }
                .filter { it.startsWith("$packagePath/$prefix") && it.endsWith(".class") }
                .map { it.removeSuffix(".class").replace('/', '.') }
                .sorted()
                .toList()
        } else {
            val classFile = File(classUrl.toURI())
            classFile.parentFile!!
                .listFiles()
                .orEmpty()
                .filter { it.isFile && it.name.startsWith(prefix) && it.name.endsWith(".class") }
                .map { "${outerClassName.substringBeforeLast('.')}.${it.name.removeSuffix(".class")}" }
                .sorted()
        }
    }

    private fun javapClasses(classNames: List<String>): String {
        val loader = ThumbnailTimelineTest::class.java.classLoader!!
        val firstResource = classNames.first().replace('.', '/') + ".class"
        val classUrl = loader.getResource(firstResource)
        assertNotNull("Compiled class not found: $firstResource", classUrl)
        val javapBin =
            File(System.getProperty("java.home"), "bin/javap").let {
                if (it.exists()) it.absolutePath else "javap"
            }
        val command =
            if (classUrl!!.protocol == "jar") {
                val jarConn = classUrl.openConnection() as JarURLConnection
                val jarFile = File(jarConn.jarFileURL.toURI())
                listOf(javapBin, "-cp", jarFile.absolutePath, "-c", "-p") + classNames
            } else {
                val paths =
                    classNames.map { name ->
                        val url = loader.getResource(name.replace('.', '/') + ".class")
                        assertNotNull("Compiled class not found: $name", url)
                        File(url!!.toURI()).absolutePath
                    }
                listOf(javapBin, "-c", "-p") + paths
            }
        val process =
            ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals("javap failed: $output", 0, process.waitFor())
        return output
    }

    private fun splitByClass(javapOutput: String): List<Pair<String, String>> {
        val result = mutableListOf<Pair<String, String>>()
        val currentLines = mutableListOf<String>()
        var currentHeader = ""
        for (line in javapOutput.lines()) {
            if (line.startsWith("Compiled from ")) {
                if (currentLines.isNotEmpty() && currentHeader.isNotEmpty()) {
                    result.add(currentHeader to currentLines.joinToString("\n"))
                }
                currentLines.clear()
                currentHeader = ""
            } else {
                if (currentHeader.isEmpty() && line.contains("class ")) {
                    currentHeader = line.trim()
                }
                currentLines.add(line)
            }
        }
        if (currentLines.isNotEmpty() && currentHeader.isNotEmpty()) {
            result.add(currentHeader to currentLines.joinToString("\n"))
        }
        return result
    }

    private fun extractMethodSection(
        disassembly: String,
        methodSignaturePrefix: String,
    ): String {
        val lines = disassembly.lines()
        val startIdx = lines.indexOfFirst { it.trim().startsWith(methodSignaturePrefix) }
        assertTrue("Method '$methodSignaturePrefix' not found in disassembly", startIdx >= 0)
        val endIdx =
            (startIdx + 1 until lines.size).firstOrNull { idx ->
                val line = lines[idx]
                line == "}" || (line.startsWith("  ") && !line.startsWith("    ") && line.endsWith(";"))
            } ?: lines.size
        return lines.subList(startIdx, endIdx).joinToString("\n")
    }
}

private class TimelineUnitApplier : AbstractApplier<Unit>(Unit) {
    override fun insertTopDown(
        index: Int,
        instance: Unit,
    ) = Unit

    override fun insertBottomUp(
        index: Int,
        instance: Unit,
    ) = Unit

    override fun remove(
        index: Int,
        count: Int,
    ) = Unit

    override fun move(
        from: Int,
        to: Int,
        count: Int,
    ) = Unit

    override fun onClear() = Unit
}

@Composable
private fun DeferredTimelineHarness(
    thumbnailCount: Int,
    visibleCount: Int,
    currentPositionFraction: () -> Float,
    isScrubbing: Boolean,
    onRootComposed: () -> Unit,
    onListComposed: () -> Unit,
    onItemWrapperComposed: (Int) -> Unit,
    onItemBodyComposed: (Int, () -> Boolean) -> Unit,
    onAutoScroll: (Int, Boolean) -> Unit,
) {
    onRootComposed()
    val fractionProvider by rememberUpdatedState(currentPositionFraction)
    val selectedIndexState =
        remember(thumbnailCount) {
            derivedStateOf {
                if (thumbnailCount > 0) {
                    ((thumbnailCount - 1) * fractionProvider())
                        .roundToInt()
                        .coerceIn(0, thumbnailCount - 1)
                } else {
                    0
                }
            }
        }

    DeferredTimelineListHarness(
        visibleCount = visibleCount,
        selectedIndexState = selectedIndexState,
        onListComposed = onListComposed,
        onItemWrapperComposed = onItemWrapperComposed,
        onItemBodyComposed = onItemBodyComposed,
    )

    LaunchedEffect(selectedIndexState, thumbnailCount, isScrubbing) {
        if (thumbnailCount <= 0) return@LaunchedEffect
        snapshotFlow { selectedIndexState.value }.collectLatest { targetIndex ->
            onAutoScroll(targetIndex, isScrubbing)
        }
    }
}

@Composable
private fun DeferredTimelineListHarness(
    visibleCount: Int,
    selectedIndexState: State<Int>,
    onListComposed: () -> Unit,
    onItemWrapperComposed: (Int) -> Unit,
    onItemBodyComposed: (Int, () -> Boolean) -> Unit,
) {
    onListComposed()
    for (index in 0 until visibleCount) {
        DeferredTimelineItemWrapperHarness(
            index = index,
            selectedIndexState = selectedIndexState,
            onWrapperComposed = onItemWrapperComposed,
            onBodyComposed = onItemBodyComposed,
        )
    }
}

@Composable
private fun DeferredTimelineItemWrapperHarness(
    index: Int,
    selectedIndexState: State<Int>,
    onWrapperComposed: (Int) -> Unit,
    onBodyComposed: (Int, () -> Boolean) -> Unit,
) {
    onWrapperComposed(index)
    val isSelectedState =
        remember(index, selectedIndexState) {
            derivedStateOf { selectedIndexState.value == index }
        }
    val isSelected =
        remember(isSelectedState) {
            { isSelectedState.value }
        }
    DeferredTimelineItemBodyHarness(
        index = index,
        isSelected = isSelected,
        onBodyComposed = onBodyComposed,
    )
}

@Composable
private fun DeferredTimelineItemBodyHarness(
    index: Int,
    isSelected: () -> Boolean,
    onBodyComposed: (Int, () -> Boolean) -> Unit,
) {
    onBodyComposed(index, isSelected)
}
