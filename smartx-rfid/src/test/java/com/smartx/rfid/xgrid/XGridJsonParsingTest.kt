package com.smartx.rfid.xgrid

import org.junit.Assert.assertEquals
import org.junit.Test

class XGridJsonParsingTest {
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `parseActionsResponse preserves action field values`() {
        val client = XGrid("https://xgrid.test")
        val parser = XGrid::class.java
            .getDeclaredMethod("parseActionsResponse", String::class.java)
            .apply { isAccessible = true }
        val response = """
            {
              "hardwareId": "device-123",
              "actions": [
                {"id": 12, "name": "Recebimento", "description": "Registrar itens."},
                {"id": 15, "name": "Expedição", "description": "Separar itens."}
              ]
            }
        """.trimIndent()

        val actions = parser.invoke(client, response) as List<Map<String, Any?>>

        assertEquals(2, actions.size)
        assertEquals(12, actions[0]["id"])
        assertEquals("Recebimento", actions[0]["name"])
        assertEquals("Registrar itens.", actions[0]["description"])
        assertEquals(15, actions[1]["id"])
        assertEquals("Expedição", actions[1]["name"])
        assertEquals("Separar itens.", actions[1]["description"])
    }
}
