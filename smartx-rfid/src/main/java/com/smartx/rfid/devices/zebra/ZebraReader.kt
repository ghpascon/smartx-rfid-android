package com.smartx.rfid.devices.zebra

import android.content.Context
import android.hardware.usb.UsbManager
import android.util.Log
import com.smartx.rfid.core.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
    
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import com.zebra.rfid.api3.Readers
import com.zebra.rfid.api3.ReaderDevice
import com.zebra.rfid.api3.RFIDReader
import com.zebra.rfid.api3.RfidEventsListener
import com.zebra.rfid.api3.RfidReadEvents
import com.zebra.rfid.api3.RfidStatusEvents
import com.zebra.rfid.api3.TagData
import com.zebra.rfid.api3.ACCESS_OPERATION_CODE
import com.zebra.rfid.api3.ACCESS_OPERATION_STATUS
import com.zebra.rfid.api3.MEMORY_BANK
import com.zebra.rfid.api3.AntennaInfo
import com.zebra.rfid.api3.ENUM_TRANSPORT
import com.zebra.rfid.api3.InvalidUsageException
import com.zebra.rfid.api3.OperationFailureException
    

/**
 * Adaptador para leitores Zebra (API3): RFD40 por USB host ou Bluetooth clássico pareado,
 * e serviço RFID integrado em handhelds Zebra compatíveis.
 * Este adaptador segue a interface `IRfidReader` do app.
 */
class ZebraReader : IRfidReader {

    enum class TransportMode {
        INTEGRATED,
        USB,
        BLUETOOTH
    }

    companion object {
        /** Parâmetro de conexão: filtrar tags repetidas no próprio leitor. */
        const val PARAM_UNIQUE_TAG_REPORT = "unique_tag_report"

        /** Parâmetro de conexão: receber eventos do gatilho físico. */
        const val PARAM_HANDHELD_EVENTS = "handheld_trigger_events"

        /** TID padrão de 96 bits: 6 palavras de 16 bits no banco Gen2. */
        internal const val TID_WORD_COUNT = 6
    }

    override val readerId: String = "ZEBRA"
    override val displayName: String = "Zebra RFID"
    override val isBle: Boolean = false

    @Volatile private var triggerEventListener: ((Boolean) -> Unit)? = null

    override fun setTriggerEventListener(listener: ((pressed: Boolean) -> Unit)?) {
        triggerEventListener = listener
    }

    /** Zebra exige escolha explícita do transporte (USB, integrado ou Bluetooth): sem auto-reconexão. */
    override val capabilities = ReaderCapabilities(supportsAutoReconnect = false)

    override val connectionOptions: List<ConnectionOption> =
        listOf(
            ConnectionOption.USB,
            ConnectionOption.INTEGRATED,
            // API3 Bluetooth uses Android's bonded-device list (classic BT), not a direct BLE GATT link.
            ConnectionOption(ConnectionOption.BLUETOOTH.id, "Bluetooth (pareado)", requiresDevice = true)
        )

    override fun prepareConnection(request: ConnectionRequest) {
        transportMode = when (request.option?.id) {
            ConnectionOption.INTEGRATED.id -> TransportMode.INTEGRATED
            ConnectionOption.BLUETOOTH.id -> TransportMode.BLUETOOTH
            else -> TransportMode.USB
        }
        targetMacAddress = request.address
        val params = resolveConnectionParams(request)
        uniqueTagReport = params.getBoolean(PARAM_UNIQUE_TAG_REPORT, false)
        handheldTriggerEvents = params.getBoolean(PARAM_HANDHELD_EVENTS, true)
    }

    @Volatile private var uniqueTagReport = false
    @Volatile private var handheldTriggerEvents = true

