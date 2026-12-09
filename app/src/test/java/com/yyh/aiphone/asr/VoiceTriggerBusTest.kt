package com.yyh.aiphone.asr

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceTriggerBusTest {

    @Before
    fun setUp() {
        VoiceTriggerBus.resetForTest()
    }

    @Test
    fun `publish completes await and removes the pending request`() = runTest {
        val requestId = VoiceTriggerBus.newRequest(VoiceSource.MANUAL)
        val waiting = async { VoiceTriggerBus.await(requestId, 5_000) }
        runCurrent()

        val result = VoiceResult.Execute(requestId, "打开微信")
        VoiceTriggerBus.publish(result)

        assertEquals(result, waiting.await())
        assertEquals(0, VoiceTriggerBus.pendingRequestCount())
        assertEquals(result, VoiceTriggerBus.lastResult.value)
    }

    @Test
    fun `result published before await is still delivered`() = runTest {
        val requestId = VoiceTriggerBus.newRequest(VoiceSource.BIXBY)
        val result = VoiceResult.Execute(requestId, "导航回家")
        VoiceTriggerBus.publish(result)

        assertEquals(result, VoiceTriggerBus.await(requestId, 5_000))
        assertEquals(0, VoiceTriggerBus.pendingRequestCount())
    }

    @Test
    fun `await times out and cleans the pending request`() = runTest {
        val requestId = VoiceTriggerBus.newRequest(VoiceSource.MANUAL)

        assertNull(VoiceTriggerBus.await(requestId, 1_000))
        assertEquals(0, VoiceTriggerBus.pendingRequestCount())
    }

    @Test
    fun `duplicate publish cannot replace the first result`() = runTest {
        val requestId = VoiceTriggerBus.newRequest(VoiceSource.MANUAL)
        val waiting = async { VoiceTriggerBus.await(requestId, 5_000) }
        runCurrent()

        val first = VoiceResult.Execute(requestId, "第一条")
        VoiceTriggerBus.publish(first)
        VoiceTriggerBus.publish(
            VoiceResult.Error(requestId, AsrError.unknown("迟到结果")),
        )

        assertEquals(first, waiting.await())
        assertEquals(first, VoiceTriggerBus.lastResult.value)
    }

    @Test
    fun `cancelRequest completes the waiter with cancelled`() = runTest {
        val requestId = VoiceTriggerBus.newRequest(VoiceSource.MANUAL)
        val waiting = async { VoiceTriggerBus.await(requestId, 5_000) }
        runCurrent()

        VoiceTriggerBus.cancelRequest(requestId)

        assertEquals(
            VoiceResult.Cancelled(requestId, "请求已取消"),
            waiting.await(),
        )
        assertEquals(0, VoiceTriggerBus.pendingRequestCount())
    }

    @Test
    fun `cancel before await is delivered`() = runTest {
        val requestId = VoiceTriggerBus.newRequest(VoiceSource.BIXBY)
        VoiceTriggerBus.cancelRequest(requestId)

        assertEquals(
            VoiceResult.Cancelled(requestId, "请求已取消"),
            VoiceTriggerBus.await(requestId, 5_000),
        )
    }

    @Test
    fun `unknown request returns null`() = runTest {
        assertNull(VoiceTriggerBus.await("missing-request", 1_000))
    }
}
