package com.shangjin.frameecho.app.ui.components

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.shangjin.frameecho.app.StartupProcessCache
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
class OnboardingManagerTest {
    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()
    private val testScope = TestScope(testDispatcher + Job())

    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var onboardingManager: OnboardingManager

    private val allStepKeys = listOf("step_welcome", "step_player_controls", "step_export_settings", "step_new_feature")
    private val legacyStepKeys = setOf("step_welcome", "step_player_controls", "step_export_settings")

    @Before
    fun setup() {
        StartupProcessCache.resetForTest()
        dataStore =
            PreferenceDataStoreFactory.create(
                corruptionHandler = createOnboardingCorruptionHandler(),
                scope = testScope,
                produceFile = { tmpFolder.newFile("test_onboarding_prefs.preferences_pb") },
            )
        onboardingManager = OnboardingManager(dataStore)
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
    fun `getUnseenStepKeys returns all step keys when no steps seen and legacy incomplete`() =
        testScope.runTest {
            val unseen = onboardingManager.getUnseenStepKeys(allStepKeys, legacyStepKeys)

            assertEquals(allStepKeys, unseen)
        }

    @Test
    fun `getUnseenStepKeys filters out steps marked as seen`() =
        testScope.runTest {
            onboardingManager.markStepsSeen(setOf("step_welcome", "step_player_controls"))

            val unseen = onboardingManager.getUnseenStepKeys(allStepKeys, legacyStepKeys)

            assertEquals(listOf("step_export_settings", "step_new_feature"), unseen)
        }

    @Test
    fun `getUnseenStepKeys returns empty list when all steps marked seen`() =
        testScope.runTest {
            onboardingManager.markAllSeen(allStepKeys)

            val unseen = onboardingManager.getUnseenStepKeys(allStepKeys, legacyStepKeys)

            assertEquals(emptyList<String>(), unseen)
        }

    @Test
    fun `getUnseenStepKeys filters legacy steps when legacy onboarding completed`() =
        testScope.runTest {
            onboardingManager.markOnboardingCompleted()

            val unseen = onboardingManager.getUnseenStepKeys(allStepKeys, legacyStepKeys)

            // legacyStepKeys ("step_welcome", "step_player_controls", "step_export_settings") should be treated as seen
            // Only "step_new_feature" should remain unseen
            assertEquals(listOf("step_new_feature"), unseen)
        }

    @Test
    fun `getUnseenStepKeys combines seen steps and legacy steps when legacy onboarding completed`() =
        testScope.runTest {
            onboardingManager.markOnboardingCompleted()
            onboardingManager.markStepsSeen(setOf("step_new_feature"))

            val unseen = onboardingManager.getUnseenStepKeys(allStepKeys, legacyStepKeys)

            assertEquals(emptyList<String>(), unseen)
        }

    @Test
    fun `resetOnboarding clears seen steps and legacy completed state`() =
        testScope.runTest {
            onboardingManager.markOnboardingCompleted()
            onboardingManager.markStepsSeen(setOf("step_new_feature"))

            onboardingManager.resetOnboarding()

            val unseen = onboardingManager.getUnseenStepKeys(allStepKeys, legacyStepKeys)

            assertEquals(allStepKeys, unseen)
        }

    @Test
    fun `getUnseenStepKeys handles empty step lists and sets`() =
        testScope.runTest {
            val unseenWithEmptyAll = onboardingManager.getUnseenStepKeys(emptyList(), legacyStepKeys)
            assertEquals(emptyList<String>(), unseenWithEmptyAll)

            val unseenWithEmptyLegacy = onboardingManager.getUnseenStepKeys(allStepKeys, emptySet())
            assertEquals(allStepKeys, unseenWithEmptyLegacy)
        }

    @Test
    fun `getUnseenStepKeys recovers from corrupted preferences file and allows subsequent writes`() =
        testScope.runTest {
            val corruptedFile = tmpFolder.newFile("corrupted_onboarding_prefs.preferences_pb")
            corruptedFile.writeBytes(byteArrayOf(0x00, 0xFF.toByte(), 0x7F, 0x12, 0x34, 0x56, 0x78))

            val corruptedDataStore =
                PreferenceDataStoreFactory.create(
                    corruptionHandler = createOnboardingCorruptionHandler(),
                    scope = testScope,
                    produceFile = { corruptedFile },
                )
            val corruptedManager = OnboardingManager(corruptedDataStore)

            assertEquals(allStepKeys, corruptedManager.getUnseenStepKeys(allStepKeys, legacyStepKeys))

            corruptedManager.markStepsSeen(setOf("step_welcome"))
            StartupProcessCache.resetForTest()

            assertEquals(
                listOf("step_player_controls", "step_export_settings", "step_new_feature"),
                corruptedManager.getUnseenStepKeys(allStepKeys, legacyStepKeys),
            )
        }

    @Test
    fun `getUnseenStepKeys degrades to empty snapshot without caching on IOException or CorruptionException`() =
        testScope.runTest {
            val faultDataStore = FaultInjectingDataStore(dataStore)
            val faultManager = OnboardingManager(faultDataStore)
            faultManager.markStepsSeen(setOf("step_welcome"))
            StartupProcessCache.resetForTest()

            faultDataStore.readFailure = IOException("simulated read failure")
            assertEquals(allStepKeys, faultManager.getUnseenStepKeys(allStepKeys, legacyStepKeys))
            assertNull(StartupProcessCache.getOnboardingSnapshot(faultDataStore))

            faultDataStore.readFailure = CorruptionException("simulated corruption")
            assertEquals(allStepKeys, faultManager.getUnseenStepKeys(allStepKeys, legacyStepKeys))
            assertNull(StartupProcessCache.getOnboardingSnapshot(faultDataStore))

            faultDataStore.readFailure = null
            assertEquals(
                listOf("step_player_controls", "step_export_settings", "step_new_feature"),
                faultManager.getUnseenStepKeys(allStepKeys, legacyStepKeys),
            )
            assertNotNull(StartupProcessCache.getOnboardingSnapshot(faultDataStore))
        }

    @Test
    fun `write operations absorb IOException and CorruptionException while clearing stale cache`() =
        testScope.runTest {
            val faultDataStore = FaultInjectingDataStore(dataStore)
            val faultManager = OnboardingManager(faultDataStore)

            faultManager.getUnseenStepKeys(allStepKeys, legacyStepKeys)
            assertNotNull(StartupProcessCache.getOnboardingSnapshot(faultDataStore))

            faultDataStore.writeFailure = IOException("simulated ENOSPC")
            faultManager.markStepsSeen(setOf("step_welcome"))
            assertNull(StartupProcessCache.getOnboardingSnapshot(faultDataStore))

            faultManager.getUnseenStepKeys(allStepKeys, legacyStepKeys)
            assertNotNull(StartupProcessCache.getOnboardingSnapshot(faultDataStore))

            faultManager.markOnboardingCompleted()
            assertNull(StartupProcessCache.getOnboardingSnapshot(faultDataStore))

            faultManager.getUnseenStepKeys(allStepKeys, legacyStepKeys)
            assertNotNull(StartupProcessCache.getOnboardingSnapshot(faultDataStore))

            faultDataStore.writeFailure = CorruptionException("simulated write corruption")
            faultManager.resetOnboarding()
            assertNull(StartupProcessCache.getOnboardingSnapshot(faultDataStore))
        }

    @Test
    fun `CancellationException propagates on read and write`() =
        testScope.runTest {
            val faultDataStore = FaultInjectingDataStore(dataStore)
            val faultManager = OnboardingManager(faultDataStore)

            faultDataStore.readFailure = CancellationException("read cancelled")
            val readResult = runCatching { faultManager.getUnseenStepKeys(allStepKeys, legacyStepKeys) }
            assertTrue(readResult.exceptionOrNull() is CancellationException)

            faultDataStore.readFailure = null
            faultDataStore.writeFailure = CancellationException("write cancelled")

            val markSeenResult = runCatching { faultManager.markStepsSeen(setOf("step_welcome")) }
            assertTrue(markSeenResult.exceptionOrNull() is CancellationException)

            val markCompletedResult = runCatching { faultManager.markOnboardingCompleted() }
            assertTrue(markCompletedResult.exceptionOrNull() is CancellationException)

            val resetResult = runCatching { faultManager.resetOnboarding() }
            assertTrue(resetResult.exceptionOrNull() is CancellationException)
        }

    @Test
    fun `default onboarding steps contain only slider and gestures and return both when unseen`() =
        testScope.runTest {
            assertEquals(listOf("slider", "gestures"), DEFAULT_ONBOARDING_STEP_KEYS)

            val unseen =
                onboardingManager.getUnseenStepKeys(
                    allStepKeys = DEFAULT_ONBOARDING_STEP_KEYS,
                    legacyStepKeys = LEGACY_ONBOARDING_STEP_KEYS,
                )

            assertEquals(DEFAULT_ONBOARDING_STEP_KEYS, unseen)
        }

    @Test
    fun `incremental markStepsSeen preserves remaining unseen step after dismissing early`() =
        testScope.runTest {
            // Simulate user viewing step 1 ("slider") and dismissing via system Back
            onboardingManager.markStepsSeen(setOf("slider"))

            val remaining =
                onboardingManager.getUnseenStepKeys(
                    allStepKeys = DEFAULT_ONBOARDING_STEP_KEYS,
                    legacyStepKeys = LEGACY_ONBOARDING_STEP_KEYS,
                )

            assertEquals(listOf("gestures"), remaining)

            // Simulate user viewing the remaining step 2 ("gestures")
            onboardingManager.markStepsSeen(setOf("gestures"))

            val afterAllSeen =
                onboardingManager.getUnseenStepKeys(
                    allStepKeys = DEFAULT_ONBOARDING_STEP_KEYS,
                    legacyStepKeys = LEGACY_ONBOARDING_STEP_KEYS,
                )

            assertEquals(emptyList<String>(), afterAllSeen)
        }

    @Test
    fun `legacy completed users treat simplified default steps as already seen`() =
        testScope.runTest {
            onboardingManager.markOnboardingCompleted()

            val unseen =
                onboardingManager.getUnseenStepKeys(
                    allStepKeys = DEFAULT_ONBOARDING_STEP_KEYS,
                    legacyStepKeys = LEGACY_ONBOARDING_STEP_KEYS,
                )

            assertEquals(emptyList<String>(), unseen)
        }

    @Test
    fun `resetOnboarding restores full default steps after completion`() =
        testScope.runTest {
            onboardingManager.markAllSeen(DEFAULT_ONBOARDING_STEP_KEYS)
            onboardingManager.markOnboardingCompleted()
            assertEquals(
                emptyList<String>(),
                onboardingManager.getUnseenStepKeys(
                    allStepKeys = DEFAULT_ONBOARDING_STEP_KEYS,
                    legacyStepKeys = LEGACY_ONBOARDING_STEP_KEYS,
                ),
            )

            onboardingManager.resetOnboarding()
            StartupProcessCache.resetForTest()

            val unseenAfterReset =
                onboardingManager.getUnseenStepKeys(
                    allStepKeys = DEFAULT_ONBOARDING_STEP_KEYS,
                    legacyStepKeys = LEGACY_ONBOARDING_STEP_KEYS,
                )

            assertEquals(DEFAULT_ONBOARDING_STEP_KEYS, unseenAfterReset)
        }
}
