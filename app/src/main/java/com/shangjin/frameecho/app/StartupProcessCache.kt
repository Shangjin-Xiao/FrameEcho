package com.shangjin.frameecho.app

import androidx.annotation.VisibleForTesting
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.shangjin.frameecho.app.ui.player.PersistedPlayerSettings
import java.util.Collections
import java.util.WeakHashMap

/**
 * Process-wide lightweight cache for startup lookups.
 *
 * - Caches resolved protected app directories to avoid repeated `canonicalPath` syscalls during
 *   inbound intent validation.
 * - Caches DataStore snapshots per [DataStore] instance for [OnboardingManager] and
 *   [PlayerPreferencesStore] with write-through updates on mutations.
 */
internal object StartupProcessCache {

    data class OnboardingSnapshot(
        val seenSteps: Set<String>,
        val legacyCompleted: Boolean
    )

    @Volatile
    private var protectedDirsEntry: Pair<String, Set<String>>? = null

    private val playerSettingsByStore =
        Collections.synchronizedMap(WeakHashMap<DataStore<Preferences>, PersistedPlayerSettings>())

    private val onboardingByStore =
        Collections.synchronizedMap(WeakHashMap<DataStore<Preferences>, OnboardingSnapshot>())

    fun getProtectedAppDirs(cacheKey: String): Set<String>? {
        if (cacheKey.isEmpty()) return null
        val entry = protectedDirsEntry ?: return null
        return if (entry.first == cacheKey) entry.second else null
    }

    fun putProtectedAppDirs(cacheKey: String, dirs: Set<String>) {
        if (cacheKey.isNotEmpty()) {
            protectedDirsEntry = cacheKey to dirs
        }
    }

    fun getPlayerSettings(store: DataStore<Preferences>): PersistedPlayerSettings? =
        playerSettingsByStore[store]

    fun putPlayerSettings(store: DataStore<Preferences>, settings: PersistedPlayerSettings) {
        playerSettingsByStore[store] = settings
    }

    fun getOnboardingSnapshot(store: DataStore<Preferences>): OnboardingSnapshot? =
        onboardingByStore[store]

    fun putOnboardingSnapshot(store: DataStore<Preferences>, snapshot: OnboardingSnapshot) {
        onboardingByStore[store] = snapshot
    }

    @VisibleForTesting
    @JvmStatic
    fun resetForTest() {
        protectedDirsEntry = null
        playerSettingsByStore.clear()
        onboardingByStore.clear()
    }
}
