package com.smartx.rfid.devices.ih25

import android.content.Context
import android.util.Log
import com.honeywell.rfidservice.EventListener
import com.honeywell.rfidservice.RfidManager
import com.honeywell.rfidservice.TriggerMode
import com.honeywell.rfidservice.rfid.AntennaPower
import com.honeywell.rfidservice.rfid.Gen2
import com.honeywell.rfidservice.rfid.OnTagReadListener
import com.honeywell.rfidservice.rfid.RfidReader
import com.honeywell.rfidservice.rfid.TagAdditionData
import com.honeywell.rfidservice.rfid.TagReadData
import com.honeywell.rfidservice.rfid.TagReadOption
import com.smartx.rfid.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adaptador para o leitor Honeywell IH25.
 * SDK: com.honeywell.rfidservice (RfidManager + RfidReader)
 *
 * Fluxo:
 *  1. connect() → manager.connect(null) → onDeviceConnected → manager.createReader()
 *  2. onReaderCreated(success, reader) → reader pronto, setOnTagReadListener configurado
 *  3. onRfidTriggered(pressed) → dispara startInventory / stopInventory automático
 *  4. disconnect() → reader.release() + manager.disconnect()
 */
class IH25Reader : IRfidReader {

    override val readerId: String = "IH25"
    override val displayName: String = "Honeywell IH25"
    override val isBle: Boolean = true

    @Volatile private var triggerEventListener: ((Boolean) -> Unit)? = null

    override fun setTriggerEventListener(listener: ((pressed: Boolean) -> Unit)?) {
        triggerEventListener = listener
    }

    @Volatile private var connectTimeoutMs = 20_000L

    override fun connectionParams(option: ConnectionOption?): List<ReaderParam> =
        listOf(ReaderParam.connectTimeout(20_000L))

    override fun prepareConnection(request: ConnectionRequest) {
        targetMacAddress = request.address
        connectTimeoutMs = resolveConnectionParams(request).getLong(ReaderParam.KEY_CONNECT_TIMEOUT_MS, 20_000L)
    }

    private val TAG = "IH25Reader"

    /** Endereço MAC BLE do dispositivo selecionado pelo usuário */
    override var targetMacAddress: String? = null

    private val _connectionState = MutableStateFlow(ReaderConnectionState.DISCONNECTED)
    override val connectionState: StateFlow<ReaderConnectionState> = _connectionState.asStateFlow()

    private var rfidManager: RfidManager? = null
    private var rfidReader: RfidReader? = null
    private var _isInventorying = false
    // Timestamp para instrumentação de conexão (ms)
    private var connectStartMs: Long = 0L

    /** Completa quando onReaderCreated dispara; permite suspender connect() até o leitor estar pronto. */
    private var connectionDeferred: CompletableDeferred<Boolean>? = null

    private val _tagChannel = MutableSharedFlow<RfidTag>(extraBufferCapacity = 64)
    override val tagFlow: Flow<RfidTag> = _tagChannel.asSharedFlow()

    @Volatile private var inventoryMode = ReaderConfig.InventoryMode.EPC_TID

    private val tagReadListener = OnTagReadListener { data: Array<TagReadData> ->
        val mode = inventoryMode
        data.forEach { tagData ->
            val epc = tagData.getEpcHexStr() ?: ""
            if (epc.isBlank()) return@forEach

            // No modo EPC+TID o SDK anexa o banco TID na própria leitura do EPC;
            // sem TID, a tag é descartada (não há leitura posterior do TID).
            val tidBytes = tagData.getAdditionData()
            val tid = if (mode.readsTid && tidBytes != null && tidBytes.isNotEmpty()) {
                tidBytes.joinToString("") { "%02X".format(it) }
            } else ""
            if (!mode.accepts(tid)) return@forEach

            _tagChannel.tryEmit(RfidTag(epc = epc, rssi = tagData.getRssi().toString(), tid = tid))
        }
    }

