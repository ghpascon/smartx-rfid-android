package com.smartx.rfid.readertests.general

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.smartx.rfid.ble.BleDevice
import com.smartx.rfid.ble.BlePermissions
import com.smartx.rfid.ble.BleScanner
import com.smartx.rfid.background.ReaderBackgroundService
import com.smartx.rfid.background.ReaderManagerProvider
import com.smartx.rfid.core.ConnectionOption
import com.smartx.rfid.core.ConnectionRequest
import com.smartx.rfid.core.IRfidReader
import com.smartx.rfid.core.ParamType
import com.smartx.rfid.core.ReaderCommandSpec
import com.smartx.rfid.core.ReaderConfig
import com.smartx.rfid.core.ReaderParam
import com.smartx.rfid.manager.ReaderManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * App de teste geral de leitores RFID.
 *
 * Tudo é montado a partir da biblioteca, sem conhecer leitores concretos:
 * - leitores: `ReaderRegistry` (novos leitores aparecem sozinhos);
 * - formas de conexão: `reader.connectionOptions`; BLE usa `BleScanner`;
 * - parâmetros de conexão: `reader.connectionParams(option)`, campos gerados do esquema (vazio = padrão do leitor);
 * - comandos do leitor: `reader.commands` (catálogo + comando cru), quando o leitor oferece;
 * - configuração: `ReaderConfig` (potência, sessão, RSSI, região); o modo é sempre EPC + TID;
 * - leitura: botão na tela (liga/desliga) ou gatilho físico (`capabilities.triggerKeyCodes`).
 *
 * Toda tecla recebida é registrada no log, o que ajuda a descobrir o keyCode de um gatilho novo.
 */
