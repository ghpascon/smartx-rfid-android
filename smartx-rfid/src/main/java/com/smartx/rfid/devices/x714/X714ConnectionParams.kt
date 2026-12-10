package com.smartx.rfid.devices.x714

import com.smartx.rfid.core.ConnectionOption
import com.smartx.rfid.core.ParamOption
import com.smartx.rfid.core.ParamType
import com.smartx.rfid.core.ParamValues
import com.smartx.rfid.core.ReaderParam

/** Meio físico usado para falar com o X714. */
enum class X714Link { BLE, SERIAL }

/**
 * Parâmetros de conexão do X714: transporte, setup e configuração inicial do inventário. O
 * comportamento base do leitor é fixo ([FIXED_COMMANDS]); potência e sessão vêm do `ReaderConfig`.
 * Ajustes posteriores podem ser feitos pelo catálogo de comandos (`reader.commands`).
 */
object X714ConnectionParams {

    // -- Transporte ---------------------------------------------------------
    const val SERIAL_PORT = "serial_port"
    const val SERIAL_BAUD = "serial_baud"
    const val SERIAL_CONFIGURE = "serial_configure"
    const val COMMAND_INTERVAL_MS = "command_interval_ms"
    const val BLE_MTU = "ble_mtu"
    const val SETUP_TIMEOUT_MS = "setup_timeout_ms"
    const val WAIT_SETUP_DONE = "wait_setup_done"
    const val RF_MODE = "rf_mode"
    const val READ_TID = "read_tid"
    const val Q_VALUE = "q_value"
    const val INV_TARGET = "inv_target"
    const val SCAN_TIME = "scan_time"
    const val INV_MASK = "inv_mask"

    /** Velocidades seriais aceitas como sugestão. */
    val BAUD_RATES = listOf(9600, 19200, 38400, 57600, 115200, 230400, 460800, 921600)

    private fun bool(
        key: String, label: String, default: Boolean?, group: String, description: String = "",
        advanced: Boolean = false
    ) = ReaderParam(
        key = key, label = label, type = ParamType.BOOLEAN, defaultValue = default?.toString(),
        description = description, group = group, advanced = advanced
    )

    private fun int(
        key: String, label: String, group: String, min: Int, max: Int, unit: String? = null,
        default: Int? = null, description: String = "", advanced: Boolean = false
    ) = ReaderParam(
        key = key, label = label, type = ParamType.INT, defaultValue = default?.toString(),
        description = description, group = group, min = min, max = max, unit = unit, advanced = advanced
    )

    private fun text(
        key: String, label: String, group: String, default: String? = null, description: String = "",
        pattern: String? = null, secret: Boolean = false, multiline: Boolean = false,
        options: List<ParamOption> = emptyList(), advanced: Boolean = false
    ) = ReaderParam(
        key = key, label = label, type = if (secret) ParamType.PASSWORD else ParamType.TEXT,
        defaultValue = default, description = description, group = group, pattern = pattern,
        multiline = multiline, options = options, advanced = advanced
    )

    private fun choice(
        key: String, label: String, group: String, options: List<ParamOption>, default: String? = null,
        description: String = "", advanced: Boolean = false
    ) = ReaderParam(
        key = key, label = label, type = ParamType.CHOICE, defaultValue = default,
        description = description, group = group, options = options, advanced = advanced
    )

    /** Parâmetros comuns a BLE e serial: configuração enviada ao leitor ao conectar. */
    private fun commonParams(): List<ReaderParam> = listOf(
        int(SETUP_TIMEOUT_MS, "Tempo limite do setup", "connection", 1_000, 120_000, "ms", 15_000,
            "Tempo esperando o leitor concluir o setup (#setup_done).", advanced = true),
        bool(WAIT_SETUP_DONE, "Aguardar #setup_done", true, "connection",
            "Se desligado, envia só os parâmetros e considera conectado ao receber #pong.", advanced = true)
    )

    private val bleParams: List<ReaderParam> = listOf(
        ReaderParam.connectTimeout(15_000),
        int(BLE_MTU, "MTU BLE solicitado", "ble", 23, 517, "bytes", 512,
            "Quanto maior, menos pacotes por comando.", advanced = true)
    )

    /** Parâmetros seriais avançados; normalmente a biblioteca detecta e abre a porta automaticamente. */
    private fun serialParams(ports: List<String>): List<ReaderParam> = listOf(
        ReaderParam.connectTimeout(5_000),
        text(SERIAL_PORT, "Forçar porta serial", "serial",
            description = "Opcional. Vazio = detecta VID/PID 1/1; se necessário, testa as portas acessíveis com #ping/#pong.",
            options = ports.map { ParamOption(it) }, advanced = true),
        choice(SERIAL_BAUD, "Baud rate", "serial", BAUD_RATES.map { ParamOption(it.toString()) }, "115200",
            "Velocidade da UART do X714.", advanced = true),
        bool(SERIAL_CONFIGURE, "Configurar a porta (stty)", true, "serial",
            "Tenta ajustar baud e modo raw antes de abrir a UART.", advanced = true),
        int(COMMAND_INTERVAL_MS, "Intervalo entre comandos", "serial", 0, 1_000, "ms", 20,
            "Pausa entre comandos de setup para respeitar o buffer serial.", advanced = true)
    )

