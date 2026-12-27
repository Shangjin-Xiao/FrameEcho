package com.shangjin.frameecho.app.ui.player

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.shangjin.frameecho.app.StartupProcessCache
import com.shangjin.frameecho.core.model.ExportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerPreferencesStoreTest {
    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()
    private val testScope = TestScope(testDispatcher + Job())

    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var store: PlayerPreferencesStore

    @Before
    fun setup() {
        StartupProcessCache.resetForTest()
        dataStore =
            PreferenceDataStoreFactory.create(
                corruptionHandler = createPlayerPreferencesCorruptionHandler(),
                scope = testScope,
                produceFile = { tmpFolder.newFile("test_player_prefs.preferences_pb") },
            )
        store = PlayerPreferencesStore(dataStore)
    }

    @After
    fun tearDown() {
        StartupProcessCache.resetForTest()
    }

    private class FaultInjectingDataStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> {
        var readFailure: Throwable? = null
        var writeFailure: Throwable? = null

        override val data: Flow<Preferences>
            get() =
                flow {
                    readFailure?.let { throw it }
                    delegate.data.collect { emit(it) }
                }

        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences {
            writeFailure?.let { throw it }
            return delegate.updateData(transform)
        }
    }

    @Test
    fun `load returns expected default values when not set`() =
        testScope.runTest {
            val settings = store.load()

            assertEquals(true, settings.rememberQuickSettings)
            assertEquals(false, settings.isMuted)
            assertEquals(false, settings.motionPhoto)
            assertEquals(true, settings.preserveMetadata)
        }

    @Test
    fun `setRememberQuickSettings persists value`() =
        testScope.runTest {
            store.setRememberQuickSettings(false)

            val settings = store.load()
            assertEquals(false, settings.rememberQuickSettings)
        }

    @Test
    fun `saveQuickSettings persists all values including format and custom uri`() =
        testScope.runTest {
            store.saveQuickSettings(
                isMuted = true,
                motionPhoto = true,
                preserveMetadata = false,
                format = "PNG",
                quality = 90,
                customFileName = "CustomName",
                exportDirectory = "DCIM_FRAMEECHO",
                customExportTreeUri = "content://com.android.externalstorage.documents/tree/primary%3APictures",
            )

            val settings = store.load()
            assertEquals(true, settings.isMuted)
            assertEquals(true, settings.motionPhoto)
            assertEquals(false, settings.preserveMetadata)
            assertEquals("PNG", settings.format)
            assertEquals(90, settings.quality)
            assertEquals("CustomName", settings.customFileName)
            assertEquals("DCIM_FRAMEECHO", settings.exportDirectory)
            assertEquals(
                "content://com.android.externalstorage.documents/tree/primary%3APictures",
                settings.customExportTreeUri,
            )
        }

    @Test
    fun `load reflects latest saved values`() =
        testScope.runTest {
            // Save non-default values
            store.setRememberQuickSettings(false)
            store.saveQuickSettings(isMuted = true, motionPhoto = true, preserveMetadata = false)

            val settings = store.load()
            assertEquals(false, settings.rememberQuickSettings)
            assertEquals(true, settings.isMuted)
            assertEquals(true, settings.motionPhoto)
            assertEquals(false, settings.preserveMetadata)
        }

    @Test
    fun `saveQuickSettings does not affect rememberQuickSettings`() =
        testScope.runTest {
            store.setRememberQuickSettings(false)
            store.saveQuickSettings(isMuted = true, motionPhoto = true, preserveMetadata = false)

            val settings = store.load()
            assertEquals(false, settings.rememberQuickSettings)
        }

    @Test
    fun `load recovers from corrupted preferences file and allows subsequent writes`() =
        testScope.runTest {
            val corruptedFile = tmpFolder.newFile("corrupted_player_prefs.preferences_pb")
            corruptedFile.writeBytes(byteArrayOf(0x00, 0xFF.toByte(), 0x7F, 0x12, 0x34, 0x56, 0x78))

            val corruptedDataStore =
                PreferenceDataStoreFactory.create(
                    corruptionHandler = createPlayerPreferencesCorruptionHandler(),
                    scope = testScope,
                    produceFile = { corruptedFile },
                )
            val corruptedStore = PlayerPreferencesStore(corruptedDataStore)

            val recovered = corruptedStore.load()
            assertEquals(PersistedPlayerSettings(), recovered)

            corruptedStore.saveQuickSettings(
                isMuted = true,
                motionPhoto = true,
                preserveMetadata = false,
                format = "WEBP",
                quality = 85,
                customFileName = "recovered_shot",
            )

            StartupProcessCache.resetForTest()
            val reloaded = corruptedStore.load()
            assertEquals(true, reloaded.isMuted)
            assertEquals(true, reloaded.motionPhoto)
            assertEquals(false, reloaded.preserveMetadata)
            assertEquals("WEBP", reloaded.format)
            assertEquals(85, reloaded.quality)
            assertEquals("recovered_shot", reloaded.customFileName)
        }

    @Test
    fun `load degrades to defaults without caching on IOException or CorruptionException and recovers`() =
        testScope.runTest {
            val faultDataStore = FaultInjectingDataStore(dataStore)
            val faultStore = PlayerPreferencesStore(faultDataStore)
            faultStore.saveQuickSettings(isMuted = true, motionPhoto = true, preserveMetadata = false)
            StartupProcessCache.resetForTest()

            faultDataStore.readFailure = IOException("simulated read failure")
            assertEquals(PersistedPlayerSettings(), faultStore.load())
            assertNull(faultStore.peekCached())

            faultDataStore.readFailure = CorruptionException("simulated corruption")
            assertEquals(PersistedPlayerSettings(), faultStore.load())
            assertNull(faultStore.peekCached())

            faultDataStore.readFailure = null
            val recovered = faultStore.load()
            assertEquals(true, recovered.isMuted)
            assertEquals(true, recovered.motionPhoto)
            assertEquals(false, recovered.preserveMetadata)
            assertNotNull(faultStore.peekCached())
        }

    @Test
    fun `writes absorb IOException and CorruptionException while clearing stale cache`() =
        testScope.runTest {
            val faultDataStore = FaultInjectingDataStore(dataStore)
            val faultStore = PlayerPreferencesStore(faultDataStore)

            faultStore.load()
            assertNotNull(faultStore.peekCached())

            faultDataStore.writeFailure = IOException("simulated ENOSPC")
            faultStore.setRememberQuickSettings(false)
            assertNull(faultStore.peekCached())

            faultStore.load()
            assertNotNull(faultStore.peekCached())

            faultStore.saveQuickSettings(isMuted = true, motionPhoto = true, preserveMetadata = false)
            assertNull(faultStore.peekCached())

            faultStore.load()
            assertNotNull(faultStore.peekCached())

            faultDataStore.writeFailure = CorruptionException("simulated write corruption")
            faultStore.setRememberQuickSettings(false)
            assertNull(faultStore.peekCached())

            faultStore.load()
            assertNotNull(faultStore.peekCached())

            faultStore.saveQuickSettings(isMuted = true, motionPhoto = false, preserveMetadata = true)
            assertNull(faultStore.peekCached())
        }

    @Test
    fun `CancellationException propagates on read and write`() =
        testScope.runTest {
            val faultDataStore = FaultInjectingDataStore(dataStore)
            val faultStore = PlayerPreferencesStore(faultDataStore)

            faultDataStore.readFailure = CancellationException("read cancelled")
            val readResult = runCatching { faultStore.load() }
            assertTrue(readResult.exceptionOrNull() is CancellationException)

            faultDataStore.readFailure = null
            faultDataStore.writeFailure = CancellationException("write cancelled")

            val toggleResult = runCatching { faultStore.setRememberQuickSettings(false) }
            assertTrue(toggleResult.exceptionOrNull() is CancellationException)

            val saveResult =
                runCatching {
                    faultStore.saveQuickSettings(isMuted = true, motionPhoto = false, preserveMetadata = true)
                }
            assertTrue(saveResult.exceptionOrNull() is CancellationException)
        }

    @Test
    fun `load normalizes out-of-range quality and oversized or blank customFileName for ExportConfig`() =
        testScope.runTest {
            dataStore.edit { prefs ->
                prefs[PlayerPreferencesStore.KEY_QUALITY] = 0
                prefs[PlayerPreferencesStore.KEY_CUSTOM_FILE_NAME] = "a".repeat(81)
            }
            StartupProcessCache.resetForTest()

            val lowQualitySettings = store.load()
            assertEquals(100, lowQualitySettings.quality)
            assertEquals("a".repeat(80), lowQualitySettings.customFileName)
            val lowQualityConfig =
                ExportConfig(
                    quality = lowQualitySettings.quality,
                    customFileName = lowQualitySettings.customFileName,
                )
            assertEquals(100, lowQualityConfig.quality)
            assertEquals(80, lowQualityConfig.customFileName?.length)

            dataStore.edit { prefs ->
                prefs[PlayerPreferencesStore.KEY_QUALITY] = 101
                prefs[PlayerPreferencesStore.KEY_CUSTOM_FILE_NAME] = "   "
            }
            StartupProcessCache.resetForTest()

            val highQualitySettings = store.load()
            assertEquals(100, highQualitySettings.quality)
            assertNull(highQualitySettings.customFileName)
            val highQualityConfig =
                ExportConfig(
                    quality = highQualitySettings.quality,
                    customFileName = highQualitySettings.customFileName,
                )
            assertEquals(100, highQualityConfig.quality)
            assertNull(highQualityConfig.customFileName)

            assertEquals(1, PlayerPreferencesStore.normalizePersistedQuality(1))
            assertEquals(100, PlayerPreferencesStore.normalizePersistedQuality(100))
            assertEquals(100, PlayerPreferencesStore.normalizePersistedQuality(-10))
            assertEquals("b".repeat(80), PlayerPreferencesStore.normalizePersistedCustomFileName("  " + "b".repeat(85) + "  "))
        }
}
