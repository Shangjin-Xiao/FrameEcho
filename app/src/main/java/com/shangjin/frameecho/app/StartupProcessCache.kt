package com.shangjin.frameecho.app

import androidx.annotation.VisibleForTesting
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.shangjin.frameecho.app.ui.player.PersistedPlayerSettings
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.WeakHashMap

/**
 * Process-wide lightweight cache for startup lookups.
 *
 * - Caches resolved protected app directories to avoid repeated `canonicalPath` syscalls during
 *   inbound intent validation.
 * - Caches DataStore snapshots per [DataStore] instance for [OnboardingManager] and
 *   [PlayerPreferencesStore] with per-store [Mutex] serialization so concurrent reads and edits
 *   cannot publish stale snapshots out of transaction order.
 */
internal object StartupProcessCache {
    data class OnboardingSnapshot(
        val seenSteps: Set<String>,
        val legacyCompleted: Boolean,
    )

    private class StoreCacheEntry<T>(
        val mutex: Mutex = Mutex(),
        @Volatile var value: T? = null,
    )

    @Volatile
    private var protectedDirsEntry: Pair<String, Set<String>>? = null

    private val playerSettingsByStore =
        WeakHashMap<DataStore<Preferences>, StoreCacheEntry<PersistedPlayerSettings>>()

    private val onboardingByStore =
        WeakHashMap<DataStore<Preferences>, StoreCacheEntry<OnboardingSnapshot>>()

    private fun <T> getOrCreateEntry(
        map: WeakHashMap<DataStore<Preferences>, StoreCacheEntry<T>>,
        store: DataStore<Preferences>,
    ): StoreCacheEntry<T> =
        synchronized(map) {
            map.getOrPut(store) { StoreCacheEntry() }
        }

    fun getProtectedAppDirs(cacheKey: String): Set<String>? {
        if (cacheKey.isEmpty()) return null
        val entry = protectedDirsEntry ?: return null
        return if (entry.first == cacheKey) entry.second else null
    }

    fun putProtectedAppDirs(
        cacheKey: String,
        dirs: Set<String>,
    ) {
        if (cacheKey.isNotEmpty()) {
            protectedDirsEntry = cacheKey to dirs
        }
    }

    fun getPlayerSettings(store: DataStore<Preferences>): PersistedPlayerSettings? = synchronized(playerSettingsByStore) { playerSettingsByStore[store] }?.value

    suspend fun getOrLoadPlayerSettings(
        store: DataStore<Preferences>,
        loader: suspend () -> PersistedPlayerSettings,
    ): PersistedPlayerSettings {
        val entry = getOrCreateEntry(playerSettingsByStore, store)
        entry.value?.let { return it }
        return entry.mutex.withLock {
            entry.value?.let { return@withLock it }
            loader().also { entry.value = it }
        }
    }

    suspend fun updatePlayerSettings(
        store: DataStore<Preferences>,
        mutator: suspend () -> PersistedPlayerSettings,
    ): PersistedPlayerSettings {
        val entry = getOrCreateEntry(playerSettingsByStore, store)
        return entry.mutex.withLock {
            try {
                mutator().also { entry.value = it }
            } catch (t: Throwable) {
                entry.value = null
                throw t
            }
        }
    }

    fun getOnboardingSnapshot(store: DataStore<Preferences>): OnboardingSnapshot? = synchronized(onboardingByStore) { onboardingByStore[store] }?.value

    suspend fun getOrLoadOnboardingSnapshot(
        store: DataStore<Preferences>,
        loader: suspend () -> OnboardingSnapshot,
    ): OnboardingSnapshot {
        val entry = getOrCreateEntry(onboardingByStore, store)
        entry.value?.let { return it }
        return entry.mutex.withLock {
            entry.value?.let { return@withLock it }
            loader().also { entry.value = it }
        }
    }

    suspend fun updateOnboardingSnapshot(
        store: DataStore<Preferences>,
        mutator: suspend () -> OnboardingSnapshot,
    ): OnboardingSnapshot {
        val entry = getOrCreateEntry(onboardingByStore, store)
        return entry.mutex.withLock {
            try {
                mutator().also { entry.value = it }
            } catch (t: Throwable) {
                entry.value = null
                throw t
            }
        }
    }

    @VisibleForTesting
    @JvmStatic
    fun resetForTest() {
        protectedDirsEntry = null
        synchronized(playerSettingsByStore) {
            playerSettingsByStore.values.forEach { it.value = null }
            playerSettingsByStore.clear()
        }
        synchronized(onboardingByStore) {
            onboardingByStore.values.forEach { it.value = null }
            onboardingByStore.clear()
        }
    }
}
