package com.shangjin.frameecho.app

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.shangjin.frameecho.app.intent.InboundVideoIntentProcessor
import com.shangjin.frameecho.app.ui.components.OnboardingManager
import com.shangjin.frameecho.app.ui.player.PlayerPreferencesStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class StartupProcessCacheTest {
    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val testScope = TestScope(UnconfinedTestDispatcher() + Job())

    @Before
    fun setUp() {
        StartupProcessCache.resetForTest()
    }

    @After
    fun tearDown() {
        StartupProcessCache.resetForTest()
    }

    private class CountingDataStore(
        private val delegate: DataStore<Preferences>,
        private val onFirstDataRead: (suspend () -> Unit)? = null,
    ) : DataStore<Preferences> {
        val dataCollections = AtomicInteger(0)

        override val data: Flow<Preferences>
            get() =
                delegate.data.onStart {
                    val count = dataCollections.incrementAndGet()
                    if (count == 1) {
                        onFirstDataRead?.invoke()
                    }
                }

        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences = delegate.updateData(transform)
    }

    @Test
    fun `protectedAppDirs caches by key and clears on resetForTest`() {
        assertNull(StartupProcessCache.getProtectedAppDirs(""))
        val dirs = setOf("/data/user/0/com.example.app", "/data/data/com.example.app")
        StartupProcessCache.putProtectedAppDirs("keyA", dirs)

        assertSame(dirs, StartupProcessCache.getProtectedAppDirs("keyA"))
        assertNull(StartupProcessCache.getProtectedAppDirs("keyB"))

        StartupProcessCache.resetForTest()
        assertNull(StartupProcessCache.getProtectedAppDirs("keyA"))
    }

    @Test
    fun `OnboardingManager reads DataStore once on cold miss and stays consistent via write-through`() =
        testScope.runTest {
            val countingStore =
                CountingDataStore(
                    PreferenceDataStoreFactory.create(
                        scope = testScope,
                        produceFile = { tmpFolder.newFile("onboarding_cache.preferences_pb") },
                    ),
                )
            val manager = OnboardingManager(countingStore)
            val allSteps = listOf("capture", "mute", "slider", "gestures")
            val legacySteps = setOf("capture", "mute")

            assertEquals(allSteps, manager.getUnseenStepKeys(allSteps, legacySteps))
            assertEquals(1, countingStore.dataCollections.get())

            // Second read hits StartupProcessCache without re-collecting DataStore.data
            assertEquals(allSteps, manager.getUnseenStepKeys(allSteps, legacySteps))
            assertEquals(1, countingStore.dataCollections.get())

            // Write-through updates preserve zero-read consistency
            manager.markStepsSeen(setOf("slider"))
            assertEquals(listOf("capture", "mute", "gestures"), manager.getUnseenStepKeys(allSteps, legacySteps))
            assertEquals(1, countingStore.dataCollections.get())

            manager.markOnboardingCompleted()
            assertEquals(listOf("gestures"), manager.getUnseenStepKeys(allSteps, legacySteps))
            assertEquals(1, countingStore.dataCollections.get())

            // Verify edited onboarding state was genuinely persisted to DataStore before resetting
            StartupProcessCache.resetForTest()
            assertEquals(listOf("gestures"), OnboardingManager(countingStore).getUnseenStepKeys(allSteps, legacySteps))
            assertEquals(2, countingStore.dataCollections.get())

            manager.resetOnboarding()
            assertEquals(allSteps, manager.getUnseenStepKeys(allSteps, legacySteps))
            assertEquals(2, countingStore.dataCollections.get())

            // Fresh process (cache reset) reads persisted reset state from DataStore
            StartupProcessCache.resetForTest()
            assertEquals(allSteps, OnboardingManager(countingStore).getUnseenStepKeys(allSteps, legacySteps))
            assertEquals(3, countingStore.dataCollections.get())
        }

    @Test
    fun `OnboardingManager serializes concurrent reads and mutations with persisted DataStore`() =
        testScope.runTest {
            val coldReadStarted = CompletableDeferred<Unit>()
            val allowColdReadToContinue = CompletableDeferred<Unit>()
            val countingStore =
                CountingDataStore(
                    delegate =
                        PreferenceDataStoreFactory.create(
                            scope = testScope,
                            produceFile = { tmpFolder.newFile("onboarding_concurrency.preferences_pb") },
                        ),
                    onFirstDataRead = {
                        coldReadStarted.complete(Unit)
                        allowColdReadToContinue.await()
                    },
                )
            val manager = OnboardingManager(countingStore)
            val allSteps = listOf("capture", "mute", "slider", "gestures")
            val legacySteps = setOf("capture", "mute")

            val readJob =
                launch(Dispatchers.Default) {
                    manager.getUnseenStepKeys(allSteps, legacySteps)
                }
            coldReadStarted.await()

            val writeJob =
                launch(Dispatchers.Default) {
                    manager.markStepsSeen(setOf("slider"))
                    manager.markOnboardingCompleted()
                }
            delay(20)
            allowColdReadToContinue.complete(Unit)

            readJob.join()
            writeJob.join()

            val cachedUnseen = manager.getUnseenStepKeys(allSteps, legacySteps)
            StartupProcessCache.resetForTest()
            val persistedUnseen = OnboardingManager(countingStore).getUnseenStepKeys(allSteps, legacySteps)
            assertEquals(persistedUnseen, cachedUnseen)
            assertEquals(listOf("gestures"), cachedUnseen)
        }

    @Test
    fun `PlayerPreferencesStore caches loads and keeps write-through parity`() =
        testScope.runTest {
            val countingStore =
                CountingDataStore(
                    PreferenceDataStoreFactory.create(
                        scope = testScope,
                        produceFile = { tmpFolder.newFile("player_prefs_cache.preferences_pb") },
                    ),
                )
            val store = PlayerPreferencesStore(countingStore)
            assertNull(store.peekCached())

            val initial = store.load()
            assertEquals(true, initial.rememberQuickSettings)
            assertEquals(1, countingStore.dataCollections.get())
            assertEquals(initial, store.peekCached())

            store.setRememberQuickSettings(false)
            store.saveQuickSettings(
                isMuted = true,
                motionPhoto = true,
                preserveMetadata = false,
                format = "WEBP",
                quality = 92,
                customFileName = "frame_shot",
                exportDirectory = "Pictures",
                customExportTreeUri = "content://tree/1",
            )
            val cached = store.load()
            assertEquals(1, countingStore.dataCollections.get())
            assertEquals(false, cached.rememberQuickSettings)
            assertEquals(true, cached.isMuted)
            assertEquals(true, cached.motionPhoto)
            assertEquals(false, cached.preserveMetadata)
            assertEquals("WEBP", cached.format)
            assertEquals(92, cached.quality)
            assertEquals("frame_shot", cached.customFileName)
            assertEquals("content://tree/1", cached.customExportTreeUri)

            // Clearing optional fields updates cache too
            store.saveQuickSettings(
                isMuted = false,
                motionPhoto = false,
                preserveMetadata = true,
                customFileName = null,
                customExportTreeUri = null,
            )
            assertNull(store.load().customFileName)
            assertNull(store.load().customExportTreeUri)

            // Fresh read from DataStore matches cached snapshot
            val expected = store.load()
            StartupProcessCache.resetForTest()
            assertEquals(expected, store.load())
            assertEquals(2, countingStore.dataCollections.get())
        }

    @Test
    fun `PlayerPreferencesStore serializes concurrent mutations and cold reads`() =
        testScope.runTest {
            val coldReadStarted = CompletableDeferred<Unit>()
            val allowColdReadToContinue = CompletableDeferred<Unit>()
            val countingStore =
                CountingDataStore(
                    delegate =
                        PreferenceDataStoreFactory.create(
                            scope = testScope,
                            produceFile = { tmpFolder.newFile("player_prefs_concurrency.preferences_pb") },
                        ),
                    onFirstDataRead = {
                        coldReadStarted.complete(Unit)
                        allowColdReadToContinue.await()
                    },
                )
            val store = PlayerPreferencesStore(countingStore)

            val readJob =
                launch(Dispatchers.Default) {
                    store.load()
                }
            coldReadStarted.await()

            val writeJob1 =
                launch(Dispatchers.Default) {
                    store.setRememberQuickSettings(false)
                }
            val writeJob2 =
                launch(Dispatchers.Default) {
                    store.saveQuickSettings(
                        isMuted = true,
                        motionPhoto = true,
                        preserveMetadata = false,
                        format = "PNG",
                        quality = 95,
                        customFileName = "concurrent_shot",
                        exportDirectory = "Movies",
                    )
                }
            delay(20)
            allowColdReadToContinue.complete(Unit)

            readJob.join()
            writeJob1.join()
            writeJob2.join()

            val cached = store.load()
            assertEquals(false, cached.rememberQuickSettings)
            assertEquals(true, cached.isMuted)
            assertEquals(true, cached.motionPhoto)
            assertEquals(false, cached.preserveMetadata)
            assertEquals("PNG", cached.format)
            assertEquals(95, cached.quality)
            assertEquals("concurrent_shot", cached.customFileName)
            assertEquals("Movies", cached.exportDirectory)

            StartupProcessCache.resetForTest()
            val persisted = store.load()
            assertEquals(persisted, cached)
        }

    @Test
    fun `StartupProcessCache invalidates entry if mutator throws or is cancelled`() =
        testScope.runTest {
            val store =
                PreferenceDataStoreFactory.create(
                    scope = testScope,
                    produceFile = { tmpFolder.newFile("player_prefs_cancel.preferences_pb") },
                )
            val prefsStore = PlayerPreferencesStore(store)
            assertEquals(true, prefsStore.load().rememberQuickSettings)
            assertNotNull(prefsStore.peekCached())

            val failed =
                runCatching {
                    StartupProcessCache.updatePlayerSettings(store) {
                        throw IllegalStateException("simulated failure after write")
                    }
                }
            assertTrue(failed.isFailure)
            assertNull(prefsStore.peekCached())
        }

    @Test
    fun `InboundVideoIntentProcessor buildIntentKey matches SHA-256 hex across concurrent threads`() {
        val processor = InboundVideoIntentProcessor()
        val uri = mockk<Uri>()
        every { uri.toString() } returns "content://media/external/video/42"
        val intent =
            mockk<Intent>(relaxed = true) {
                every { action } returns Intent.ACTION_VIEW
                every { data } returns uri
                every { type } returns "video/mp4"
            }

        val encoded = "26:android.intent.action.VIEW|33:content://media/external/video/42|9:video/mp4"
        val expectedHex =
            MessageDigest
                .getInstance("SHA-256")
                .digest(encoded.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(Locale.ROOT, it) }

        val firstKey = processor.buildIntentKey(intent)
        assertNotNull(firstKey)
        assertEquals(expectedHex, firstKey)

        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures =
                (1..16).map { idx ->
                    pool.submit(
                        Callable {
                            val threadUri = mockk<Uri>()
                            every { threadUri.toString() } returns "content://media/external/video/$idx"
                            val threadIntent =
                                mockk<Intent>(relaxed = true) {
                                    every { action } returns Intent.ACTION_VIEW
                                    every { data } returns threadUri
                                    every { type } returns "video/mp4"
                                }
                            val payload = "26:android.intent.action.VIEW|${31 + idx.toString().length}:content://media/external/video/$idx|9:video/mp4"
                            val expected =
                                MessageDigest
                                    .getInstance("SHA-256")
                                    .digest(payload.toByteArray(Charsets.UTF_8))
                                    .joinToString("") { "%02x".format(Locale.ROOT, it) }
                            processor.buildIntentKey(threadIntent) == expected
                        },
                    )
                }
            assertTrue(futures.all { it.get() })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `InboundVideoIntentProcessor collectProtectedAppDirs deduplicates lexically, includes all dirs in key, and skips caching on failure`() {
        val processor = InboundVideoIntentProcessor()
        val dataDir = tmpFolder.newFolder("protected_data")
        val filesDir = File(dataDir, "files").apply { mkdirs() }
        val cacheDir = File(dataDir, "cache").apply { mkdirs() }
        val appInfo =
            ApplicationInfo().apply {
                this.dataDir = dataDir.absolutePath
                deviceProtectedDataDir = dataDir.absolutePath + "/."
            }
        val context =
            mockk<Context>(relaxed = true) {
                every { applicationInfo } returns appInfo
                every { this@mockk.dataDir } returns dataDir
                every { this@mockk.filesDir } returns filesDir
                every { this@mockk.cacheDir } returns cacheDir
                every { packageName } returns "com.shangjin.frameecho.test"
            }

        val resolvedPaths = mutableListOf<String>()
        val first =
            processor.collectProtectedAppDirs(context) { file ->
                resolvedPaths.add(file.path)
                file.canonicalPath
            }
        // Five context candidate paths share one unique lexical directory, plus 2 package aliases = 3 total
        assertEquals(3, resolvedPaths.size)
        assertEquals(1, resolvedPaths.count { it == dataDir.absolutePath })

        // Cache hit invokes canonical resolver 0 additional times
        val second =
            processor.collectProtectedAppDirs(context) { file ->
                resolvedPaths.add(file.path)
                file.canonicalPath
            }
        assertEquals(3, resolvedPaths.size)
        assertEquals(first, second)
        assertTrue(dataDir.canonicalPath in first)
        assertTrue("/data/data/com.shangjin.frameecho.test" in first)

        // Context with identical appDataDir/dataDir/packageName but different deviceProtectedDataDir gets distinct cache entry
        val altProtectedDir = tmpFolder.newFolder("alt_device_protected")
        val altAppInfo =
            ApplicationInfo().apply {
                this.dataDir = dataDir.absolutePath
                deviceProtectedDataDir = altProtectedDir.absolutePath
            }
        val altContext =
            mockk<Context>(relaxed = true) {
                every { applicationInfo } returns altAppInfo
                every { this@mockk.dataDir } returns dataDir
                every { this@mockk.filesDir } returns filesDir
                every { this@mockk.cacheDir } returns cacheDir
                every { packageName } returns "com.shangjin.frameecho.test"
            }
        val altDirs = processor.collectProtectedAppDirs(altContext)
        assertNotEquals(first, altDirs)
        assertTrue(altProtectedDir.canonicalPath in altDirs)

        // Transient canonicalPath failure must not cache an incomplete set
        StartupProcessCache.resetForTest()
        var shouldFail = true
        var failCalls = 0
        val partial =
            processor.collectProtectedAppDirs(context) { file ->
                failCalls++
                if (shouldFail && file.path == dataDir.absolutePath) {
                    throw IOException("transient canonical failure")
                }
                file.canonicalPath
            }
        assertTrue(partial.isNotEmpty())
        shouldFail = false
        val retriedCallsBefore = failCalls
        val recovered =
            processor.collectProtectedAppDirs(context) { file ->
                failCalls++
                file.canonicalPath
            }
        assertTrue("Expected retry after transient canonicalPath failure", failCalls > retriedCallsBefore)
        assertEquals(first, recovered)
    }
}
