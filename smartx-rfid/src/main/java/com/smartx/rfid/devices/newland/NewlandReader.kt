package com.smartx.rfid.devices.newland

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import com.nlscan.uhf.lib.TagInfo
import com.nlscan.uhf.lib.UHFConstants
import com.nlscan.uhf.lib.UHFManager
import com.nlscan.uhf.lib.UHFReader
import com.nlscan.uhf.lib.scanner.ScanSettings
import com.smartx.rfid.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Adaptador para os módulos UHF da Newland (AIDC RFID, SDK v13.1 — `com.nlscan.uhf.lib`).
 *
 * Protocolo (ver vendor-sdks/docs/newland-aidc):
 *  - A conexão é assíncrona: `UHFManager.asyncConnect(path|MAC, pluginType, model, null)` e o
 *    resultado chega por broadcast (`uhf_state`: 1=CONNECTED, 6=CONNECT_FAIL, ...).
 *  - Tags NÃO vêm por callback: o serviço envia o broadcast `nlscan.intent.action.uhf.ACTION_RESULT_EX`
 *    com `tag_info` (Parcelable[] de [TagInfo]). O receiver precisa estar registrado ANTES do inventário.
 *  - Inventário: `startTagInventory()` / `stopTagInventory()`; o estado (4/5) também é notificado por broadcast
 *    e pode mudar sem comando do app (gatilho do coletor PDA ou do leitor BLE, estados 7/8).
 *  - Configuração: `setParam(key, name, value)` / `getParam(key, name, default)`.
 *
 * Conexões:
 *  - INTEGRADO (coletor PDA Newland): porta serial `/dev/ttyS0:921600` ou o caminho lido da configuração
 *    do sistema (`UHFConstants.getDevPathOnNewlandPDA()`).
 *  - BLUETOOTH: leitor externo Newland, endereço MAC escolhido pelo usuário.
 *
 * Gatilho do PDA: chega como KeyEvent (keycode 243) e é repassado via onTriggerPressed/Released.
 */
class NewlandReader : IRfidReader {

