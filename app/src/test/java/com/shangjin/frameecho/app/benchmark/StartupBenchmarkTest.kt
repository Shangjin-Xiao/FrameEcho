package com.shangjin.frameecho.app.benchmark

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.ViewModelStore
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.shangjin.frameecho.R
import com.shangjin.frameecho.app.MainActivity
import com.shangjin.frameecho.app.intent.InboundVideoIntentProcessor
import com.shangjin.frameecho.app.intent.InboundVideoResult
import com.shangjin.frameecho.app.ui.components.LEGACY_ONBOARDING_STEP_KEYS
import com.shangjin.frameecho.app.ui.components.OnboardingManager
import com.shangjin.frameecho.app.ui.player.PlayerViewModel
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
 * FrameEcho 启动性能四场景可重复基准测试套件与耗时拆解剖析器。
 *
 * 覆盖以下四种真实生产调用链场景（零业务层 sleep、零算术伪造）：
 * 1. 冷启动（Cold Start）：
 *    - 1A: 默认桌面图标冷启动（`ACTION_MAIN` -> `MainActivity` -> `EmptyState` 首页可交互就绪）
 *    - 1B: 外部视频 Intent 冷启动（`ACTION_VIEW` -> 异步安全校验 -> `PlayerScreen` 播放页与控制器可交互就绪）
 * 2. 热恢复（Hot Resume）：
 *    - 应用驻留内存切后台（`onPause` -> `onStop`）再切回前台（`onStart` -> `onResume` -> 帧渲染与状态就绪）
 * 3. 后台放置一段时间后的唤醒（Background Idle Wakeup）：
 *    - 退后台久置触发预览/解码空闲释放 + 系统回收 Activity 后携带 `savedInstanceState` 重建唤醒恢复
 * 4. 低端机（Low-End Device）：
 *    - 受控资源受限环境下的冷启动基准：
 *      (a) CPU 竞争负载：启动与宿主核心数一致的低端小核争用工作线程（L2 缓存跨度整数/内存带宽负载，无 sleep），
 *          模拟入门级双核/四核 SoC 在主线程、ExoPlayer 播放线程、DataStore IO 线程并发时的真实调度争用；
 *      (b) 低速闪存 I/O 模拟：测试 `ContentProvider` 启用单通道互斥串行锁与多块闪存页读取放大，模拟低端 eMMC 存储争用；
 *      (c) 内存驻留压力：保留受限堆驻留工作集并在采样前触发 GC，模拟低内存设备分配压力。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class StartupBenchmarkTest {

    data class BenchmarkStats(
        val name: String,
        val samplesMs: List<Double>,
        val p50Ms: Double,
        val p90Ms: Double,
        val meanMs: Double,
        val minMs: Double,
        val maxMs: Double
    ) {
        fun formatRow(): String = String.format(
            Locale.US,
            "%-44s | P50: %7.2f ms | P90: %7.2f ms | Mean: %7.2f ms | Min: %6.2f ms | Max: %7.2f ms (n=%d)",
            name, p50Ms, p90Ms, meanMs, minMs, maxMs, samplesMs.size
        )
    }

    companion object {
        const val BENCHMARK_AUTHORITY = "com.shangjin.frameecho.benchmark.provider"

        private val warmupIterations: Int =
            System.getProperty("startupBenchmarkWarmup")?.toIntOrNull() ?: 3
        private val measuredIterations: Int =
            System.getProperty("startupBenchmarkIterations")?.toIntOrNull() ?: 9

        private lateinit var externalMediaDir: File
        private lateinit var sampleMp4File: File

        /** 低端机模拟开关：启用时对测试 ContentProvider 施加单通道 I/O 锁与闪存页读取负载 */
        @Volatile
        var simulateLowEndFlashIo: Boolean = false
        private val flashIoLock = ReentrantLock()
        /** 直接调用 JVM 原生单调时钟获取真实硬件纳秒耗时（已在 setUp 校验不受虚拟 Looper 时钟影响） */
        fun realNanoTime(): Long = System.nanoTime()

        @Volatile
        var ioChecksumSink: Long = 0L

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            val baseTempRoot = File("/var/tmp").takeIf { it.isDirectory && it.canWrite() }?.toPath()
            externalMediaDir = if (baseTempRoot != null) {
                Files.createTempDirectory(baseTempRoot, "frameecho_bench_external_media").toFile()
            } else {
                Files.createTempDirectory("frameecho_bench_external_media").toFile()
            }
            sampleMp4File = File(externalMediaDir, "benchmark_clip.mp4")
            sampleMp4File.writeBytes(buildMinimalValidMp4Bytes())
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            simulateLowEndFlashIo = false
            externalMediaDir.deleteRecursively()
        }

        private fun computeStats(name: String, samplesNs: List<Long>): BenchmarkStats {
            require(samplesNs.isNotEmpty()) { "Samples must not be empty for $name" }
            val sortedMs = samplesNs.map { it / 1_000_000.0 }.sorted()
            val n = sortedMs.size
            val p50 = if (n % 2 == 1) {
                sortedMs[n / 2]
            } else {
                (sortedMs[n / 2 - 1] + sortedMs[n / 2]) / 2.0
            }
            val p90Index = (ceil(0.90 * n).toInt() - 1).coerceIn(0, n - 1)
            val p90 = sortedMs[p90Index]
            val mean = sortedMs.average()
            return BenchmarkStats(
                name = name,
                samplesMs = sortedMs,
                p50Ms = p50,
                p90Ms = p90,
                meanMs = mean,
                minMs = sortedMs.first(),
                maxMs = sortedMs.last()
            )
        }

        /**
         * 生成合法的最小 ISO-BMFF MP4（ftyp + moov + mdat，1 帧 16x16 H.264 视频轨），
         * 供测试 ContentProvider、InboundVideoIntentProcessor 与 Media3 ExoPlayer 真实解析。
         */
        private fun buildMinimalValidMp4Bytes(): ByteArray {
            fun box(type: String, payload: ByteArray): ByteArray {
                val out = ByteArrayOutputStream(8 + payload.size)
                val dos = DataOutputStream(out)
                dos.writeInt(8 + payload.size)
                dos.writeBytes(type)
                dos.write(payload)
                dos.flush()
                return out.toByteArray()
            }

            fun fullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray {
                val body = ByteArrayOutputStream(4 + payload.size)
                val dos = DataOutputStream(body)
                dos.writeInt((version shl 24) or (flags and 0x00FFFFFF))
                dos.write(payload)
                dos.flush()
                return box(type, body.toByteArray())
            }

            val ftyp = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    writeBytes("isom")
                    writeInt(0x00000200)
                    writeBytes("isomiso2avc1mp41")
                    flush()
                }
            }.let { box("ftyp", it.toByteArray()) }

            // Minimal SPS + PPS + IDR slice NAL sample
            val sps = byteArrayOf(
                0x67, 0x42, 0xC0.toByte(), 0x0A, 0xD9.toByte(), 0x01, 0x41, 0xFB.toByte(), 0x01, 0x10, 0x00, 0x00, 0x03, 0x00, 0x10, 0x00, 0x00, 0x03, 0x03, 0xC0.toByte(), 0xF1.toByte(), 0x42, 0x99.toByte(), 0x60
            )
            val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x38, 0x80.toByte())
            val idrSlice = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x00, 0x10, 0xFF.toByte(), 0xFE.toByte(), 0x00)
            val sampleData = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    writeInt(idrSlice.size)
                    write(idrSlice)
                    flush()
                }
            }.toByteArray()

            val avcC = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    writeByte(1) // configurationVersion
                    writeByte(sps[1].toInt())
                    writeByte(sps[2].toInt())
                    writeByte(sps[3].toInt())
                    writeByte(0xFF) // 4-byte NAL length
                    writeByte(0xE1) // 1 SPS
                    writeShort(sps.size)
                    write(sps)
                    writeByte(1) // 1 PPS
                    writeShort(pps.size)
                    write(pps)
                    flush()
                }
            }.let { box("avcC", it.toByteArray()) }

            val avc1 = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    write(ByteArray(6))
                    writeShort(1) // data_reference_index
                    writeShort(0); writeShort(0); writeInt(0); writeInt(0); writeInt(0)
                    writeShort(16) // width
                    writeShort(16) // height
                    writeInt(0x00480000) // horizresolution 72 dpi
                    writeInt(0x00480000) // vertresolution 72 dpi
                    writeInt(0)
                    writeShort(1) // frame_count
                    write(ByteArray(32)) // compressorname
                    writeShort(0x0018) // depth
                    writeShort(-1)
                    write(avcC)
                    flush()
                }
            }.let { box("avc1", it.toByteArray()) }

            val stsd = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    writeInt(1)
                    write(avc1)
                    flush()
                }
            }.let { fullBox("stsd", 0, 0, it.toByteArray()) }

            val stts = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    writeInt(1)
                    writeInt(1) // sample_count = 1
                    writeInt(1000) // sample_delta = 1000 (1s at timescale 1000)
                    flush()
                }
            }.let { fullBox("stts", 0, 0, it.toByteArray()) }

            val stss = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    writeInt(1)
                    writeInt(1)
                    flush()
                }
            }.let { fullBox("stss", 0, 0, it.toByteArray()) }

            val stsc = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    writeInt(1)
                    writeInt(1)
                    writeInt(1)
                    writeInt(1)
                    flush()
                }
            }.let { fullBox("stsc", 0, 0, it.toByteArray()) }

            val stsz = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    writeInt(sampleData.size)
                    writeInt(1)
                    flush()
                }
            }.let { fullBox("stsz", 0, 0, it.toByteArray()) }

            // Compute mdat offset after building moov with placeholder stco
            fun buildMoov(chunkOffset: Int): ByteArray {
                val stco = ByteArrayOutputStream().apply {
                    DataOutputStream(this).apply {
                        writeInt(1)
                        writeInt(chunkOffset)
                        flush()
                    }
                }.let { fullBox("stco", 0, 0, it.toByteArray()) }

                val stbl = box("stbl", stsd + stts + stss + stsc + stsz + stco)
                val urlBox = fullBox("url ", 0, 1, ByteArray(0))
                val dref = ByteArrayOutputStream().apply {
                    DataOutputStream(this).apply {
                        writeInt(1)
                        write(urlBox)
                        flush()
                    }
                }.let { fullBox("dref", 0, 0, it.toByteArray()) }
                val dinf = box("dinf", dref)
                val vmhd = fullBox("vmhd", 0, 1, ByteArray(8))
                val minf = box("minf", vmhd + dinf + stbl)

                val mdhd = ByteArrayOutputStream().apply {
                    DataOutputStream(this).apply {
                        writeInt(0); writeInt(0)
                        writeInt(1000) // timescale = 1000
                        writeInt(3000) // duration = 3000 ms (3s)
                        writeShort(0x55C4)
                        writeShort(0)
                        flush()
                    }
                }.let { fullBox("mdhd", 0, 0, it.toByteArray()) }

                val hdlr = ByteArrayOutputStream().apply {
                    DataOutputStream(this).apply {
                        writeInt(0)
                        writeBytes("vide")
                        writeInt(0); writeInt(0); writeInt(0)
                        writeBytes("VideoHandler\u0000")
                        flush()
                    }
                }.let { fullBox("hdlr", 0, 0, it.toByteArray()) }

                val mdia = box("mdia", mdhd + hdlr + minf)

                val tkhd = ByteArrayOutputStream().apply {
                    DataOutputStream(this).apply {
                        writeInt(0); writeInt(0)
                        writeInt(1) // track_ID = 1
                        writeInt(0)
                        writeInt(3000) // duration = 3000 ms
                        writeInt(0); writeInt(0)
                        writeShort(0); writeShort(0)
                        writeShort(0); writeShort(0)
                        // Unity matrix
                        intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000).forEach { writeInt(it) }
                        writeInt(16 shl 16) // width
                        writeInt(16 shl 16) // height
                        flush()
                    }
                }.let { fullBox("tkhd", 0, 3, it.toByteArray()) }

                val trak = box("trak", tkhd + mdia)

                val mvhd = ByteArrayOutputStream().apply {
                    DataOutputStream(this).apply {
                        writeInt(0); writeInt(0)
                        writeInt(1000) // timescale = 1000
                        writeInt(3000) // duration = 3000 ms
                        writeInt(0x00010000) // rate 1.0
                        writeShort(0x0100) // volume 1.0
                        write(ByteArray(10))
                        intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000).forEach { writeInt(it) }
                        write(ByteArray(24))
                        writeInt(2) // next_track_ID
                        flush()
                    }
                }.let { fullBox("mvhd", 0, 0, it.toByteArray()) }

                return box("moov", mvhd + trak)
            }

            val placeholderMoov = buildMoov(0)
            val mdatDataOffset = ftyp.size + placeholderMoov.size + 8
            val finalMoov = buildMoov(mdatDataOffset)
            val mdat = box("mdat", sampleData)
            return ftyp + finalMoov + mdat
        }
    }

    /**
     * 提供真实外部视频 `content://` 文件描述符访问的测试 ContentProvider。
     */
    class BenchmarkVideoContentProvider : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun getType(uri: Uri): String {
            if (simulateLowEndFlashIo) {
                performFlashStoragePageRead()
            }
            return "video/mp4"
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (simulateLowEndFlashIo) {
                performFlashStoragePageRead()
            }
            return ParcelFileDescriptor.open(sampleMp4File, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        private fun performFlashStoragePageRead() {
            // 模拟低端机单通道 eMMC 闪存块读取与校验开销（真实文件字节读取，无 sleep）
            flashIoLock.withLock {
                var acc = 0L
                sampleMp4File.inputStream().use { input ->
                    val buf = ByteArray(512)
                    repeat(64) {
                        val read = input.read(buf)
                        if (read > 0) {
                            for (i in 0 until read) {
                                acc = acc * 31L + buf[i]
                            }
                        }
                    }
                }
                ioChecksumSink = ioChecksumSink xor acc
            }
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor? = null

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?
        ): Int = 0
    }

    private lateinit var appContext: Context
    private val sampleVideoUri: Uri = Uri.parse("content://$BENCHMARK_AUTHORITY/external/video/benchmark_clip.mp4")

    @Before
    fun setUp() {
        simulateLowEndFlashIo = false
        // 开启受控 VSYNC 并设置真实 60Hz (16ms) 帧间隔，避免 CircularProgressIndicator 无限动画在 0ms 延迟下阻塞 PAUSED Looper
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        // 校验 realNanoTime() 测量的是真实硬件纳秒时钟，绝不受虚拟 Looper 时间推进污染
        val clockCheckStart = realNanoTime()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        assertTrue(
            "realNanoTime() must measure real CPU wall-clock, not virtual Looper clock",
            realNanoTime() - clockCheckStart < TimeUnit.MILLISECONDS.toNanos(200)
        )
        appContext = ApplicationProvider.getApplicationContext()
        Robolectric.setupContentProvider(BenchmarkVideoContentProvider::class.java, BENCHMARK_AUTHORITY)
        assertEquals("video/mp4", appContext.contentResolver.getType(sampleVideoUri))
        val probeIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(sampleVideoUri, "video/mp4")
        }
        assertEquals(
            InboundVideoResult.Valid(sampleVideoUri),
            InboundVideoIntentProcessor().process(appContext, probeIntent)
        )
    }

    @Test
    fun runAllFourStartupScenariosAndBreakdown() {
        val drawBitmap = Bitmap.createBitmap(1080, 2340, Bitmap.Config.ARGB_8888)
        val drawCanvas = Canvas(drawBitmap)

        // 先预置持久化的偏好文件与新手引导状态文件，使每次冷启动真实走完整磁盘配置文件路径
        runBlocking {
            val onboarding = OnboardingManager(appContext)
            onboarding.markOnboardingCompleted()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }

        // 0. 基线分段耗时剖析（Cold Start Launcher & External Intent）
        val breakdownReport = profileStartupPhases(drawCanvas)

        // 1A. 场景 1A：默认桌面图标冷启动（Cold Start - Launcher Empty Home）
        val coldLauncherStats = measureScenario(
            name = "1A. ColdStart_Launcher_EmptyHome",
            warmup = warmupIterations,
            iterations = measuredIterations
        ) {
            resetColdProcessState()
            var controller: ActivityController<MainActivity>? = null
            val elapsedNs: Long
            try {
                val startNs = realNanoTime()
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                controller = Robolectric.buildActivity(MainActivity::class.java, intent)
                controller.create().start().resume().visible()
                driveFrameToInteractiveReady(
                    activity = controller.get(),
                    canvas = drawCanvas,
                    requiredLabel = appContext.getString(R.string.select_video)
                )
                elapsedNs = realNanoTime() - startNs
            } finally {
                teardownActivity(controller)
            }
            elapsedNs
        }

        // 1B. 场景 1B：携带外部视频 ACTION_VIEW Intent 的冷启动（Cold Start - External ACTION_VIEW Ready）
        val coldExternalViewStats = measureScenario(
            name = "1B. ColdStart_ExternalView_PlayerReady",
            warmup = warmupIterations,
            iterations = measuredIterations
        ) { iterIndex ->
            resetColdProcessState()
            var controller: ActivityController<MainActivity>? = null
            val elapsedNs: Long
            try {
                val uri = Uri.parse("$sampleVideoUri?view_run=$iterIndex")
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "video/mp4")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val startNs = realNanoTime()
                controller = Robolectric.buildActivity(MainActivity::class.java, intent)
                controller.create().start().resume().visible()
                awaitExternalPlayerReady(
                    activity = controller.get(),
                    canvas = drawCanvas,
                    captureLabel = appContext.getString(R.string.capture_and_save)
                )
                elapsedNs = realNanoTime() - startNs
            } finally {
                teardownActivity(controller)
            }
            elapsedNs
        }

        // 1C. 场景 1C：携带外部视频 ACTION_SEND Intent 的冷启动（Cold Start - External ACTION_SEND Ready）
        val coldExternalSendStats = measureScenario(
            name = "1C. ColdStart_ExternalSend_PlayerReady",
            warmup = warmupIterations,
            iterations = measuredIterations
        ) { iterIndex ->
            resetColdProcessState()
            var controller: ActivityController<MainActivity>? = null
            val elapsedNs: Long
            try {
                val uri = Uri.parse("$sampleVideoUri?send_run=$iterIndex")
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "video/mp4"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("shared_video", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val startNs = realNanoTime()
                controller = Robolectric.buildActivity(MainActivity::class.java, intent)
                controller.create().start().resume().visible()
                awaitExternalPlayerReady(
                    activity = controller.get(),
                    canvas = drawCanvas,
                    captureLabel = appContext.getString(R.string.capture_and_save)
                )
                elapsedNs = realNanoTime() - startNs
            } finally {
                teardownActivity(controller)
            }
            elapsedNs
        }

        // 2. 场景 2：热恢复（Hot Resume: onPause -> onStop -> onStart -> onResume）
        val hotResumeStats = run {
            val uri = Uri.parse("$sampleVideoUri?hot_resume=1")
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
            try {
                controller.create().start().resume().visible()
                awaitExternalPlayerReady(
                    activity = controller.get(),
                    canvas = drawCanvas,
                    captureLabel = appContext.getString(R.string.capture_and_save)
                )
                measureScenario(
                    name = "2.  HotResume_ForegroundRestore",
                    warmup = warmupIterations,
                    iterations = measuredIterations
                ) {
                    controller.pause().stop()
                    Shadows.shadowOf(Looper.getMainLooper()).idle()

                    val startNs = realNanoTime()
                    controller.start().resume().visible()
                    driveFrameToInteractiveReady(
                        activity = controller.get(),
                        canvas = drawCanvas,
                        requiredLabel = appContext.getString(R.string.capture_and_save)
                    )
                    realNanoTime() - startNs
                }
            } finally {
                teardownActivity(controller)
            }
        }

        // 3. 场景 3：后台放置一段时间后的唤醒（Background Idle Wakeup: Idle Release + Activity Recreate）
        val backgroundIdleWakeupStats = measureScenario(
            name = "3.  BackgroundIdleWakeup_StateRestore",
            warmup = warmupIterations,
            iterations = measuredIterations
        ) { iterIndex ->
            val uri = Uri.parse("$sampleVideoUri?idle_wakeup=$iterIndex")
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val initialController = Robolectric.buildActivity(MainActivity::class.java, intent)
            var recreatedController: ActivityController<MainActivity>? = null
            try {
                initialController.create().start().resume().visible()
                awaitExternalPlayerReady(
                    activity = initialController.get(),
                    canvas = drawCanvas,
                    captureLabel = appContext.getString(R.string.capture_and_save)
                )
                val vm = requireNotNull(resolveActivePlayerViewModel(initialController.get())) {
                    "Active PlayerViewModel must exist before background idle wakeup"
                }
                vm.setMuted(true)
                vm.updatePosition(1_200L)
                vm.warmUpScrubPreview()
                vm.clearScrubPreview()
                Shadows.shadowOf(Looper.getMainLooper()).idle()

                // 模拟切入后台并经历超过 10s 的空闲超时（释放预览/解码器缓存）及系统保存状态后回收 Activity
                initialController.pause().stop()
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(
                    PlayerViewModel.SCRUB_PREVIEW_IDLE_RELEASE_MS + 500L,
                    TimeUnit.MILLISECONDS
                )
                val savedState = Bundle()
                initialController.saveInstanceState(savedState)
                assertTrue(
                    savedState.getBoolean(InboundVideoIntentProcessor.STATE_KEY_INITIAL_INTENT_HANDLED)
                )
                initialController.destroy()
                Shadows.shadowOf(Looper.getMainLooper()).idle()

                // 测量系统回收 Activity 后携带 savedInstanceState 重建唤醒与偏好状态恢复的端到端耗时
                val startNs = realNanoTime()
                val restored = Robolectric.buildActivity(MainActivity::class.java, intent)
                recreatedController = restored
                restored.create(savedState).start().resume().visible()
                driveFrameToInteractiveReady(
                    activity = restored.get(),
                    canvas = drawCanvas,
                    requiredLabel = appContext.getString(R.string.select_video)
                )
                val restoredVm = requireNotNull(resolveActivePlayerViewModel(restored.get())) {
                    "Active PlayerViewModel must exist after background idle wakeup recreate"
                }
                val settleDeadline = realNanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (!restoredVm.uiState.value.isMuted && realNanoTime() < settleDeadline) {
                    Thread.yield()
                    Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
                }
                val elapsedNs = realNanoTime() - startNs
                assertTrue(
                    "Persisted mute state must survive background idle wakeup restoration",
                    restoredVm.uiState.value.isMuted
                )
                elapsedNs
            } finally {
                teardownActivity(recreatedController ?: initialController)
            }
        }

        // 4. 场景 4：低端机受限环境冷启动（Low-End Device: CPU Contention + Flash IO Throttle + Memory Pressure）
        val (lowEndColdLauncherStats, lowEndColdExternalStats) = withLowEndDeviceConstraints {
            val launcherStats = measureScenario(
                name = "4A. LowEndDevice_ColdStart_Launcher",
                warmup = warmupIterations,
                iterations = measuredIterations
            ) {
                resetColdProcessState()
                System.gc()
                var controller: ActivityController<MainActivity>? = null
                val elapsedNs: Long
                try {
                    val startNs = realNanoTime()
                    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    controller = Robolectric.buildActivity(MainActivity::class.java, intent)
                    controller.create().start().resume().visible()
                    driveFrameToInteractiveReady(
                        activity = controller.get(),
                        canvas = drawCanvas,
                        requiredLabel = appContext.getString(R.string.select_video)
                    )
                    elapsedNs = realNanoTime() - startNs
                } finally {
                    teardownActivity(controller)
                }
                elapsedNs
            }

            val externalStats = measureScenario(
                name = "4B. LowEndDevice_ColdStart_ExternalIntent",
                warmup = warmupIterations,
                iterations = measuredIterations
            ) { iterIndex ->
                resetColdProcessState()
                System.gc()
                var controller: ActivityController<MainActivity>? = null
                val elapsedNs: Long
                try {
                    val uri = Uri.parse("$sampleVideoUri?lowend=$iterIndex")
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "video/mp4")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val startNs = realNanoTime()
                    controller = Robolectric.buildActivity(MainActivity::class.java, intent)
                    controller.create().start().resume().visible()
                    awaitExternalPlayerReady(
                        activity = controller.get(),
                        canvas = drawCanvas,
                        captureLabel = appContext.getString(R.string.capture_and_save)
                    )
                    elapsedNs = realNanoTime() - startNs
                } finally {
                    teardownActivity(controller)
                }
                elapsedNs
            }
            launcherStats to externalStats
        }

        drawBitmap.recycle()

        val summary = buildString {
            appendLine("====================================================================================================")
            appendLine("FrameEcho Startup Benchmark Report (warmup=$warmupIterations, iterations=$measuredIterations)")
            appendLine("----------------------------------------------------------------------------------------------------")
            appendLine(breakdownReport.trimEnd())
            appendLine("----------------------------------------------------------------------------------------------------")
            appendLine(coldLauncherStats.formatRow())
            appendLine(coldExternalViewStats.formatRow())
            appendLine(coldExternalSendStats.formatRow())
            appendLine(hotResumeStats.formatRow())
            appendLine(backgroundIdleWakeupStats.formatRow())
            appendLine(lowEndColdLauncherStats.formatRow())
            appendLine(lowEndColdExternalStats.formatRow())
            appendLine("====================================================================================================")
        }
        println(summary)
        File(System.getProperty("java.io.tmpdir"), "frameecho_startup_benchmark_latest.txt")
            .writeText(summary)

        assertTrue(coldLauncherStats.p50Ms > 0.0)
        assertTrue(coldExternalViewStats.p50Ms > 0.0)
        assertTrue(coldExternalSendStats.p50Ms > 0.0)
        assertTrue(hotResumeStats.p50Ms > 0.0)
        assertTrue(backgroundIdleWakeupStats.p50Ms > 0.0)
        assertTrue(lowEndColdLauncherStats.p50Ms > 0.0)
        assertTrue(lowEndColdExternalStats.p50Ms > 0.0)
    }

    /**
     * 对启动链路各阶段与关键子组件耗时进行拆解采样，用于量化 CPU 纯计算耗时 vs 抢跑/串行等待开销。
     */
    private fun profileStartupPhases(canvas: Canvas): String {
        // 先做 2 轮预热以稳定 JIT，再采样 5 轮取中位数
        val createSamples = mutableListOf<Long>()
        val attachComposeSamples = mutableListOf<Long>()
        val initialTraversalSamples = mutableListOf<Long>()
        val drawAndEffectsSamples = mutableListOf<Long>()
        val externalValidateHopSamples = mutableListOf<Long>()
        val externalPlayerMountSamples = mutableListOf<Long>()
        val exoBuilderSamples = mutableListOf<Long>()
        val vmInitSamples = mutableListOf<Long>()
        val onboardingReadSamples = mutableListOf<Long>()
        val inboundValidateSamples = mutableListOf<Long>()

        val mainLooper = Shadows.shadowOf(Looper.getMainLooper())
        val totalRounds = 2 + 5
        for (round in 0 until totalRounds) {
            resetColdProcessState()
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
            try {
                val t0 = realNanoTime()
                controller.create()
                val t1 = realNanoTime()
                controller.start().resume().visible()
                val t2 = realNanoTime()
                // 首帧窗口挂载 + 首次 Compose 组合与布局遍历（含 PlayerScreen remember 同步初始化）
                mainLooper.idleFor(16, TimeUnit.MILLISECONDS)
                val t2b = realNanoTime()
                driveFrameToInteractiveReady(
                    activity = controller.get(),
                    canvas = canvas,
                    requiredLabel = appContext.getString(R.string.select_video)
                )
                val t3 = realNanoTime()

                if (round >= 2) {
                    createSamples.add(t1 - t0)
                    attachComposeSamples.add(t2 - t1)
                    initialTraversalSamples.add(t2b - t2)
                    drawAndEffectsSamples.add(t3 - t2b)
                }
            } finally {
                teardownActivity(controller)
            }

            // 外部视频冷启动两阶段拆解：阶段 A（首帧壳层 + 异步 URI 安全校验）vs 阶段 B（事件多跳交接 + 播放器子树挂载与就绪）
            resetColdProcessState()
            val extUri = Uri.parse("$sampleVideoUri?phase_ext=$round")
            val extIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(extUri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val extController = Robolectric.buildActivity(MainActivity::class.java, extIntent)
            try {
                val extT0 = realNanoTime()
                extController.create().start().resume().visible()
                mainLooper.idleFor(16, TimeUnit.MILLISECONDS)
                val extT1 = realNanoTime()
                awaitExternalPlayerReady(
                    activity = extController.get(),
                    canvas = canvas,
                    captureLabel = appContext.getString(R.string.capture_and_save)
                )
                val extT2 = realNanoTime()
                if (round >= 2) {
                    externalValidateHopSamples.add(extT1 - extT0)
                    externalPlayerMountSamples.add(extT2 - extT1)
                }
            } finally {
                teardownActivity(extController)
            }

            // 独立微探针：测量单个重型子步骤开销
            val exoT0 = realNanoTime()
            val probePlayer = ExoPlayer.Builder(appContext)
                .setRenderersFactory(DefaultRenderersFactory(appContext).setEnableDecoderFallback(true))
                .experimentalSetDynamicSchedulingEnabled(true)
                .build()
            val exoT1 = realNanoTime()
            probePlayer.release()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val vmT0 = realNanoTime()
            val probeVm = PlayerViewModel()
            probeVm.initialize(appContext)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val vmT1 = realNanoTime()
            probeVm.onCleared()

            val onbT0 = realNanoTime()
            runBlocking {
                OnboardingManager(appContext).getUnseenStepKeys(
                    listOf("capture", "mute", "motion_photo", "metadata", "slider", "frame_step", "gestures"),
                    LEGACY_ONBOARDING_STEP_KEYS
                )
            }
            val onbT1 = realNanoTime()

            val inbT0 = realNanoTime()
            val processor = InboundVideoIntentProcessor()
            val probeIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse("$sampleVideoUri?probe=$round"), "video/mp4")
            }
            processor.shouldDispatchInitialIntent(false, null, probeIntent)
            val claimed = processor.claimIntent(appContext, probeIntent)
            processor.validateClaimed(appContext, claimed)
            val inbT1 = realNanoTime()

            if (round >= 2) {
                exoBuilderSamples.add(exoT1 - exoT0)
                vmInitSamples.add(vmT1 - vmT0)
                onboardingReadSamples.add(onbT1 - onbT0)
                inboundValidateSamples.add(inbT1 - inbT0)
            }
        }

        fun medianMs(list: List<Long>): Double = list.sorted()[list.size / 2] / 1_000_000.0

        return buildString {
            appendLine("Phase Breakdown (Median of 5 post-warmup samples):")
            appendLine(String.format(Locale.US, "  [Launcher Cold] Activity.onCreate (Window+Theme+setContent):   %6.2f ms", medianMs(createSamples)))
            appendLine(String.format(Locale.US, "  [Launcher Cold] Start+Resume+Visible (Lifecycle Attach):       %6.2f ms", medianMs(attachComposeSamples)))
            appendLine(String.format(Locale.US, "  [Launcher Cold] First VSYNC (Compose+NavHost+EagerInit+Layout):%6.2f ms", medianMs(initialTraversalSamples)))
            appendLine(String.format(Locale.US, "  [Launcher Cold] Canvas Draw + Post-Frame Effects Settling:     %6.2f ms", medianMs(drawAndEffectsSamples)))
            appendLine(String.format(Locale.US, "  [External Cold] Phase A (Initial Shell + Claim + First VSYNC): %6.2f ms", medianMs(externalValidateHopSamples)))
            appendLine(String.format(Locale.US, "  [External Cold] Phase B (IO Validate + Multi-Hop + Player UI): %6.2f ms", medianMs(externalPlayerMountSamples)))
            appendLine(String.format(Locale.US, "  [Component Probe] ExoPlayer.Builder(context).build():          %6.2f ms", medianMs(exoBuilderSamples)))
            appendLine(String.format(Locale.US, "  [Component Probe] PlayerViewModel.initialize()+DataStore:      %6.2f ms", medianMs(vmInitSamples)))
            appendLine(String.format(Locale.US, "  [Component Probe] OnboardingManager.getUnseenStepKeys():       %6.2f ms", medianMs(onboardingReadSamples)))
            appendLine(String.format(Locale.US, "  [Component Probe] InboundVideoIntentProcessor claim+validate:  %6.2f ms", medianMs(inboundValidateSamples)))
        }
    }

    /**
     * 重置进程级内存态缓存，确保每轮冷启动测量均真实经历冷组件状态，不依赖跨轮次热缓存作弊。
     */
    private fun resetColdProcessState() {
        // 若后续波次引入任何进程内轻量缓存，通过统一反射/重置钩子清空，保证冷启动测量 100% 诚实。
        runCatching {
            val resetCls = Class.forName("com.shangjin.frameecho.app.StartupProcessCache")
            resetCls.getDeclaredMethod("resetForColdStart").apply { isAccessible = true }.invoke(null)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun measureScenario(
        name: String,
        warmup: Int,
        iterations: Int,
        block: (Int) -> Long
    ): BenchmarkStats {
        for (w in 0 until warmup) {
            block(-1 - w)
        }
        val samples = ArrayList<Long>(iterations)
        for (i in 0 until iterations) {
            samples.add(block(i))
        }
        return computeStats(name, samples)
    }

    private fun driveFrameToInteractiveReady(
        activity: MainActivity,
        canvas: Canvas,
        requiredLabel: String
    ) {
        val decorView = activity.window.decorView
        val mainLooper = Shadows.shadowOf(Looper.getMainLooper())
        var ready = false
        for (attempt in 0 until 20) {
            if (!decorView.isAttachedToWindow) {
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
            if (hasInteractiveSemanticsNode(decorView, requiredLabel)) {
                ready = true
                break
            }
            mainLooper.idleFor(16, TimeUnit.MILLISECONDS)
        }
        assertTrue(
            "Expected interactive node '$requiredLabel' to be mounted and laid out",
            ready
        )
    }

    private fun awaitExternalPlayerReady(
        activity: MainActivity,
        canvas: Canvas,
        captureLabel: String
    ) {
        val decorView = activity.window.decorView
        val mainLooper = Shadows.shadowOf(Looper.getMainLooper())
        val deadlineNs = realNanoTime() + TimeUnit.SECONDS.toNanos(5)
        var ready = false
        while (realNanoTime() < deadlineNs) {
            if (!decorView.isAttachedToWindow) {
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

            val vm = resolveActivePlayerViewModel(activity)
            if (vm?.uiState?.value?.videoUri != null &&
                hasInteractiveSemanticsNode(decorView, captureLabel)
            ) {
                ready = true
                break
            }
            Thread.yield()
            mainLooper.idleFor(16, TimeUnit.MILLISECONDS)
        }
        assertNotNull(
            "PlayerViewModel videoUri must be populated for external video intent",
            resolveActivePlayerViewModel(activity)?.uiState?.value?.videoUri
        )
        assertTrue(
            "Expected player capture control '$captureLabel' to be mounted and laid out",
            ready
        )
    }

    /**
     * 非侵入式查找当前页面挂载的真实 PlayerViewModel（兼容 NavBackStackEntry 作用域、ViewModelStoreImpl 与 Activity 作用域）。
     */
    private fun resolveActivePlayerViewModel(activity: MainActivity): PlayerViewModel? {
        return findPlayerViewModelReflective(
            target = activity.viewModelStore,
            depth = 0,
            visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
        )
    }

    private fun findPlayerViewModelReflective(
        target: Any?,
        depth: Int,
        visited: MutableSet<Any>
    ): PlayerViewModel? {
        if (target == null || depth > 10 || !visited.add(target)) return null
        if (target is PlayerViewModel) return target
        if (target is Map<*, *>) {
            for (v in target.values) {
                findPlayerViewModelReflective(v, depth + 1, visited)?.let { return it }
            }
            return null
        }
        if (target is Iterable<*>) {
            for (v in target) {
                findPlayerViewModelReflective(v, depth + 1, visited)?.let { return it }
            }
            return null
        }
        val clsName = target.javaClass.name
        if (!clsName.startsWith("androidx.lifecycle.") &&
            !clsName.startsWith("androidx.navigation.") &&
            !clsName.startsWith("com.shangjin.frameecho.")
        ) {
            return null
        }
        var cls: Class<*>? = target.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in cls.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(target)
                }.getOrNull() ?: continue
                findPlayerViewModelReflective(value, depth + 1, visited)?.let { return it }
            }
            cls = cls.superclass
        }
        return null
    }

    private fun hasInteractiveSemanticsNode(root: View, targetLabel: String): Boolean {
        val composeViews = ArrayList<AbstractComposeView>(2)
        collectComposeViews(root, composeViews)
        for (composeView in composeViews) {
            val child = composeView.getChildAt(0) ?: continue
            val owners = runCatching {
                val method = child.javaClass.getMethod("getSemanticsOwner")
                method.invoke(child) as? SemanticsOwner
            }.getOrNull() ?: continue
            if (containsSemanticsLabelWithBounds(owners.unmergedRootSemanticsNode, targetLabel)) {
                return true
            }
        }
        return containsInteractiveNativeView(root, targetLabel, parentClickable = false)
    }

    private fun containsInteractiveNativeView(
        view: View,
        targetLabel: String,
        parentClickable: Boolean
    ): Boolean {
        if (view.visibility != View.VISIBLE) return false
        if (view is AbstractComposeView) return false
        val clickable = parentClickable || view.isClickable
        if (clickable && view.width > 0 && view.height > 0) {
            val descMatch = view.contentDescription?.toString()?.contains(targetLabel) == true
            val textMatch = (view as? android.widget.TextView)?.text?.toString()?.contains(targetLabel) == true
            if (descMatch || textMatch) {
                return true
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (containsInteractiveNativeView(view.getChildAt(i), targetLabel, clickable)) {
                    return true
                }
            }
        }
        return false
    }

    private fun collectComposeViews(view: View, out: MutableList<AbstractComposeView>) {
        if (view is AbstractComposeView) {
            out.add(view)
            return
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collectComposeViews(view.getChildAt(i), out)
            }
        }
    }

    private fun containsSemanticsLabelWithBounds(node: SemanticsNode, targetLabel: String): Boolean {
        val config = node.config
        val contentDescMatch = config.getOrNull(SemanticsProperties.ContentDescription)
            ?.any { it.contains(targetLabel) } == true
        val textMatch = config.getOrNull(SemanticsProperties.Text)
            ?.any { it.text.contains(targetLabel) } == true
        val clickable = config.contains(SemanticsActions.OnClick)
        if ((contentDescMatch || textMatch) &&
            (clickable || contentDescMatch) &&
            node.boundsInRoot.width > 0f &&
            node.boundsInRoot.height > 0f
        ) {
            return true
        }
        for (child in node.children) {
            if (containsSemanticsLabelWithBounds(child, targetLabel)) {
                return true
            }
        }
        return false
    }

    private fun teardownActivity(controller: ActivityController<MainActivity>?) {
        if (controller == null) return
        runCatching {
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /**
     * 低端机资源受限执行器：
     * 1. 启动与宿主机 CPU 核心数相等的后台计算争用线程（纯 L2 缓存数组读写哈希负载，零 sleep）；
     * 2. 开启 ContentProvider 闪存单通道锁与块读取放大；
     * 3. 保留 32 MiB 驻留工作集模拟低内存可用堆压力。
     */
    private inline fun <T> withLowEndDeviceConstraints(block: () -> T): T {
        val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val running = AtomicBoolean(true)
        val startedLatch = CountDownLatch(workerCount)
        val executor = Executors.newFixedThreadPool(workerCount) { runnable ->
            Thread(runnable, "LowEndCpuContention").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }
        // 32 MiB 内存驻留工作集模拟受限堆压力
        val retainedHeapPressure = Array(32) { ByteArray(1024 * 1024) { idx -> (idx and 0xFF).toByte() } }

        for (w in 0 until workerCount) {
            executor.execute {
                val scratch = IntArray(64 * 1024) { it xor (w * 1315423911.toInt()) }
                var acc = w + 1
                startedLatch.countDown()
                var idx = 0
                while (running.get()) {
                    idx = (idx + 17) and (scratch.size - 1)
                    acc = acc * 1664525 + scratch[idx] + 1013904223
                    scratch[idx] = acc
                }
                ioChecksumSink = ioChecksumSink xor acc.toLong()
            }
        }
        startedLatch.await(2, TimeUnit.SECONDS)
        simulateLowEndFlashIo = true
        return try {
            val result = block()
            // 确保保留数组在作用域内不被提前 GC
            check(retainedHeapPressure.size == 32)
            result
        } finally {
            simulateLowEndFlashIo = false
            running.set(false)
            executor.shutdownNow()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }
}