    private val eventListener = object : EventListener {
        override fun onDeviceConnected(device: Any) {
            val now = System.currentTimeMillis()
            Log.i(TAG, "IH25 dispositivo conectado t=%d".format(now))
            if (connectStartMs != 0L) Log.d(TAG, "IH25 delta desde connect=%d ms".format(now - connectStartMs))
            _connectionState.value = ReaderConnectionState.CONNECTING
            // Dispositivo conectado — solicita criação do leitor RFID
            rfidManager?.createReader()
        }

        override fun onDeviceDisconnected(device: Any) {
            Log.i(TAG, "IH25 dispositivo desconectado")
            rfidReader = null
            _isInventorying = false
            _connectionState.value = ReaderConnectionState.DISCONNECTED
        }

        override fun onReaderCreated(success: Boolean, reader: RfidReader) {
            if (success) {
                val now = System.currentTimeMillis()
                Log.i(TAG, "IH25 reader criado com sucesso t=%d".format(now))
                if (connectStartMs != 0L) Log.d(TAG, "IH25 readerCreated delta since connect=%d ms".format(now - connectStartMs))
                rfidReader = reader
                reader.setOnTagReadListener(tagReadListener)
                rfidManager?.setTriggerMode(TriggerMode.RFID)
                _connectionState.value = ReaderConnectionState.CONNECTED
            } else {
                Log.e(TAG, "IH25 falha ao criar reader")
                _connectionState.value = ReaderConnectionState.ERROR
            }
            // Desbloqueia connect() que está aguardando
            connectionDeferred?.complete(success)
            connectionDeferred = null
        }

        override fun onRfidTriggered(pressed: Boolean) {
            val listener = triggerEventListener
            if (listener != null) {
                listener.invoke(pressed)
            } else if (pressed) {
                onTriggerPressed()
            } else {
                onTriggerReleased()
            }
        }

        override fun onTriggerModeSwitched(mode: TriggerMode) {
            Log.d(TAG, "Modo de gatilho alterado: $mode")
        }
    }

    override suspend fun connect(context: Context): Boolean = withContext(Dispatchers.IO) {
        _connectionState.value = ReaderConnectionState.CONNECTING
        return@withContext try {
            val deferred = CompletableDeferred<Boolean>()
            connectionDeferred = deferred

            // Instrumentação: marca o início da tentativa de conexão
            connectStartMs = System.currentTimeMillis()
            Log.i(TAG, "IH25.connect start t=%d".format(connectStartMs))

            val manager = RfidManager.getInstance(context)
            manager.addEventListener(eventListener)
            val bleStarted = manager.connect(targetMacAddress)
            rfidManager = manager

            val afterConnectCallMs = System.currentTimeMillis()
            Log.d(TAG, "IH25.manager.connect returned=%s t=%d delta=%d".format(bleStarted, afterConnectCallMs, afterConnectCallMs - connectStartMs))

            if (!bleStarted) {
                // BLE nem conseguiu iniciar — falha imediata
                connectionDeferred = null
                _connectionState.value = ReaderConnectionState.ERROR
                return@withContext false
            }

            // Aguarda onReaderCreated (timeout 20s para pareamento BLE + criação do reader)
            val ready = withTimeoutOrNull(connectTimeoutMs) { deferred.await() } ?: false
            if (!ready) {
                Log.e(TAG, "IH25 timeout aguardando reader")
                _connectionState.value = ReaderConnectionState.ERROR
            }
            // Limpa timestamp de conexão após término
            val endMs = System.currentTimeMillis()
            Log.i(TAG, "IH25.connect end ready=%s t=%d total=%d".format(ready, endMs, endMs - connectStartMs))
            connectStartMs = 0L
            ready
        } catch (e: Exception) {
            Log.e(TAG, "Falha ao conectar IH25", e)
            connectionDeferred = null
            _connectionState.value = ReaderConnectionState.ERROR
            connectStartMs = 0L
            false
        }
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        try {
            if (_isInventorying) stopInventory()
            rfidReader?.release()
            rfidManager?.removeEventListener(eventListener)
            rfidManager?.disconnect()
            rfidManager = null
            rfidReader = null
            _connectionState.value = ReaderConnectionState.DISCONNECTED
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao desconectar IH25", e)
        }
        Unit
    }

