package com.smartx.rfid.core

/**
 * Forma de conexão oferecida por um leitor.
 *
 * @property id identificador estável (ex.: "bluetooth")
 * @property label texto para exibir ao usuário
 * @property requiresDevice true se o usuário precisa escolher um dispositivo (ex.: scan BLE)
 */
data class ConnectionOption(
    val id: String,
    val label: String,
    val requiresDevice: Boolean = false
) {
    companion object {
        /** Leitor embutido no próprio coletor (sem escolha de dispositivo). */
        val INTEGRATED = ConnectionOption("integrated", "Integrado")

        /** Leitor externo via Bluetooth (exige escolher um dispositivo). */
        val BLUETOOTH = ConnectionOption("bluetooth", "Bluetooth", requiresDevice = true)

        /** Leitor via porta serial/USB do coletor. */
        val SERIAL = ConnectionOption("serial", "Serial")

        /** Leitor RFID Zebra conectado diretamente por USB host (ex.: RFD40). */
        val USB = ConnectionOption("usb", "USB")

        /** Opções conhecidas pela biblioteca. */
        val ALL: List<ConnectionOption> = listOf(INTEGRATED, BLUETOOTH, SERIAL, USB)

        /** Procura uma opção conhecida pelo [id] (ex.: ao restaurar uma conexão salva). */
        fun fromId(id: String?): ConnectionOption? = ALL.firstOrNull { it.id == id }
    }
}

/**
 * Tudo o que o app informa para conectar.
 *
 * @property option opção escolhida (null = padrão do leitor, a primeira de `connectionOptions`)
 * @property address endereço do dispositivo (MAC BLE), quando a opção exige
 * @property params parâmetros específicos do leitor, descritos por [IRfidReader.connectionParams].
 *                  Chaves ausentes usam o padrão do leitor
 * @property initialConfig configuração aplicada logo após conectar (null = mantém a do leitor)
 * @property maxAttempts tentativas de conexão (null = padrão do `ReaderManager.connect`)
 * @property retryDelayMs espera entre as tentativas (null = padrão do `ReaderManager.connect`)
 */
data class ConnectionRequest(
    val option: ConnectionOption? = null,
    val address: String? = null,
    val params: ParamValues = ParamValues.EMPTY,
    val initialConfig: ReaderConfig? = null,
    val maxAttempts: Int? = null,
    val retryDelayMs: Long? = null
) {

    /** Cópia com um parâmetro definido. */
    fun withParam(key: String, value: Any?): ConnectionRequest = copy(params = params.with(key, value))

    /** Cópia com vários parâmetros definidos. */
    fun withParams(values: Map<String, Any?>): ConnectionRequest = copy(params = params.withAll(values))

    /**
     * Converte para um mapa de textos, simples de salvar (SharedPreferences, DataStore, JSON).
     * Restaure com [fromMap]. Contém senhas informadas em [params]: proteja o armazenamento.
     */
    fun toMap(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        option?.let { out[KEY_OPTION] = it.id }
        address?.let { out[KEY_ADDRESS] = it }
        maxAttempts?.let { out[KEY_ATTEMPTS] = it.toString() }
        retryDelayMs?.let { out[KEY_RETRY_DELAY] = it.toString() }
        initialConfig?.let {
            out["$CONFIG_PREFIX.tx_power"] = it.txPower.toString()
            out["$CONFIG_PREFIX.session"] = it.session.toString()
            out["$CONFIG_PREFIX.rssi_filter"] = it.rssiFilter.toString()
            out["$CONFIG_PREFIX.inventory_mode"] = it.inventoryMode.name
            out["$CONFIG_PREFIX.region"] = it.region.toString()
        }
        params.toMap().forEach { (k, v) -> out["$PARAM_PREFIX.$k"] = v }
        return out
    }

    companion object {
        private const val KEY_OPTION = "option"
        private const val KEY_ADDRESS = "address"
        private const val KEY_ATTEMPTS = "max_attempts"
        private const val KEY_RETRY_DELAY = "retry_delay_ms"
        private const val CONFIG_PREFIX = "config"
        private const val PARAM_PREFIX = "param"

        /** Atalho: `ConnectionRequest.of(ConnectionOption.SERIAL, null, "serial_baud" to 115200)`. */
        fun of(
            option: ConnectionOption? = null,
            address: String? = null,
            vararg params: Pair<String, Any?>
        ): ConnectionRequest = ConnectionRequest(option, address, ParamValues.of(*params))

        /**
         * Reconstrói um pedido salvo com [toMap]. [options] são as opções do leitor
         * (`reader.connectionOptions`), usadas para recuperar a opção pelo id.
         */
        fun fromMap(
            map: Map<String, String>,
            options: List<ConnectionOption> = ConnectionOption.ALL
        ): ConnectionRequest {
            val option = map[KEY_OPTION]?.let { id ->
                options.firstOrNull { it.id == id } ?: ConnectionOption.fromId(id)
            }
            val hasConfig = map.keys.any { it.startsWith("$CONFIG_PREFIX.") }
            val defaults = ReaderConfig()
            val config = if (!hasConfig) null else ReaderConfig(
                txPower = map["$CONFIG_PREFIX.tx_power"]?.toIntOrNull() ?: defaults.txPower,
                session = map["$CONFIG_PREFIX.session"]?.toIntOrNull() ?: defaults.session,
                rssiFilter = map["$CONFIG_PREFIX.rssi_filter"]?.toIntOrNull() ?: defaults.rssiFilter,
                inventoryMode = map["$CONFIG_PREFIX.inventory_mode"]
                    ?.let { name -> ReaderConfig.InventoryMode.values().firstOrNull { it.name == name } }
                    ?: defaults.inventoryMode,
                region = map["$CONFIG_PREFIX.region"]?.toIntOrNull() ?: defaults.region
            )
            val params = map.filterKeys { it.startsWith("$PARAM_PREFIX.") }
                .mapKeys { it.key.removePrefix("$PARAM_PREFIX.") }
            return ConnectionRequest(
                option = option,
                address = map[KEY_ADDRESS],
                params = ParamValues.from(params),
                initialConfig = config,
                maxAttempts = map[KEY_ATTEMPTS]?.toIntOrNull(),
                retryDelayMs = map[KEY_RETRY_DELAY]?.toLongOrNull()
            )
        }
    }
}

/**
 * Descrição completa de uma forma de conexão: a opção e os parâmetros que ela aceita.
 * Permite ao app montar a tela de conexão de QUALQUER leitor sem conhecê-lo.
 */
data class ConnectionSchema(
    val readerId: String,
    val option: ConnectionOption,
    val params: List<ReaderParam>
) {
    /** Pedido pronto com os valores padrão do leitor para esta opção. */
    fun defaultRequest(address: String? = null): ConnectionRequest = ConnectionRequest(
        option = option,
        address = address,
        params = ParamValues.EMPTY.withDefaults(params)
    )

    /** Parâmetros agrupados por [ReaderParam.group], na ordem de declaração. */
    fun groups(): Map<String, List<ReaderParam>> = params.groupBy { it.group }
}

/** Um [ConnectionSchema] por forma de conexão do leitor. */
fun IRfidReader.connectionSchemas(): List<ConnectionSchema> =
    connectionOptions.map { ConnectionSchema(readerId, it, connectionParams(it)) }

/** Schema de uma opção específica (null = a opção padrão do leitor). */
fun IRfidReader.connectionSchema(option: ConnectionOption? = null): ConnectionSchema {
    val chosen = option ?: connectionOptions.first()
    return ConnectionSchema(readerId, chosen, connectionParams(chosen))
}
