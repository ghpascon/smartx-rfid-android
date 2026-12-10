package com.smartx.rfid.devices.x714

import android.content.Context
import android.util.Log
import com.smartx.rfid.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adaptador do leitor próprio X714, por dois meios físicos com o mesmo protocolo de texto
 * (veja `commands.md`):
 *  - [ConnectionOption.BLUETOOTH]: BLE, Nordic UART Service;
 *  - [ConnectionOption.SERIAL]: UART integrada do coletor (`/dev/tty*`).
 *
 * Conexão: abre o enlace → envia os comandos de setup (derivados de
 * [X714ConnectionParams], com `#setup_reader` por último) → conectado ao receber `#setup_done`.
 * Os parâmetros de conexão (`ConnectionRequest.params`) controlam transporte, tempos e
 * a configuração enviada ao leitor; veja [connectionParams].
 *
 * Leitura:
 *  - Software: `#read:on` / `#read:off` (o estado só muda quando o leitor confirma);
 *  - Gatilho GPI: `#in_1:on/off` (quando `gpi_start` está desligado) → mesma ação.
 *
 * Tags: `#t+@epc|tid|ant|rssi|protect`. Demais comandos: [commands] (catálogo completo).
 */
class X714Reader : IRfidReader {

    override val readerId: String = "X714"
    override val displayName: String = "X714"
    override val isBle: Boolean = true

    private val tag = "X714Reader"

    override val connectionOptions: List<ConnectionOption> = X714ConnectionParams.connectionOptions

    /** Endereço MAC BLE selecionado antes de connect(). Ignorado na conexão serial. */
    override var targetMacAddress: String? = null

    override var logSink: ((String) -> Unit)? = null

    private val _connectionState = MutableStateFlow(ReaderConnectionState.DISCONNECTED)
    override val connectionState: StateFlow<ReaderConnectionState> = _connectionState.asStateFlow()

    private val _tags = MutableSharedFlow<RfidTag>(extraBufferCapacity = 128)
    override val tagFlow: Flow<RfidTag> = _tags.asSharedFlow()

    private val _inventoryState = MutableStateFlow(false)
    override val inventoryStateFlow: StateFlow<Boolean> = _inventoryState.asStateFlow()

    private val commandChannel = X714CommandChannel(
        send = { sendCommand(it) },
        isConnected = { _connectionState.value == ReaderConnectionState.CONNECTED }
    )

    /** Comandos do X714 (catálogo, execução e envio cru), idênticos em BLE e serial. */
    override val commands: ReaderCommands get() = commandChannel

    /**
     * Lê do leitor a configuração atual (`#get_config`: rf_mode, q_value, read_tid, inv_target,
     * scan_time, inv_mask...) e a identificação do módulo (`#get_reader_info`), em chave → valor.
     */
    override suspend fun readDeviceInfo(): Map<String, String> {
        if (_connectionState.value != ReaderConnectionState.CONNECTED) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (id in listOf("get_reader_info", "get_config")) {
            val r = commandChannel.execute(id)
            out += r.fields().filterKeys { it != "cfg" && it != "reader_info" }
            out += r.assignments()
        }
        return out
    }

    // Padrão sem prepareConnection(): BLE com os valores padrão (mesmo setup de sempre).
    @Volatile private var settings: X714Settings = X714Settings.from(
        ConnectionOption.BLUETOOTH,
        ParamValues.EMPTY.withDefaults(X714ConnectionParams.schema(ConnectionOption.BLUETOOTH))
    )

    @Volatile private var transport: X714Transport? = null
    private val assembler = X714LineAssembler()

    @Volatile private var setupDeferred: CompletableDeferred<Boolean>? = null
    @Volatile private var powerDeferred: CompletableDeferred<Int>? = null
    @Volatile private var sessionDeferred: CompletableDeferred<Int>? = null

    private var cachedPower = 20
    private var cachedSession = 1
    @Volatile private var inventoryMode = ReaderConfig.InventoryMode.EPC_TID

    private fun log(msg: String) {
        Log.d(tag, msg)
        logSink?.invoke(msg)
    }

    // ── Parâmetros de conexão ─────────────────────────────────────────────────

    override fun connectionParams(option: ConnectionOption?): List<ReaderParam> =
        X714ConnectionParams.schema(option ?: ConnectionOption.BLUETOOTH, listSerialPorts())

    override fun validateConnection(request: ConnectionRequest): List<String> {
        val option = request.option ?: ConnectionOption.BLUETOOTH
        val errors = ArrayList(super.validateConnection(request))
        if (option.id == ConnectionOption.SERIAL.id) {
            val port = request.params.getString(X714ConnectionParams.SERIAL_PORT)?.trim()
            if (port != null && !X714SerialTransport.isValidPortPath(port)) {
                errors += "Porta serial: use um caminho /dev/<nome>"
            }
        } else if (request.address.isNullOrBlank()) {
            errors += "Endereço Bluetooth do X714 não informado"
        }
        return errors
    }

