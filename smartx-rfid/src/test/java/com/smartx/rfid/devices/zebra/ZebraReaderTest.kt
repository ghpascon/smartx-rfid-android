package com.smartx.rfid.devices.zebra

import com.smartx.rfid.core.ConnectionOption
import com.smartx.rfid.core.ConnectionRequest
import org.junit.Assert.assertEquals
import org.junit.Test

class ZebraReaderTest {

    @Test
    fun `exposes USB integrated and paired Bluetooth for Zebra`() {
        val reader = ZebraReader()

        assertEquals(ConnectionOption.USB, reader.connectionOptions.first())
        assertEquals(
            listOf(ConnectionOption.USB.id, ConnectionOption.INTEGRATED.id, ConnectionOption.BLUETOOTH.id),
            reader.connectionOptions.map { it.id }
        )
        assertEquals("Bluetooth (pareado)", reader.connectionOptions.last().label)
        assertEquals(true, reader.connectionOptions.last().requiresDevice)
        assertEquals(false, reader.isBle)
    }

    @Test
    fun `prepares correct SDK transport for each connection option`() {
        val reader = ZebraReader()

        reader.prepareConnection(ConnectionRequest(ConnectionOption.USB))
        assertEquals(ZebraReader.TransportMode.USB, reader.transportMode)

        reader.prepareConnection(ConnectionRequest(ConnectionOption.INTEGRATED))
        assertEquals(ZebraReader.TransportMode.INTEGRATED, reader.transportMode)
        assertEquals(null, reader.targetMacAddress)

        val mac = "AA:BB:CC:DD:EE:FF"
        reader.prepareConnection(ConnectionRequest(reader.connectionOptions.last(), mac))
        assertEquals(ZebraReader.TransportMode.BLUETOOTH, reader.transportMode)
        assertEquals(mac, reader.targetMacAddress)
    }
}