class ReaderTestActivity : Activity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var manager: ReaderManager
    private lateinit var scanner: BleScanner

    // Seleções
    private var selectedReader: IRfidReader? = null
    private var selectedOption: ConnectionOption? = null
    private var selectedDevice: BleDevice? = null
    private val devices = ArrayList<BleDevice>()
    private var scanJob: Job? = null
    private var shownConfig: ReaderConfig? = null
    private var anyKeyMode = false

    // Contadores
    private var keyDowns = 0
    private var keyUps = 0
    private var triggerPresses = 0
    private var triggerReleases = 0
    private var inventoryStarts = 0
    private var inventoryStops = 0
    private var totalReads = 0
    private var sessionReads = 0
    private var sessionStartAt = 0L
    private var lastKeyAt = 0L
    private var lastKey = "-"
    private var lastTag = "-"
    private var wasInventorying = false

    // Parâmetros dinâmicos e comandos
    private class ParamInputs {
        val getters = LinkedHashMap<String, () -> String?>()
        fun values(): Map<String, String> =
            getters.mapNotNull { (key, get) -> get()?.let { key to it } }.toMap()
    }

    private val connInputs = ParamInputs()
    private val cmdInputs = ParamInputs()
    private var showAdvanced = false
    private var cmdSpecs: List<ReaderCommandSpec> = emptyList()
    private var cmdReader: IRfidReader? = null
    private var cmdLinesJob: Job? = null

    private val logLines = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    // Views
    private lateinit var readerSpinner: Spinner
    private lateinit var readerInfo: TextView
    private lateinit var optionSpinner: Spinner
    private lateinit var bleRow: LinearLayout
    private lateinit var deviceSpinner: Spinner
    private lateinit var scanButton: Button
    private lateinit var paramsBox: LinearLayout
    private lateinit var cmdCard: LinearLayout
    private lateinit var cmdSpinner: Spinner
    private lateinit var cmdDesc: TextView
    private lateinit var cmdArgsBox: LinearLayout
    private lateinit var rawField: EditText
    private lateinit var powerField: EditText
    private lateinit var rssiField: EditText
    private lateinit var regionField: EditText
    private lateinit var sessionSpinner: Spinner
    private lateinit var modeSpinner: Spinner
    private lateinit var readButton: Button
    private lateinit var connPill: TextView
    private lateinit var readPill: TextView
    private lateinit var headerSubtitle: TextView
    private lateinit var uniqueView: TextView
    private lateinit var readsView: TextView
    private lateinit var triggerView: TextView
    private lateinit var diagView: TextView
    private lateinit var tagsView: TextView
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        manager = (application as ReaderManagerProvider).readerManager
        scanner = BleScanner(applicationContext)

        setContentView(buildUi())
        observeManager()
        startTicker()

        log("Escolha o leitor, CONECTAR e leia pelo botão da tela ou pelo gatilho.")
    }

    override fun onDestroy() {
        scanJob?.cancel()
        uiScope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Gatilho físico
    // ---------------------------------------------------------------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)

        val reader = manager.activeReader
        val explicitTrigger = reader?.capabilities?.triggerKeyCodes?.contains(code) == true
        // Digitando num campo: só intercepta teclas explicitamente configuradas como gatilho.
        if (currentFocus is EditText && !explicitTrigger) return super.dispatchKeyEvent(event)

        val down = event.action == KeyEvent.ACTION_DOWN
        val repeat = down && event.repeatCount > 0
        val name = KeyEvent.keyCodeToString(code)

        if (!repeat) {
            if (down) keyDowns++ else keyUps++
            val note = when {
                reader == null -> " (sem leitor conectado)"
                explicitTrigger -> " [GATILHO]"
                anyKeyMode -> " [modo qualquer tecla]"
                else -> " (ignorada: não é gatilho do ${reader.readerId})"
            }
            val dir = if (down) "DOWN" else "UP  "
            lastKey = "$dir $name ($code) scan=${event.scanCode}"
            val now = android.os.SystemClock.elapsedRealtime()
            val since = if (lastKeyAt == 0L) "-" else "+${now - lastKeyAt}ms"
            lastKeyAt = now
            val dev = event.device?.name ?: "dev=${event.deviceId}"
            log(
                "TECLA $dir $name ($code) scan=${event.scanCode} $since fonte=0x${Integer.toHexString(event.source)} " +
                    "origem='$dev' flags=0x${Integer.toHexString(event.flags)} leitura=${if (wasInventorying) "ligada" else "parada"}$note"
            )
        }

        val handled = when {
            anyKeyMode -> if (down) manager.onTriggerPressed() else manager.onTriggerReleased()
            else -> if (down) manager.onKeyDown(code) else manager.onKeyUp(code)
        }
        if (handled && !repeat) {
            if (down) triggerPresses++ else triggerReleases++
        }
        return handled || super.dispatchKeyEvent(event)
    }

    // ---------------------------------------------------------------------
    // Manager
    // ---------------------------------------------------------------------

    private fun observeManager() {
        uiScope.launch {
            manager.state.collect { s ->
                if (s.isInventorying != wasInventorying) {
                    wasInventorying = s.isInventorying
                    if (s.isInventorying) {
                        inventoryStarts++
                        sessionReads = 0
                        sessionStartAt = android.os.SystemClock.elapsedRealtime()
                        log(">>> LEITURA INICIADA (#$inventoryStarts)")
                    } else {
                        inventoryStops++
                        val secs = (android.os.SystemClock.elapsedRealtime() - sessionStartAt) / 1000.0
                        log("<<< LEITURA PARADA (#$inventoryStops): $sessionReads leituras em ${"%.1f".format(Locale.US, secs)}s")
                    }
                }
                // Preenche os campos de configuração com o que o leitor devolveu ao conectar.
                if (s.isConnected && s.config != shownConfig) {
                    shownConfig = s.config
                    showConfig(s.config)
                } else if (!s.isConnected) {
                    shownConfig = null
                }
                updateCommands(if (s.isConnected) s.activeReader else null)
            }
        }
        uiScope.launch {
            var shown = 0
            manager.connectionLog.collect { lines ->
                if (lines.size < shown) shown = 0
                lines.drop(shown).forEach { log("conexão: $it") }
                shown = lines.size
            }
        }
        uiScope.launch {
            manager.triggerEvents.collect { event ->
                val action = if (event.pressed) "pressionado" else "liberado"
                log("GATILHO ${event.readerId} $action")
            }
        }
        uiScope.launch {
            manager.tags.events.collect { tag ->
                totalReads++
                sessionReads++
                if (sessionReads <= 5) {
                    log("TAG #$sessionReads epc=${tag.epc} (${tag.epc.length} hex) tid=${tag.tid.ifBlank { "-" }} rssi=${tag.rssi.ifBlank { "-" }}")
                }
                lastTag = "EPC=${tag.epc} TID=${tag.tid.ifBlank { "-" }} RSSI=${tag.rssi.ifBlank { "-" }}"
            }
        }
    }

    /** Redesenha status e tags a cada 200 ms (evita redesenhar a cada tag lida). */
    private fun startTicker() {
        uiScope.launch {
            while (isActive) {
                refreshStatus()
                delay(200)
            }
        }
    }

    private fun connect() {
        val reader = selectedReader ?: return log("Nenhum leitor selecionado.")
        val option = selectedOption
        var address: String? = null
        if (option?.requiresDevice ?: reader.isBle) {
            if (!ensureBlePermissions()) return
            address = selectedDevice?.address ?: return log("Escolha um dispositivo (BUSCAR) antes de conectar.")
        }
        if (manager.state.value.isConnecting) return log("Já conectando...")
        val backgroundStarted = try {
            ReaderBackgroundService.start(this)
            log("Serviço foreground RFID solicitado; eventos do SDK poderão continuar em segundo plano.")
            true
        } catch (e: Exception) {
            log("AVISO: não foi possível iniciar serviço foreground: ${e.message}")
            false
        }
        uiScope.launch {
            log("Preparando conexão: leitor=${reader.readerId}, opção=${option?.id ?: "padrão"}.")
            if (reader.readerId.equals("X714", ignoreCase = true) && option?.id == "serial") {
                log("X714 serial: busca USB VID=0x0001/PID=0x0001; sem correspondência, escolhe a porta acessível única ou testa várias com #ping/#pong.")
                log("UART interna não tem permissão runtime Android; acesso depende das permissões do dispositivo e do SELinux.")
            }
            log("Conectando em ${reader.displayName} [${reader.readerId}]" +
                (option?.let { " via ${it.label}" } ?: "") + (address?.let { " ($it)" } ?: "") + "...")
            val sent = connInputs.values()
            log("Parâmetros enviados (${sent.size}): " + sent.keys.joinToString().ifEmpty { "nenhum (padrões do leitor)" })
            val request = ConnectionRequest(option, address).withParams(sent)
            log("Aguardando resultado; detalhes de seleção da porta, permissões e setup serão listados abaixo.")
            val ok = manager.connect(reader, request)
            log(if (ok) "CONECTADO em ${reader.displayName}" else "FALHA: ${manager.state.value.lastError}")
            if (!ok && backgroundStarted) ReaderBackgroundService.stop(this@ReaderTestActivity)
        }
    }

    private fun disconnect() {
        try {
            ReaderBackgroundService.stop(this)
            log("Desconexão solicitada; o serviço vai parar o inventário e liberar o leitor.")
        } catch (e: Exception) {
            log("Falha ao parar serviço RFID: ${e.message}")
        }
    }

    private fun toggleRead() {
        if (manager.activeReader == null) return log("Conecte antes de ler.")
        manager.toggleInventory()
    }

    private fun applyConfig() {
        if (manager.activeReader == null) return log("Conecte antes de aplicar a configuração.")
        val base = manager.state.value.config
        val config = base.copy(
            txPower = powerField.text.toString().toIntOrNull() ?: base.txPower,
            rssiFilter = rssiField.text.toString().toIntOrNull() ?: base.rssiFilter,
            region = regionField.text.toString().toIntOrNull() ?: base.region,
            session = sessionSpinner.selectedItemPosition.coerceAtLeast(0),
            inventoryMode = if (modeSpinner.selectedItemPosition == MODE_EPC_ONLY) {
                ReaderConfig.InventoryMode.EPC_ONLY
            } else {
                ReaderConfig.InventoryMode.EPC_TID
            }
        )
        uiScope.launch {
            val ok = manager.applyConfig(config)
            log(if (ok) "Configuração aplicada: $config" else "FALHA ao aplicar configuração.")
        }
    }

    // ---------------------------------------------------------------------
    // Comandos do leitor (reader.commands)
    // ---------------------------------------------------------------------

    private fun updateCommands(reader: IRfidReader?) {
        if (reader === cmdReader) return
        cmdReader = reader
        cmdLinesJob?.cancel()
        val cmds = reader?.commands
        if (reader == null || cmds == null) {
            cmdCard.visibility = View.GONE
            cmdSpecs = emptyList()
            return
        }
        cmdSpecs = cmds.catalog
        cmdSpinner.setItems(cmdSpecs.map { "${it.group}  ·  ${it.label}${if (it.dangerous) "  (!)" else ""}" })
        cmdCard.visibility = View.VISIBLE
        cmdLinesJob = uiScope.launch { cmds.lines.collect { log("leitor: $it") } }
        uiScope.launch {
            val info = reader.readDeviceInfo()
            if (info.isNotEmpty()) {
                log("Configura\u00e7\u00e3o lida do leitor (${info.size}):")
                info.forEach { (k, v) -> log("  $k = $v") }
            }
        }
    }

    private fun onCommandSelected(index: Int) {
        val spec = cmdSpecs.getOrNull(index) ?: return
        cmdDesc.text = spec.description.ifBlank { spec.template }
        renderParams(cmdArgsBox, spec.params, cmdInputs, includeAdvanced = true)
    }

    private fun runCommand() {
        val cmds = manager.activeReader?.commands ?: return log("Conecte antes de enviar comandos.")
        val spec = cmdSpecs.getOrNull(cmdSpinner.selectedItemPosition) ?: return
        val args = cmdInputs.values()
        uiScope.launch {
            val r = cmds.execute(spec.id, args)
            log("CMD ${spec.id} -> ${if (r.ok) "ok" else r.error}  [${r.command}]")
        }
    }

    private fun sendRawCommand() {
        val cmds = manager.activeReader?.commands ?: return log("Conecte antes de enviar comandos.")
        val text = rawField.text.toString().trim()
        if (text.isEmpty()) return
        uiScope.launch {
            val r = cmds.sendRaw(text)
            log("RAW $text -> ${if (r.ok) "ok" else r.error}")
        }
    }

    // ---------------------------------------------------------------------
    // Campos gerados a partir de ReaderParam
    // ---------------------------------------------------------------------

    private fun renderConnectionParams() {
        val reader = selectedReader ?: return
        renderParams(paramsBox, reader.connectionParams(selectedOption), connInputs, showAdvanced)
        if (reader.readerId.equals("X714", ignoreCase = true) && selectedOption?.id == "serial") {
            paramsBox.addView(TextView(this).apply {
                text = "Serial automática: identifica USB VID=0x0001/PID=0x0001; sem correspondência, usa a porta acessível única ou testa várias com #ping/#pong. UART interna depende das permissões do sistema/SELinux, não de permissão runtime Android."
                textSize = 11f
                setTextColor(COLOR_MUTED)
                setPadding(dp(2), dp(3), dp(2), dp(6))
            }, 0)
        }
    }

    /** Campo vazio (ou "(padrão)") não é enviado: vale o padrão do leitor. */
    private fun renderParams(box: LinearLayout, params: List<ReaderParam>, inputs: ParamInputs, includeAdvanced: Boolean) {
        box.removeAllViews()
        inputs.getters.clear()
        val visible = params.filter { includeAdvanced || !it.advanced }
        if (visible.isEmpty()) {
            box.addView(TextView(this).apply {
                text = if (params.isEmpty()) "Automático: sem parâmetros." else "Somente parâmetros avançados."
                textSize = 12f
                setTextColor(COLOR_MUTED)
            })
            return
        }
        visible.groupBy { it.group }.forEach { (group, list) ->
            box.addView(TextView(this).apply {
                text = group.uppercase()
                textSize = 10f
                letterSpacing = 0.08f
                setTextColor(COLOR_MUTED)
                setPadding(dp(2), dp(8), 0, dp(2))
            })
            list.forEach { box.addView(paramView(it, inputs)) }
        }
    }

    private fun paramView(p: ReaderParam, inputs: ParamInputs): View {
        val unit = p.unit?.let { " ($it)" }.orEmpty()
        val range = if (p.min != null || p.max != null) " [${p.min ?: ""}..${p.max ?: ""}]" else ""
        val input: View = when {
            p.type == ParamType.BOOLEAN || p.type == ParamType.CHOICE -> {
                val options = if (p.type == ParamType.BOOLEAN) listOf("true" to "Sim", "false" to "Não")
                else p.options.map { it.value to it.label }
                val sp = Spinner(this)
                val defaultLabel = p.defaultValue?.let { d -> options.firstOrNull { it.first == d }?.second ?: d }
                sp.setItems(listOf("(padrão${defaultLabel?.let { ": $it" } ?: ""})") + options.map { it.second })
                inputs.getters[p.key] = { options.getOrNull(sp.selectedItemPosition - 1)?.first }
                boxed(sp)
            }
            else -> EditText(this).apply {
                textSize = 14f
                hint = p.defaultValue ?: "(vazio = padrão do leitor)"
                background = rounded(COLOR_BG, 10, COLOR_BORDER)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                when {
                    p.type == ParamType.PASSWORD ->
                        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    p.type == ParamType.INT ->
                        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
                    p.multiline -> {
                        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        minLines = 3
                        gravity = Gravity.TOP
                    }
                    else -> inputType = InputType.TYPE_CLASS_TEXT
                }
                if (!p.multiline) setSingleLine()
                inputs.getters[p.key] = { text.toString().trim().ifEmpty { null } }
            }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
            addView(TextView(context).apply {
                text = p.label + unit + range + if (p.required) " *" else ""
                textSize = 11f
                setTextColor(COLOR_TEXT)
                setPadding(dp(2), 0, 0, dp(3))
            })
            if (p.description.isNotBlank()) addView(TextView(context).apply {
                text = p.description
                textSize = 10f
                setTextColor(COLOR_MUTED)
                setPadding(dp(2), 0, 0, dp(3))
            })
            addView(input)
        }
    }

    private fun clearAll() {
        keyDowns = 0; keyUps = 0; triggerPresses = 0; triggerReleases = 0
        inventoryStarts = 0; inventoryStops = 0; totalReads = 0
        lastKey = "-"; lastTag = "-"
        manager.clearTags()
        logLines.clear()
        log("Contadores, tags e log limpos.")
    }

    // ---------------------------------------------------------------------
    // Bluetooth
    // ---------------------------------------------------------------------

    private fun ensureBlePermissions(): Boolean {
        val missing = BlePermissions.missing(this)
        if (missing.isEmpty()) return true
        log("Solicitando permissões de Bluetooth...")
        requestPermissions(missing.toTypedArray(), REQUEST_BLE)
        return false
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_BLE) return
        log(if (BlePermissions.hasAll(this)) "Permissões concedidas. Toque novamente." else "Permissões de Bluetooth negadas.")
    }

    private fun scanDevices() {
        if (scanJob?.isActive == true) {
            scanJob?.cancel()
            return
        }
        if (!ensureBlePermissions()) return
        if (!scanner.isBluetoothEnabled) return log("Bluetooth desligado.")
        devices.clear()
        showDevices()
        scanButton.text = "PARAR"
        log("Buscando dispositivos Bluetooth pareados e disponíveis...")
        scanJob = uiScope.launch {
            try {
                scanner.scan().collect { device ->
                    if (devices.none { it.address == device.address }) {
                        devices += device
                        showDevices()
                    }
                }
            } catch (e: Exception) {
                log("Erro na busca: ${e.message}")
            } finally {
                scanButton.text = "BUSCAR"
                log("Busca finalizada: ${devices.size} dispositivo(s).")
            }
        }
    }

    private fun showDevices() {
        val previous = selectedDevice?.address
        deviceSpinner.setItems(
            devices.map { "${it.name}  ${it.address}${if (it.isPaired) "  (pareado)" else ""}" }.ifEmpty { listOf("nenhum dispositivo") },
            devices.indexOfFirst { it.address == previous }.coerceAtLeast(0)
        )
    }

    // ---------------------------------------------------------------------
    // Seleção de leitor / opções
    // ---------------------------------------------------------------------

    private fun onReaderSelected(reader: IRfidReader) {
        selectedReader = reader
        val options = reader.connectionOptions
        selectedOption = options.firstOrNull()
        optionSpinner.setItems(options.map { it.label })
        readerInfo.text = buildString {
            append("id=${reader.readerId}")
            if (reader.isBle) append(" | BLE")
            val caps = reader.capabilities
            append(" | gatilho: ")
            append(
                when {
                    !caps.usesKeyEventTrigger -> "pelo SDK/protocolo"
                    caps.triggerKeyCodes.isEmpty() -> "qualquer tecla"
                    else -> "teclas " + caps.triggerKeyCodes.sorted().joinToString()
                }
            )
        }
        updateBleRow()
        renderConnectionParams()
    }

    private fun updateBleRow() {
        val needsDevice = selectedOption?.requiresDevice ?: (selectedReader?.isBle == true)
        bleRow.visibility = if (needsDevice) View.VISIBLE else View.GONE
    }

    private fun showConfig(config: ReaderConfig) {
        powerField.setText(config.txPower.toString())
        rssiField.setText(config.rssiFilter.toString())
        regionField.setText(config.region.toString())
        sessionSpinner.setSelection(config.session.coerceIn(0, 3))
        modeSpinner.setSelection(
            if (config.inventoryMode == ReaderConfig.InventoryMode.EPC_ONLY) MODE_EPC_ONLY else MODE_EPC_TID
        )
    }

    // ---------------------------------------------------------------------
    // UI (em código, sem resources/AppCompat)
    // ---------------------------------------------------------------------

    private fun refreshStatus() {
        val s = manager.state.value
        val reader = s.activeReader

        val (connText, connColor) = when {
            s.isConnecting -> "CONECTANDO" to COLOR_WARN
            s.isConnected -> "CONECTADO" to COLOR_OK
            else -> "DESCONECTADO" to COLOR_MUTED
        }
        setPill(connPill, connText, connColor)
        setPill(readPill, if (s.isInventorying) "LENDO" else "PARADO", if (s.isInventorying) COLOR_OK else COLOR_MUTED)
        headerSubtitle.text = if (s.isConnected && reader != null) "${reader.displayName}  ·  ${reader.readerId}" else "Teste geral de leitores RFID"

        uniqueView.text = manager.tags.count.toString()
        readsView.text = totalReads.toString()
        triggerView.text = triggerPresses.toString()

        diagView.text = buildString {
            appendLine("Última tecla : $lastKey")
            appendLine("Teclas       : down=$keyDowns up=$keyUps")
            appendLine("Gatilho      : press=$triggerPresses solta=$triggerReleases")
            appendLine("Leitura      : iniciou ${inventoryStarts}x, parou ${inventoryStops}x")
            append("Última tag   : $lastTag")
            s.lastError?.let { append("\nErro         : $it") }
        }

        readButton.text = if (s.isInventorying) "PARAR LEITURA" else "INICIAR LEITURA"
        readButton.background = buttonBackground(if (s.isInventorying) COLOR_DANGER else COLOR_OK)

        val shown = manager.tags.snapshot().sortedByDescending { it.timestamp }.take(MAX_TAGS_SHOWN)
        tagsView.text = if (shown.isEmpty()) {
            "Nenhuma tag lida"
        } else {
            SpannableStringBuilder().also { sb ->
                shown.forEachIndexed { i, tag ->
                    if (i > 0) sb.append("\n")
                    val start = sb.length
                    sb.append(tag.epc)
                    sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    val detailStart = sb.length
                    sb.append("\n  TID ${tag.tid.ifBlank { "-" }}  ·  RSSI ${tag.rssi.ifBlank { "-" }}  ·  x${tag.readCount}")
                    sb.setSpan(ForegroundColorSpan(COLOR_MUTED), detailStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(RelativeSizeSpan(0.85f), detailStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
    }

    private fun log(message: String) {
        Log.d("ReaderTest", message)
        logLines.addFirst("${timeFormat.format(Date())}  $message")
        while (logLines.size > MAX_LOG_LINES) logLines.removeLast()
        if (::logView.isInitialized) logView.text = logLines.joinToString("\n")
    }

    private fun buildUi(): View {
        window.statusBarColor = COLOR_HEADER

        // Cabeçalho
        connPill = pill()
        readPill = pill()
        headerSubtitle = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFB8C7D9.toInt())
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_HEADER)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(TextView(context).apply {
                text = "SmartX RFID"
                textSize = 22f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.WHITE)
            })
            addView(headerSubtitle)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(10), 0, 0)
                addView(connPill)
                addView(readPill)
            })
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        // Leitor
        readerSpinner = spinner { index -> manager.readers.getOrNull(index)?.let(::onReaderSelected) }
        readerInfo = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(COLOR_MUTED)
            setPadding(dp(2), dp(6), 0, 0)
        }
        content.addView(card("LEITOR", boxed(readerSpinner), readerInfo))

        // Conexão
        optionSpinner = spinner { index ->
            selectedOption = selectedReader?.connectionOptions?.getOrNull(index)
            updateBleRow()
            renderConnectionParams()
        }
        deviceSpinner = spinner { index -> selectedDevice = devices.getOrNull(index) }
        scanButton = button("BUSCAR", COLOR_SECONDARY) { scanDevices() }.also {
            it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        bleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            addView(boxed(deviceSpinner).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(scanButton)
        }
        paramsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val advancedBox = CheckBox(this).apply {
            text = "Mostrar parâmetros avançados"
            textSize = 13f
            setOnCheckedChangeListener { _, checked ->
                showAdvanced = checked
                renderConnectionParams()
            }
        }
        content.addView(
            card(
                "CONEXÃO",
                boxed(optionSpinner),
                bleRow,
                advancedBox,
                paramsBox,
                row(button("CONECTAR", COLOR_PRIMARY) { connect() }, button("DESCONECTAR", COLOR_MUTED) { disconnect() })
            )
        )

        // Configuração (modo de leitura padrão: EPC + TID)
        powerField = numberField()
        rssiField = numberField()
        regionField = numberField()
        sessionSpinner = spinner { }.also { it.setItems(listOf("S0", "S1", "S2", "S3"), 1) }
        modeSpinner = spinner { }.also { it.setItems(listOf("EPC + TID", "Somente EPC"), MODE_EPC_TID) }
        content.addView(
            card(
                "CONFIGURAÇÃO",
                row(labeled("Potência (dBm)", powerField), labeled("RSSI mín.", rssiField), labeled("Região", regionField)),
                row(labeled("Sessão", boxed(sessionSpinner)), labeled("Modo de leitura", boxed(modeSpinner))),
                button("APLICAR CONFIGURAÇÃO", COLOR_SECONDARY) { applyConfig() }.also {
                    it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { setMargins(dp(3), dp(6), dp(3), dp(3)) }
                }
            )
        )

        // Leitura
        readButton = button("INICIAR LEITURA", COLOR_OK) { toggleRead() }.also {
            it.textSize = 17f
            it.layoutParams = LinearLayout.LayoutParams(0, dp(64), 2f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
        }
        uniqueView = statNumber()
        readsView = statNumber()
        triggerView = statNumber()
        content.addView(
            card(
                "LEITURA",
                row(readButton, button("LIMPAR", COLOR_MUTED) { clearAll() }),
                row(stat("ÚNICAS", uniqueView), stat("LEITURAS", readsView), stat("GATILHO", triggerView))
            )
        )

        // Comandos do leitor (visível só quando o leitor conectado oferece reader.commands)
        cmdSpinner = spinner { index -> onCommandSelected(index) }
        cmdDesc = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(COLOR_MUTED)
            setPadding(dp(2), dp(4), 0, dp(4))
        }
        cmdArgsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rawField = EditText(this).apply {
            textSize = 13f
            hint = "comando cru (ex.: get_info)"
            setSingleLine()
            background = rounded(COLOR_BG, 10, COLOR_BORDER)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f)
                .apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
        }
        cmdCard = card(
            "COMANDOS DO LEITOR",
            boxed(cmdSpinner),
            cmdDesc,
            cmdArgsBox,
            button("EXECUTAR", COLOR_SECONDARY) { runCommand() }.also {
                it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
                    .apply { setMargins(dp(3), dp(6), dp(3), dp(3)) }
            },
            row(rawField, button("ENVIAR", COLOR_MUTED) { sendRawCommand() })
        ).apply { visibility = View.GONE }
        content.addView(cmdCard)

        // Tags
        tagsView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(COLOR_TEXT)
        }
        content.addView(card("TAGS RECENTES", tagsView))

        // Diagnóstico
        diagView = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(COLOR_TEXT)
        }
        val anyKey = CheckBox(this).apply {
            text = "Qualquer tecla = gatilho (diagnóstico)"
            textSize = 13f
            setOnCheckedChangeListener { _, checked ->
                anyKeyMode = checked
                log("Modo qualquer tecla: ${if (checked) "LIGADO" else "desligado"}")
            }
        }
        content.addView(card("DIAGNÓSTICO", diagView, anyKey))

        // Log
        logView = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFB8E0C4.toInt())
            background = rounded(COLOR_HEADER, 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        content.addView(card("LOG  ·  mais recente primeiro", logView))

        // Preenche seletores (dispara onReaderSelected para o primeiro leitor)
        readerSpinner.setItems(manager.readers.map { "${it.displayName}  [${it.readerId}]" })
        showDevices()
        log("Leitores: " + manager.readers.joinToString { it.readerId })

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            addView(header)
            addView(ScrollView(context).apply {
                isFillViewport = true
                // Evita que o foco inicial em um campo role a tela para longe do seletor de leitor.
                isFocusableInTouchMode = true
                descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
                addView(content)
                post { requestFocus(); scrollTo(0, 0) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    // ---------------------------------------------------------------------
    // Componentes visuais
    // ---------------------------------------------------------------------

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color)
        if (strokeColor != null) setStroke(dp(1), strokeColor)
    }

    private fun buttonBackground(color: Int) =
        RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), rounded(color, 10), null)

    private fun card(title: String, vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(Color.WHITE, 14, COLOR_BORDER)
        elevation = dp(2).toFloat()
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(0, 0, 0, dp(12)) }
        addView(TextView(context).apply {
            text = title
            textSize = 11f
            letterSpacing = 0.08f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(COLOR_PRIMARY)
            setPadding(dp(2), 0, 0, dp(8))
        })
        views.forEach { addView(it) }
    }

    private fun spinner(onSelected: (Int) -> Unit) = Spinner(this).apply {
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = onSelected(position)
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    /** Moldura arredondada para um Spinner. */
    private fun boxed(spinner: Spinner) = LinearLayout(this).apply {
        background = rounded(COLOR_BG, 10, COLOR_BORDER)
        setPadding(dp(6), 0, dp(6), 0)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
        spinner.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44))
        addView(spinner)
    }

    private fun Spinner.setItems(items: List<String>, selected: Int = 0) {
        adapter = ArrayAdapter(this@ReaderTestActivity, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(selected.coerceIn(0, (items.size - 1).coerceAtLeast(0)))
    }

    private fun numberField() = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
        textSize = 15f
        setSingleLine()
        gravity = Gravity.CENTER
        background = rounded(COLOR_BG, 10, COLOR_BORDER)
        setPadding(dp(8), dp(10), dp(8), dp(10))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    /** Campo com legenda acima, ocupando uma fração igual da linha. */
    private fun labeled(caption: String, field: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
        addView(TextView(context).apply {
            text = caption
            textSize = 11f
            setTextColor(COLOR_MUTED)
            setPadding(dp(2), 0, 0, dp(3))
        })
        addView(field)
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEach { addView(it) }
    }

    private fun button(text: String, color: Int, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 14f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.WHITE)
        background = buttonBackground(color)
        stateListAnimator = null
        isFocusable = false // o gatilho nunca deve "clicar" um botão focado
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
    }

    private fun pill() = TextView(this).apply {
        textSize = 11f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.WHITE)
        setPadding(dp(12), dp(4), dp(12), dp(4))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(0, 0, dp(8), 0) }
    }

    private fun setPill(view: TextView, text: String, color: Int) {
        if (view.text.toString() != text) view.text = text
        if (view.tag != color) {
            view.tag = color
            view.background = rounded(color, 20)
        }
    }

    private fun statNumber() = TextView(this).apply {
        textSize = 24f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(COLOR_TEXT)
        gravity = Gravity.CENTER
        text = "0"
    }

    private fun stat(caption: String, number: TextView) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = rounded(COLOR_BG, 10)
        setPadding(dp(4), dp(8), dp(4), dp(8))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { setMargins(dp(3), dp(6), dp(3), dp(3)) }
        addView(number)
        addView(TextView(context).apply {
            text = caption
            textSize = 10f
            letterSpacing = 0.08f
            gravity = Gravity.CENTER
            setTextColor(COLOR_MUTED)
        })
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val MAX_LOG_LINES = 300
        const val MAX_TAGS_SHOWN = 15
        const val MODE_EPC_TID = 0
        const val MODE_EPC_ONLY = 1
        const val REQUEST_BLE = 1001

        val COLOR_HEADER = 0xFF0D1B2A.toInt()
        val COLOR_BG = 0xFFF2F4F8.toInt()
        val COLOR_BORDER = 0xFFE0E5EC.toInt()
        val COLOR_TEXT = 0xFF1F2933.toInt()
        val COLOR_MUTED = 0xFF7B8794.toInt()
        val COLOR_PRIMARY = 0xFF1565C0.toInt()
        val COLOR_SECONDARY = 0xFF3F51B5.toInt()
        val COLOR_OK = 0xFF1B8E3E.toInt()
        val COLOR_WARN = 0xFFE08A00.toInt()
        val COLOR_DANGER = 0xFFC62828.toInt()
    }
}
