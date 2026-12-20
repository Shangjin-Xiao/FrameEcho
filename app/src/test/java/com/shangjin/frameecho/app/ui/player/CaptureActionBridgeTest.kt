package com.shangjin.frameecho.app.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureActionBridgeTest {
    @Test
    fun invokeWhenUnboundIsSafeNoOp() {
        val bridge = CaptureActionBridge()

        assertNull(bridge.onCapture)
        bridge.onCapture?.invoke()
    }

    @Test
    fun bindAndInvokeTriggersAction() {
        val bridge = CaptureActionBridge()
        var captureCount = 0
        val action: () -> Unit = { captureCount++ }

        bridge.bind(action)
        bridge.onCapture?.invoke()
        bridge.onCapture?.invoke()

        assertEquals(2, captureCount)
    }

    @Test
    fun unbindClearsActionAndSubsequentInvokeIsNoOp() {
        val bridge = CaptureActionBridge()
        var captureCount = 0
        val action: () -> Unit = { captureCount++ }

        bridge.bind(action)
        bridge.onCapture?.invoke()
        bridge.unbind(action)
        bridge.onCapture?.invoke()

        assertNull(bridge.onCapture)
        assertEquals(1, captureCount)
    }

    @Test
    fun rebindReplacesActionAndStaleUnbindDoesNotClearNewAction() {
        val bridge = CaptureActionBridge()
        val calls = mutableListOf<String>()
        val firstAction: () -> Unit = { calls.add("first") }
        val secondAction: () -> Unit = { calls.add("second") }

        bridge.bind(firstAction)
        bridge.bind(secondAction)

        // Simulates an out-of-order dispose of the previous session after a new binding took over
        bridge.unbind(firstAction)
        bridge.onCapture?.invoke()

        assertEquals(listOf("second"), calls)

        bridge.unbind(secondAction)
        assertNull(bridge.onCapture)
    }

    @Test
    fun sessionExitBridgeBindsInvokesAndIgnoresStaleUnbind() {
        val bridge = SessionExitBridge()
        val calls = mutableListOf<String>()
        val firstExit: () -> Unit = { calls.add("first") }
        val secondExit: () -> Unit = { calls.add("second") }

        assertNull(bridge.onPrepareExit)
        bridge.bind(firstExit)
        bridge.bind(secondExit)
        bridge.unbind(firstExit)
        bridge.onPrepareExit?.invoke()

        assertEquals(listOf("second"), calls)

        bridge.unbind(secondExit)
        assertNull(bridge.onPrepareExit)
    }
}