    companion object {
        /** Keycode do gatilho UHF nos coletores Newland (demo oficial: `keyCode == 243`). */
        const val TRIGGER_KEY_CODE = 243

        private const val TAG = "NewlandReader"
        private const val DEFAULT_SERIAL_PATH = "/dev/ttyS0:921600"
        private const val CONNECT_TIMEOUT_MS = 30_000L

        // Broadcasts de estado (a variante sem _EX é usada pelo serviço embutido nos PDAs)
        private const val ACTION_STATE_EX = "com.nlscan.intent.action.ACTOIN_UHF_STATE_CHANGE_EX"
        private const val ACTION_STATE = "com.nlscan.intent.action.ACTOIN_UHF_STATE_CHANGE"
        private const val ACTION_TAGS_EX = "nlscan.intent.action.uhf.ACTION_RESULT_EX"

        // uhf_state
        private const val STATE_CONNECTED = 1
        private const val STATE_DISCONNECTED = 2
        private const val STATE_START_INVENTORY = 4
        private const val STATE_STOP_INVENTORY = 5
        private const val STATE_CONNECT_FAIL = 6
        private const val STATE_START_INVENTORY_BLE = 7
        private const val STATE_STOP_INVENTORY_BLE = 8
        private const val STATE_DISCONNECTED_BACKGROUND = 17

        // Parâmetros (key / name)
        private const val K_ANT_POWER = "RF_ANTPOWER"
        private const val N_ANT_POWER = "PARAM_RF_ANTPOWER"
        private const val K_SESSION = "POTL_GEN2_SESSION"
        private const val N_SESSION = "PARAM_POTL_GEN2_SESSION"
        private const val K_REGION = "FREQUENCY_REGION"
        private const val N_REGION = "PARAM_FREQUENCY_REGION"
        private const val K_RSSI = "INV_FIELD_RSSI"
        private const val N_RSSI = "PARAM_INV_FIELD_RSSI"
        private const val K_EMBEDDED = "TAG_EMBEDEDDATA"
        private const val N_EMBEDDED = "PARAM_TAG_EMBEDEDDATA"

        private const val BANK_TID = 2
        private const val TID_BYTES = 12

        /**
         * Regra das teclas físicas do PDA (confirmado no log do ScanProxy do aparelho):
         * - 243 = tecla "back" (gatilho traseiro): inicia/para o RFID e NÃO aciona o barcode;
         * - demais teclas (241/242: principal/esquerda/direita): só barcode, nunca o RFID.
         */
        const val RFID_KEY_CODE = 243

        /** Gatilho UHF do SDK da tecla 243 e a configuração de funções da mesma tecla. */
        private const val RFID_UHF_TRIGGER = "uhf_trigger_mode_black"
        private const val RFID_KEY_FUNCTIONS_SETTING = "keyboard_scan_key_back"
        private const val FUNCTION_UHF_ONLY = "uhf"

        /** Gatilhos UHF das teclas que devem permanecer apenas com o barcode. */
        private val BARCODE_ONLY_UHF_TRIGGERS = listOf(
            "uhf_trigger_mode_main",
            "uhf_trigger_mode_left",
            "uhf_trigger_mode_right"
        )

        /** Bytes → HEX maiúsculo. */
        internal fun toHex(bytes: ByteArray, length: Int = bytes.size): String {
            val n = length.coerceIn(0, bytes.size)
            val sb = StringBuilder(n * 2)
            for (i in 0 until n) sb.append("%02X".format(bytes[i].toInt() and 0xFF))
            return sb.toString()
        }

        /** O SDK Newland pode emitir primeiro um evento EPC sem o dado embutido. */
        internal fun hasEmbeddedTid(value: String?): Boolean = try {
            if (value.isNullOrBlank()) false else {
                val json = JSONObject(value)
                json.optInt("bank") == BANK_TID && json.optInt("bytecnt") > 0
            }
        } catch (_: Exception) {
            false
        }

        /** O módulo pode informar potência em dBm (26) ou centi-dBm (2600); normaliza para dBm. */
        internal fun normalizePower(raw: Int): Int = if (raw >= 100) raw / 100 else raw
    }

    override val readerId: String = "NEWLAND"
    override val displayName: String = "Newland"
    override val isBle: Boolean = false

    override val capabilities = ReaderCapabilities(
        usesKeyEventTrigger = true,
        triggerKeyCodes = setOf(TRIGGER_KEY_CODE)
    )

    override val connectionOptions: List<ConnectionOption> =
        listOf(ConnectionOption.INTEGRATED, ConnectionOption.BLUETOOTH)

    override var targetMacAddress: String? = null

    override var logSink: ((String) -> Unit)? = null

    @Volatile private var connectTimeoutMs = CONNECT_TIMEOUT_MS

    override fun connectionParams(option: ConnectionOption?): List<ReaderParam> =
        listOf(ReaderParam.connectTimeout(CONNECT_TIMEOUT_MS))

    override fun prepareConnection(request: ConnectionRequest) {
        useBluetooth = request.option?.id == ConnectionOption.BLUETOOTH.id
        targetMacAddress = if (useBluetooth) request.address else null
        connectTimeoutMs = resolveConnectionParams(request)
            .getLong(ReaderParam.KEY_CONNECT_TIMEOUT_MS, CONNECT_TIMEOUT_MS)
    }

    private val _connectionState = MutableStateFlow(ReaderConnectionState.DISCONNECTED)
    override val connectionState: StateFlow<ReaderConnectionState> = _connectionState.asStateFlow()

    private val _tagChannel = MutableSharedFlow<RfidTag>(extraBufferCapacity = 128)
    override val tagFlow: Flow<RfidTag> = _tagChannel.asSharedFlow()

    private val _inventoryState = MutableStateFlow(false)
    override val inventoryStateFlow: StateFlow<Boolean> = _inventoryState.asStateFlow()

