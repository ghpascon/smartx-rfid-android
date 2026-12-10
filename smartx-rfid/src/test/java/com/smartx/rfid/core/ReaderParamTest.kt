package com.smartx.rfid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderParamTest {

    private val intParam = ReaderParam("n", "Número", ParamType.INT, min = 1, max = 10, unit = "ms")
    private val choice = ReaderParam(
        "c", "Escolha", ParamType.CHOICE, options = listOf(ParamOption("a"), ParamOption("b"))
    )

    @Test
    fun `int validation checks type and range`() {
        assertNull(intParam.validate("5"))
        assertNull(intParam.validate(null))
        assertTrue(intParam.validate("x")!!.contains("inteiro"))
        assertTrue(intParam.validate("0")!!.contains("mínimo"))
        assertTrue(intParam.validate("11")!!.contains("máximo"))
    }

    @Test
    fun `choice and boolean and required validation`() {
        assertNull(choice.validate("A"))
        assertTrue(choice.validate("z")!!.contains("a, b"))
        assertNull(ReaderParam("b", "B", ParamType.BOOLEAN).validate("on"))
        assertTrue(ReaderParam("b", "B", ParamType.BOOLEAN).validate("talvez")!!.isNotEmpty())
        assertTrue(ReaderParam("r", "R", required = true).validate("  ")!!.contains("obrigat"))
    }

    @Test
    fun `pattern is enforced`() {
        val p = ReaderParam("p", "P", pattern = "^[0-9a-f]{4}$")
        assertNull(p.validate("abcd"))
        assertTrue(p.validate("xyz")!!.contains("formato"))
    }

    @Test
    fun `values read typed with defaults`() {
        val v = ParamValues.of("a" to 5, "b" to "on", "c" to "  ", "d" to "7000")
        assertEquals(5, v.getInt("a"))
        assertEquals(true, v.getBoolean("b"))
        assertNull(v.getString("c"))
        assertEquals("  ", v.getRaw("c"))
        assertEquals(9, v.getInt("zz", 9))
        assertEquals(7000L, v.getLong("d", 1L))
        assertFalse(v.getBoolean("zz", false))
    }

    @Test
    fun `withDefaults only fills missing keys and skips null defaults`() {
        val schema = listOf(
            ReaderParam("x", "X", defaultValue = "1"),
            ReaderParam("y", "Y", defaultValue = null),
            ReaderParam("z", "Z", defaultValue = "3")
        )
        val v = ParamValues.of("z" to "9").withDefaults(schema)
        assertEquals("1", v.getString("x"))
        assertFalse("y" in v)
        assertEquals("9", v.getString("z"))
    }

    @Test
    fun `validate reports every invalid value and ignores unknown keys`() {
        val schema = listOf(intParam, choice)
        val errors = ParamValues.of("n" to "99", "c" to "q", "outro" to "?").validate(schema)
        assertEquals(2, errors.size)
    }

    @Test
    fun `toString does not leak values`() {
        assertFalse(ParamValues.of("senha" to "segredo").toString().contains("segredo"))
    }

    @Test
    fun `connection request map round trip`() {
        val request = ConnectionRequest(
            option = ConnectionOption.SERIAL,
            address = null,
            params = ParamValues.of("serial_baud" to 115200, "prefix" to ""),
            initialConfig = ReaderConfig(txPower = 25, session = 2),
            maxAttempts = 5,
            retryDelayMs = 250
        )
        val restored = ConnectionRequest.fromMap(request.toMap())
        assertEquals(request.option, restored.option)
        assertEquals(request.params, restored.params)
        assertEquals(25, restored.initialConfig?.txPower)
        assertEquals(2, restored.initialConfig?.session)
        assertEquals(5, restored.maxAttempts)
        assertEquals(250L, restored.retryDelayMs)
    }

    @Test
    fun `command template builds optional segments and boolean literals`() {
        val spec = ReaderCommandSpec(
            id = "t", label = "T", group = "g",
            template = "#cmd:{a};{b}[;{c}][;{flag:confirm}]",
            params = listOf(
                ReaderParam("a", "A"),
                ReaderParam("b", "B", ParamType.BOOLEAN),
                ReaderParam("c", "C"),
                ReaderParam("flag", "F", ParamType.BOOLEAN)
            )
        )
        assertEquals("#cmd:1;on", spec.buildCommand(ParamValues.of("a" to 1, "b" to true)))
        assertEquals(
            "#cmd:1;off;x;confirm",
            spec.buildCommand(ParamValues.of("a" to 1, "b" to false, "c" to "x", "flag" to true))
        )
    }

    @Test
    fun `command values are not re-expanded and cannot inject new commands`() {
        val spec = ReaderCommandSpec(
            id = "t", label = "T", group = "g", template = "#p:{a}",
            params = listOf(ReaderParam("a", "A"))
        )
        assertEquals("#p:{b}[x]", spec.buildCommand(ParamValues.of("a" to "{b}[x]")))
        assertEquals("#p:ab", spec.buildCommand(ParamValues.of("a" to "a\r\nb")))
    }

    @Test
    fun `dangerous command requires confirm`() {
        val spec = ReaderCommandSpec(id = "k", label = "K", group = "g", template = "#kill", dangerous = true)
        assertTrue(spec.validate(ParamValues.EMPTY).isNotEmpty())
        assertTrue(spec.validate(ParamValues.of("confirm" to true)).isEmpty())
    }

    @Test
    fun `command result helpers parse fields`() {
        val r = CommandResult(
            "#get_info", listOf("#NAME:X714", "#VERSION: 1.2", "#READER_INFO:fw=3;type=4"), true
        )
        assertEquals("1.2", r.valueOf("#version:"))
        assertEquals("X714", r.fields()["name"])
        assertEquals("3", r.assignments()["fw"])
        assertTrue(r.ok)
    }
}
