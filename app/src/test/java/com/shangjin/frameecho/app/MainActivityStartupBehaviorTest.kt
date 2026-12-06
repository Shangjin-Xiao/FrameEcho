package com.shangjin.frameecho.app

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.shangjin.frameecho.R
import com.shangjin.frameecho.app.benchmark.StartupBenchmarkTest
import com.shangjin.frameecho.app.ui.EmptyHomeNativeView
import com.shangjin.frameecho.app.ui.components.ALL_ONBOARDING_STEP_KEYS
import com.shangjin.frameecho.app.ui.components.LEGACY_ONBOARDING_STEP_KEYS
import com.shangjin.frameecho.app.ui.components.OnboardingManager
import com.shangjin.frameecho.app.ui.player.PlayerPreferencesStore
import com.shangjin.frameecho.app.ui.player.PlayerViewModel
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer

/**
 * 冷启动优化路径的功能等价性与视觉渲染回归单测：
 * 1. 默认桌面冷启动挂载 `EmptyHomeNativeView`（不提前初始化 `ComposeView` 或 `PlayerViewModel`），
 *    包含完整无障碍可交互热区，点击“关于”无缝切换至 Compose `AboutScreen` 且支持返回与配置重建；
 * 2. 外部视频 `ACTION_VIEW` / `ACTION_SEND` 冷启动并行安全校验后一步直达 `PlayerScreen`，
 *    标记 `isExternalSession = true` 并在 `recreate()` 时严格防重放；
 * 3. `StartupProcessCache` 对 `PlayerPreferencesStore` 与 `OnboardingManager` 的读写/重置保持强一致。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivityStartupBehaviorTest {

    companion object {
        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            StartupBenchmarkTest.setUpClass()
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            StartupBenchmarkTest.tearDownClass()
        }
    }

    private lateinit var appContext: Context
    private val sampleVideoUri: Uri =
        Uri.parse("content://${StartupBenchmarkTest.BENCHMARK_AUTHORITY}/external/video/benchmark_clip.mp4")

    @Before
    fun setUp() {
        StartupProcessCache.resetForColdStart()
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        appContext = ApplicationProvider.getApplicationContext()
        Robolectric.setupContentProvider(
            StartupBenchmarkTest.BenchmarkVideoContentProvider::class.java,
            StartupBenchmarkTest.BENCHMARK_AUTHORITY
        )
    }

    @After
    fun tearDown() {
        StartupProcessCache.resetForColdStart()
    }

    /** 验证桌面冷启动挂载原生空态首屏且延迟初始化 Compose 与 ViewModel，点击关于可无缝进入并返回。 */
    @Test
    fun launcherColdStartMountsNativeHomeAndTransitionsCleanlyToAbout() {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        try {
            controller.create().start().resume().visible()
            val activity = controller.get()
            val bitmap = renderDecorToBitmap(activity)

            // 1. 首屏仅挂载 EmptyHomeNativeView，零 Compose 宿主与零 PlayerViewModel 实例分配
            val nativeHome = findFirstViewOfType(activity.window.decorView, EmptyHomeNativeView::class.java)
            assertNotNull("桌面冷启动应挂载 EmptyHomeNativeView", nativeHome)
            assertNull(
                "桌面空态首屏不应提前挂载 AbstractComposeView",
                findFirstViewOfType(activity.window.decorView, AbstractComposeView::class.java)
            )
            assertNull(
                "桌面空态首屏不应提前创建 PlayerViewModel",
                findActivePlayerViewModel(activity)
            )

            // 2. 校验顶栏与中心胶囊的真实无障碍点击节点与非空像素渲染
            val selectLabel = activity.getString(R.string.select_video)
            val aboutLabel = activity.getString(R.string.about)
            val selectTargets = findClickableNativeViewsByDescription(nativeHome!!, selectLabel)
            val aboutTargets = findClickableNativeViewsByDescription(nativeHome, aboutLabel)
            assertEquals("应包含顶栏与主按钮共 2 个选择视频可点击热区", 2, selectTargets.size)
            assertEquals("应包含 1 个关于按钮可点击热区", 1, aboutTargets.size)
            assertHasDistinctRenderedPixels(bitmap)
            maybeSaveScreenshot(bitmap, "frameecho_home_light.png")

            // 3. 点击“关于”热区后无缝切换挂载 Compose 宿主并展示 About 页面
            assertTrue(aboutTargets.first().performClick())
            val aboutReady = pumpFramesUntil(activity) {
                findFirstViewOfType(activity.window.decorView, AbstractComposeView::class.java) != null &&
                    hasComposeSemanticsDescription(activity.window.decorView, activity.getString(R.string.go_back))
            }
            assertTrue("点击关于后应无缝挂载 Compose AboutScreen", aboutReady)

            // 4. 触发系统返回键应回到主界面，不直接销毁 Activity
            activity.onBackPressedDispatcher.onBackPressed()
            val backToPlayerEmpty = pumpFramesUntil(activity) {
                hasComposeSemanticsText(activity.window.decorView, activity.getString(R.string.no_video_selected))
            }
            assertTrue("从关于页按返回键应回到主空态界面", backToPlayerEmpty)
            assertFalse(activity.isFinishing)
        } finally {
            teardown(controller)
        }
    }

    /** 验证深色模式下原生空态首屏正确解析夜间主题色板并完成非空绘制。 */
    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h891dp-night-xxhdpi")
    fun launcherColdStartDarkThemeRendersDarkPaletteCleanly() {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        try {
            controller.create().start().resume().visible()
            val activity = controller.get()
            val nightMask = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMask)

            val bitmap = renderDecorToBitmap(activity)
            assertHasDistinctRenderedPixels(bitmap)
            // 深色背景顶角像素亮度应明显低于浅色背景
            val cornerPixel = bitmap.getPixel(24, 24)
            val red = (cornerPixel shr 16) and 0xFF
            val green = (cornerPixel shr 8) and 0xFF
            val blue = cornerPixel and 0xFF
            assertTrue("深色模式背景像素应处于暗色区间 (RGB=$red,$green,$blue)", red < 80 && green < 80 && blue < 80)
            maybeSaveScreenshot(bitmap, "frameecho_home_dark.png")
        } finally {
            teardown(controller)
        }
    }

    /** 验证外部视频 ACTION_VIEW 与 ACTION_SEND 冷启动直达播放页且配置重建不重复消费。 */
    @Test
    fun externalActionViewAndSendColdStartMountPlayerAndPreventReplayOnRecreate() {
        runBlocking {
            OnboardingManager(appContext).markOnboardingCompleted()
        }
        StartupProcessCache.resetForColdStart()

        // 1. 验证 ACTION_VIEW 冷启动直达播放页且标记外部会话
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(sampleVideoUri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val viewController = Robolectric.buildActivity(MainActivity::class.java, viewIntent)
        try {
            viewController.create().start().resume().visible()
            val activity = viewController.get()
            val captureLabel = activity.getString(R.string.capture_and_save)
            val ready = pumpFramesUntil(activity) {
                val vm = findActivePlayerViewModel(activity)
                vm?.uiState?.value?.videoUri == sampleVideoUri &&
                    vm.uiState.value.isExternalSession &&
                    hasComposeSemanticsDescription(activity.window.decorView, captureLabel)
            }
            assertTrue("外部视频 ACTION_VIEW 冷启动应直接挂载播放页并展示截帧主按钮", ready)

            val playerBitmap = renderDecorToBitmap(activity)
            assertHasDistinctRenderedPixels(playerBitmap)
            maybeSaveScreenshot(playerBitmap, "frameecho_player_ready.png")

            // 模拟系统保存状态销毁并携带同一初始外部 Intent 重建 Activity，验证严格防重放
            val savedState = android.os.Bundle()
            viewController.pause().stop().saveInstanceState(savedState).destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val recreatedController = Robolectric.buildActivity(MainActivity::class.java, viewIntent)
            try {
                recreatedController.create(savedState).start().resume().visible()
                val recreatedActivity = recreatedController.get()
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                val vmAfterRecreate = findActivePlayerViewModel(recreatedActivity)!!
                assertNull(
                    "Activity 携带 savedInstanceState 重建后不应重复消费同一个初始外部 Intent",
                    vmAfterRecreate.uiState.value.videoUri
                )
            } finally {
                teardown(recreatedController)
            }
        } finally {
            teardown(viewController)
        }

        // 2. 验证 ACTION_SEND（EXTRA_STREAM + ClipData）冷启动同样直达播放页
        StartupProcessCache.resetForColdStart()
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, sampleVideoUri)
            clipData = ClipData.newRawUri("shared", sampleVideoUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val sendController = Robolectric.buildActivity(MainActivity::class.java, sendIntent)
        try {
            sendController.create().start().resume().visible()
            val activity = sendController.get()
            val captureLabel = activity.getString(R.string.capture_and_save)
            val ready = pumpFramesUntil(activity) {
                val vm = findActivePlayerViewModel(activity)
                vm?.uiState?.value?.videoUri == sampleVideoUri &&
                    vm.uiState.value.isExternalSession &&
                    hasComposeSemanticsDescription(activity.window.decorView, captureLabel)
            }
            assertTrue("外部视频 ACTION_SEND 冷启动应直接挂载播放页并展示截帧主按钮", ready)
        } finally {
            teardown(sendController)
        }
    }

    /** 验证 StartupProcessCache 在偏好与引导状态读写及重置时保持强一致。 */
    @Test
    fun startupProcessCacheRemainsConsistentAcrossReadsWritesAndReset() = runBlocking {
        val tempDir = Files.createTempDirectory("startup_cache_test").toFile()
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefsDataStore = PreferenceDataStoreFactory.create(
                scope = storeScope,
                produceFile = { File(tempDir, "player_quick_settings.preferences_pb") }
            )
            val onboardingDataStore = PreferenceDataStoreFactory.create(
                scope = storeScope,
                produceFile = { File(tempDir, "onboarding_prefs.preferences_pb") }
            )

            val prefsStore = PlayerPreferencesStore(prefsDataStore)
            assertNull("冷状态下 peekCached 应为空", prefsStore.peekCached())

            val initial = prefsStore.load()
            assertFalse(initial.isMuted)
            assertEquals(initial, prefsStore.peekCached())

            prefsStore.saveQuickSettings(
                isMuted = true,
                motionPhoto = true,
                preserveMetadata = false,
                format = "PNG",
                quality = 92,
                customFileName = "clip_frame"
            )
            val updatedCached = prefsStore.peekCached()
            assertNotNull(updatedCached)
            assertTrue(updatedCached!!.isMuted)
            assertTrue(updatedCached.motionPhoto)
            assertFalse(updatedCached.preserveMetadata)
            assertEquals("PNG", updatedCached.format)
            assertEquals(92, updatedCached.quality)
            assertEquals("clip_frame", updatedCached.customFileName)

            val onboarding = OnboardingManager(onboardingDataStore)
            assertEquals(
                ALL_ONBOARDING_STEP_KEYS,
                onboarding.getUnseenStepKeys(ALL_ONBOARDING_STEP_KEYS, LEGACY_ONBOARDING_STEP_KEYS)
            )
            onboarding.markStepsSeen(setOf("capture", "mute"))
            assertEquals(
                ALL_ONBOARDING_STEP_KEYS.filterNot { it == "capture" || it == "mute" },
                onboarding.getUnseenStepKeys(ALL_ONBOARDING_STEP_KEYS, LEGACY_ONBOARDING_STEP_KEYS)
            )
            onboarding.resetOnboarding()
            assertEquals(
                ALL_ONBOARDING_STEP_KEYS,
                onboarding.getUnseenStepKeys(ALL_ONBOARDING_STEP_KEYS, LEGACY_ONBOARDING_STEP_KEYS)
            )

            StartupProcessCache.resetForColdStart()
            assertNull("调用 resetForColdStart 后进程缓存应清空", prefsStore.peekCached())
            assertTrue("清空内存缓存后重新从磁盘读取仍保持一致", prefsStore.load().isMuted)
        } finally {
            storeScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    private fun renderDecorToBitmap(activity: MainActivity): Bitmap {
        val bitmap = Bitmap.createBitmap(1080, 2340, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val decorView = activity.window.decorView
        val mainLooper = Shadows.shadowOf(Looper.getMainLooper())
        if (!decorView.isAttachedToWindow ||
            findFirstViewOfType(decorView, AbstractComposeView::class.java)?.isAttachedToWindow == false
        ) {
            mainLooper.idleFor(16, TimeUnit.MILLISECONDS)
        } else {
            mainLooper.idle()
        }
        decorView.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2340, View.MeasureSpec.EXACTLY)
        )
        decorView.layout(0, 0, 1080, 2340)
        decorView.draw(canvas)
        mainLooper.idle()
        return bitmap
    }

    private fun pumpFramesUntil(activity: MainActivity, predicate: () -> Boolean): Boolean {
        val bitmap = Bitmap.createBitmap(1080, 2340, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val decorView = activity.window.decorView
        val mainLooper = Shadows.shadowOf(Looper.getMainLooper())
        repeat(40) {
            if (!decorView.isAttachedToWindow ||
                findFirstViewOfType(decorView, AbstractComposeView::class.java)?.isAttachedToWindow == false
            ) {
                mainLooper.idleFor(16, TimeUnit.MILLISECONDS)
            } else {
                mainLooper.idle()
            }
            decorView.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2340, View.MeasureSpec.EXACTLY)
            )
            decorView.layout(0, 0, 1080, 2340)
            decorView.draw(canvas)
            mainLooper.idle()
            if (predicate()) return true
            Thread.yield()
            mainLooper.idleFor(16, TimeUnit.MILLISECONDS)
        }
        return predicate()
    }

    private fun assertHasDistinctRenderedPixels(bitmap: Bitmap) {
        val uniqueColors = HashSet<Int>()
        for (y in 40 until bitmap.height step 24) {
            for (x in 40 until bitmap.width step 24) {
                uniqueColors.add(bitmap.getPixel(x, y))
            }
        }
        assertTrue("首屏渲染位图应包含背景、图标徽章与文字等多种有效色彩像素，实际颜色数=${uniqueColors.size}", uniqueColors.size >= 3)
    }

    private fun maybeSaveScreenshot(bitmap: Bitmap, fileName: String) {
        val dirPath = System.getProperty("captureStartupScreenshotsDir") ?: return
        val dir = File(dirPath).apply { mkdirs() }
        val outFile = File(dir, fileName)
        FileOutputStream(outFile).use { fos ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)
        }
    }

    private fun <T : View> findFirstViewOfType(root: View, clazz: Class<T>): T? {
        if (clazz.isInstance(root)) return clazz.cast(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findFirstViewOfType(root.getChildAt(i), clazz)?.let { return it }
            }
        }
        return null
    }

    private fun findClickableNativeViewsByDescription(root: View, desc: String): List<View> {
        val out = ArrayList<View>()
        fun walk(v: View) {
            if (v.visibility == View.VISIBLE && v.isClickable && v.width > 0 && v.height > 0 &&
                v.contentDescription?.toString() == desc
            ) {
                out.add(v)
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    walk(v.getChildAt(i))
                }
            }
        }
        walk(root)
        return out
    }

    private fun hasComposeSemanticsText(root: View, text: String): Boolean =
        anySemanticsNode(root) { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(text) } == true &&
                node.boundsInRoot.width > 0f && node.boundsInRoot.height > 0f
        }

    private fun hasComposeSemanticsDescription(root: View, label: String): Boolean =
        anySemanticsNode(root) { node ->
            val matched = node.config.getOrNull(SemanticsProperties.ContentDescription)
                ?.any { it.contains(label) } == true
            val clickable = node.config.contains(SemanticsActions.OnClick)
            matched && clickable && node.boundsInRoot.width > 0f && node.boundsInRoot.height > 0f
        }

    private fun anySemanticsNode(root: View, predicate: (SemanticsNode) -> Boolean): Boolean {
        val composeViews = ArrayList<AbstractComposeView>()
        fun collect(v: View) {
            if (v is AbstractComposeView) {
                composeViews.add(v)
                return
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) collect(v.getChildAt(i))
            }
        }
        collect(root)
        for (cv in composeViews) {
            val child = cv.getChildAt(0) ?: continue
            val owner = runCatching {
                child.javaClass.getMethod("getSemanticsOwner").invoke(child) as? SemanticsOwner
            }.getOrNull() ?: continue
            fun dfs(node: SemanticsNode): Boolean {
                if (predicate(node)) return true
                for (c in node.children) {
                    if (dfs(c)) return true
                }
                return false
            }
            if (dfs(owner.rootSemanticsNode) || dfs(owner.unmergedRootSemanticsNode)) return true
        }
        return false
    }

    private fun findActivePlayerViewModel(activity: MainActivity): PlayerViewModel? {
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        fun search(target: Any?, depth: Int): PlayerViewModel? {
            if (target == null || depth > 8 || !visited.add(target)) return null
            if (target is PlayerViewModel) return target
            if (target is Map<*, *>) {
                for (v in target.values) search(v, depth + 1)?.let { return it }
                return null
            }
            val clsName = target.javaClass.name
            if (!clsName.startsWith("androidx.lifecycle.") && !clsName.startsWith("com.shangjin.frameecho.")) {
                return null
            }
            var cls: Class<*>? = target.javaClass
            while (cls != null && cls != Any::class.java) {
                for (f in cls.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                    val value = runCatching {
                        f.isAccessible = true
                        f.get(target)
                    }.getOrNull() ?: continue
                    search(value, depth + 1)?.let { return it }
                }
                cls = cls.superclass
            }
            return null
        }
        return search(activity.viewModelStore, 0)
    }

    private fun teardown(controller: ActivityController<MainActivity>?) {
        if (controller == null) return
        runCatching {
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