    override fun startInventory(): Boolean {
        val reader = rfidReader ?: return false
        val option = TagReadOption().apply {
            setData(inventoryMode.readsTid)
            setRssi(true)
        }
        // EPC+TID: read(TID_BANK) devolve EPC e TID na mesma leitura. EPC: read(option) só lê o EPC.
        val ok = if (inventoryMode.readsTid) {
            reader.read(TagAdditionData.TID_BANK, option)
        } else {
            reader.read(option)
        }
        if (ok) _isInventorying = true
        return ok
    }

    override fun stopInventory(): Boolean {
        val reader = rfidReader ?: return false
        val ok = reader.stopRead()
        if (ok) _isInventorying = false
        return ok
    }

    override fun isInventorying() = _isInventorying

    override suspend fun applyConfig(config: ReaderConfig): Boolean = withContext(Dispatchers.IO) {
        val reader = rfidReader ?: return@withContext false
        var success = true
        // O modo de leitura só vale na próxima leitura: reinicia o inventário se já estava rodando.
        val wasInventorying = _isInventorying
        if (wasInventorying) stopInventory()
        try {
            // SDK IH25 usa centidBm (cdBm): 30 dBm → 3000 cdBm
            val cdBm = config.txPower.coerceIn(5, 30) * 100
            val ap = AntennaPower(1, cdBm, cdBm)
            val t0 = System.currentTimeMillis()
            Log.d(TAG, "applyConfig: setAntennaPower start t=%d power=%d".format(t0, config.txPower))
            reader.setAntennaPower(arrayOf(ap))
            val t1 = System.currentTimeMillis()
            Log.d(TAG, "applyConfig: setAntennaPower end t=%d delta=%d".format(t1, t1 - t0))

            val session = when (config.session) {
                0 -> Gen2.Session.Session0
                1 -> Gen2.Session.Session1
                2 -> Gen2.Session.Session2
                else -> Gen2.Session.Session3
            }
            Log.d(TAG, "applyConfig: setSession start t=%d session=%d".format(System.currentTimeMillis(), config.session))
            reader.setSession(session)
            Log.d(TAG, "applyConfig: setSession end t=%d".format(System.currentTimeMillis()))
            inventoryMode = config.inventoryMode
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao aplicar configuração IH25", e)
            success = false
        }
        if (wasInventorying) startInventory()
        success
    }

    override suspend fun readConfig(): ReaderConfig = withContext(Dispatchers.IO) {
        val reader = rfidReader ?: return@withContext ReaderConfig()
        return@withContext try {
            val powers = reader.getAntennaPower()
            // SDK retorna cdBm; converte para dBm dividindo por 100
            val cdBm = powers?.firstOrNull()?.readPower ?: 3000
            val dBm = (cdBm / 100).coerceIn(5, 30)
            val sessionEnum = reader.getSession()
            val sessionInt = when (sessionEnum) {
                Gen2.Session.Session0 -> 0
                Gen2.Session.Session1 -> 1
                Gen2.Session.Session2 -> 2
                Gen2.Session.Session3 -> 3
                else -> 1
            }
            ReaderConfig(txPower = dBm, session = sessionInt, inventoryMode = inventoryMode)
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao ler configuração IH25", e)
            ReaderConfig()
        }
    }

    override fun onTriggerPressed(): Boolean {
        if (_connectionState.value != ReaderConnectionState.CONNECTED) return false
        if (!_isInventorying) startInventory()
        return true
    }

    override fun onTriggerReleased(): Boolean {
        if (_isInventorying) stopInventory()
        return true
    }
}
