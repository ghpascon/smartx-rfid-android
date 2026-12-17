package com.smartx.rfid.devices.r6

import android.content.Context
import android.util.Log
import com.rscja.deviceapi.RFIDWithUHFBLE
import com.rscja.deviceapi.entity.UHFTAGInfo
import com.rscja.deviceapi.interfaces.ConnectionStatus
import com.rscja.deviceapi.interfaces.ConnectionStatusCallback
import com.rscja.deviceapi.interfaces.IUHFInventoryCallback
import com.rscja.deviceapi.interfaces.KeyEventCallback
import com.smartx.rfid.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Adaptador para o leitor Chainway R6 (UHF Bluetooth LE).
 * SDK: com.rscja.deviceapi (RFIDWithUHFBLE), o mesmo AAR `chainway-deviceapi` do C72/P80.
 *
 * Fluxo: connect(MAC) → applyConfig() → startInventory() → (tags via tagFlow) → stopInventory() → disconnect()
 *
 * Particularidades (validadas contra o demo oficial `R6/uhf-ble-demo`):
 *  - `RFIDWithUHFBLE.connect(mac, callback)` é assíncrono; o mesmo callback recebe depois as quedas.
 *  - O RSSI só vem nas tags se `setSupportRssi(true)` for chamado após conectar.
 *  - Potência em dBm inteiros de 1 a 30; região é o código bruto do SDK (ex.: 0x3C = Brasil).
 *  - O gatilho chega por `KeyEventCallback` do SDK (não por KeyEvent do Android): keycode 3 = gatilho
 *    pressionado (segurar para ler), keycode 4 = gatilho solto, keycode 1 = botão de alternância.
 */
class R6Reader : IRfidReader {

    companion object {
        const val READER_ID = "R6"

        /** Potência mínima/máxima aceita pelo módulo (dBm). */
        const val MIN_POWER_DBM = 1
        const val MAX_POWER_DBM = 30

        /** Códigos de região do SDK (`setFrequencyMode`). */
        const val REGION_CHINA_1 = 0x01
        const val REGION_CHINA_2 = 0x02
        const val REGION_EUROPE = 0x04
        const val REGION_USA = 0x08
        const val REGION_KOREA = 0x16
        const val REGION_JAPAN = 0x32
        const val REGION_SOUTH_AFRICA = 0x33
        const val REGION_TAIWAN = 0x34
        const val REGION_VIETNAM = 0x35
        const val REGION_PERU = 0x36
        const val REGION_RUSSIA = 0x37
        const val REGION_MALAYSIA = 0x3B
        const val REGION_BRAZIL = 0x3C
        const val REGION_MOROCCO = 0x80

        /** Regiões que o demo oficial do R6 oferece; qualquer outro valor é rejeitado. */
        val SUPPORTED_REGIONS: Set<Int> = setOf(
            REGION_CHINA_1, REGION_CHINA_2, REGION_EUROPE, REGION_USA, REGION_KOREA, REGION_JAPAN,
            REGION_SOUTH_AFRICA, REGION_TAIWAN, REGION_VIETNAM, REGION_PERU, REGION_RUSSIA,
            REGION_MALAYSIA, REGION_BRAZIL, REGION_MOROCCO
        )

        /** Keycodes do `KeyEventCallback` do SDK. */
        const val KEY_TOGGLE = 1
        const val KEY_TRIGGER_DOWN = 3
        const val KEY_TRIGGER_UP = 4

        /** Tempo para o módulo assentar depois de CONNECTED (o demo oficial espera 500 ms). */
        private const val SETTLE_DELAY_MS = 500L
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 15_000L
        private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

        /**
         * Devolve só o EPC. O R6 envia o EPC sem PC; o SDK então lê os 2 primeiros bytes do EPC como
         * "PC" (ex.: pc='E280') e devolve o resto preenchido com zeros até o tamanho que esse falso PC
         * indica (ex.: pc='E280' epc='11700000020C2077D304000...0'). Nesse caso o EPC real é pc + epc sem
         * o preenchimento: E28011700000020C2077D304.
         *
         * Regras:
         *  - epc sem preenchimento de zeros no fim: PC válido; mantém só o EPC (sem PC e sem excesso);
         *  - epc com preenchimento: junta pc + epc, descarta os zeros finais e arredonda para palavras
         *    de 16 bits, com mínimo de 96 bits (24 caracteres hex, o tamanho do EPC padrão).
         */
        fun normalizeEpc(rawEpc: String?, rawPc: String?): String {
            var epc = rawEpc?.trim()?.uppercase().orEmpty()
            val pc = rawPc?.trim()?.uppercase().orEmpty()
            if (epc.isEmpty()) return epc

            if (epc.endsWith(PADDING)) {
                val combined = pc + epc
                val lastNonZero = combined.indexOfLast { it != '0' }
                if (lastNonZero < 0) return ""
                val wordAligned = (lastNonZero + 1 + 3) / 4 * 4
                return combined.take(maxOf(MIN_EPC_HEX_LENGTH, wordAligned))
            }

            val words = pc.takeIf { it.length >= 4 }?.substring(0, 2)?.toIntOrNull(16)?.shr(3) ?: 0
            val expected = words * 4
            if (expected == 0) return epc
            if (epc.length > expected && epc.startsWith(pc.take(4))) epc = epc.drop(4)
            return if (epc.length > expected) epc.take(expected) else epc
        }

        private const val PADDING = "00000000"
        private const val MIN_EPC_HEX_LENGTH = 24

        /** Normaliza um valor de potência para a faixa aceita pelo R6. */
        fun clampPower(dbm: Int): Int = dbm.coerceIn(MIN_POWER_DBM, MAX_POWER_DBM)
    }