    override fun connectionParams(option: ConnectionOption?): List<ReaderParam> = listOf(
        ReaderParam(
            key = PARAM_UNIQUE_TAG_REPORT, label = "Relatar cada tag uma vez", type = ParamType.BOOLEAN,
            defaultValue = "false", group = "reading",
            description = "Ligado: o leitor Zebra filtra tags repetidas (unique tag report)."
        ),
        ReaderParam(
            key = PARAM_HANDHELD_EVENTS, label = "Eventos do gatilho", type = ParamType.BOOLEAN,
            defaultValue = "true", group = "reading", advanced = true,
            description = "Recebe os eventos do gatilho físico do leitor."
        )
    )

    private val TAG = "ZebraReader"

    // Mantido pelo contrato IRfidReader; Zebra neste adapter não usa endereço BLE.
    override var targetMacAddress: String? = null
    var transportMode: TransportMode = TransportMode.USB

    private val _connectionState = MutableStateFlow(ReaderConnectionState.DISCONNECTED)
    override val connectionState = _connectionState.asStateFlow()

    private val _tagChannel = MutableSharedFlow<RfidTag>(extraBufferCapacity = 128)
    override val tagFlow: Flow<RfidTag> = _tagChannel.asSharedFlow()

    private var readers: Readers? = null
    private var availableDevices: ArrayList<ReaderDevice>? = null
    private var readerDevice: ReaderDevice? = null
    private var rfidReader: RFIDReader? = null

    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var _isInventorying = false

    @Volatile private var inventoryMode = ReaderConfig.InventoryMode.EPC_TID

    /** true se a sequência de leitura do TID foi configurada no leitor (inventário com TID inline). */
    @Volatile private var tidSequenceReady = false

    /** true se o inventário em andamento foi iniciado por performSequence (EPC+TID). */
    @Volatile private var sequenceInventory = false

    @Volatile private var missingTidWarningLogged = false