    @Volatile private var useBluetooth = false
    @Volatile private var manager: UHFManager? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var connectWaiter: CompletableDeferred<Boolean>? = null
    @Volatile private var rssiThreshold: Int = Int.MIN_VALUE
    @Volatile private var requireTidInInventory = true
    @Volatile private var missingTidReportLogged = false
    private var receiversRegistered = false

    /** Estado original de cada gatilho UHF do sistema, restaurado ao desconectar. */
    private val savedTriggers = LinkedHashMap<String, Boolean>()

    /** Funções originais ("scan,uhf") da tecla 243, restauradas ao desconectar. */
    private var savedKeyFunctions: String? = null

    private fun log(msg: String) {
        Log.d(TAG, msg)
        logSink?.invoke(msg)
    }

    // ── Receivers ─────────────────────────────────────────────────────────────

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val state = intent?.getIntExtra(UHFManager.EXTRA_UHF_STATE, -1) ?: return
            onUhfState(state)
        }
    }

    private val tagReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent != null) handleTags(intent)
        }
    }

    private fun onUhfState(state: Int) {
        log("uhf_state=$state")
        when (state) {
            STATE_CONNECTED -> {
                _connectionState.value = ReaderConnectionState.CONNECTED
                connectWaiter?.complete(true)
            }
            STATE_CONNECT_FAIL -> {
                connectWaiter?.complete(false)
            }
            STATE_DISCONNECTED, STATE_DISCONNECTED_BACKGROUND -> {
                _inventoryState.value = false
                if (connectWaiter?.isActive == true) {
                    // ainda conectando: o resultado final virá como CONNECTED ou CONNECT_FAIL
                    return
                }
                if (_connectionState.value == ReaderConnectionState.CONNECTED) {
                    _connectionState.value = ReaderConnectionState.DISCONNECTED
                }
            }
            STATE_START_INVENTORY -> _inventoryState.value = true
            STATE_STOP_INVENTORY -> _inventoryState.value = false
            // Gatilho do leitor BLE: o serviço pede que o app inicie/pare a leitura
            STATE_START_INVENTORY_BLE -> startInventory()
            STATE_STOP_INVENTORY_BLE -> stopInventory()
        }
    }

    @Suppress("DEPRECATION")
    private fun handleTags(intent: Intent) {
        val raw = intent.getParcelableArrayExtra(UHFManager.EXTRA_TAG_INFO) ?: return
        for (parcel in raw) {
            val info = TagInfo.parse(parcel) ?: continue
            val epcBytes = info.EpcId ?: continue
            val epc = toHex(epcBytes, if (info.Epclen.toInt() == 0) epcBytes.size else info.Epclen.toInt())
            if (epc.isEmpty()) continue

            val rssi = info.RSSI
            if (rssi != 0 && rssi < rssiThreshold) continue

            val embedded = info.EmbededData
            val tid = if (embedded != null && info.EmbededDatalen > 0) toHex(embedded, info.EmbededDatalen.toInt()) else ""

            // O firmware/SDK pode enviar um primeiro pacote EPC-only e outro com o dado
            // embutido. O demo oficial ignora esse primeiro pacote quando TID está habilitado.
            if (requireTidInInventory && tid.isEmpty()) {
                if (!missingTidReportLogged) {
                    missingTidReportLogged = true
                    log("Evento EPC sem TID ignorado; aguardando o dado embutido da leitura EPC+TID")
                }
                continue
            }

            _tagChannel.tryEmit(
                RfidTag(
                    epc = epc,
                    rssi = if (rssi != 0) rssi.toString() else "",
                    tid = tid,
                    antenna = (info.AntennaID.toInt() and 0xFF).coerceAtLeast(1),
                    readCount = info.ReadCnt.coerceAtLeast(1)
                )
            )
        }
    }

    private fun registerReceivers(ctx: Context) {
        if (receiversRegistered) return
        // Os broadcasts vêm do serviço/outro processo: o receiver precisa ser exportado (Android 14+).
        val stateFilter = IntentFilter().apply {
            addAction(ACTION_STATE_EX)
            addAction(ACTION_STATE)
            runCatching { UHFManager.getStateActionName() }.getOrNull()?.let { addAction(it) }
        }
        val tagFilter = IntentFilter().apply {
            addAction(ACTION_TAGS_EX)
            runCatching { UHFManager.getResultActionName() }.getOrNull()?.let { addAction(it) }
        }
        ContextCompat.registerReceiver(ctx, stateReceiver, stateFilter, ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(ctx, tagReceiver, tagFilter, ContextCompat.RECEIVER_EXPORTED)
        receiversRegistered = true
    }

    private fun unregisterReceivers() {
        val ctx = appContext
        if (receiversRegistered && ctx != null) {
            runCatching { ctx.unregisterReceiver(stateReceiver) }
            runCatching { ctx.unregisterReceiver(tagReceiver) }
        }
        receiversRegistered = false
    }

    // ── Conexão ───────────────────────────────────────────────────────────────

    private fun resolveSerialPath(): String {
        val path = runCatching { UHFConstants.getDevPathOnNewlandPDA() }.getOrNull()
        return if (path.isNullOrBlank()) DEFAULT_SERIAL_PATH else path
    }

    override suspend fun connect(context: Context): Boolean = withContext(Dispatchers.IO) {
        _connectionState.value = ReaderConnectionState.CONNECTING
        try {
            val app = context.applicationContext
            appContext = app
            val mgr = UHFManager.getInstance(app)
            manager = mgr

            // Receivers antes de conectar: o resultado e as tags só chegam por broadcast
            registerReceivers(app)

            if (!mgr.isConnected) {
                val (target, plugin) = if (useBluetooth) {
                    val mac = targetMacAddress
                    if (mac.isNullOrBlank()) {
                        log("Endereço Bluetooth não informado")
                        return@withContext fail()
                    }
                    mac to UHFManager.PLUGIN_TYPE_BLE
                } else {
                    resolveSerialPath() to UHFManager.PLUGIN_TYPE_SERIEL
                }

                val waiter = CompletableDeferred<Boolean>()
                connectWaiter = waiter
                log("asyncConnect($target, plugin=$plugin)")
                val er = mgr.asyncConnect(target, plugin, null, null)
                if (er != UHFReader.READER_STATE.OK_ERR) {
                    log("asyncConnect falhou: $er")
                    return@withContext fail()
                }
                val ok = withTimeoutOrNull(connectTimeoutMs) { waiter.await() } ?: false
                connectWaiter = null
                if (!ok && !mgr.isConnected) {
                    log("Falha/timeout ao conectar")
                    return@withContext fail()
                }
            }

            // Sem isto as tags chegam sem RSSI
            mgr.setParam(K_RSSI, N_RSSI, "1")
            requireTidInInventory = hasEmbeddedTid(mgr.getParam(K_EMBEDDED, N_EMBEDDED, null))
            missingTidReportLogged = false
            if (!useBluetooth) configureScanKeys(mgr, app)
            _inventoryState.value = mgr.isInInventory
            _connectionState.value = ReaderConnectionState.CONNECTED
            true
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao conectar Newland", e)
            fail()
        }
    }

    /**
     * Garante a regra de teclas:
     * - tecla 243 ("back"): UHF ligado e função "scan" (barcode) removida, ficando só "uhf";
     * - main/left/right: UHF desligado, continuam só com o barcode.
     * O estado original é guardado e restaurado em [releaseScanKeys].
     */
    private fun configureScanKeys(mgr: UHFManager, ctx: Context) {
        fun setUhfTrigger(trigger: String, wanted: Boolean) {
            try {
                val previous = mgr.isTriggerOn(trigger)
                if (trigger !in savedTriggers) savedTriggers[trigger] = previous
                if (previous != wanted) {
                    log("setTrigger($trigger, $wanted) -> ${mgr.setTrigger(trigger, wanted)}")
                }
            } catch (e: Throwable) {
                log("Gatilho $trigger indisponível: ${e.message}")
            }
        }

        BARCODE_ONLY_UHF_TRIGGERS.forEach { setUhfTrigger(it, false) }
        setUhfTrigger(RFID_UHF_TRIGGER, true)

        // Remove o "scan" da tecla 243: sem isso o sistema dispara o barcode junto com o RFID
        try {
            val resolver = ctx.contentResolver
            val current = ScanSettings.Global.getString(resolver, RFID_KEY_FUNCTIONS_SETTING, null)
            log("$RFID_KEY_FUNCTIONS_SETTING = $current")
            if (savedKeyFunctions == null) savedKeyFunctions = current
            if (current != FUNCTION_UHF_ONLY) {
                val ok = ScanSettings.Global.putString(resolver, RFID_KEY_FUNCTIONS_SETTING, FUNCTION_UHF_ONLY)
                log("$RFID_KEY_FUNCTIONS_SETTING = $FUNCTION_UHF_ONLY -> $ok")
            }
        } catch (e: Throwable) {
            log("Não foi possível desativar o barcode na tecla $RFID_KEY_CODE: ${e.message}")
        }
    }

    private fun releaseScanKeys(mgr: UHFManager) {
        for ((trigger, previous) in savedTriggers) {
            runCatching { if (mgr.isTriggerOn(trigger) != previous) mgr.setTrigger(trigger, previous) }
        }
        savedTriggers.clear()

        val functions = savedKeyFunctions
        val ctx = appContext
        if (functions != null && ctx != null) {
            runCatching { ScanSettings.Global.putString(ctx.contentResolver, RFID_KEY_FUNCTIONS_SETTING, functions) }
        }
        savedKeyFunctions = null
    }

    private fun fail(): Boolean {
        connectWaiter = null
        unregisterReceivers()
        _connectionState.value = ReaderConnectionState.ERROR
        return false
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        try {
            if (_inventoryState.value) stopInventory()
            manager?.let { releaseScanKeys(it) }
            manager?.disconnect()
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao desconectar Newland", e)
        } finally {
            unregisterReceivers()
            manager = null
            _inventoryState.value = false
            _connectionState.value = ReaderConnectionState.DISCONNECTED
        }
        Unit
    }

    // ── Inventário ────────────────────────────────────────────────────────────

    override fun startInventory(): Boolean {
        val mgr = manager ?: return false
        return try {
            // O serviço do PDA pode já ter iniciado a leitura pelo gatilho
            if (mgr.isInInventory) {
                _inventoryState.value = true
                return true
            }
            val ok = mgr.startTagInventory() == UHFReader.READER_STATE.OK_ERR
            if (ok) _inventoryState.value = true else log("startTagInventory falhou")
            ok
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao iniciar inventário", e)
            false
        }
    }

    override fun stopInventory(): Boolean {
        val mgr = manager ?: run {
            _inventoryState.value = false
            return false
        }
        return try {
            if (!mgr.isInInventory) {
                _inventoryState.value = false
                return true
            }
            val ok = mgr.stopTagInventory() == UHFReader.READER_STATE.OK_ERR
            if (ok) _inventoryState.value = false else log("stopTagInventory falhou")
            ok
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao parar inventário", e)
            false
        }
    }

    override fun isInventorying(): Boolean = _inventoryState.value

    // ── Configuração ──────────────────────────────────────────────────────────

    override suspend fun applyConfig(config: ReaderConfig): Boolean = withContext(Dispatchers.IO) {
        val mgr = manager ?: return@withContext false
        rssiThreshold = config.rssiFilter

        // O módulo não aceita parâmetros durante o inventário (o app oficial bloqueia as telas)
        val wasInventorying = mgr.isInInventory
        if (wasInventorying) stopInventory()

        var ok = true
        fun set(key: String, name: String, value: String?): Boolean {
            val er = mgr.setParam(key, name, value)
            val success = er == UHFReader.READER_STATE.OK_ERR
            if (!success) log("setParam($key)=$value -> $er")
            return success
        }

        try {
            val power = config.txPower.coerceIn(0, 33)
            val ant = JSONArray().put(
                JSONObject().put("antid", 1).put("readPower", power).put("writePower", power)
            )
            ok = set(K_ANT_POWER, N_ANT_POWER, ant.toString()) && ok
            ok = set(K_SESSION, N_SESSION, config.session.coerceIn(0, 3).toString()) && ok
            ok = set(K_RSSI, N_RSSI, "1") && ok

            // Região só é trocada quando difere (a troca recria a tabela de frequências)
            if (config.region >= 0 && mgr.getParam(K_REGION, N_REGION, "")?.trim() != config.region.toString()) {
                ok = set(K_REGION, N_REGION, config.region.toString()) && ok
            }

            // O módulo aceita apenas UM dado adicional por tag: TID (EPC_TID / EPC_TID_USER) ou nenhum.
            val embedded = when (config.inventoryMode) {
                ReaderConfig.InventoryMode.EPC_ONLY -> null
                ReaderConfig.InventoryMode.EPC_TID,
                ReaderConfig.InventoryMode.EPC_TID_USER -> JSONObject()
                    .put("bank", BANK_TID)
                    .put("startaddr", 0)
                    .put("bytecnt", TID_BYTES)
                    .toString()
            }
            val embeddedSet = set(K_EMBEDDED, N_EMBEDDED, embedded)
            requireTidInInventory = embeddedSet && config.inventoryMode != ReaderConfig.InventoryMode.EPC_ONLY
            if (config.inventoryMode == ReaderConfig.InventoryMode.EPC_ONLY || embeddedSet) {
                missingTidReportLogged = false
            }
            ok = embeddedSet && ok
            if (config.inventoryMode == ReaderConfig.InventoryMode.EPC_TID_USER) {
                log("Newland não lê USER junto do inventário; usando EPC+TID")
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao aplicar configuração Newland", e)
            ok = false
        } finally {
            if (wasInventorying) startInventory()
        }
        ok
    }

    override suspend fun readConfig(): ReaderConfig = withContext(Dispatchers.IO) {
        val default = ReaderConfig()
        val mgr = manager ?: return@withContext default
        try {
            val power = mgr.getParam(K_ANT_POWER, N_ANT_POWER, null)
                ?.takeIf { it.isNotBlank() }
                ?.let { JSONArray(it).optJSONObject(0)?.optInt("readPower", -1) }
                ?.takeIf { it >= 0 }
                ?.let(::normalizePower)
                ?: default.txPower

            val session = mgr.getParam(K_SESSION, N_SESSION, null)?.trim()?.toIntOrNull() ?: default.session
            val region = mgr.getParam(K_REGION, N_REGION, null)?.trim()?.toIntOrNull() ?: default.region

            val embedded = mgr.getParam(K_EMBEDDED, N_EMBEDDED, null)
            val hasTid = hasEmbeddedTid(embedded)

            ReaderConfig(
                txPower = power,
                session = session,
                rssiFilter = if (rssiThreshold == Int.MIN_VALUE) default.rssiFilter else rssiThreshold,
                inventoryMode = if (hasTid) ReaderConfig.InventoryMode.EPC_TID else ReaderConfig.InventoryMode.EPC_ONLY,
                region = region
            )
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao ler configuração Newland", e)
            default
        }
    }

    // ── Gatilho ───────────────────────────────────────────────────────────────

    override fun onTriggerPressed(): Boolean {
        if (_connectionState.value != ReaderConnectionState.CONNECTED) return false
        startInventory()
        return true
    }

    override fun onTriggerReleased(): Boolean {
        if (_connectionState.value != ReaderConnectionState.CONNECTED) return false
        stopInventory()
        return true
    }
}
