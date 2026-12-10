package com.smartx.rfid.devices.x714

import com.smartx.rfid.core.ParamOption
import com.smartx.rfid.core.ParamType
import com.smartx.rfid.core.ReaderCommandSpec
import com.smartx.rfid.core.ReaderParam

/**
 * Catálogo dos comandos do X714 (manual `commands.md`), igual para BLE e serial.
 * Serve de base para telas de diagnóstico/configuração dinâmicas.
 */
object X714CommandCatalog {

    private const val HEX_PWD = "^(?i)[0-9a-f]{8}$"
    private const val HEX_EVEN4 = "^(?i)([0-9a-f]{4})+$"
    private const val HEX_ANY = "^(?i)[0-9a-f]+$"

    private val MEMORIES = listOf("reserved", "epc", "tid", "user").map { ParamOption(it) }
    private val FILTER_TYPES = listOf(ParamOption("epc"), ParamOption("tid"))

    private fun p(
        key: String, label: String, type: ParamType = ParamType.TEXT, default: String? = null,
        required: Boolean = false, min: Int? = null, max: Int? = null, unit: String? = null,
        pattern: String? = null, options: List<ParamOption> = emptyList(), description: String = ""
    ) = ReaderParam(
        key = key, label = label, type = type, defaultValue = default, required = required,
        min = min, max = max, unit = unit, pattern = pattern, options = options,
        description = description, group = "command"
    )

    private fun onOff(key: String, label: String, default: Boolean? = null, required: Boolean = true) =
        p(key, label, ParamType.BOOLEAN, default?.toString(), required)

    private fun int(key: String, label: String, min: Int, max: Int, unit: String? = null, required: Boolean = true) =
        p(key, label, ParamType.INT, required = required, min = min, max = max, unit = unit)

    private fun choice(key: String, label: String, options: List<ParamOption>, default: String? = null) =
        ReaderParam(
            key = key, label = label, type = ParamType.CHOICE, defaultValue = default,
            required = true, options = options, group = "command"
        )

    private val pwd = p("pwd", "Senha de acesso (8 hex)", default = "00000000", pattern = HEX_PWD)
    private val filterType = choice("type", "Filtro da tag", FILTER_TYPES, "epc")
    private val filterValue = p("value", "EPC/TID alvo (hex)", required = true, pattern = HEX_ANY)
    private val mem = choice("mem", "Memória", MEMORIES, "user")
    private val addr = ReaderParam(
        key = "addr", label = "Endereço (palavras)", type = ParamType.INT, defaultValue = "0",
        min = 0, max = 255, group = "command", required = true
    )
    private val words = int("words", "Palavras (16 bits)", 1, 64)
    private val confirm = p("confirm", "Confirmo (irreversível)", ParamType.BOOLEAN, "false")

    private fun spec(
        id: String, label: String, group: String, template: String, description: String = "",
        params: List<ReaderParam> = emptyList(), responses: List<String> = emptyList(),
        endMarker: String? = null, timeoutMs: Long = 3_000L, settleMs: Long = 0L,
        query: Boolean = false, dangerous: Boolean = false
    ) = ReaderCommandSpec(
        id, label, group, template, description, params, responses, endMarker, timeoutMs, settleMs,
        query, dangerous
    )

    private fun simpleToggle(id: String, label: String, group: String, command: String, response: String) =
        spec(id, label, group, "#$command:{enable}", params = listOf(onOff("enable", label, required = true)),
            responses = listOf("#$response:"))

    private fun simpleNumber(
        id: String, label: String, group: String, command: String, response: String,
        min: Int, max: Int, unit: String? = null
    ) = spec(id, label, group, "#$command:{value}", params = listOf(int("value", label, min, max, unit)),
        responses = listOf("#$response:"))

    private fun simpleText(id: String, label: String, group: String, command: String, response: String,
                           pattern: String? = null, required: Boolean = false, secret: Boolean = false) =
        spec(id, label, group, "#$command:{value}",
            params = listOf(
                ReaderParam("value", label, if (secret) ParamType.PASSWORD else ParamType.TEXT,
                    required = required, pattern = pattern, group = "command")
            ),
            responses = listOf("#$response:"))

