package com.smartx.rfid.core

import com.smartx.rfid.core.ReaderConfig.InventoryMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InventoryModeTest {

    @Test
    fun `epc only never requires tid`() {
        assertFalse(InventoryMode.EPC_ONLY.readsTid)
        assertTrue(InventoryMode.EPC_ONLY.accepts(""))
        assertTrue(InventoryMode.EPC_ONLY.accepts(null))
        assertTrue(InventoryMode.EPC_ONLY.accepts("E280"))
    }

    @Test
    fun `tid modes reject reads without tid`() {
        for (mode in listOf(InventoryMode.EPC_TID, InventoryMode.EPC_TID_USER)) {
            assertTrue(mode.readsTid)
            assertFalse(mode.accepts(null))
            assertFalse(mode.accepts(""))
            assertFalse(mode.accepts("   "))
            assertTrue(mode.accepts("E2801160"))
        }
    }
}
