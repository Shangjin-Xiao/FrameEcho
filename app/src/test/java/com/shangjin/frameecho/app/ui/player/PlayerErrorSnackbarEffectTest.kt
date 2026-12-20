package com.shangjin.frameecho.app.ui.player

import android.os.Trace
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshots.Snapshot
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerErrorSnackbarEffectTest {
    @Test
    fun coldStartExternalError_showsReturnActionAndInvokesCallbackOnPerformAction() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            mockkStatic(Trace::class)
            every { Trace.beginSection(any()) } just Runs
            every { Trace.endSection() } just Runs

            try {
                val errorFlow = MutableStateFlow<PlayerError?>(PlayerError.ExternalVideoAccessFailed)
                val snackbarHostState = SnackbarHostState()
                var clearCount = 0
                var returnCount = 0

                val clock = BroadcastFrameClock()
                val recomposer = Recomposer(dispatcher + clock)
                val recomposerJob =
                    launch(dispatcher + clock) {
                        recomposer.runRecomposeAndApplyChanges()
                    }
                val composition = Composition(NoOpApplier(), recomposer)

                composition.setContent {
                    val error by errorFlow.collectAsState()
                    PlayerErrorSnackbarEffect(
                        error = error,
                        showReturnToPreviousAppAction = true,
                        snackbarHostState = snackbarHostState,
                        captureErrorMsg = "Capture failed",
                        exportErrorMsgGeneric = "Export failed",
                        permissionErrorMsg = "Permission denied",
                        unsupportedVideoFormatMsg = "Unsupported format",
                        externalVideoAccessFailedMsg = "External access failed",
                        returnActionLabel = "Return",
                        onClearError = {
                            clearCount++
                            errorFlow.value = null
                        },
                        onReturnToPreviousApp = { returnCount++ },
                    )
                }

                Snapshot.sendApplyNotifications()
                clock.sendFrame(16_000_000L)
                testScheduler.runCurrent()

                val snackbarData = snackbarHostState.currentSnackbarData
                assertNotNull(snackbarData)
                assertEquals("External access failed", snackbarData?.visuals?.message)
                assertEquals("Return", snackbarData?.visuals?.actionLabel)

                snackbarData?.performAction()
                testScheduler.runCurrent()

                assertEquals(1, clearCount)
                assertEquals(1, returnCount)

                composition.dispose()
                recomposer.cancel()
                recomposerJob.cancel()
            } finally {
                unmockkStatic(Trace::class)
                Dispatchers.resetMain()
            }
        }

    @Test
    fun inAppError_showsMessageWithoutReturnAction() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            mockkStatic(Trace::class)
            every { Trace.beginSection(any()) } just Runs
            every { Trace.endSection() } just Runs

            try {
                val errorFlow = MutableStateFlow<PlayerError?>(PlayerError.UnsupportedVideoFormat)
                val snackbarHostState = SnackbarHostState()
                var clearCount = 0
                var returnCount = 0

                val clock = BroadcastFrameClock()
                val recomposer = Recomposer(dispatcher + clock)
                val recomposerJob =
                    launch(dispatcher + clock) {
                        recomposer.runRecomposeAndApplyChanges()
                    }
                val composition = Composition(NoOpApplier(), recomposer)

                composition.setContent {
                    val error by errorFlow.collectAsState()
                    PlayerErrorSnackbarEffect(
                        error = error,
                        showReturnToPreviousAppAction = false,
                        snackbarHostState = snackbarHostState,
                        captureErrorMsg = "Capture failed",
                        exportErrorMsgGeneric = "Export failed",
                        permissionErrorMsg = "Permission denied",
                        unsupportedVideoFormatMsg = "Unsupported format",
                        externalVideoAccessFailedMsg = "External access failed",
                        returnActionLabel = "Return",
                        onClearError = {
                            clearCount++
                            errorFlow.value = null
                        },
                        onReturnToPreviousApp = { returnCount++ },
                    )
                }

                Snapshot.sendApplyNotifications()
                clock.sendFrame(16_000_000L)
                testScheduler.runCurrent()

                val snackbarData = snackbarHostState.currentSnackbarData
                assertNotNull(snackbarData)
                assertEquals("Unsupported format", snackbarData?.visuals?.message)
                assertNull(snackbarData?.visuals?.actionLabel)

                snackbarData?.dismiss()
                testScheduler.runCurrent()

                assertEquals(1, clearCount)
                assertEquals(0, returnCount)

                composition.dispose()
                recomposer.cancel()
                recomposerJob.cancel()
            } finally {
                unmockkStatic(Trace::class)
                Dispatchers.resetMain()
            }
        }

    private class NoOpApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(
            index: Int,
            instance: Unit,
        ) = Unit

        override fun insertBottomUp(
            index: Int,
            instance: Unit,
        ) = Unit

        override fun remove(
            index: Int,
            count: Int,
        ) = Unit

        override fun move(
            from: Int,
            to: Int,
            count: Int,
        ) = Unit

        override fun onClear() = Unit
    }
}
