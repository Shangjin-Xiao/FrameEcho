package com.shangjin.frameecho.app.ui.player

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.shangjin.frameecho.app.StartupProcessCache
import kotlinx.coroutines.flow.first
import java.io.IOException

internal data class PersistedPlayerSettings(
    val rememberQuickSettings: Boolean = true,
    val isMuted: Boolean = false,
    val motionPhoto: Boolean = false,
    val preserveMetadata: Boolean = true,
    val format: String? = null,
    val quality: Int = 100,
    val customFileName: String? = null,
    val exportDirectory: String? = null,
    val customExportTreeUri: String? = null,
)

internal fun createPlayerPreferencesCorruptionHandler(): ReplaceFileCorruptionHandler<Preferences> = ReplaceFileCorruptionHandler { emptyPreferences() }

/** Singleton DataStore instance for player quick settings. */
private val Context.playerPrefsDataStore: DataStore<Preferences>
    by preferencesDataStore(
        name = "player_quick_settings",
        corruptionHandler = createPlayerPreferencesCorruptionHandler(),
    )

/**
 * Persistence for player quick toggles using Jetpack DataStore.
 *
 * DataStore replaces SharedPreferences with a coroutine-based, type-safe API
 * that avoids blocking the main thread on reads. Initial loading is performed
 * asynchronously via coroutines in ViewModelScope to prevent main thread disk I/O blocking.
 *
 * @param dataStore The DataStore instance to use. Production code should use
 *   the convenience [Context] constructor; tests can inject an in-memory store.
 */
internal class PlayerPreferencesStore(
    private val dataStore: DataStore<Preferences>,
) {
    /** Convenience constructor for production use. */
    constructor(context: Context) : this(context.playerPrefsDataStore)

    fun peekCached(): PersistedPlayerSettings? = StartupProcessCache.getPlayerSettings(dataStore)

    suspend fun load(): PersistedPlayerSettings =
        try {
            StartupProcessCache.getOrLoadPlayerSettings(dataStore) {
                parsePreferences(dataStore.data.first())
            }
        } catch (expected: CorruptionException) {
            // Degrade to default settings without caching fallback on corruption.
            PersistedPlayerSettings()
        } catch (expected: IOException) {
            // Degrade to default settings without caching fallback on transient I/O failure.
            PersistedPlayerSettings()
        }

    suspend fun setRememberQuickSettings(enabled: Boolean) {
        updateSettingsSafely {
            val updated =
                dataStore.edit { prefs ->
                    prefs[KEY_REMEMBER_QUICK_SETTINGS] = enabled
                }
            parsePreferences(updated)
        }
    }

    suspend fun saveQuickSettings(
        isMuted: Boolean,
        motionPhoto: Boolean,
        preserveMetadata: Boolean,
        format: String? = null,
        quality: Int = DEFAULT_QUALITY,
        customFileName: String? = null,
        exportDirectory: String? = null,
        customExportTreeUri: String? = null,
    ) {
        val normalizedQuality = normalizePersistedQuality(quality)
        val normalizedCustomFileName = normalizePersistedCustomFileName(customFileName)
        updateSettingsSafely {
            val updated =
                dataStore.edit { prefs ->
                    prefs[KEY_IS_MUTED] = isMuted
                    prefs[KEY_MOTION_PHOTO] = motionPhoto
                    prefs[KEY_PRESERVE_METADATA] = preserveMetadata
                    if (format != null) prefs[KEY_FORMAT] = format
                    prefs[KEY_QUALITY] = normalizedQuality
                    if (normalizedCustomFileName != null) {
                        prefs[KEY_CUSTOM_FILE_NAME] = normalizedCustomFileName
                    } else {
                        prefs.remove(KEY_CUSTOM_FILE_NAME)
                    }
                    if (exportDirectory != null) prefs[KEY_EXPORT_DIRECTORY] = exportDirectory
                    if (customExportTreeUri != null) {
                        prefs[KEY_CUSTOM_TREE_URI] = customExportTreeUri
                    } else {
                        prefs.remove(KEY_CUSTOM_TREE_URI)
                    }
                }
            parsePreferences(updated)
        }
    }

    private suspend fun updateSettingsSafely(mutator: suspend () -> PersistedPlayerSettings) {
        try {
            StartupProcessCache.updatePlayerSettings(dataStore, mutator)
        } catch (expected: CorruptionException) {
            // StartupProcessCache has already cleared stale cache; absorb to avoid crashing caller.
        } catch (expected: IOException) {
            // StartupProcessCache has already cleared stale cache; absorb to avoid crashing caller.
        }
    }

    private fun parsePreferences(prefs: Preferences): PersistedPlayerSettings =
        PersistedPlayerSettings(
            rememberQuickSettings = prefs[KEY_REMEMBER_QUICK_SETTINGS] ?: DEFAULT_REMEMBER_QUICK_SETTINGS,
            isMuted = prefs[KEY_IS_MUTED] ?: false,
            motionPhoto = prefs[KEY_MOTION_PHOTO] ?: false,
            preserveMetadata = prefs[KEY_PRESERVE_METADATA] ?: true,
            format = prefs[KEY_FORMAT],
            quality = normalizePersistedQuality(prefs[KEY_QUALITY]),
            customFileName = normalizePersistedCustomFileName(prefs[KEY_CUSTOM_FILE_NAME]),
            exportDirectory = prefs[KEY_EXPORT_DIRECTORY],
            customExportTreeUri = prefs[KEY_CUSTOM_TREE_URI],
        )

    internal companion object {
        val KEY_REMEMBER_QUICK_SETTINGS = booleanPreferencesKey("remember_quick_settings")
        val KEY_IS_MUTED = booleanPreferencesKey("is_muted")
        val KEY_MOTION_PHOTO = booleanPreferencesKey("motion_photo")
        val KEY_PRESERVE_METADATA = booleanPreferencesKey("preserve_metadata")
        val KEY_FORMAT = stringPreferencesKey("format")
        val KEY_QUALITY = intPreferencesKey("quality")
        val KEY_CUSTOM_FILE_NAME = stringPreferencesKey("custom_file_name")
        val KEY_EXPORT_DIRECTORY = stringPreferencesKey("export_directory")
        val KEY_CUSTOM_TREE_URI = stringPreferencesKey("custom_tree_uri")
        const val DEFAULT_REMEMBER_QUICK_SETTINGS = true
        const val MIN_QUALITY = 1
        const val MAX_QUALITY = 100
        const val DEFAULT_QUALITY = 100
        const val MAX_CUSTOM_FILE_NAME_LENGTH = 80

        fun normalizePersistedQuality(quality: Int?): Int = quality?.takeIf { it in MIN_QUALITY..MAX_QUALITY } ?: DEFAULT_QUALITY

        fun normalizePersistedCustomFileName(customFileName: String?): String? = customFileName?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_CUSTOM_FILE_NAME_LENGTH)
    }
}