    override val readerId: String = READER_ID
    override val displayName: String = "Chainway R6"
    override val isBle: Boolean = true

    private val TAG = "R6Reader"

    /** Endereço MAC BLE do R6 selecionado pelo usuário. */
    override var targetMacAddress: String? = null

    override var logSink: ((String) -> Unit)? = null

    @Volatile private var triggerEventListener: ((Boolean) -> Unit)? = null

    override fun setTriggerEventListener(listener: ((pressed: Boolean) -> Unit)?) {
        triggerEventListener = listener
    }

    @Volatile private var connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS

    override fun connectionParams(option: ConnectionOption?): List<ReaderParam> =
        listOf(ReaderParam.connectTimeout(DEFAULT_CONNECT_TIMEOUT_MS))

    override fun validateConnection(request: ConnectionRequest): List<String> {
        val problems = super.validateConnection(request).toMutableList()
        val address = request.address
        if (address.isNullOrBlank()) {
            problems += "Selecione o R6 (endereço Bluetooth obrigatório)"
        } else if (!MAC_REGEX.matches(address.trim())) {
            problems += "Endereço Bluetooth inválido: $address"
        }
        return problems
    }

    override fun prepareConnection(request: ConnectionRequest) {
        targetMacAddress = request.address?.trim()?.uppercase()
        connectTimeoutMs = resolveConnectionParams(request)
            .getLong(ReaderParam.KEY_CONNECT_TIMEOUT_MS, DEFAULT_CONNECT_TIMEOUT_MS)
    }

    private val _connectionState = MutableStateFlow(ReaderConnectionState.DISCONNECTED)
    override val connectionState: StateFlow<ReaderConnectionState> = _connectionState.asStateFlow()

    private val _inventoryState = MutableStateFlow(false)
    override val inventoryStateFlow: StateFlow<Boolean> = _inventoryState.asStateFlow()

    private val _tagChannel = MutableSharedFlow<RfidTag>(extraBufferCapacity = 128)
    override val tagFlow: Flow<RfidTag> = _tagChannel.asSharedFlow()

    @Volatile private var rfid: RFIDWithUHFBLE? = null
    /** O R6 trabalha sempre em modo somente EPC (EPC+TID não é estável neste módulo). */
    @Volatile private var inventoryMode = ReaderConfig.InventoryMode.EPC_ONLY
    @Volatile private var lastPower = MAX_POWER_DBM