    /**
     * Configura o leitor para ler EPC+TID no mesmo inventário: a operação de leitura do banco TID
     * entra na sequência de acesso e roda para cada tag inventariada. Sem [enable], limpa a sequência.
     */
    private fun configureTidSequence(reader: RFIDReader, enable: Boolean): Boolean {
        return try {
            val seq = reader.Actions.TagAccess.OperationSequence
            try { seq.deleteAll() } catch (_: Exception) {}
            if (enable) {
                val op = seq.Operation()
                op.setAccessOperationCode(ACCESS_OPERATION_CODE.ACCESS_OPERATION_READ)
                op.ReadAccessParams.setMemoryBank(MEMORY_BANK.MEMORY_BANK_TID)
                op.ReadAccessParams.setOffset(0)
                // Count=0 é interpretado como leitura vazia por alguns firmwares/API3.
                op.ReadAccessParams.setCount(TID_WORD_COUNT)
                seq.add(op)
            }
            true
        } catch (e: Throwable) {
            Log.w(TAG, "Sequência de leitura do TID indisponível: ${e.message}")
            false
        }
    }
    private val eventsListener = object : RfidEventsListener {
        override fun eventReadNotify(e: RfidReadEvents?) {
            try {
                // Use getReadTags (stable across SDK versions)
                val tags = try { rfidReader?.Actions?.getReadTags(1000) } catch (_: Throwable) { null } ?: return

                for (t in tags) {
                    try {
                        val rawEpc = try { t.getTagID() } catch (ex: Exception) {
                            Log.e(TAG, "Tag.getTagID() threw", ex)
                            null
                        }
                        if (rawEpc.isNullOrBlank()) {
                            val opCode = try { t.getOpCode().toString() } catch (_: Exception) { "?" }
                            val opStatus = try { t.getOpStatus().toString() } catch (_: Exception) { "?" }
                            val mem = try { t.getMemoryBankData() ?: "" } catch (_: Exception) { "" }
                            Log.w(TAG, "Tag missing TagID (possible translation error). opCode=$opCode opStatus=$opStatus memBankData=${mem.take(80)}")
                            continue
                        }
                        val epc = normalizeEpc(rawEpc, try { t.getPC() } catch (_: Exception) { 0 })

                        val rssiStr = try { t.getPeakRSSI().toString() } catch (ex: Exception) { Log.e(TAG, "getPeakRSSI() threw for $epc", ex); "" }
                        val rssiNum = rssiStr.toDoubleOrNull()
                        if (rssiNum != null && rssiNum < -75.0) {
                            Log.w(TAG, "Low RSSI for $epc: $rssiNum dBm — tag translation may fail at low power")
                        }

                        // Modo EPC+TID: tenta obter o TID pela sequência de acesso. Se o SDK não o
                        // devolver, preserva o EPC na lista para não perder uma leitura válida.
                        val mode = inventoryMode
                        val tid = if (mode.readsTid) extractTid(t) else ""
                        if (mode.readsTid && !mode.accepts(tid) && !missingTidWarningLogged) {
                            missingTidWarningLogged = true
                            logConnection("A sequência Zebra está ativa, mas o SDK não retornou o banco TID; mantendo o EPC com TID vazio. Verifique a operação de acesso e o suporte da tag.")
                        }

                        Log.d(TAG, "Tag read: epc=$epc tid=$tid rssi=$rssiStr")

                        val tagObj = RfidTag(epc = epc, rssi = rssiStr, tid = tid)

                        // Try non-suspending emit first; if buffer full, launch coroutine to suspend and emit
                        val emitted = _tagChannel.tryEmit(tagObj)
                        if (!emitted) {
                            Log.w(TAG, "tagFlow buffer full, launching emitter for $epc")
                            ioScope.launch { try { _tagChannel.emit(tagObj) } catch (ex: Exception) { Log.e(TAG, "failed to emit tag via coroutine", ex) } }
                        }
                    } catch (ex: Exception) {
                        Log.e(TAG, "error processing TagData element", ex)
                    }
                }
            } catch (ex: Exception) {
                Log.e(TAG, "eventReadNotify error", ex)
            }
        }

        override fun eventStatusNotify(e: RfidStatusEvents?) {
            try {
                val t = e?.StatusEventData
                if (t != null && t.getStatusEventType() != null) {
                    // Trigger events: HANDHELD_TRIGGER_EVENT -> forward to app via onTriggerPressed
                    val st = t.getStatusEventType()
                    // HANDHELD_TRIGGER_EVENT handling
                    try {
                        val h = com.zebra.rfid.api3.STATUS_EVENT_TYPE.HANDHELD_TRIGGER_EVENT
                        if (st == h) {
                            val hh = t.HandheldTriggerEventData
                            if (hh != null) {
                                val pressed = hh.getHandheldEvent() == com.zebra.rfid.api3.HANDHELD_TRIGGER_EVENT_TYPE.HANDHELD_TRIGGER_PRESSED
                                val listener = triggerEventListener
                                if (listener != null) {
                                    listener.invoke(pressed)
                                } else if (pressed) {
                                    onTriggerPressed()
                                } else {
                                    onTriggerReleased()
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
            } catch (ex: Exception) {
                Log.e(TAG, "eventStatusNotify error", ex)
            }
        }
    }

    override suspend fun connect(context: Context): Boolean = withContext(Dispatchers.IO) {
        _connectionState.value = ReaderConnectionState.CONNECTING
        try {
            releaseSdkObjects()
            val transport = when (transportMode) {
                TransportMode.INTEGRATED -> ENUM_TRANSPORT.SERVICE_SERIAL
                TransportMode.USB -> ENUM_TRANSPORT.SERVICE_USB
                TransportMode.BLUETOOTH -> ENUM_TRANSPORT.BLUETOOTH
            }

            logConnection("Procurando leitor Zebra via $transport...")
            val usbManager = context.applicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager
            if (transportMode == TransportMode.USB) {
                val usbDevices = usbManager?.deviceList?.values.orEmpty()
                logConnection("USB host do Android: ${usbDevices.size} dispositivo(s) enumerado(s)." +
                    usbDevices.joinToString(prefix = if (usbDevices.isEmpty()) "" else " ") {
                        "${it.deviceName} VID=%04X PID=%04X".format(it.vendorId, it.productId)
                    })
            }
            if (transportMode == TransportMode.BLUETOOTH) {
                logConnection("API3 Bluetooth lista leitores Zebra já pareados no Android; endereço solicitado=${targetMacAddress ?: "automático"}.")
            }

            readers = Readers(context.applicationContext, transport)
            availableDevices = readers?.GetAvailableRFIDReaderList()
            if (availableDevices.isNullOrEmpty()) {
                val msg = when {
                    transportMode == TransportMode.USB && usbManager?.deviceList.isNullOrEmpty() ->
                        "Android não enumerou nenhum dispositivo USB host. O RFD40 está conectado ao computador; para este app, conecte-o diretamente ao USB host do TC21."
                    transportMode == TransportMode.INTEGRATED ->
                        "SDK Zebra não encontrou leitor integrado via $transport. Esse modo requer handheld Zebra e serviço RFID/API3 compatíveis."
                    transportMode == TransportMode.BLUETOOTH ->
                        "SDK Zebra não encontrou leitor RFD40 pareado. Emparelhe o leitor nas configurações Bluetooth do Android e tente novamente."
                    else -> "SDK Zebra não encontrou leitor via $transport."
                }
                logConnection(msg)
                Log.w(TAG, msg)
                releaseSdkObjects()
                _connectionState.value = ReaderConnectionState.ERROR
                return@withContext false
            }

            availableDevices.orEmpty().forEachIndexed { index, device ->
                logConnection("Candidato[$index]: name=${device.getName()}, address=${device.getAddress()}, " +
                    "serial=${device.getSerialNumber()}, model=${device.getModelNumber()}, transport=${device.getTransport()}")
            }

            val candidates = availableDevices.orEmpty()
            readerDevice = when (transportMode) {
                // Never fall back to another transport or an arbitrary reader.
                TransportMode.INTEGRATED -> candidates.filter {
                    it.getTransport().equals("SERVICE_SERIAL", ignoreCase = true)
                }.singleOrNull()
                TransportMode.USB -> candidates.filter {
                    it.getTransport().equals("SERVICE_USB", ignoreCase = true)
                }.singleOrNull()
                TransportMode.BLUETOOTH -> {
                    val bluetoothCandidates = candidates.filter {
                        it.getTransport().equals("BLUETOOTH", ignoreCase = true)
                    }
                    val requestedAddress = targetMacAddress?.normalizeBluetoothAddress()
                    if (requestedAddress.isNullOrBlank()) {
                        bluetoothCandidates.singleOrNull()
                    } else {
                        // API3 2.0.5.275 stores the paired BT address in serialNumber; address may be null.
                        bluetoothCandidates.firstOrNull {
                            it.getAddress().orEmpty().normalizeBluetoothAddress() == requestedAddress ||
                                it.getSerialNumber().orEmpty().normalizeBluetoothAddress() == requestedAddress
                        }
                    }
                }
            }

            if (readerDevice == null) {
                val msg = when {
                    candidates.size > 1 ->
                        "O SDK listou ${candidates.size} leitor(es), mas nenhum único candidato corresponde a $transport; conexão cancelada para evitar dispositivo errado."
                    transportMode == TransportMode.INTEGRATED ->
                        "Não foi encontrado leitor integrado via $transport; confirme se o handheld tem serviço Zebra RFID habilitado."
                    transportMode == TransportMode.BLUETOOTH && candidates.isNotEmpty() ->
                        "API3 encontrou ${candidates.size} leitor(es) pareado(s), mas nenhum corresponde ao endereço $targetMacAddress. Confira o pareamento do RFD40 e tente novamente."
                    transportMode == TransportMode.BLUETOOTH ->
                        "Nenhum RFD40 compatível foi encontrado entre os dispositivos pareados; emparelhe-o nas configurações Bluetooth do Android."
                    else -> "Não foi possível selecionar um leitor USB via $transport."
                }
                logConnection(msg)
                Log.w(TAG, msg)
                releaseSdkObjects()
                _connectionState.value = ReaderConnectionState.ERROR
                return@withContext false
            }

            rfidReader = readerDevice?.getRFIDReader()
            if (rfidReader == null) {
                logConnection("O SDK encontrou ${readerDevice?.getName()}, mas não criou a instância RFIDReader.")
                releaseSdkObjects()
                _connectionState.value = ReaderConnectionState.ERROR
                return@withContext false
            }

            // connect
            if (!rfidReader!!.isConnected) {
                try {
                    logConnection("Conectando em ${readerDevice?.getName()} via ${readerDevice?.getTransport()}...")
                    rfidReader!!.connect()
                } catch (ie: InvalidUsageException) {
                    Log.e(TAG, "InvalidUsageException connect", ie)
                    logConnection("SDK Zebra rejeitou a conexão: ${ie.message}")
                } catch (of: OperationFailureException) {
                    Log.e(TAG, "OperationFailureException connect", of)
                    logConnection("Falha na conexão Zebra: ${of.message}")
                }
            }

            if (rfidReader!!.isConnected) {
                // configure events
                rfidReader!!.Events.addEventsListener(eventsListener)
                rfidReader!!.Events.setTagReadEvent(true)
                rfidReader!!.Events.setHandheldEvent(handheldTriggerEvents)
                // Do not attach extra tag data to read events to reduce processing overhead (Zebra não envia TID aqui)
                try { rfidReader!!.Events.setAttachTagDataWithReadEvent(false) } catch (_: Exception) {}
                try { rfidReader!!.Config.setUniqueTagReport(uniqueTagReport) } catch (_: Exception) {}
                try {
                    val pows = try { rfidReader!!.ReaderCapabilities.getTransmitPowerLevelValues() } catch (_: Exception) { null }
                    val antCount = try { rfidReader!!.ReaderCapabilities.getNumAntennaSupported() } catch (_: Exception) { -1 }
                    if (pows != null) Log.d(TAG, "Connected reader power values: ${pows.joinToString(", ")}")
                    Log.d(TAG, "Connected reader antennas: $antCount")
                } catch (ex: Exception) {
                    Log.e(TAG, "Failed to read reader capabilities on connect", ex)
                }
                _connectionState.value = ReaderConnectionState.CONNECTED
                logConnection("Conectado ao leitor Zebra ${readerDevice?.getName()} via $transport.")
                return@withContext true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Zebra connect error", e)
            logConnection("Erro ao conectar Zebra: ${e.javaClass.simpleName}: ${e.message}")
        }
        releaseSdkObjects()
        _connectionState.value = ReaderConnectionState.ERROR
        false
    }

    private fun String.normalizeBluetoothAddress(): String = filter { it.isLetterOrDigit() }.uppercase()

    private fun logConnection(message: String) {
        Log.i(TAG, message)
        runCatching { logSink?.invoke(message) }
    }

    /** Dispose retained SDK state before retries and after unsuccessful connection attempts. */
    private fun releaseSdkObjects() {
        try { rfidReader?.Events?.removeEventsListener(eventsListener) } catch (_: Exception) {}
        try { if (rfidReader?.isConnected == true) rfidReader?.disconnect() } catch (_: Exception) {}
        try { readers?.Dispose() } catch (_: Exception) {}
        rfidReader = null
        readerDevice = null
        availableDevices = null
        readers = null
    }

    override suspend fun disconnect() {
        withContext(Dispatchers.IO) {
            try {
                releaseSdkObjects()
                _connectionState.value = ReaderConnectionState.DISCONNECTED
            } catch (e: Exception) {
                Log.e(TAG, "Zebra disconnect error", e)
            }
        }
    }

    override fun startInventory(): Boolean {
        try {
            rfidReader?.let { reader ->
                // Build AntennaInfo with all supported antennas to mirror sample apps
                val antennaCount = try { reader.ReaderCapabilities.getNumAntennaSupported() } catch (_: Exception) { 1 }
                val antennaInfo = AntennaInfo()
                try {
                    val ids = ShortArray(antennaCount.coerceAtLeast(1))
                    for (i in 0 until ids.size) ids[i] = (i + 1).toShort()
                    antennaInfo.setAntennaID(ids)
                } catch (_: Exception) {}

                // Ensure operating mode for inventory
                try { reader.Config.setOperatingMode(com.zebra.rfid.api3.ENUM_OPERATING_MODE.INVENTORY_MODE) } catch (_: Exception) {}

                try {
                    if (inventoryMode.readsTid && tidSequenceReady) {
                        reader.Actions.TagAccess.OperationSequence.performSequence(null, null, antennaInfo)
                        sequenceInventory = true
                    } else {
                        sequenceInventory = false
                        reader.Actions.Inventory.perform(null, null, antennaInfo)
                    }
                } catch (e: Exception) {
                    if (sequenceInventory) throw e
                    // fallback to no-arg perform if signature differs
                    reader.Actions.Inventory.perform()
                }
                _isInventorying = true
                return true
            }
        } catch (e: Exception) {
            Log.e(TAG, "startInventory", e)
        }
        return false
    }

    override fun stopInventory(): Boolean {
        try {
            rfidReader?.let { reader ->
                if (sequenceInventory) reader.Actions.TagAccess.OperationSequence.stopSequence()
                else reader.Actions.Inventory.stop()
                sequenceInventory = false
                _isInventorying = false
                return true
            }
        } catch (e: Exception) {
            Log.e(TAG, "stopInventory", e)
        }
        return false
    }

    override fun isInventorying(): Boolean = _isInventorying

    /** TID da leitura: dado do banco TID da operação de leitura ou, se houver, o campo TID da tag. */
    private fun extractTid(t: TagData): String {
        val fromRead = try {
            t.getMemoryBankData()
        } catch (_: Exception) { null }
        val raw = fromRead?.takeIf { it.isNotBlank() }
            ?: try { t.getTID() } catch (_: Exception) { null }
        return normalizeTidData(raw)
    }

    /**
     * The Gen2 PC word-count field (bits 15..11) defines the EPC length. Some API3
     * firmware/SDK combinations append access-operation data to getTagID(); use PC
     * as the authoritative boundary rather than allowing that suffix into the tag list.
     */
    private fun normalizeEpc(raw: String, pc: Int): String {
        val compact = raw.filterNot { it.isWhitespace() }.uppercase()
        val epcWords = (pc ushr 11) and 0x1F
        val expectedHexLength = epcWords * 4
        if (
            expectedHexLength >= 4 && compact.length > expectedHexLength &&
            compact.length % 2 == 0 && compact.all { it in '0'..'9' || it in 'A'..'F' }
        ) {
            Log.w(TAG, "TagID length=${compact.length} differs from PC EPC length=$expectedHexLength; trimming appended data")
            return compact.take(expectedHexLength)
        }
        return compact
    }

    override suspend fun applyConfig(config: ReaderConfig): Boolean = withContext(Dispatchers.IO) {
        try {
            // Zebra uses transmit power index; map dBm to nearest index
            val reader = rfidReader ?: return@withContext false

            // Modo de leitura: EPC+TID usa a sequência de acesso (TID lido junto com o EPC); EPC usa o
            // inventário simples. A mudança vale a partir do próximo startInventory().
            val wasInventorying = _isInventorying
            if (wasInventorying) stopInventory()
            inventoryMode = config.inventoryMode
            tidSequenceReady = configureTidSequence(reader, config.inventoryMode.readsTid) && config.inventoryMode.readsTid
            Log.d(TAG, "applyConfig: modo=${config.inventoryMode} sequenciaTid=$tidSequenceReady")

            val values = reader.ReaderCapabilities.getTransmitPowerLevelValues()
            Log.d(TAG, "applyConfig: available transmitPower values: ${values?.joinToString(", ")}")
            if (values != null && values.isNotEmpty()) {
                // Detect scale (many readers report 0..300 -> 0.1 dBm steps)
                val maxRaw = values.maxOrNull()?.toDouble() ?: 0.0
                val scale = if (maxRaw > 100.0) 10.0 else 1.0
                val scaled = values.map { it.toDouble() / scale }

                var bestIdx = 0
                var bestDiff = Double.MAX_VALUE
                for (i in scaled.indices) {
                    val diff = kotlin.math.abs(scaled[i] - config.txPower)
                    if (diff < bestDiff) {
                        bestDiff = diff
                        bestIdx = i
                    }
                }

                val chosenRaw = values[bestIdx]
                val chosenScaled = scaled[bestIdx]
                Log.d(TAG, "applyConfig: chosen bestIdx=$bestIdx raw=$chosenRaw scaled=$chosenScaled for requested ${config.txPower} dBm (scale=$scale)")

                // Apply the chosen index to all supported antennas for consistency
                val antennaCount = try { reader.ReaderCapabilities.getNumAntennaSupported() } catch (_: Exception) { 1 }
                for (antennaId in 1..antennaCount) {
                    try {
                        Log.d(TAG, "applyConfig: setting antenna $antennaId transmitPowerIndex=$bestIdx")
                        val antennaConfig = reader.Config.Antennas.getAntennaRfConfig(antennaId)
                        // set safe defaults used by samples
                        try { antennaConfig.setrfModeTableIndex(0) } catch (_: Exception) {}
                        try { antennaConfig.setTari(0) } catch (_: Exception) {}
                        antennaConfig.setTransmitPowerIndex(bestIdx)
                        reader.Config.Antennas.setAntennaRfConfig(antennaId, antennaConfig)

                        val verifyIdx = try { reader.Config.Antennas.getAntennaRfConfig(antennaId).getTransmitPowerIndex() } catch (_: Exception) { -1 }
                        val verifyRaw = if (verifyIdx >= 0 && verifyIdx < values.size) values[verifyIdx] else -1
                        val verifyScaled = if (verifyRaw >= 0) verifyRaw.toDouble() / scale else -1.0
                        Log.d(TAG, "applyConfig: antenna $antennaId verifyIdx=$verifyIdx verifyRaw=$verifyRaw verifyScaled=$verifyScaled dBm")
                    } catch (ex: Exception) {
                        Log.e(TAG, "applyConfig: failed setting antenna $antennaId powerIndex=$bestIdx", ex)
                    }
                }

                // Try to ensure the reader is in inventory mode
                try { reader.Config.setOperatingMode(com.zebra.rfid.api3.ENUM_OPERATING_MODE.INVENTORY_MODE) } catch (_: Exception) {}

                Log.d(TAG, "applyConfig: setTransmitPowerIndex=$bestIdx for requested ${config.txPower}")
            }
            // map session -> set SingulationControl per antenna (S0..S3)
            try {
                val sessionEnum = when (config.session) {
                    0 -> com.zebra.rfid.api3.SESSION.SESSION_S0
                    1 -> com.zebra.rfid.api3.SESSION.SESSION_S1
                    2 -> com.zebra.rfid.api3.SESSION.SESSION_S2
                    else -> com.zebra.rfid.api3.SESSION.SESSION_S3
                }
                val antennaCount2 = try { reader.ReaderCapabilities.getNumAntennaSupported() } catch (_: Exception) { 1 }
                for (antennaId in 1..antennaCount2) {
                    try {
                        val sing = reader.Config.Antennas.getSingulationControl(antennaId)
                        try { sing.setSession(sessionEnum) } catch (_: Exception) {}
                        try { sing.Action.setInventoryState(com.zebra.rfid.api3.INVENTORY_STATE.INVENTORY_STATE_A) } catch (_: Exception) {}
                        try { sing.Action.setSLFlag(com.zebra.rfid.api3.SL_FLAG.SL_ALL) } catch (_: Exception) {}
                        reader.Config.Antennas.setSingulationControl(antennaId, sing)
                        Log.d(TAG, "applyConfig: antenna $antennaId session set=${config.session}")
                    } catch (ex: Exception) {
                        Log.e(TAG, "applyConfig: failed setting session for antenna $antennaId", ex)
                    }
                }
            } catch (ex: Exception) {
                Log.e(TAG, "applyConfig: session mapping failed", ex)
            }
            if (wasInventorying) startInventory()
            return@withContext true
        } catch (e: Exception) {
            Log.e(TAG, "applyConfig error", e)
            return@withContext false
        }
    }

    override suspend fun readConfig(): ReaderConfig = withContext(Dispatchers.IO) {
        try {
            val reader = rfidReader ?: return@withContext ReaderConfig()
            val powers = reader.ReaderCapabilities.getTransmitPowerLevelValues()
            val idx = try { reader.Config.Antennas.getAntennaRfConfig(1).getTransmitPowerIndex() } catch (_: Exception) { -1 }
            Log.d(TAG, "readConfig: available powers=${powers?.joinToString(", ")} idx=$idx")
            val txDbm = if (powers != null && idx >= 0 && idx < powers.size) {
                // Normalize possible scales
                val raw = powers[idx].toDouble()
                when {
                    raw in 0.0..40.0 -> raw.roundToInt()
                    (raw / 10.0) in 0.0..40.0 -> (raw / 10.0).roundToInt()
                    (raw / 100.0) in 0.0..40.0 -> (raw / 100.0).roundToInt()
                    else -> raw.roundToInt()
                }
            } else ReaderConfig().txPower
            Log.d(TAG, "readConfig: resolved txDbm=$txDbm")
            // map session if available: read one antenna singulation control to infer session
            var sessionResolved = ReaderConfig().session
            try {
                val sing = reader.Config.Antennas.getSingulationControl(1)
                val s = try { sing.getSession() } catch (_: Exception) { null }
                sessionResolved = when (s) {
                    com.zebra.rfid.api3.SESSION.SESSION_S0 -> 0
                    com.zebra.rfid.api3.SESSION.SESSION_S1 -> 1
                    com.zebra.rfid.api3.SESSION.SESSION_S2 -> 2
                    com.zebra.rfid.api3.SESSION.SESSION_S3 -> 3
                    else -> sessionResolved
                }
                Log.d(TAG, "readConfig: resolved session=$sessionResolved from singulation control")
            } catch (ex: Exception) {
                Log.d(TAG, "readConfig: could not read singulation control session", ex)
            }
            return@withContext ReaderConfig(txPower = txDbm, session = sessionResolved, inventoryMode = inventoryMode)
        } catch (e: Exception) {
            Log.e(TAG, "readConfig error", e)
            return@withContext ReaderConfig()
        }
    }

    override fun onTriggerPressed(): Boolean {
        // For handheld triggers, start inventory
        if (_connectionState.value != ReaderConnectionState.CONNECTED) return false
        startInventory()
        return true
    }

    override fun onTriggerReleased(): Boolean {
        stopInventory()
        return true
    }
}

internal fun normalizeTidData(raw: String?): String =
    raw?.filterNot(Char::isWhitespace)?.uppercase().orEmpty()
