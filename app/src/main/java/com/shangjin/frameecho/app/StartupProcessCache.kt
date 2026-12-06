package com.shangjin.frameecho.app

import android.graphics.Path as AndroidPath
import androidx.compose.material3.ColorScheme
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.shangjin.frameecho.app.ui.player.PersistedPlayerSettings
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * 进程内轻量启动加速缓存。
 *
 * - 缓存应用自身不可变的私有数据目录规范路径集合，避免每次外部视频校验重复执行 7 次文件系统 canonicalPath 系统调用；
 * - 按 DataStore 实例缓存已读取的播放器快捷设置与新手引导状态，并在写入/重置时同步更新，加速 Activity 重建与热恢复；
 * - 缓存 Android 12+ 动态配色方案与原生首屏矢量路径；
 * - 提供 [resetForColdStart] 钩子，供基准测试在每轮冷启动前清空全部进程级缓存，确保冷启动测量 100% 诚实。
 */
internal object StartupProcessCache {

    data class OnboardingSnapshot(
        val seenSteps: Set<String>,
        val legacyCompleted: Boolean
    )

    @Volatile
    private var protectedDirsCacheKey: String? = null

    @Volatile
    private var protectedDirsCacheValue: Set<String>? = null

    private val playerSettingsByStore =
        Collections.synchronizedMap(WeakHashMap<DataStore<Preferences>, PersistedPlayerSettings>())

    private val onboardingByStore =
        Collections.synchronizedMap(WeakHashMap<DataStore<Preferences>, OnboardingSnapshot>())

    private val nativeVectorPaths = ConcurrentHashMap<String, AndroidPath>(4)

    @Volatile
    private var cachedLightDynamicScheme: ColorScheme? = null

    @Volatile
    private var cachedDarkDynamicScheme: ColorScheme? = null

    fun getProtectedAppDirs(cacheKey: String): Set<String>? {
        return if (cacheKey.isNotEmpty() && protectedDirsCacheKey == cacheKey) {
            protectedDirsCacheValue
        } else {
            null
        }
    }

    fun putProtectedAppDirs(cacheKey: String, dirs: Set<String>) {
        if (cacheKey.isNotEmpty()) {
            protectedDirsCacheKey = cacheKey
            protectedDirsCacheValue = dirs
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

    fun getDynamicColorScheme(darkTheme: Boolean): ColorScheme? =
        if (darkTheme) cachedDarkDynamicScheme else cachedLightDynamicScheme

    fun putDynamicColorScheme(darkTheme: Boolean, scheme: ColorScheme) {
        if (darkTheme) {
            cachedDarkDynamicScheme = scheme
        } else {
            cachedLightDynamicScheme = scheme
        }
    }

    fun getOrCreateNativePath(key: String, factory: () -> AndroidPath): AndroidPath =
        nativeVectorPaths[key] ?: factory().also { nativeVectorPaths[key] = it }

    private val vectorPathCache =
        Collections.synchronizedMap(WeakHashMap<androidx.compose.ui.graphics.vector.ImageVector, androidx.compose.ui.graphics.Path>())

    fun getVectorPath(imageVector: androidx.compose.ui.graphics.vector.ImageVector): androidx.compose.ui.graphics.Path? =
        vectorPathCache[imageVector]

    fun putVectorPath(imageVector: androidx.compose.ui.graphics.vector.ImageVector, path: androidx.compose.ui.graphics.Path) {
        vectorPathCache[imageVector] = path
    }

    @JvmStatic
    fun resetForColdStart() {
        protectedDirsCacheKey = null
        protectedDirsCacheValue = null
        cachedLightDynamicScheme = null
        cachedDarkDynamicScheme = null
        nativeVectorPaths.clear()
        vectorPathCache.clear()
        playerSettingsByStore.clear()
        onboardingByStore.clear()
    }
}