    override fun prepareConnection(request: ConnectionRequest) {
        val option = request.option ?: ConnectionOption.BLUETOOTH
        targetMacAddress = if (option.id == ConnectionOption.SERIAL.id) null else request.address
        settings = X714Settings.from(option, resolveConnectionParams(request))
    }

    // ── Recepção ──────────────────────────────────────────────────────────────

    private fun processIncoming(text: String) {
        for (raw in assembler.feed(text)) handleLine(raw)
    }

    private fun handleLine(raw: String) {
        val line = X714Protocol.normalize(raw)
        if (line.isEmpty()) return
        log("← $line")

        when {
            line == "#setup_done" -> {
                // false = a conexão já foi encerrada antes deste pacote (race comum em BLE).
                val accepted = setupDeferred?.complete(true) == true
                setupDeferred = null
                if (accepted) {
                    log("✓ setup_done — leitor pronto!")
                    _connectionState.value = ReaderConnectionState.CONNECTED
                } else {
                    Log.w(tag, "#setup_done recebido fora de uma conexão em andamento — ignorado")
                }
            }

            line == "#pong" && !settings.waitSetupDone -> {
                val accepted = setupDeferred?.complete(true) == true
                setupDeferred = null
                if (accepted) _connectionState.value = ReaderConnectionState.CONNECTED
            }

            X714Protocol.isTag(line) -> parseTag(line)

            // Confirmação do leitor: fonte da verdade do estado de leitura.
            line == "#read:on" -> _inventoryState.value = true
            line == "#read:off" -> _inventoryState.value = false

            // Gatilho GPI: atualização otimista (o leitor pode não ecoar #read:on) e comando explícito.
            line == "#in_1:on" -> {
                _inventoryState.value = true
                sendCommand("#read:on")
            }
            line == "#in_1:off" -> {
                _inventoryState.value = false
                sendCommand("#read:off")
            }

            line.startsWith("#ant_power:") || line.startsWith("#power:") || line.startsWith("#read_power:") -> {
                line.substringAfter(':').trim().toIntOrNull()?.let { v ->
                    cachedPower = v
                    powerDeferred?.complete(v)
                    powerDeferred = null
                }
            }

            line.startsWith("#session:") -> {
                line.substringAfter(':').trim().toIntOrNull()?.let { v ->
                    cachedSession = v
                    sessionDeferred?.complete(v)
                    sessionDeferred = null
                }
            }

            else -> {
                if (line.startsWith("#invalid_cmd") || line.startsWith("#error")) {
                    log("AVISO: o leitor recusou um comando: ${raw.trim()}")
                }
            }
        }

        // Tudo que não é tag vai para o canal de comandos (respostas e eventos).
        if (raw.startsWith("#") && !X714Protocol.isTag(line)) commandChannel.onLine(raw)
    }

    /** Linha `#t+@epc|tid|ant|rssi|protect` (já normalizada); EPC/TID em maiúsculas. */
    private fun parseTag(line: String) {
        val parts = line.removePrefix("#t+@").split("|")
        if (parts.size < 4) {
            Log.w(tag, "Formato de tag inesperado: $line")
            return
        }
        val epc = parts[0].trim().uppercase()
        val tid = parts[1].trim().uppercase()
        val antenna = parts[2].trim().toIntOrNull() ?: 1
        val rssi = parts[3].trim()
        if (epc.isBlank()) return
        // EPC e TID chegam na mesma linha. No modo EPC+TID uma linha sem TID é descartada;
        // no modo EPC o TID é ignorado.
        val mode = inventoryMode
        if (!mode.accepts(tid)) return
        _tags.tryEmit(
            RfidTag(epc = epc, rssi = rssi, tid = if (mode.readsTid) tid else "", antenna = antenna)
        )
    }

    // ── Envio ─────────────────────────────────────────────────────────────────

    private fun sendCommand(cmd: String) {
        val t = transport ?: return
        log("→ $cmd")
        t.write("$cmd\n") // \n é adicionado aqui — NUNCA no caller
    }

    // ── Queda do enlace ───────────────────────────────────────────────────────

    private fun handleClosed(reason: String) {
        log("Enlace encerrado: $reason")
        _inventoryState.value = false
        setupDeferred?.complete(false)
        setupDeferred = null
        _connectionState.value = ReaderConnectionState.DISCONNECTED
    }

    // ── IRfidReader ───────────────────────────────────────────────────────────

