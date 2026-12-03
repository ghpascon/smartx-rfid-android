package com.smartx.rfid.devices.newland

import com.smartx.rfid.core.ConnectionOption
import com.smartx.rfid.core.ConnectionRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NewlandReaderTest {

    @Test
    fun toHex_usesEpcLength() {
        val bytes = byteArrayOf(0x30, 0x0A, 0xFF.toByte(), 0x00, 0x11)
        assertEquals("300AFF", NewlandReader.toHex(bytes, 3))
        assertEquals("300AFF0011", NewlandReader.toHex(bytes))
    }

    @Test
    fun normalizePower_acceptsDbmAndCentiDbm() {
        assertEquals(26, NewlandReader.normalizePower(26))
        assertEquals(27, NewlandReader.normalizePower(2700))
    }

    @Test
    fun hasEmbeddedTid_requiresTidBankAndPositiveLength() {
        assertTrue(NewlandReader.hasEmbeddedTid("{\"bank\":2,\"startaddr\":0,\"bytecnt\":12}"))
        assertFalse(NewlandReader.hasEmbeddedTid("{\"bank\":1,\"bytecnt\":12}"))
        assertFalse(NewlandReader.hasEmbeddedTid("{\"bank\":2,\"bytecnt\":0}"))
        assertFalse(NewlandReader.hasEmbeddedTid("not-json"))
        assertFalse(NewlandReader.hasEmbeddedTid(null))
    }

    @Test
    fun exposesIntegratedAndBluetoothOptions() {
        val reader = NewlandReader()
        assertEquals(listOf(ConnectionOption.INTEGRATED, ConnectionOption.BLUETOOTH), reader.connectionOptions)
        assertTrue(reader.capabilities.usesKeyEventTrigger)
        assertEquals(setOf(NewlandReader.TRIGGER_KEY_CODE), reader.capabilities.triggerKeyCodes)
    }

    @Test
    fun prepareConnection_storesMacOnlyForBluetooth() {
        val reader = NewlandReader()
        reader.prepareConnection(ConnectionRequest(ConnectionOption.BLUETOOTH, "AA:BB:CC:DD:EE:FF"))
        assertEquals("AA:BB:CC:DD:EE:FF", reader.targetMacAddress)
        reader.prepareConnection(ConnectionRequest(ConnectionOption.INTEGRATED, "AA:BB:CC:DD:EE:FF"))
        assertEquals(null, reader.targetMacAddress)
    }
}