    /** Completa quando o SDK informa CONNECTED/DISCONNECTED durante connect(). */
    @Volatile private var connectDeferred: CompletableDeferred<Boolean>? = null

    /** true entre o keycode 3 (gatilho pressionado) e o keycode 4 (gatilho solto). */
    @Volatile private var triggerHeld = false

    private fun log(msg: String) {
        Log.d(TAG, msg)
        logSink?.invoke(msg)
    }

    private val statusCallback = ConnectionStatusCallback<Any> { status, _ ->
        Log.i(TAG, "Status BLE: $status")
        when (status) {
            ConnectionStatus.CONNECTED -> connectDeferred?.complete(true)
            ConnectionStatus.DISCONNECTED -> {
                val pending = connectDeferred
                if (pending != null && !pending.isCompleted) {
                    pending.complete(false)
                } else if (_connectionState.value == ReaderConnectionState.CONNECTED) {
                    // Queda depois de conectado (fora de alcance, desligado): o manager reconecta.
                    triggerHeld = false
                    _inventoryState.value = false
                    _connectionState.value = ReaderConnectionState.DISCONNECTED
                }
            }
            else -> Unit
        }
    }

    private val inventoryCallback = IUHFInventoryCallback { info -> publishTag(info) }

    private val keyCallback = object : KeyEventCallback {
        override fun onKeyDown(keycode: Int) = handleKeyDown(keycode)
        override fun onKeyUp(keycode: Int) = handleKeyUp(keycode)
    }

