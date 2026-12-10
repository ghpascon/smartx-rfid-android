package com.smartx.rfid.devices.x714

import com.smartx.rfid.core.ConnectionOption
import com.smartx.rfid.core.ParamValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class X714Test {

    private fun defaults(option: ConnectionOption = ConnectionOption.BLUETOOTH) =
        ParamValues.EMPTY.withDefaults(X714ConnectionParams.schema(option))

    @Test
    fun `line assembler splits concatenated commands and keeps partial text`() {
        val a = X714LineAssembler()
        assertEquals(listOf("#ok", "#setup_done"), a.feed("#ok#setup_done"))
        assertEquals(emptyList<String>(), a.feed("par"))
        assertEquals(listOf("parcial"), a.feed("cial\r\n"))
        assertEquals(listOf("#read:on", "#t+@aa|bb|1|-50|off"), a.feed("#read:on\n#t+@aa|bb|1|-50|off"))
    }

    @Test
    fun `default setup keeps the historical command sequence`() {
        val cmds = X714ConnectionParams.setupCommands(defaults())
        listOf(
            "#simple_send:off", "#always_send:on", "#keyboard:off", "#decode_gtin:off", "#start_reading:off",
            "#gpi_start:off", "#protected_inventory:off", "#hotspot:on", "#webhook:off", "#buzzer:on", "#prefix:"
        ).forEach { assertTrue("faltou $it em $cmds", it in cmds) }
        listOf("#rf_mode:5", "#read_tid:on", "#q_value:4", "#inv_target:a", "#scan_time:0", "#inv_mask:off")
            .forEach { assertTrue("faltou $it em $cmds", it in cmds) }
        assertEquals("#setup_reader", cmds.last())
    }

    @Test
    fun `inventory params appear in BLE and serial schemas including advanced fields`() {
        val expected = setOf("rf_mode", "read_tid", "q_value", "inv_target", "scan_time", "inv_mask")
        for (option in listOf(ConnectionOption.BLUETOOTH, ConnectionOption.SERIAL)) {
            val schema = X714ConnectionParams.schema(option)
            assertTrue("$option: faltam opções RF", schema.map { it.key }.containsAll(expected))
        }
        val serial = X714ConnectionParams.schema(ConnectionOption.SERIAL)
        assertTrue(serial.any { it.key == X714ConnectionParams.SERIAL_PORT && it.advanced })
        assertTrue(serial.any { it.key == X714ConnectionParams.SETUP_TIMEOUT_MS && it.advanced })
    }

    @Test
    fun `fixed commands cannot be changed by the user`() {
        val keys = X714ConnectionParams.schema(ConnectionOption.BLUETOOTH).map { it.key }.toSet()
        listOf(
            "simple_send", "always_send", "keyboard", "decode_gtin", "gpi_start", "protected_inventory",
            "hotspot", "wifi_ssid", "webhook", "write_retry", "extra_commands",
            "buzzer", "prefix", "antennas", "sync_read_tid"
        ).forEach { assertFalse("$it não deveria ser configurável", it in keys) }

        val cmds = X714ConnectionParams.setupCommands(
            defaults().withAll(mapOf("simple_send" to true, "always_send" to false, "extra_commands" to "#restart"))
        )
        assertTrue("#simple_send:off" in cmds && "#always_send:on" in cmds)
        assertFalse("#simple_send:on" in cmds || "#restart" in cmds)
    }

    @Test
    fun `setup is the fixed commands plus the final command`() {
        val inventory = listOf("#rf_mode:5", "#read_tid:on", "#q_value:4", "#inv_target:a", "#scan_time:0", "#inv_mask:off")
        assertEquals(
            X714ConnectionParams.FIXED_COMMANDS + inventory + "#setup_reader",
            X714ConnectionParams.setupCommands(defaults())
        )
        assertEquals(
            X714ConnectionParams.FIXED_COMMANDS + inventory + "#ping",
            X714ConnectionParams.setupCommands(defaults().withAll(mapOf("wait_setup_done" to false)))
        )
        assertTrue("#inv_mask:epc;e280" in X714ConnectionParams.setupCommands(
            defaults().withAll(mapOf("inv_mask" to "epc;e280", "rf_mode" to 3))
        ))
    }

    @Test
    fun `settings resolve the transport from the option`() {
        val ble = X714Settings.from(ConnectionOption.BLUETOOTH, defaults())
        assertEquals(X714Link.BLE, ble.link)
        assertEquals(512, ble.bleMtu)
        assertEquals(0L, ble.commandIntervalMs)

        val values = defaults(ConnectionOption.SERIAL).withAll(
            mapOf("serial_port" to "/dev/ttyS1", "serial_baud" to 921600)
        )
        val serial = X714Settings.from(ConnectionOption.SERIAL, values)
        assertEquals(X714Link.SERIAL, serial.link)
        assertEquals("/dev/ttyS1", serial.serialPort)
        assertEquals(921600, serial.serialBaud)
        assertEquals(20L, serial.commandIntervalMs)
        assertEquals(5_000L, serial.connectTimeoutMs)
    }

    @Test
    fun `schema validation and port path guard`() {
        val reader = X714Reader()
        val bad = com.smartx.rfid.core.ConnectionRequest.of(
            ConnectionOption.SERIAL, null, "serial_port" to "../etc/passwd", "serial_baud" to 1
        )
        assertTrue(reader.validateConnection(bad).isNotEmpty())
        val ok = com.smartx.rfid.core.ConnectionRequest.of(ConnectionOption.SERIAL, null, "serial_port" to "/dev/ttyACM0")
        assertTrue(reader.validateConnection(ok).isEmpty())
        assertTrue(reader.validateConnection(com.smartx.rfid.core.ConnectionRequest()).isNotEmpty()) // BLE sem endereço
        assertFalse(X714SerialTransport.isValidPortPath("/dev/../etc"))
        assertFalse(X714SerialTransport.isValidPortPath("/tmp/x"))
    }

    @Test
    fun `automatic serial fallback selects only an unambiguous single port`() {
        assertEquals("/dev/ttyUSB0", X714SerialTransport.chooseSinglePort(listOf("/dev/ttyUSB0")))
        assertEquals("/dev/ttyUSB0", X714SerialTransport.chooseSinglePort(listOf("/dev/ttyUSB0", "/dev/ttyUSB0")))
        assertEquals(null, X714SerialTransport.chooseSinglePort(emptyList()))
        assertEquals(null, X714SerialTransport.chooseSinglePort(listOf("/dev/ttyUSB0", "/dev/ttyACM0")))
    }

    @Test
    fun `catalog ids are unique and templates reference declared params`() {
        val ids = X714CommandCatalog.commands.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        val placeholder = Regex("\\{([A-Za-z0-9_]+)(?::[^}]*)?}")
        X714CommandCatalog.commands.forEach { spec ->
            val declared = spec.params.map { it.key }.toSet()
            placeholder.findAll(spec.template).forEach {
                assertTrue("${spec.id}: ${it.groupValues[1]} não declarado", it.groupValues[1] in declared)
            }
        }
        assertNotNull(X714CommandCatalog.find("read_power"))
    }

    @Test
    fun `catalog builds protocol commands`() {
        fun build(id: String, vararg a: Pair<String, Any?>) =
            X714CommandCatalog.find(id)!!.let { it.buildCommand(ParamValues.of(*a)) }
        assertEquals("#read_power:30", build("read_power", "value" to 30))
        assertEquals("#buzzer:on", build("buzzer", "enable" to true))
        assertEquals("initreadtag:off", build("init_read_tag", "enable" to false))
        assertEquals(
            "#read_data:user;0;4;00000000;epc;E280",
            build("read_data", "words" to 4, "value" to "E280")
        )
        assertEquals("#inv_mask:epc;e280", build("inv_mask", "hex" to "e280"))
        assertEquals("#inv_mask:tid;32;e280", build("inv_mask", "mem" to "tid", "addr" to 32, "hex" to "e280"))
        assertEquals("#measure_rl:1,915000", build("measure_rl", "ant" to 1, "freq" to 915000))
        assertEquals("#measure_rl:1", build("measure_rl", "ant" to 1))
        assertEquals(
            "#lock:epc;password;00000000;epc;E280;confirm",
            build("lock", "value" to "E280", "confirm" to true)
        )
    }
}
