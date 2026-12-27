package com.shangjin.frameecho.app.ui.components

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.shangjin.frameecho.app.StartupProcessCache
import kotlinx.coroutines.flow.first
import java.io.IOException

internal fun createOnboardingCorruptionHandler(): ReplaceFileCorruptionHandler<Preferences> = ReplaceFileCorruptionHandler { emptyPreferences() }

/** Singleton DataStore instance for onboarding state. */
private val Context.onboardingDataStore: DataStore<Preferences>
    by preferencesDataStore(
        name = "onboarding_prefs",
        corruptionHandler = createOnboardingCorruptionHandler(),
    )

/**
 * Manages onboarding state with per-step tracking.
 *
 * Each onboarding step has a unique string key. When the user sees a step,
 * its key is added to a persisted set. This allows new steps to be introduced
 * in future app updates without replaying steps the user has already seen.
 *
 * @param dataStore The DataStore instance to use. Production code should use
 *   the convenience [Context] constructor; tests can inject an in-memory store.
 */
class OnboardingManager(
    private val dataStore: DataStore<Preferences>,
) {
    /** Convenience constructor for production use. */
    constructor(context: Context) : this(context.onboardingDataStore)

    private fun parseSnapshot(prefs: Preferences): StartupProcessCache.OnboardingSnapshot =
        StartupProcessCache.OnboardingSnapshot(
            seenSteps = prefs[KEY_SEEN_STEPS] ?: emptySet(),
            legacyCompleted = prefs[LEGACY_KEY_COMPLETED] ?: false,
        )

    private suspend fun readSnapshot(): StartupProcessCache.OnboardingSnapshot =
        try {
            StartupProcessCache.getOrLoadOnboardingSnapshot(dataStore) {
                parseSnapshot(dataStore.data.first())
            }
        } catch (expected: CorruptionException) {
            // Degrade to empty snapshot without caching fallback on corruption.
            EMPTY_SNAPSHOT
        } catch (expected: IOException) {
            // Degrade to empty snapshot without caching fallback on transient I/O failure.
            EMPTY_SNAPSHOT
        }

    private suspend fun updateSnapshotSafely(
        mutator: suspend () -> StartupProcessCache.OnboardingSnapshot,
    ) {
        try {
            StartupProcessCache.updateOnboardingSnapshot(dataStore, mutator)
        } catch (expected: CorruptionException) {
            // StartupProcessCache has already cleared stale cache; absorb to keep UI responsive.
        } catch (expected: IOException) {
            // StartupProcessCache has already cleared stale cache; absorb to keep UI responsive.
        }
    }

    /**
     * Returns the list of step keys that the user has NOT yet seen.
     * If the user completed the legacy onboarding, all legacy steps are
     * considered seen; only genuinely new steps are returned.
     */
    suspend fun getUnseenStepKeys(
        allStepKeys: List<String>,
        legacyStepKeys: Set<String>,
    ): List<String> {
        val snapshot = readSnapshot()
        // If user completed legacy onboarding, treat all legacy steps as seen
        val effectivelySeen =
            if (snapshot.legacyCompleted) {
                snapshot.seenSteps + legacyStepKeys
            } else {
                snapshot.seenSteps
            }
        return allStepKeys.filter { it !in effectivelySeen }
    }

    /**
     * Mark a set of step keys as seen.
     */
    suspend fun markStepsSeen(keys: Set<String>) {
        updateSnapshotSafely {
            val updatedPrefs =
                dataStore.edit { prefs ->
                    val current = prefs[KEY_SEEN_STEPS] ?: emptySet()
                    prefs[KEY_SEEN_STEPS] = current + keys
                }
            parseSnapshot(updatedPrefs)
        }
    }

    /**
     * Convenience: mark all steps as seen (equivalent to completing onboarding).
     */
    suspend fun markAllSeen(allStepKeys: List<String>) {
        markStepsSeen(allStepKeys.toSet())
    }

    /**
     * Legacy compat: mark old boolean as completed too.
     */
    suspend fun markOnboardingCompleted() {
        updateSnapshotSafely {
            val updatedPrefs =
                dataStore.edit { prefs ->
                    @Suppress("DEPRECATION")
                    prefs[LEGACY_KEY_COMPLETED] = true
                }
            parseSnapshot(updatedPrefs)
        }
    }

    /**
     * Reset all onboarding state (for "Show guide again" in About screen).
     */
    suspend fun resetOnboarding() {
        updateSnapshotSafely {
            val updatedPrefs =
                dataStore.edit { prefs ->
                    prefs[KEY_SEEN_STEPS] = emptySet()
                    @Suppress("DEPRECATION")
                    prefs[LEGACY_KEY_COMPLETED] = false
                }
            parseSnapshot(updatedPrefs)
        }
    }

    private companion object {
        val EMPTY_SNAPSHOT =
            StartupProcessCache.OnboardingSnapshot(
                seenSteps = emptySet(),
                legacyCompleted = false,
            )
        val KEY_SEEN_STEPS = stringSetPreferencesKey("onboarding_seen_steps")

        // Keep the old key for migration detection
        @Suppress("DEPRECATION")
        val LEGACY_KEY_COMPLETED =
            androidx.datastore.preferences.core
                .booleanPreferencesKey("onboarding_completed")
    }
}