    private fun query(id: String, label: String, group: String, command: String, vararg responses: String,
                      endMarker: String? = null, settleMs: Long = 200L, timeoutMs: Long = 3_000L) =
        spec(id, label, group, "#$command", responses = responses.toList(), endMarker = endMarker,
            settleMs = settleMs, timeoutMs = timeoutMs, query = true)

    val commands: List<ReaderCommandSpec> = listOf(
        // -- Conectividade -----------------------------------------------------------------
        query("ping", "Ping", "connection", "ping", "#pong", settleMs = 0),
        query("get_state", "Estado de leitura", "connection", "get_state", "#reading", "#idle", settleMs = 0),
        query("get_info", "Informações gerais", "connection", "get_info", "#version:", settleMs = 400),
        query("get_serial", "Serial do dispositivo", "connection", "get_serial", "#serial:", settleMs = 0),
        spec("restart", "Reiniciar o leitor", "connection", "#restart",
            "Reinicia o ESP; a conexão será perdida e não há resposta."),

        // -- Leitura ------------------------------------------------------------------------
        spec("read_on", "Iniciar leitura", "reading", "#read:on", "O evento #READ:ON só chega se o estado mudou."),
        spec("read_off", "Parar leitura", "reading", "#read:off"),
        spec("clear", "Limpar buffer de tags", "reading", "#clear", responses = listOf("#tags_cleared")),
        query("get_tags", "Tags em buffer (EPC)", "reading", "get_tags", "#tags:", settleMs = 300),
        query("get_tags_all", "Tags em buffer (EPC/TID/ANT/RSSI)", "reading", "get_tags_all", "#tags:", settleMs = 300),
        simpleToggle("init_read_tag", "Leitura automática no boot", "reading", "init_read_tag", "init_read_tag")
            .copy(template = "initreadtag:{enable}", responses = listOf("#init_read_tag:")),
        simpleToggle("start_reading", "Leitura automática", "reading", "start_reading", "start_reading"),
        simpleToggle("always_send", "Enviar sempre", "reading", "always_send", "always_send"),
        simpleToggle("simple_send", "Envio simplificado", "reading", "simple_send", "simple_send"),
        spec("simple_send_format", "Formato do envio simplificado", "reading", "#simple_send_format:{value}",
            params = listOf(p("value", "INICIO;FIM, rchlo ou renner", required = true)),
            responses = listOf("#simple_send_format:")),
        query("get_simple_send_format", "Ler formato simplificado", "reading", "get_simple_send_format",
            "#simple_send_format:", settleMs = 0),
        simpleToggle("gpi_start", "GPI controla a leitura", "reading", "gpi_start", "gpi_start"),
        simpleNumber("gpi_stop_delay", "Atraso de parada do GPI", "reading", "gpi_stop_delay", "gpi_stop_delay",
            0, 600_000, "ms"),
        simpleText("prefix", "Prefixo aceito", "reading", "prefix", "prefix"),
        query("get_prefix", "Ler prefixo", "reading", "get_prefix", "#prefix:", settleMs = 0),
        simpleText("write_prefix", "Prefixo de regravação", "reading", "write_prefix", "write_prefix"),
        query("get_write_prefix", "Ler prefixo de regravação", "reading", "get_write_prefix",
            "#write_prefix:", settleMs = 0),
        simpleToggle("keyboard", "Saída teclado HID", "reading", "keyboard", "keyboard"),
        simpleToggle("decode_gtin", "Converter EPC para GTIN", "reading", "decode_gtin", "decode_gtin"),

        // -- Tags ---------------------------------------------------------------------------
        spec("read_data", "Ler bloco de memória", "tags",
            "#read_data:{mem};{addr};{words};{pwd};{type};{value}",
            params = listOf(mem, addr, words, pwd, filterType, filterValue),
            responses = listOf("#read_data:"), timeoutMs = 8_000, settleMs = 300),
        spec("write_block", "Escrever bloco de memória", "tags",
            "#write_block:{mem};{addr};{hex};{pwd};{type};{value}",
            params = listOf(
                choice("mem", "Memória", listOf("reserved", "epc", "user").map { ParamOption(it) }, "user"),
                addr, p("hex", "Dados (hex, múltiplo de 4)", required = true, pattern = HEX_EVEN4),
                pwd, filterType, filterValue
            ),
            responses = listOf("#tag_write:"), timeoutMs = 8_000, settleMs = 300),
        spec("erase", "Apagar bloco de memória", "tags",
            "#erase:{mem};{addr};{words};{pwd};{type};{value}",
            params = listOf(mem, addr, words, pwd, filterType, filterValue),
            responses = listOf("#erase:"), timeoutMs = 8_000, settleMs = 300),
        spec("write_epc", "Gravar EPC", "tags", "#write:{epc};{pwd}[;{type};{target}]",
            "Sem filtro regrava a primeira tag lida; com filtro (epc/tid) só a tag indicada.",
            params = listOf(
                p("epc", "Novo EPC (hex, múltiplo de 4)", required = true, pattern = HEX_EVEN4),
                pwd, ReaderParam("type", "Filtro da tag", ParamType.CHOICE, options = FILTER_TYPES, group = "command"),
                p("target", "EPC/TID alvo (hex)", pattern = HEX_ANY)
            ),
            responses = listOf("#tag_write:"), timeoutMs = 8_000, settleMs = 300),
        spec("lock", "Bloquear/desbloquear área", "tags", "#lock:{area};{protect};{pwd};{type};{value}[;{confirm:confirm}]",
            "Níveis permlock/permopen são permanentes e exigem confirmação.",
            params = listOf(
                choice("area", "Área", listOf("kill", "access", "epc", "tid", "user").map { ParamOption(it) }, "epc"),
                choice("protect", "Proteção", listOf("open", "permopen", "password", "permlock").map { ParamOption(it) }, "password"),
                pwd, filterType, filterValue, confirm
            ),
            responses = listOf("#lock:"), timeoutMs = 8_000, settleMs = 300),
        spec("kill", "Matar tag (IRREVERSÍVEL)", "tags", "#kill:{kill_pwd};{type};{value};confirm",
            params = listOf(
                p("kill_pwd", "Senha de kill (8 hex)", required = true, pattern = HEX_PWD),
                filterType, filterValue, confirm
            ),
            responses = listOf("#kill:"), timeoutMs = 8_000, settleMs = 300, dangerous = true),
        spec("write_lock", "Gravar EPC + senha e travar", "tags",
            "#write_lock:{epc};{pwd};{type};{value};{new_pwd}[;{areas}]",
            params = listOf(
                p("epc", "Novo EPC (hex)", required = true, pattern = HEX_EVEN4),
                pwd, filterType, filterValue,
                p("new_pwd", "Nova senha (8 hex, ≠ 00000000)", required = true, pattern = HEX_PWD),
                p("areas", "Áreas (epc,access,user)", default = "epc,access")
            ),
            responses = listOf("#write_lock:"), timeoutMs = 20_000, settleMs = 300),
        spec("change_password", "Alterar senha da tag", "tags", "#change_password:{epc};{new_pwd};{old_pwd}",
            params = listOf(
                p("epc", "EPC (24 hex)", required = true, pattern = "^(?i)[0-9a-f]{24}$"),
                p("new_pwd", "Nova senha (8 hex)", required = true, pattern = HEX_PWD),
                p("old_pwd", "Senha atual (8 hex)", default = "00000000", pattern = HEX_PWD)
            ),
            responses = listOf("#lock:"), timeoutMs = 8_000, settleMs = 300),
        spec("protected_mode", "Modo protegido da tag", "tags", "#protected_mode:{epc};{pwd};{enable}",
            params = listOf(
                p("epc", "EPC (hex)", required = true, pattern = HEX_ANY), pwd, onOff("enable", "Ativar")
            ),
            responses = listOf("#tag_protected:"), timeoutMs = 8_000, settleMs = 300),
        spec("protected_inventory", "Inventário protegido", "tags", "#protected_inventory:{enable}[;{password}]",
            params = listOf(
                onOff("enable", "Ativar"),
                p("password", "Senha (8 hex)", ParamType.PASSWORD, pattern = HEX_PWD)
            ),
            responses = listOf("#protected_inventory:")),
        query("get_protected_inventory", "Ler inventário protegido", "tags", "get_protected_inventory",
            "#protected_inventory:", settleMs = 300),

        // -- RF / inventário ---------------------------------------------------------------
        simpleNumber("rf_mode", "RF mode", "rf", "rf_mode", "rf_mode", 0, 255),
        query("get_rf_mode", "Ler RF mode", "rf", "get_rf_mode", "#rf_mode:", settleMs = 400),
        query("rf_modes", "RF modes válidos", "rf", "rf_modes", "#rf_modes:", settleMs = 0),
        query("rf_modes_info", "RF modes (descrição)", "rf", "rf_modes_info", "#rf_mode_info:",
            endMarker = "#rf_mode_info:end", timeoutMs = 6_000),
        simpleToggle("read_tid", "Ler TID no inventário", "rf", "read_tid", "read_tid"),
        simpleNumber("q_value", "Valor Q", "rf", "q_value", "q_value", 0, 15),
        spec("inv_target", "Target do inventário", "rf", "#inv_target:{value}",
            params = listOf(choice("value", "Target", listOf(ParamOption("a"), ParamOption("b")), "a")),
            responses = listOf("#inv_target:")),
        simpleNumber("scan_time", "Tempo de varredura", "rf", "scan_time", "scan_time", 0, 255, "x100 ms"),
        spec("inv_mask", "Filtro (máscara) do inventário", "rf", "#inv_mask:{mem};[{addr};]{hex}",
            params = listOf(
                choice("mem", "Memória", listOf("epc", "tid", "user").map { ParamOption(it) }, "epc"),
                ReaderParam("addr", "Endereço em bits (opcional)", ParamType.INT, min = 0, max = 4095, group = "command"),
                p("hex", "Máscara (hex)", required = true, pattern = HEX_ANY)
            ),
            responses = listOf("#inv_mask:")),
        spec("inv_mask_off", "Remover filtro do inventário", "rf", "#inv_mask:off", responses = listOf("#inv_mask:")),
        query("get_inventory_config", "Config. do inventário", "rf", "get_inventory_config", "#inventory_config:"),
        simpleNumber("write_retry", "Tentativas de escrita", "rf", "write_retry", "write_retry", 0, 7),
        spec("write_power", "Potência de escrita", "rf", "#write_power:{value}",
            params = listOf(p("value", "'auto' ou dBm", required = true, pattern = "^(?i)(auto|\\d{1,2})$")),
            responses = listOf("#write_power:")),
        simpleToggle("ant_check", "Verificar antena", "rf", "ant_check", "ant_check"),
        simpleNumber("read_interval", "Intervalo entre envios", "rf", "read_interval", "read_interval", 50, 3_600_000, "ms"),
        query("get_read_interval", "Ler intervalo", "rf", "get_read_interval", "#read_interval:", settleMs = 0),
        query("get_reader_config", "Config. do módulo", "rf", "get_reader_config", settleMs = 600),
        query("get_reader_info", "Info do módulo", "rf", "get_reader_info", "#reader_info:", settleMs = 400),
        query("get_temp", "Temperatura do módulo", "rf", "get_temp", "#temperatura:", settleMs = 0),
        query("get_config", "Dump de configuração", "rf", "get_config", "#cfg:", endMarker = "#cfg:end", timeoutMs = 6_000),

        // -- Potência, sessão e antenas ----------------------------------------------------
        query("get_power", "Ler potência", "power", "get_power", "#ant_power:", "#power:", settleMs = 0),
        spec("read_power", "Definir potência", "power", "#read_power:{value}",
            params = listOf(int("value", "Potência", 0, 33, "dBm")),
            responses = listOf("#read_power:", "#power:")),
        query("get_session", "Ler sessão", "power", "get_session", "#session:", settleMs = 0),
        spec("session", "Definir sessão", "power", "#session:{value}",
            params = listOf(int("value", "Sessão", 0, 3)), responses = listOf("#session:")),
        spec("set_ant", "Configurar antena", "power", "#set_ant:{ant},{active},{power},{rssi}",
            params = listOf(
                int("ant", "Antena", 1, 16), onOff("active", "Ativa", true),
                int("power", "Potência", 0, 33, "dBm"),
                ReaderParam("rssi", "RSSI mínimo", ParamType.INT, defaultValue = "-100", min = -127, max = 0,
                    group = "command", required = true)
            ),
            responses = listOf("#ant_configured:")),
        spec("measure_rl", "Medir return loss", "power", "#measure_rl:{ant}[,{freq}]",
            params = listOf(int("ant", "Antena", 1, 16),
                ReaderParam("freq", "Frequência (kHz)", ParamType.INT, min = 800_000, max = 1_000_000, group = "command")),
            responses = listOf("#return_loss:"), timeoutMs = 6_000),
        spec("set_cmd", "Vários ajustes de uma vez", "power", "#set_cmd:{commands}",
            "Subcomandos separados por | e sem # (ex.: session:1|read_power:30|buzzer:on).",
            params = listOf(p("commands", "Subcomandos", required = true)), settleMs = 500),

        // -- Indicadores / saídas ----------------------------------------------------------
        simpleToggle("buzzer", "Buzzer", "indicators", "buzzer", "buzzer"),
        simpleToggle("buzzer_pwm", "Buzzer passivo (PWM)", "indicators", "buzzer_pwm", "buzzer_pwm"),
        simpleNumber("set_buzzer_freq", "Frequência do buzzer", "indicators", "set_buzzer_freq", "buzzer_freq",
            100, 10_000, "Hz"),
        query("get_buzzer_freq", "Ler frequência do buzzer", "indicators", "get_buzzer_freq", "#buzzer_freq:", settleMs = 0),
        simpleNumber("set_indicator_time", "Duração dos indicadores", "indicators", "set_indicator_time",
            "indicator_time", 0, 60_000, "ms"),
        query("get_indicator_time", "Ler duração dos indicadores", "indicators", "get_indicator_time",
            "#indicator_time:", settleMs = 0),
        spec("gpo", "Saída GPO", "indicators", "#gpo:{n},{state}",
            params = listOf(int("n", "Saída", 1, 8), onOff("state", "Ligada")), responses = listOf("#gpo:")),

        // -- Rede ---------------------------------------------------------------------------
        simpleToggle("hotspot", "Hotspot", "network", "hotspot", "hotspot"),
        simpleText("hotspot_name", "Nome do hotspot", "network", "hotspot_name", "hotspot_name"),
        simpleToggle("dhcp", "DHCP da Ethernet", "network", "dhcp", "dhcp"),
        simpleText("static_ip", "IP estático", "network", "static_ip", "static_ip", required = true),
        simpleText("gateway_ip", "Gateway", "network", "gateway_ip", "gateway_ip", required = true),
        simpleText("subnet_mask", "Máscara de sub-rede", "network", "subnet_mask", "subnet_mask", required = true),
        simpleText("wifi_ssid", "Wi-Fi: SSID", "network", "wifi_ssid", "wifi_ssid", required = true),
        simpleText("wifi_password", "Wi-Fi: senha", "network", "wifi_password", "wifi_password",
            required = true, secret = true),
        simpleToggle("webhook", "Webhook", "network", "webhook", "webhook"),
        simpleText("webhook_url", "Webhook: URL", "network", "webhook_url", "webhook_url", required = true),
        simpleNumber("webhook_interval", "Webhook: intervalo", "network", "webhook_interval", "webhook_interval",
            100, 3_600_000, "ms"),

        // -- Aplicação ----------------------------------------------------------------------
        spec("setup_reader", "Reiniciar setup do módulo", "connection", "#setup_reader",
            responses = listOf("#setup_done"), timeoutMs = 15_000)
    )

    fun find(id: String): ReaderCommandSpec? = commands.firstOrNull { it.id == id }
}
