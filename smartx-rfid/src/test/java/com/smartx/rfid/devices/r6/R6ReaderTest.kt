package com.smartx.rfid.devices.r6

import com.smartx.rfid.core.ConnectionOption
import com.smartx.rfid.core.ConnectionRequest
import com.smartx.rfid.core.ReaderConnectionState
import com.smartx.rfid.manager.ReaderRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class R6ReaderTest {

    @Suppress("UNCHECKED_CAST")
    private fun connected(reader: R6Reader): R6Reader {
        val f = R6Reader::class.java.getDeclaredField("_connectionState").apply { isAccessible = true }
        (f.get(reader) as MutableStateFlow<ReaderConnectionState>).value = ReaderConnectionState.CONNECTED
        return reader
    }

    @Test
    fun registry_exposesR6() {
        assertTrue("R6" in ReaderRegistry.registeredIds())
        assertNotNull(ReaderRegistry.create("R6"))
    }

    @Test
    fun declaresBluetoothOnlyAndSdkTrigger() {
        val reader = R6Reader()
        assertTrue(reader.isBle)
        assertEquals(listOf(ConnectionOption.BLUETOOTH), reader.connectionOptions)
        assertFalse(reader.capabilities.usesKeyEventTrigger)
    }

    @Test
    fun validateConnection_requiresWellFormedMac() {
        val reader = R6Reader()
        assertTrue(reader.validateConnection(ConnectionRequest(ConnectionOption.BLUETOOTH, null)).isNotEmpty())
        assertTrue(reader.validateConnection(ConnectionRequest(ConnectionOption.BLUETOOTH, "xyz")).isNotEmpty())
        assertTrue(reader.validateConnection(ConnectionRequest(ConnectionOption.BLUETOOTH, "C6:2C:61:B0:BA:08")).isEmpty())
    }

    @Test
    fun prepareConnection_normalizesMac() {
        val reader = R6Reader()
        reader.prepareConnection(ConnectionRequest(ConnectionOption.BLUETOOTH, " c6:2c:61:b0:ba:08 "))
        assertEquals("C6:2C:61:B0:BA:08", reader.targetMacAddress)
    }

    @Test
    fun clampPower_keepsSdkRange() {
        assertEquals(1, R6Reader.clampPower(0))
        assertEquals(1, R6Reader.clampPower(-5))
        assertEquals(20, R6Reader.clampPower(20))
        assertEquals(30, R6Reader.clampPower(33))
    }

    @Test
    fun brazilRegion_isSupported() {
        assertTrue(R6Reader.REGION_BRAZIL in R6Reader.SUPPORTED_REGIONS)
        assertFalse(0x99 in R6Reader.SUPPORTED_REGIONS)
    }

    @Test
    fun keys_ignoredWhileDisconnected() {
        val reader = R6Reader()
        val events = mutableListOf<Boolean>()
        reader.setTriggerEventListener { events += it }
        reader.handleKeyDown(R6Reader.KEY_TRIGGER_DOWN)
        reader.handleKeyUp(R6Reader.KEY_TRIGGER_UP)
        assertTrue(events.isEmpty())
    }

    @Test
    fun triggerHold_pressesAndReleases() {
        val reader = connected(R6Reader())
        reader.triggerExecutor = java.util.concurrent.Executor { it.run() }
        val events = mutableListOf<Boolean>()
        reader.setTriggerEventListener { events += it }
        reader.handleKeyDown(R6Reader.KEY_TRIGGER_DOWN)
        reader.handleKeyUp(R6Reader.KEY_TRIGGER_UP)
        reader.handleKeyDown(R6Reader.KEY_TRIGGER_DOWN)
        reader.handleKeyDown(R6Reader.KEY_TOGGLE) // repeticao do mesmo aperto: ignorada
        reader.handleKeyUp(R6Reader.KEY_TRIGGER_UP)
        assertEquals(listOf(true, false, true, false), events)
    }

    @Test
    fun normalizeEpc_stripsPcAndExcess() {
        // PC 3000 = 6 palavras = 24 caracteres hex
        val epc = "E28011606000020D2BB1C7A1"
        assertEquals(epc, R6Reader.normalizeEpc(epc, "3000"))
        assertEquals(epc, R6Reader.normalizeEpc("3000" + epc, "3000"))
        assertEquals(epc, R6Reader.normalizeEpc(epc + "AABBCCDD", "3000"))
        assertEquals(epc, R6Reader.normalizeEpc(epc, null))
    }

    @Test
    fun normalizeEpc_rebuildsEpcMisreadAsPc() {
        // Logs reais do R6: o SDK lê 'E280' como PC e preenche o resto com zeros.
        fun raw(tail: String) = tail.padEnd(108, '0')
        assertEquals("E28011700000020C2077D304", R6Reader.normalizeEpc(raw("11700000020C2077D304"), "E280"))
        assertEquals("E28011700000020C2077DA03", R6Reader.normalizeEpc(raw("11700000020C2077DA03"), "E280"))
        assertEquals("E28011700000020C2077D30D", R6Reader.normalizeEpc(raw("11700000020C2077D30D"), "E280"))
        assertEquals("E28011700000020C2077DA00", R6Reader.normalizeEpc(raw("11700000020C2077DA00"), "E280"))
    }

    @Test
    fun anyKeyDown_isPress_keyUp4_isRelease() {
        val reader = connected(R6Reader())
        reader.triggerExecutor = java.util.concurrent.Executor { it.run() }
        val events = mutableListOf<Boolean>()
        reader.setTriggerEventListener { events += it }
        reader.handleKeyDown(R6Reader.KEY_TOGGLE)
        reader.handleKeyUp(R6Reader.KEY_TRIGGER_UP)
        reader.handleKeyDown(R6Reader.KEY_TOGGLE)
        reader.handleKeyUp(R6Reader.KEY_TRIGGER_UP)
        assertEquals(listOf(true, false, true, false), events)
    }
}
