package com.smartx.rfid.manager

import android.content.Context
import com.smartx.rfid.FakeReader
import com.smartx.rfid.core.ConnectionOption
import com.smartx.rfid.core.ConnectionRequest
import com.smartx.rfid.core.ReaderCapabilities
import com.smartx.rfid.core.ReaderConfig
import com.smartx.rfid.core.ReaderConnectionState
import com.smartx.rfid.core.ReaderTriggerEvent
import com.smartx.rfid.core.RfidTag
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderManagerTest {

    private val context: Context = Mockito.mock(Context::class.java)

    @Test
    fun `connect succeeds, publishes active reader and applies config`() = runTest {
        val reader = FakeReader()
        val manager = ReaderManager(context, listOf(reader), backgroundScope)

        assertTrue(manager.connect(reader, retryDelayMs = 0))

        val state = manager.state.value
        assertSame(reader, state.activeReader)
        assertTrue(state.isConnected)
        assertFalse(state.isConnecting)
        assertEquals(20, state.config.txPower)
        assertEquals(1, reader.appliedConfigs.size)
        assertTrue(manager.connectionLog.value.any { it.contains("Pronto") })
    }

    @Test
    fun `connect retries until success`() = runTest {
        val reader = FakeReader(failuresBeforeSuccess = 2)
        val manager = ReaderManager(context, listOf(reader), backgroundScope)

        assertTrue(manager.connect(reader, maxAttempts = 3, retryDelayMs = 0))
        assertEquals(3, reader.connectCalls)
    }

    @Test
    fun `connect fails after max attempts`() = runTest {
        val reader = FakeReader(failuresBeforeSuccess = 10)
        val manager = ReaderManager(context, listOf(reader), backgroundScope)

        assertFalse(manager.connect(reader, maxAttempts = 2, retryDelayMs = 0))
        assertEquals(2, reader.connectCalls)
        assertNull(manager.activeReader)
        assertNotNull(manager.state.value.lastError)
        assertFalse(manager.state.value.isConnecting)

        manager.clearError()
        assertNull(manager.state.value.lastError)
    }

    @Test
    fun `prepareConnection forwards BLE address`() = runTest {
        val reader = FakeReader(isBle = true)
        val manager = ReaderManager(context, listOf(reader), backgroundScope)

        manager.connect(reader, ConnectionRequest(ConnectionOption.BLUETOOTH, "AA:BB:CC:DD:EE:FF"), retryDelayMs = 0)
        assertEquals("AA:BB:CC:DD:EE:FF", reader.targetMacAddress)
    }

    @Test
    fun `tags from active reader are collected and cleared on disconnect`() = runTest {
        val reader = FakeReader()
        val manager = ReaderManager(context, listOf(reader), backgroundScope)
        manager.connect(reader, retryDelayMs = 0)
        runCurrent()

        reader.emit(RfidTag(epc = "E200"))
        reader.emit(RfidTag(epc = "E200"))
        runCurrent()
        assertEquals(1, manager.tags.count)
        assertEquals(2, manager.tags.snapshot().first().readCount)

        manager.disconnect()
        assertEquals(0, manager.tags.count)
        assertNull(manager.activeReader)
        assertEquals(ReaderConnectionState.DISCONNECTED, manager.state.value.connectionState)
    }

    @Test
    fun `inventory and trigger update state`() = runTest {
        val reader = FakeReader()
        val manager = ReaderManager(context, listOf(reader), backgroundScope)
        manager.connect(reader, retryDelayMs = 0)

        assertTrue(manager.toggleInventory())
        assertTrue(manager.state.value.isInventorying)
        assertFalse(manager.toggleInventory())
        assertFalse(manager.state.value.isInventorying)

        manager.onTriggerPressed()
        assertTrue(manager.state.value.isInventorying)
        manager.onTriggerReleased()
        assertFalse(manager.state.value.isInventorying)
    }

    @Test
    fun `onKeyDown and onKeyUp only react to the reader trigger keycodes`() = runTest {
        val reader = FakeReader(
            capabilities = ReaderCapabilities(
                usesKeyEventTrigger = true,
                triggerKeyCodes = setOf(291, 293)
            )
        )
        val manager = ReaderManager(context, listOf(reader), backgroundScope)
        manager.connect(reader, retryDelayMs = 0)

        assertFalse(manager.onKeyDown(24)) // volume: ignorada
        assertFalse(manager.state.value.isInventorying)

        assertTrue(manager.onKeyDown(291))
        assertTrue(manager.state.value.isInventorying)
        assertTrue(manager.onKeyDown(291)) // repetição enquanto segura
        assertTrue(manager.state.value.isInventorying)

        assertFalse(manager.onKeyUp(24))
        assertTrue(manager.state.value.isInventorying)
        assertTrue(manager.onKeyUp(291))
        assertFalse(manager.state.value.isInventorying)
    }

    @Test
    fun `SDK trigger callbacks are published to the public event flow`() = runTest {
        val reader = FakeReader()
        val manager = ReaderManager(context, listOf(reader), backgroundScope)
        assertTrue(manager.connect(reader, retryDelayMs = 0))

        val events = async { manager.triggerEvents.take(2).toList() }
        runCurrent()
        reader.emitTrigger(true)
        assertTrue("trigger press updates manager inventory state", manager.state.value.isInventorying)
        reader.emitTrigger(false)
        assertFalse("trigger release updates manager inventory state", manager.state.value.isInventorying)

        assertEquals(
            listOf(ReaderTriggerEvent("FAKE", true, 0L), ReaderTriggerEvent("FAKE", false, 0L)),
            events.await().map { it.copy(timestampMs = 0L) }
        )
    }

    @Test
    fun `P80 reader declares the Chainway scan keys as trigger`() {
        val caps = com.smartx.rfid.devices.p80.P80Reader().capabilities
        assertTrue(caps.usesKeyEventTrigger)
        assertTrue(caps.triggerKeyCodes.containsAll(listOf(291, 293, 294, 295, 311)))
    }

    @Test
    fun `applyConfig remembers only when asked`() = runTest {
        val reader = FakeReader()
        val manager = ReaderManager(context, listOf(reader), backgroundScope)
        manager.connect(reader, retryDelayMs = 0)

        manager.applyConfig(ReaderConfig(txPower = 10, session = 0), remember = false)
        assertEquals(20, manager.state.value.config.txPower)

        manager.applyConfig(ReaderConfig(txPower = 10))
        assertEquals(10, manager.state.value.config.txPower)
    }

    @Test
    fun `findById returns the registered instance`() = runTest {
        val a = FakeReader(readerId = "A")
        val b = FakeReader(readerId = "B")
        val manager = ReaderManager(context, listOf(a, b), backgroundScope)
        assertSame(b, manager.findById("B"))
        assertNull(manager.findById("Z"))
    }

    @Test
    fun `invalid connection params are rejected before connecting`() = runTest {
        val reader = FakeReader()
        reader.paramSchema = listOf(
            com.smartx.rfid.core.ReaderParam("n", "Número", com.smartx.rfid.core.ParamType.INT, min = 1, max = 5)
        )
        val manager = ReaderManager(context, listOf(reader), backgroundScope)

        val bad = ConnectionRequest.of(null, null, "n" to 9)
        assertFalse(manager.connect(reader, bad, retryDelayMs = 0))
        assertEquals(0, reader.connectCalls)
        assertNotNull(manager.state.value.lastError)
        assertFalse(manager.state.value.isConnecting)

        assertTrue(manager.connect(reader, ConnectionRequest.of(null, null, "n" to 3), retryDelayMs = 0))
        assertEquals(3, reader.lastRequest?.params?.getInt("n"))
    }

    @Test
    fun `initialConfig is applied instead of the reader config and attempts come from the request`() = runTest {
        val reader = FakeReader(failuresBeforeSuccess = 4)
        val manager = ReaderManager(context, listOf(reader), backgroundScope)
        val request = ConnectionRequest(
            initialConfig = ReaderConfig(txPower = 12, session = 3), maxAttempts = 5, retryDelayMs = 0
        )

        assertTrue(manager.connect(reader, request))
        assertEquals(5, reader.connectCalls)
        assertEquals(12, manager.state.value.config.txPower)
        assertEquals(12, reader.appliedConfigs.single().txPower)
    }

    @Test
    fun `connect by id and unknown id`() = runTest {
        val reader = FakeReader(readerId = "A")
        val manager = ReaderManager(context, listOf(reader), backgroundScope)

        assertFalse(manager.connect("Z"))
        assertNotNull(manager.state.value.lastError)
        assertTrue(manager.connect("A", retryDelayMs = 0))
        assertSame(reader, manager.activeReader)
    }
}
