package com.shangjin.frameecho.app.ui.components

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.shangjin.frameecho.app.StartupProcessCache
import kotlinx.coroutines.flow.first

/** Singleton DataStore instance for onboarding state. */
private val Context.onboardingDataStore: DataStore<Preferences>
        by preferencesDataStore(name = "onboarding_prefs")

internal val ALL_ONBOARDING_STEP_KEYS = listOf(
    "capture",
    "mute",
    "motion_photo",
    "metadata",
    "slider",
    "frame_step",
    "gestures"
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
class OnboardingManager(private val dataStore: DataStore<Preferences>) {

    /** Convenience constructor for production use. */
    constructor(context: Context) : this(context.onboardingDataStore)

    private suspend fun readSnapshot(): StartupProcessCache.OnboardingSnapshot {
        StartupProcessCache.getOnboardingSnapshot(dataStore)?.let { return it }
        val prefs = dataStore.data.first()
        val snapshot = StartupProcessCache.OnboardingSnapshot(
            seenSteps = prefs[KEY_SEEN_STEPS] ?: emptySet(),
            legacyCompleted = prefs[LEGACY_KEY_COMPLETED] ?: false
        )
        StartupProcessCache.putOnboardingSnapshot(dataStore, snapshot)
        return snapshot
    }

    /**
     * Returns the list of step keys that the user has NOT yet seen.
     * If the user completed the legacy onboarding, all legacy steps are
     * considered seen; only genuinely new steps are returned.
     */
    suspend fun getUnseenStepKeys(allStepKeys: List<String>, legacyStepKeys: Set<String>): List<String> {
        val snapshot = readSnapshot()
        // If user completed legacy onboarding, treat all legacy steps as seen
        val effectivelySeen = if (snapshot.legacyCompleted) {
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
        val updatedPrefs = dataStore.edit { prefs ->
            val current = prefs[KEY_SEEN_STEPS] ?: emptySet()
            prefs[KEY_SEEN_STEPS] = current + keys
        }
        StartupProcessCache.putOnboardingSnapshot(
            dataStore,
            StartupProcessCache.OnboardingSnapshot(
                seenSteps = updatedPrefs[KEY_SEEN_STEPS] ?: emptySet(),
                legacyCompleted = updatedPrefs[LEGACY_KEY_COMPLETED] ?: false
            )
        )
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
        val updatedPrefs = dataStore.edit { prefs ->
            @Suppress("DEPRECATION")
            prefs[LEGACY_KEY_COMPLETED] = true
        }
        StartupProcessCache.putOnboardingSnapshot(
            dataStore,
            StartupProcessCache.OnboardingSnapshot(
                seenSteps = updatedPrefs[KEY_SEEN_STEPS] ?: emptySet(),
                legacyCompleted = updatedPrefs[LEGACY_KEY_COMPLETED] ?: false
            )
        )
    }

    /**
     * Reset all onboarding state (for "Show guide again" in About screen).
     */
    suspend fun resetOnboarding() {
        dataStore.edit { prefs ->
            prefs[KEY_SEEN_STEPS] = emptySet()
            @Suppress("DEPRECATION")
            prefs[LEGACY_KEY_COMPLETED] = false
        }
        StartupProcessCache.putOnboardingSnapshot(
            dataStore,
            StartupProcessCache.OnboardingSnapshot(
                seenSteps = emptySet(),
                legacyCompleted = false
            )
        )
    }

    private companion object {
        val KEY_SEEN_STEPS = stringSetPreferencesKey("onboarding_seen_steps")

        // Keep the old key for migration detection
        @Suppress("DEPRECATION")
        val LEGACY_KEY_COMPLETED = androidx.datastore.preferences.core.booleanPreferencesKey("onboarding_completed")
    }
}