    override suspend fun connect(context: Context): Boolean = withContext(Dispatchers.IO) {
        val s = settings
        closeTransport()

        val newTransport: X714Transport = when (s.link) {
            X714Link.BLE -> {
                val mac = targetMacAddress
                if (mac.isNullOrBlank()) {
                    log("ERRO: endereço BLE não definido")
                    return@withContext false
                }
                X714BleTransport(context, mac, s.bleMtu, ::log, ::processIncoming, ::handleClosed)
            }

            X714Link.SERIAL -> {
                val usbHost = X714UsbTransport.hasUsbHost(context)
                log("USB host ${if (usbHost) "suportado" else "NÃO suportado"} neste aparelho")
                if (s.serialPort.isNullOrBlank() && usbHost && X714UsbTransport.findDriver(context) != null) {
                    X714UsbTransport(
                        context, s.serialBaud, s.commandIntervalMs,
                        ::log, ::processIncoming, ::handleClosed
                    )
                } else {
                    X714SerialTransport(
                        s.serialPort, s.serialBaud, s.serialConfigure, s.commandIntervalMs,
                        ::log, ::processIncoming, ::handleClosed
                    )
                }
            }
        }

        _connectionState.value = ReaderConnectionState.CONNECTING
        assembler.reset()
        val startMs = System.currentTimeMillis()
        log("Conectando ao X714 por ${if (s.link == X714Link.BLE) "Bluetooth" else "serial"}...")

        val deferred = CompletableDeferred<Boolean>()
        setupDeferred = deferred
        transport = newTransport

        if (!newTransport.open(s.connectTimeoutMs)) {
            failConnect("não foi possível abrir o enlace")
            return@withContext false
        }

        log("Enviando ${s.setupCommands.size} comando(s) de setup...")
        s.setupCommands.forEach { sendCommand(it) }
        log("Setup enfileirado — aguardando ${if (s.waitSetupDone) "#setup_done" else "#pong"}...")

        val ready = withTimeoutOrNull(s.setupTimeoutMs) { deferred.await() } ?: false
        val elapsed = System.currentTimeMillis() - startMs
        Log.i(tag, "X714.connect ready=$ready elapsed=${elapsed}ms")

        if (!ready) {
            failConnect("sem resposta do leitor em ${elapsed}ms. Verifique se está ligado e conectado.")
        }
        ready
    }

    private suspend fun failConnect(reason: String) {
        log("ERRO: $reason")
        setupDeferred = null
        closeTransport()
        _connectionState.value = ReaderConnectionState.ERROR
    }

    private suspend fun closeTransport() {
        val t = transport ?: return
        transport = null
        try {
            t.close()
        } catch (e: Exception) {
            Log.e(tag, "Erro ao fechar o transporte", e)
        }
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        try {
            if (_inventoryState.value) sendCommand("#read:off") // best-effort, sem aguardar
            setupDeferred?.complete(false)
            setupDeferred = null
            closeTransport()
        } finally {
            _inventoryState.value = false
            _connectionState.value = ReaderConnectionState.DISCONNECTED
        }
        Unit
    }

    override fun startInventory(): Boolean {
        if (transport == null) return false
        sendCommand("#read:on") // o estado é atualizado ao receber #read:on do leitor
        return true
    }

    override fun stopInventory(): Boolean {
        if (transport == null) return false
        sendCommand("#read:off")
        return true
    }

    override fun isInventorying(): Boolean = _inventoryState.value

    override suspend fun applyConfig(config: ReaderConfig): Boolean = withContext(Dispatchers.IO) {
        var ok = true

        val pwr = CompletableDeferred<Int>()
        powerDeferred = pwr
        sendCommand("#read_power:${config.txPower}")
        val power = withTimeoutOrNull(5_000L) { pwr.await() }
        if (power != null) cachedPower = power else { ok = false; powerDeferred = null }

        val ses = CompletableDeferred<Int>()
        sessionDeferred = ses
        sendCommand("#session:${config.session}")
        val session = withTimeoutOrNull(5_000L) { ses.await() }
        if (session != null) cachedSession = session else { ok = false; sessionDeferred = null }

        Log.i(tag, "applyConfig ok=$ok power=$cachedPower session=$cachedSession")
        inventoryMode = config.inventoryMode
        ok
    }

    override suspend fun readConfig(): ReaderConfig = withContext(Dispatchers.IO) {
        val pwr = CompletableDeferred<Int>()
        powerDeferred = pwr
        sendCommand("#get_power") // responde #ANT_POWER:x (firmwares antigos: #POWER:x)
        val power = withTimeoutOrNull(5_000L) { pwr.await() } ?: cachedPower
        powerDeferred = null

        val ses = CompletableDeferred<Int>()
        sessionDeferred = ses
        sendCommand("#get_session")
        val session = withTimeoutOrNull(5_000L) { ses.await() } ?: cachedSession
        sessionDeferred = null

        Log.i(tag, "readConfig power=$power session=$session")
        ReaderConfig(txPower = power, session = session, inventoryMode = inventoryMode)
    }

    // O X714 não tem gatilho físico mapeado no app (usa GPI interno via #in_1)
    override fun onTriggerPressed(): Boolean = false
    override fun onTriggerReleased(): Boolean = false

    // ── Extras ────────────────────────────────────────────────────────────────

    /** Informações do leitor (`#get_info`): name, bt_mac, eth_mac, ip, version, power. Vazio se falhar. */
    suspend fun readInfo(): Map<String, String> =
        commandChannel.execute("get_info").fields()

    companion object {
        /** Portas seriais candidatas do aparelho (`/dev/ttyACM*`, `ttyUSB*`, `ttyS*`...). */
        fun listSerialPorts(): List<String> = X714SerialTransport.listPorts()
    }
}