    /** Opções de inventário aplicadas durante o setup, iguais para BLE e serial. */
    private fun inventoryParams(): List<ReaderParam> = listOf(
        int(RF_MODE, "RF mode", "inventory", 0, 255, default = 5,
            description = "Modo de RF enviado como #rf_mode:N."),
        bool(READ_TID, "Ler TID", true, "inventory",
            "Ativa/desativa a leitura de TID (#read_tid)."),
        int(Q_VALUE, "Q value", "inventory", 0, 15, default = 4,
            description = "Valor Q do inventário."),
        choice(INV_TARGET, "Target", "inventory", listOf(ParamOption("a"), ParamOption("b")), "a",
            "Target Gen2 do inventário."),
        int(SCAN_TIME, "Scan time", "inventory", 0, 255, "x100 ms", 0,
            "Tempo de varredura; 0 mantém o padrão do leitor."),
        text(INV_MASK, "Máscara do inventário", "inventory",
            description = "Vazio = filtro desligado. Formato: memória;[endereço;]hex. Exemplo: epc;e280.",
            pattern = "(?i)(?:epc|tid|user);(?:[0-9]+;)?[0-9a-f]+", advanced = true)
    )

    /** Opções de conexão do X714: Bluetooth (NUS) e serial integrada. */
    val connectionOptions: List<ConnectionOption> = listOf(ConnectionOption.BLUETOOTH, ConnectionOption.SERIAL)

    /** Schema de parâmetros para a [option] (null = Bluetooth). */
    fun schema(option: ConnectionOption?, serialPorts: List<String> = emptyList()): List<ReaderParam> =
        if (option?.id == ConnectionOption.SERIAL.id) {
            serialParams(serialPorts) + commonParams() + inventoryParams()
        } else {
            bleParams + commonParams() + inventoryParams()
        }

    // ------------------------------------------------------------------------
    // Setup
    // ------------------------------------------------------------------------

    /**
     * Enviados sempre, antes dos parâmetros do usuário: envio completo (sem simplificação), envio
     * contínuo, sem teclado HID nem conversão GTIN, leitura controlada pelo app (sem início automático
     * nem GPI no leitor), sem inventário protegido, hotspot ligado, webhook desligado, buzzer ligado e filtro de prefixo limpo.
     */
    val FIXED_COMMANDS: List<String> = listOf(
        "#simple_send:off",
        "#always_send:on",
        "#keyboard:off",
        "#decode_gtin:off",
        "#start_reading:off",
        "#gpi_start:off",
        "#protected_inventory:off",
        "#hotspot:on",
        "#webhook:off",
        "#buzzer:on",
        "#prefix:"
    )

    /**
    * Comandos enviados ao conectar, na ordem: [FIXED_COMMANDS], parâmetros de inventário e
    * `#setup_reader` (ou `#ping`, se [WAIT_SETUP_DONE] estiver desligado) por último.
     */
    fun setupCommands(values: ParamValues): List<String> {
        val out = ArrayList<String>()

        // Padrões fixos (não configuráveis): garantem o comportamento esperado pela biblioteca.
        out += FIXED_COMMANDS

        out += "#rf_mode:${values.getInt(RF_MODE, 5).coerceIn(0, 255)}"
        out += "#read_tid:${if (values.getBoolean(READ_TID, true)) "on" else "off"}"
        out += "#q_value:${values.getInt(Q_VALUE, 4).coerceIn(0, 15)}"
        out += "#inv_target:${values.getString(INV_TARGET)?.trim()?.lowercase()?.takeIf { it == "a" || it == "b" } ?: "a"}"
        out += "#scan_time:${values.getInt(SCAN_TIME, 0).coerceIn(0, 255)}"
        val mask = values.getString(INV_MASK)?.trim().orEmpty()
        out += if (mask.isEmpty() || !Regex("(?i)(?:epc|tid|user);(?:[0-9]+;)?[0-9a-f]+").matches(mask)) {
            "#inv_mask:off"
        } else {
            "#inv_mask:$mask"
        }

        out += if (values.getBoolean(WAIT_SETUP_DONE, true)) "#setup_reader" else "#ping"
        return out
    }
}

/** Configuração resolvida de uma conexão X714 (a partir de [ReaderParam]s já com padrões). */
internal data class X714Settings(
    val link: X714Link = X714Link.BLE,
    val connectTimeoutMs: Long = 15_000L,
    val setupTimeoutMs: Long = 15_000L,
    val bleMtu: Int = 512,
    val serialPort: String? = null,
    val serialBaud: Int = 115_200,
    val serialConfigure: Boolean = true,
    val commandIntervalMs: Long = 0L,
    val waitSetupDone: Boolean = true,
    val setupCommands: List<String> = emptyList()
) {
    companion object {
        fun from(option: ConnectionOption?, values: ParamValues): X714Settings {
            val serial = option?.id == ConnectionOption.SERIAL.id
            return X714Settings(
                link = if (serial) X714Link.SERIAL else X714Link.BLE,
                connectTimeoutMs = values.getLong(ReaderParam.KEY_CONNECT_TIMEOUT_MS, if (serial) 5_000L else 15_000L),
                setupTimeoutMs = values.getLong(X714ConnectionParams.SETUP_TIMEOUT_MS, 15_000L),
                bleMtu = values.getInt(X714ConnectionParams.BLE_MTU, 512).coerceIn(23, 517),
                serialPort = values.getString(X714ConnectionParams.SERIAL_PORT)?.trim(),
                serialBaud = values.getInt(X714ConnectionParams.SERIAL_BAUD, 115_200),
                serialConfigure = values.getBoolean(X714ConnectionParams.SERIAL_CONFIGURE, true),
                commandIntervalMs = if (serial) values.getLong(X714ConnectionParams.COMMAND_INTERVAL_MS, 20L) else 0L,
                waitSetupDone = values.getBoolean(X714ConnectionParams.WAIT_SETUP_DONE, true),
                setupCommands = X714ConnectionParams.setupCommands(values)
            )
        }
    }
}