    override suspend fun connect(context: Context): Boolean = withContext(Dispatchers.IO) {
        val address = targetMacAddress
        if (address.isNullOrBlank() || !MAC_REGEX.matches(address)) {
            log("R6: endereço Bluetooth ausente ou inválido")
            _connectionState.value = ReaderConnectionState.ERROR
            return@withContext false
        }
        _connectionState.value = ReaderConnectionState.CONNECTING
        val deferred = CompletableDeferred<Boolean>()
        connectDeferred = deferred
        try {
            // Sessão anterior (queda/reconexão): libera o SDK antes de inicializar de novo.
            rfid?.let { runCatching { it.free() } }
            val instance = RFIDWithUHFBLE.getInstance()
            if (!instance.init(context.applicationContext)) {
                log("R6: falha ao inicializar o SDK (init)")
                _connectionState.value = ReaderConnectionState.ERROR
                return@withContext false
            }
            rfid = instance

            log("R6: conectando em $address...")
            instance.connect(address, statusCallback)

            val connected = withTimeoutOrNull(connectTimeoutMs) { deferred.await() } ?: false
            if (!connected) {
                log("R6: não conectou (timeout ou recusado)")
                runCatching { instance.disconnect() }
                _connectionState.value = ReaderConnectionState.ERROR
                return@withContext false
            }

            // O módulo precisa de um instante antes de aceitar comandos.
            delay(SETTLE_DELAY_MS)
            if (instance.getConnectStatus() != ConnectionStatus.CONNECTED) {
                log("R6: conexão caiu durante a inicialização")
                _connectionState.value = ReaderConnectionState.ERROR
                return@withContext false
            }

            // Sem isto o SDK não devolve o RSSI nas tags.
            instance.setSupportRssi(true)
            if (!instance.setEPCMode()) log("R6: falha ao ajustar modo EPC")
            instance.setInventoryCallback(inventoryCallback)
            instance.setKeyEventCallback(keyCallback)
            _connectionState.value = ReaderConnectionState.CONNECTED
            log("R6: conectado")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Falha ao conectar R6", e)
            log("R6: erro ao conectar: ${e.message}")
            runCatching { rfid?.disconnect() }
            _connectionState.value = ReaderConnectionState.ERROR
            false
        } finally {
            connectDeferred = null
        }
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        try {
            if (_inventoryState.value) stopInventory()
            rfid?.let {
                it.setKeyEventCallback(null)
                it.setInventoryCallback(null)
                it.disconnect()
                it.free()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao desconectar R6", e)
        }
        rfid = null
        triggerHeld = false
        _inventoryState.value = false
        _connectionState.value = ReaderConnectionState.DISCONNECTED
        Unit
    }

    private var rawTagCount = 0

    private fun publishTag(info: UHFTAGInfo) {
        if (rawTagCount < 3) {
            rawTagCount++
            log(
                "R6: tag bruta pc='${info.getPc()}' epc='${info.getEPC()}' " +
                    "tid='${info.getTid()}' rssi='${info.getRssi()}'"
            )
        }
        val epc = normalizeEpc(info.getEPC(), info.getPc())
        if (epc.isEmpty()) return
        _tagChannel.tryEmit(RfidTag(epc = epc, rssi = info.getRssi().orEmpty().trim()))
    }

    @Synchronized
    override fun startInventory(): Boolean {
        val r = rfid ?: return false
        if (_connectionState.value != ReaderConnectionState.CONNECTED) return false
        if (_inventoryState.value) return true
        // O SDK só entrega tags ao callback registrado; registra de novo a cada início.
        r.setInventoryCallback(inventoryCallback)
        rawTagCount = 0
        val ok = r.startInventoryTag() || r.isInventorying()
        if (ok) {
            _inventoryState.value = true
            log("R6: inventário iniciado (modo=$inventoryMode)")
        } else {
            log("R6: startInventoryTag falhou")
        }
        return ok
    }

    @Synchronized
    override fun stopInventory(): Boolean {
        val r = rfid ?: return false
        val ok = r.stopInventory()
        if (ok) {
            _inventoryState.value = false
            log("R6: inventário parado")
        } else {
            log("R6: stopInventory falhou")
        }
        return ok
    }

    override fun isInventorying() = _inventoryState.value

    override suspend fun applyConfig(config: ReaderConfig): Boolean = withContext(Dispatchers.IO) {
        val r = rfid ?: return@withContext false
        if (_connectionState.value != ReaderConnectionState.CONNECTED) return@withContext false

        // O módulo só aceita configuração com o inventário parado.
        val wasInventorying = _inventoryState.value
        if (wasInventorying) stopInventory()

        var success = true
        fun step(name: String, block: () -> Boolean) {
            val ok = try { block() } catch (e: Exception) { Log.e(TAG, "applyConfig $name", e); false }
            if (!ok) {
                log("R6: falha ao aplicar $name")
                success = false
            }
        }

        val power = clampPower(config.txPower)
        step("potência ($power dBm)") { r.setPower(power).also { if (it) lastPower = power } }

        // Região: só altera se explicitamente configurada (>= 0) e conhecida pelo R6.
        if (config.region >= 0) {
            step("região (${config.region})") {
                config.region in SUPPORTED_REGIONS && r.setFrequencyMode(config.region)
            }
        }

        // Sempre somente EPC, qualquer que seja o modo pedido.
        step("modo de inventário (EPC)") { r.setEPCMode() }

        step("session (${config.session})") {
            val gen2 = r.getGen2()
            if (gen2 == null) {
                false
            } else {
                gen2.setQuerySession(config.session.coerceIn(0, 3))
                r.setGen2(gen2)
            }
        }

        if (wasInventorying) startInventory()
        success
    }

    override suspend fun readConfig(): ReaderConfig = withContext(Dispatchers.IO) {
        val r = rfid ?: return@withContext ReaderConfig()
        if (_connectionState.value != ReaderConnectionState.CONNECTED) return@withContext ReaderConfig()
        try {
            val power = r.getPower().takeIf { it in MIN_POWER_DBM..MAX_POWER_DBM } ?: lastPower
            val session = r.getGen2()?.getQuerySession()?.takeIf { it in 0..3 } ?: 1
            val region = r.getFrequencyMode().takeIf { it in SUPPORTED_REGIONS } ?: -1
            ReaderConfig(txPower = power, session = session, inventoryMode = inventoryMode, region = region)
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao ler configuração do R6", e)
            ReaderConfig(txPower = lastPower, inventoryMode = inventoryMode)
        }
    }

    override suspend fun readDeviceInfo(): Map<String, String> = withContext(Dispatchers.IO) {
        val r = rfid ?: return@withContext emptyMap()
        // Consultas ao módulo durante o inventário competem com a leitura.
        if (_connectionState.value != ReaderConnectionState.CONNECTED || _inventoryState.value) {
            return@withContext emptyMap()
        }
        val out = LinkedHashMap<String, String>()
        runCatching { r.getBattery() }.getOrNull()?.takeIf { it >= 0 }?.let { out["battery_percent"] = it.toString() }
        runCatching { r.getTemperature() }.getOrNull()?.let { out["temperature_c"] = it.toString() }
        runCatching { r.getVersion() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { out["uhf_version"] = it }
        runCatching { r.getSTM32Version() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { out["stm32_version"] = it }
        runCatching { r.getEx10SDKFirmware() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { out["ex10_firmware"] = it }
        runCatching { r.getBluetoothVersion() }.getOrNull()?.forEach { (k, v) -> if (!v.isNullOrBlank()) out["bt_$k"] = v }
        out
    }

    // -------------------------------------------------------------------------
    // Gatilho
    // -------------------------------------------------------------------------

    /**
     * Os comandos de inventário são síncronos (várias consultas BLE) e o callback do SDK chega na
     * thread principal; por isso o gatilho é processado numa thread própria, em ordem.
     */
    internal var triggerExecutor: Executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "R6-trigger").apply { isDaemon = true }
    }

    private fun dispatchTrigger(pressed: Boolean) {
        triggerExecutor.execute {
            try {
                val listener = triggerEventListener
                if (listener != null) {
                    listener.invoke(pressed)
                } else if (pressed) {
                    onTriggerPressed()
                } else {
                    onTriggerReleased()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Erro no gatilho", e)
            }
        }
    }

    /**
     * Gatilho segurado: qualquer tecla que não seja o keycode 4 do SDK (solto) é "pressionado";
     * o keycode 4 é "solto". O keycode bruto vai para o log para diagnóstico.
     */
    internal fun handleKeyDown(keycode: Int) {
        log("R6: SDK onKeyDown(keycode=$keycode) ${keyContext()}")
        if (_connectionState.value != ReaderConnectionState.CONNECTED) return
        if (keycode == KEY_TRIGGER_UP) return
        if (sawKeyUp) {
            // Firmware que informa a soltura: gatilho segurado.
            if (triggerHeld) return // repetição do mesmo aperto
            triggerHeld = true
            dispatchTrigger(true)
        } else {
            // Ainda não chegou nenhuma soltura: segue segurar para ler; se a soltura (keycode 4) vier,
            // para; se o firmware só mandar o aperto, cada aperto alterna a leitura.
            val start = !_inventoryState.value
            triggerHeld = start
            dispatchTrigger(start)
        }
    }

    /** true depois de o firmware enviar a primeira soltura (keycode 4). */
    @Volatile private var sawKeyUp = false

    @Volatile private var lastKeyAtMs = 0L

    /** Contexto para diagnóstico: tempo desde o evento anterior, leitura e se já houve keyUp. */
    private fun keyContext(): String {
        val now = android.os.SystemClock.elapsedRealtime()
        val since = if (lastKeyAtMs == 0L) "primeiro" else "+${now - lastKeyAtMs}ms"
        lastKeyAtMs = now
        return "[$since, leitura=${if (_inventoryState.value) "ligada" else "parada"}, " +
            "keyUp(4) já visto=$sawKeyUp, thread=${Thread.currentThread().name}]"
    }

    internal fun handleKeyUp(keycode: Int) {
        log("R6: SDK onKeyUp(keycode=$keycode) ${keyContext()}")
        if (keycode != KEY_TRIGGER_UP) return
        sawKeyUp = true
        triggerHeld = false
        if (_connectionState.value != ReaderConnectionState.CONNECTED) return
        dispatchTrigger(false)
    }

    override fun onTriggerPressed(): Boolean {
        if (_connectionState.value != ReaderConnectionState.CONNECTED) return false
        if (!_inventoryState.value) startInventory()
        return true
    }

    override fun onTriggerReleased(): Boolean {
        if (_inventoryState.value) stopInventory()
        return true
    }
}
