package com.shangjin.frameecho.app.ui.about

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class UpdatePreferencesTest {
    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()
    private val testScope = TestScope(testDispatcher + Job())

    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var preferences: UpdatePreferences

    @Before
    fun setup() {
        dataStore =
            PreferenceDataStoreFactory.create(
                scope = testScope,
                produceFile = { tmpFolder.newFile("test_update_prefs.preferences_pb") },
            )
        preferences = UpdatePreferences(dataStore)
    }

    @Test
    fun `unignoreVersion clears permanently ignored version and allows re-ignoring`() =
        testScope.runTest {
            assertFalse(preferences.isVersionPermanentlyIgnored("v1.4.0"))

            preferences.ignoreVersionPermanently("v1.4.0")
            assertTrue(preferences.isVersionPermanentlyIgnored("v1.4.0"))
            assertFalse(preferences.isVersionPermanentlyIgnored("v1.5.0"))

            preferences.unignoreVersion("v1.4.0")
            assertFalse(preferences.isVersionPermanentlyIgnored("v1.4.0"))

            preferences.ignoreVersionPermanently("v1.4.0")
            assertTrue(preferences.isVersionPermanentlyIgnored("v1.4.0"))
        }

    @Test
    fun `unignoreVersion preserves other ignored versions`() =
        testScope.runTest {
            preferences.ignoreVersionPermanently("v1.4.0")
            preferences.ignoreVersionPermanently("v1.5.0")

            preferences.unignoreVersion("v1.4.0")

            assertFalse(preferences.isVersionPermanentlyIgnored("v1.4.0"))
            assertTrue(preferences.isVersionPermanentlyIgnored("v1.5.0"))
        }
}
