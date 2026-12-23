package com.smartx.rfid.readertests.xgrid

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.content.Context
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.smartx.rfid.license.LicenseManager
import com.smartx.rfid.xgrid.XGrid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Ferramenta manual para testar autenticação, keepalive e endpoints de objetos/ações do XGrid. */
class XGridTestActivity : Activity() {
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var urlInput: EditText
    private lateinit var usernameInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var healthButton: Button
    private lateinit var loginButton: Button
    private lateinit var connectionTestButton: Button
    private lateinit var keepAliveButton: Button
    private lateinit var objectsButton: Button
    private lateinit var actionsButton: Button
    private lateinit var executeActionButton: Button
    private lateinit var epcsInput: EditText
    private lateinit var actionIdInput: EditText
    private lateinit var tagsInput: EditText
    private lateinit var inventoryIdInput: EditText
    private lateinit var inventoriesButton: Button
    private lateinit var exportInventoryButton: Button
    private lateinit var submitReadingsButton: Button
    private lateinit var logs: TextView
    private lateinit var logsScroll: ScrollView
    private var xgrid: XGrid? = null
    private var sessionAuthenticated = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = DARK
        window.navigationBarColor = PAGE
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        setContentView(buildScreen())
        appendLog("XGrid Lab iniciado")
        appendLog(if (BuildConfig.XGRID_BASE_URL.isBlank()) {
            "URL não configurada: informe a URL do XGrid em reader_tests/xgrid/config.json ou neste campo."
        } else {
            "URL carregada da configuração: ${BuildConfig.XGRID_BASE_URL}"
        })
        appendLog("O hardwareId do payload será o ANDROID_ID original deste dispositivo, conforme LicenseManager.")
    }

    override fun onDestroy() {
        activityScope.cancel()
        super.onDestroy()
    }

    private fun buildScreen(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(PAGE)
            clipToPadding = false
            setPadding(dp(18), dp(16), dp(18), dp(24))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(content)

        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(23), dp(22), dp(22))
            background = rounded(DARK, 22)
        }
        hero.addView(label("SMARTX  /  DEVELOPER TOOLS", 11, Color.rgb(151, 196, 220), true))
        hero.addView(label("XGrid Lab", 29, Color.WHITE, true).apply {
            setPadding(0, dp(7), 0, dp(4))
        })
        hero.addView(label("Login, consulta de objetos e teste das ações XScan.", 14, Color.rgb(220, 230, 238), false))
        content.addView(hero, matchWidth())

        content.addView(sectionTitle("01  ·  Conexão e login"))
        val loginCard = card()
        loginCard.addView(fieldLabel("URL BASE DO XGRID"))
        urlInput = editField("https://servidor-xgrid", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply {
            setText(BuildConfig.XGRID_BASE_URL)
        }
        loginCard.addView(urlInput, marginTop(6))
        loginCard.addView(fieldLabel("USUÁRIO").apply { setPadding(0, dp(14), 0, dp(0)) })
        usernameInput = editField("Usuário XGrid", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        loginCard.addView(usernameInput, marginTop(6))
        loginCard.addView(fieldLabel("SENHA").apply { setPadding(0, dp(14), 0, dp(0)) })
        passwordInput = editField("Senha XGrid", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            transformationMethod = PasswordTransformationMethod.getInstance()
        }
        loginCard.addView(passwordInput, marginTop(6))
        healthButton = secondaryButton("Verificar serviço (/health)", ::testHealth)
        loginCard.addView(healthButton, marginTop(14))
        loginButton = primaryButton("Entrar e enviar payload de teste", ::loginAndSend)
        loginCard.addView(loginButton, marginTop(8))
        connectionTestButton = secondaryButton("Testar conexão (/api/auth/me)", ::testConnection).apply {
            isEnabled = false
        }
        loginCard.addView(connectionTestButton, marginTop(8))
        keepAliveButton = secondaryButton("Enviar keepalive novamente", ::sendKeepAlive).apply {
            isEnabled = false
        }
        loginCard.addView(keepAliveButton, marginTop(8))
        content.addView(loginCard, matchWidth())

        content.addView(sectionTitle("02  ·  Rotas XScan e objetos"))
        val endpointsCard = card()
        endpointsCard.addView(fieldLabel("EPCS PARA BUSCA (SEPARADOS POR LINHA OU VÍRGULA)"))
        epcsInput = multiLineEditField(
            "Um EPC por linha",
            "000000000000000000000001\n000000000000000000000002",
            minLines = 2,
            maxLines = 4
        )
        endpointsCard.addView(epcsInput, marginTop(6))
        objectsButton = secondaryButton("Buscar objetos (/api/objects/get_objects_by_epcs)", ::getObjectsByEpcs).apply {
            isEnabled = false
        }
        endpointsCard.addView(objectsButton, marginTop(10))
        actionsButton = secondaryButton("Listar ações (/api/xscan/actions)", ::getXscanActions).apply {
            isEnabled = false
        }
        endpointsCard.addView(actionsButton, marginTop(8))
        endpointsCard.addView(fieldLabel("ID DA AÇÃO").apply { setPadding(0, dp(14), 0, 0) })
        actionIdInput = editField("Ex.: 12", InputType.TYPE_CLASS_NUMBER).apply { setText("12") }
        endpointsCard.addView(actionIdInput, marginTop(6))
        endpointsCard.addView(fieldLabel("TAGS EM JSON (ARRAY DE OBJETOS)").apply {
            setPadding(0, dp(14), 0, 0)
        })
        tagsInput = multiLineEditField(
            "Cole um array JSON com as tags",
            """[
  {
    "epc": "000000000000000000000001",
    "tid": "e28000000000000000000001",
    "antenna": 1,
    "rssi": -45.2,
    "timestamp": "2026-12-22T14:44:19.263Z",
    "count": 1
  }
]""",
            minLines = 7,
            maxLines = 12
        )
        endpointsCard.addView(tagsInput, marginTop(6))
        executeActionButton = secondaryButton("Executar ação (/api/xscan/actions/execute)", ::executeXscanAction).apply {
            isEnabled = false
        }
        endpointsCard.addView(executeActionButton, marginTop(10))
        content.addView(endpointsCard, matchWidth())

        content.addView(sectionTitle("03  ·  Inventários RFID"))
        val inventoryCard = card()
        inventoryCard.addView(fieldLabel("ID DO INVENTÁRIO (EXPORTAR / ENVIAR)"))
        inventoryIdInput = editField("Ex.: 81", InputType.TYPE_CLASS_NUMBER)
        inventoryCard.addView(inventoryIdInput, marginTop(6))
        inventoriesButton = secondaryButton("Listar meus inventários", ::getMyInventories).apply {
            isEnabled = false
        }
        inventoryCard.addView(inventoriesButton, marginTop(10))
        exportInventoryButton = secondaryButton("Exportar tags esperadas", ::exportInventory).apply {
            isEnabled = false
        }
        inventoryCard.addView(exportInventoryButton, marginTop(8))
        submitReadingsButton = secondaryButton("Enviar lista completa de EPCs", ::submitInventoryReadings).apply {
            isEnabled = false
        }
        inventoryCard.addView(submitReadingsButton, marginTop(8))
        inventoryCard.addView(label("O envio encerra a coleta; use os EPCs acima e envie a lista completa, inclusive vazia.", 12, MUTED, false).apply {
            setPadding(0, dp(9), 0, 0)
        })
        content.addView(inventoryCard, matchWidth())

        content.addView(sectionTitle("04  ·  Log de execução"))
        val logCard = card()
        logCard.addView(label("EVENTOS DE REDE E AUTENTICAÇÃO", 11, MUTED, true))
        logCard.addView(label("Deslize dentro da área para percorrer o histórico.", 11, MUTED, false).apply {
            setPadding(0, dp(4), 0, 0)
        })
        logsScroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            isSmoothScrollingEnabled = true
            scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = rounded(Color.rgb(247, 249, 251), 12, BORDER)
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                        view.parent.requestDisallowInterceptTouchEvent(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        view.parent.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
        }
        logs = label("", 12, INK, false).apply {
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            // Deixa os gestos de toque para o ScrollView interno, sem ativar seleção de texto.
            setTextIsSelectable(false)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        logsScroll.addView(logs, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        logCard.addView(logsScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(250)).apply {
            topMargin = dp(9)
        })
        logCard.addView(secondaryButton("Limpar logs") { logs.text = "" }, marginTop(10))
        content.addView(logCard, matchWidth())

        content.addView(label(
            "As três rotas novas usam o hardwareId real deste dispositivo. Faça login antes de consultá-las ou executar uma ação.",
            12,
            MUTED,
            false
        ).apply { setPadding(dp(4), dp(14), dp(4), 0) }, matchWidth())
        return scroll
    }

    private fun loginAndSend() {
        hideKeyboard()
        val baseUrl = urlInput.text.toString().trim()
        val username = usernameInput.text.toString().trim()
        val password = passwordInput.text.toString()
        if (baseUrl.isBlank() || username.isBlank() || password.isBlank()) {
            appendLog("Informe URL, usuário e senha para autenticar.")
            Toast.makeText(this, "Preencha URL, usuário e senha", Toast.LENGTH_SHORT).show()
            return
        }

        setBusy(true)
        sessionAuthenticated = false
        appendLog("Iniciando login em $baseUrl/api/auth/login")
        val client = try {
            XGrid(applicationContext, baseUrl, username, password)
        } catch (error: Exception) {
            setBusy(false)
            appendLog("URL inválida: ${error.message}")
            return
        }
        xgrid = client
        activityScope.launch {
            try {
                if (!client.login()) {
                    xgrid = null
                    appendLog("Login recusado: role master não é aceita por este fluxo.")
                    return@launch
                }
                sessionAuthenticated = true
                keepAliveButton.isEnabled = true
                connectionTestButton.isEnabled = true
                appendLog("Login concluído${client.getProfileName()?.let { " — perfil: $it" }.orEmpty()}.")
                client.getCompanyName()?.let { appendLog("Empresa: $it") }
                client.getExpiresAt()?.let { appendLog("Token válido até ${formatInstant(it)}") }
                appendLog("Enviando payload de teste para /api/xscan/keepalive")
                val response = client.keepAlive(buildTestPayload())
                appendLog("Keepalive respondeu com sucesso: ${response.ifBlank { "(resposta vazia)" }}")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                appendLog("Falha: ${error.message ?: error::class.java.simpleName}")
            } finally {
                setBusy(false)
            }
        }
    }

    private fun testHealth() {
        val baseUrl = urlInput.text.toString().trim()
        if (baseUrl.isBlank()) {
            appendLog("Informe a URL base para testar /health.")
            return
        }
        val client = try {
            XGrid(baseUrl)
        } catch (error: Exception) {
            appendLog("URL inválida: ${error.message}")
            return
        }

        setBusy(true)
        appendLog("Verificando disponibilidade em $baseUrl/health (sem autenticação)")
        activityScope.launch {
            try {
                val response = client.checkHealth()
                appendLog("Serviço disponível: ${response.ifBlank { "(resposta vazia)" }}")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                appendLog("Falha na verificação de /health: ${error.message ?: error::class.java.simpleName}")
            } finally {
                setBusy(false)
            }
        }
    }

    private fun testConnection() {
        val client = xgrid
        if (client == null || !sessionAuthenticated) {
            appendLog("Faça login antes de testar a conexão.")
            return
        }
        setBusy(true)
        appendLog("Testando conexão autenticada em /api/auth/me")
        activityScope.launch {
            try {
                val response = client.checkConnection()
                appendLog("Conexão validada: ${response.ifBlank { "(resposta vazia)" }}")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                appendLog("Falha no teste de conexão: ${error.message ?: error::class.java.simpleName}")
            } finally {
                setBusy(false)
            }
        }
    }

    private fun sendKeepAlive() {
        val client = xgrid
        if (client == null || !client.isAuthenticated()) {
            appendLog("Sem sessão válida. Faça login novamente.")
            keepAliveButton.isEnabled = false
            return
        }
        setBusy(true)
        appendLog("Enviando novo payload de teste para /api/xscan/keepalive")
        activityScope.launch {
            try {
                val response = client.keepAlive(buildTestPayload())
                appendLog("Keepalive respondeu com sucesso: ${response.ifBlank { "(resposta vazia)" }}")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                appendLog("Falha no keepalive: ${error.message ?: error::class.java.simpleName}")
            } finally {
                setBusy(false)
            }
        }
    }

    /** Consulta objetos usando os EPCs digitados na tela e registra a lista retornada. */
    private fun getObjectsByEpcs() {
        val client = authenticatedClient() ?: return
        val epcs = epcsInput.text.toString()
            .split(Regex("[,\\s]+"))
            .map(String::trim)
            .filter(String::isNotEmpty)
        if (epcs.isEmpty()) {
            appendLog("Informe ao menos um EPC para consultar objetos.")
            return
        }
        setBusy(true)
        appendLog("Consultando /api/objects/get_objects_by_epcs com ${epcs.size} EPC(s)")
        activityScope.launch {
            try {
                val objects = client.getObjectsByEpcs(epcs)
                val json = JSONArray().apply { objects.forEach { put(JSONObject(it)) } }
                appendLog("Objetos encontrados (${objects.size}):\n${json.toString(2)}")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                appendLog("Falha na busca de objetos: ${error.message ?: error::class.java.simpleName}")
            } finally {
                setBusy(false)
            }
        }
    }

    /** Lista as ações XScan disponíveis para o hardwareId real do aparelho. */
    private fun getXscanActions() {
        val client = authenticatedClient() ?: return
        setBusy(true)
        appendLog("Consultando ações em /api/xscan/actions para este dispositivo")
        activityScope.launch {
            try {
                val actions = client.getXscanActions()
                val json = JSONArray().apply { actions.forEach { put(JSONObject(it)) } }
                appendLog("Ações disponíveis (${actions.size}):\n${json.toString(2)}")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                appendLog("Falha ao listar ações: ${error.message ?: error::class.java.simpleName}")
            } finally {
                setBusy(false)
            }
        }
    }

    /** Executa a ação informada com o array JSON de tags editado na tela. */
    private fun executeXscanAction() {
        val client = authenticatedClient() ?: return
        val actionId = actionIdInput.text.toString().toIntOrNull()
        if (actionId == null) {
            appendLog("Informe um ID numérico para a ação.")
            return
        }
        val tags = try {
            val array = JSONArray(tagsInput.text.toString())
            (0 until array.length()).map { index ->
                array.opt(index) as? JSONObject
                    ?: throw IllegalArgumentException("O item na posição $index não é um objeto JSON")
            }
        } catch (error: Exception) {
            appendLog("JSON de tags inválido: ${error.message ?: error::class.java.simpleName}")
            return
        }
        setBusy(true)
        appendLog("Executando ação $actionId com ${tags.size} tag(s) em /api/xscan/actions/execute")
        activityScope.launch {
            try {
                val response = client.executeXscanAction(actionId, tags)
                appendLog("Ação executada: ${response.ifBlank { "(resposta vazia)" }}")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                appendLog("Falha ao executar ação: ${error.message ?: error::class.java.simpleName}")
            } finally {
                setBusy(false)
            }
        }
    }

    /** Demonstra a consulta paginada dos inventários atribuídos ao usuário. */
    private fun getMyInventories() = runInventoryCall("Listando /api/inventories/my_inventories") { client ->
        JSONObject(client.getMyInventories()).toString(2)
    }

    /** Demonstra a exportação padrão, com tags esperadas ainda não encontradas. */
    private fun exportInventory() = runInventoryCall("Exportando /api/inventories/export/{id}") { client ->
        JSONObject(client.exportInventory(inventoryId())).toString(2)
    }

    /** Envia a lista completa (inclusive vazia) e finaliza a coleta do inventário. */
    private fun submitInventoryReadings() = runInventoryCall("Enviando EPCs para /api/inventories/{id}/readings") { client ->
        val epcs = epcsInput.text.toString().split(Regex("[,\\s]+")).filter(String::isNotBlank)
        client.submitInventoryReadings(inventoryId(), epcs)
    }

    private fun runInventoryCall(label: String, request: suspend (XGrid) -> String) {
        val client = authenticatedClient() ?: return
        val id = runCatching { inventoryId() }.getOrNull()
        if (label.contains("{id}") && id == null) {
            appendLog("Informe um ID numérico de inventário maior que zero.")
            return
        }
        setBusy(true)
        appendLog(label)
        activityScope.launch {
            try {
                appendLog(request(client).ifBlank { "Resposta vazia" })
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                appendLog("Falha na rota de inventários: ${error.message ?: error::class.java.simpleName}")
            } finally {
                setBusy(false)
            }
        }
    }

    private fun inventoryId(): Int = inventoryIdInput.text.toString().toIntOrNull()
        ?.takeIf { it > 0 } ?: throw IllegalArgumentException("ID inválido")

    /** Retorna o cliente somente quando a sessão estiver autenticada e o token continuar válido. */
    private fun authenticatedClient(): XGrid? {
        val client = xgrid
        if (client == null || !sessionAuthenticated || !client.isAuthenticated()) {
            appendLog("Sem sessão válida. Faça login novamente.")
            return null
        }
        return client
    }

    private fun buildTestPayload(): JSONObject {
        // Usa o mesmo ANDROID_ID original fornecido pelo LicenseManager, sem hash.
        val hardwareId = LicenseManager.androidHardwareId(applicationContext)
        val device = JSONObject()
            .put("hardwareId", hardwareId)
            .put("manufacturer", "Janam")
            .put("brand", "Janam")
            .put("model", "XR2")
            .put("device", "XR2")
            .put("product", "XR2")
            .put("androidVersion", "13")
            .put("sdkInt", "33")
            .put("appName", "XSCAN")
            .put("appVersion", "9.2.2")
        val gps = JSONObject()
            .put("available", false)
            .put("latitude", JSONObject.NULL)
            .put("longitude", JSONObject.NULL)
        val reader = JSONObject()
            .put("model", "XR2")
            .put("type", "XR2")
            .put("connected", true)
            .put("reading", false)
            .put("info", JSONObject())
        val readerConfig = JSONObject()
            .put("txPower", 30)
            .put("session", 1)
            .put("rssiFilter", -120)
            .put("inventoryMode", "EPC_TID")
            .put("region", -1)
            .put("_inventoryMode", JSONArray().put("EPC_ONLY").put("EPC_TID"))
        val appConfig = JSONObject()
            .put("buzzerEnabled", false)
            .put("readTid", true)
            .put("rssiFilter", -120)
            .put("prefixes", JSONArray())
        val apiConfig = JSONObject()
            .put("enabled", true)
            .put("port", 5000)
            .put("bindAddress", "0.0.0.0")
            .put("requireAuth", false)
            .put("cors", true)
            .put("openapiEnabled", true)
            .put("startOnBoot", true)
            .put("autoConnectOnStart", true)
            .put("keepAwake", true)
            .put("maxBodyBytes", 262144)
            .put("tagsPageSizeDefault", 100)
            .put("tagsPageSizeMax", 5000)
            .put("notificationChannelName", "Serviço RFID")
        val config = JSONObject()
            .put("reader", readerConfig)
            .put("app", appConfig)
            .put("api", apiConfig)
        val api = JSONObject()
            .put("serviceRunning", true)
            .put("startedAt", "2026-12-17T13:57:56.518Z")
            .put("uptimeSeconds", 981)
            .put("triggerServiceActive", true)
            .put("enabled", true)
            .put("running", true)
            .put("port", 5000)
            .put("urls", JSONArray().put("http://192.168.0.69:5000"))
            .put("authRequired", false)
            .put("error", JSONObject.NULL)
        return JSONObject()
            .put("device", device)
            .put("gps", gps)
            .put("reader", reader)
            .put("config", config)
            .put("api", api)
    }

    private fun appendLog(message: String) {
        val timestamp = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.getDefault())
            .withZone(ZoneId.systemDefault()).format(Instant.now())
        val existing = logs.text.toString().lineSequence().filter { it.isNotBlank() }.toMutableList()
        existing += "[$timestamp] $message"
        logs.text = existing.takeLast(MAX_LOG_LINES).joinToString("\n")
        logsScroll.post { logsScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun setBusy(busy: Boolean) {
        healthButton.isEnabled = !busy
        loginButton.isEnabled = !busy
        connectionTestButton.isEnabled = !busy && sessionAuthenticated
        keepAliveButton.isEnabled = !busy && sessionAuthenticated && xgrid?.isAuthenticated() == true
        val canCallApi = !busy && sessionAuthenticated && xgrid?.isAuthenticated() == true
        objectsButton.isEnabled = canCallApi
        actionsButton.isEnabled = canCallApi
        executeActionButton.isEnabled = canCallApi
        inventoriesButton.isEnabled = canCallApi
        exportInventoryButton.isEnabled = canCallApi
        submitReadingsButton.isEnabled = canCallApi
        loginButton.text = if (busy) "Processando…" else "Entrar e enviar payload de teste"
    }

    private fun hideKeyboard() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(passwordInput.windowToken, 0)
        passwordInput.clearFocus()
    }

    private fun formatInstant(value: Instant): String = DateTimeFormatter
        .ofPattern("dd/MM/yyyy HH:mm:ss", Locale.getDefault())
        .withZone(ZoneId.systemDefault())
        .format(value)

    private fun sectionTitle(value: String) = label(value, 15, INK, true).apply {
        setPadding(dp(3), dp(22), dp(3), dp(10))
    }

    private fun fieldLabel(value: String) = label(value, 11, MUTED, true)

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(17), dp(17), dp(17), dp(17))
        background = rounded(Color.WHITE, 18, BORDER)
        elevation = dp(2).toFloat()
    }

    private fun editField(hintText: String, inputTypeValue: Int) = EditText(this).apply {
        hint = hintText
        inputType = inputTypeValue
        setSingleLine(true)
        textSize = 14f
        setTextColor(INK)
        setHintTextColor(MUTED)
        setPadding(dp(13), dp(11), dp(13), dp(11))
        background = rounded(Color.rgb(247, 249, 251), 12, BORDER)
    }

    private fun multiLineEditField(
        hintText: String,
        initialText: String,
        minLines: Int,
        maxLines: Int
    ) = EditText(this).apply {
        hint = hintText
        setText(initialText)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setSingleLine(false)
        setMinLines(minLines)
        setMaxLines(maxLines)
        gravity = Gravity.TOP or Gravity.START
        textSize = 13f
        setTextColor(INK)
        setHintTextColor(MUTED)
        setPadding(dp(13), dp(11), dp(13), dp(11))
        background = rounded(Color.rgb(247, 249, 251), 12, BORDER)
    }

    private fun label(value: String, size: Int, color: Int, bold: Boolean) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER_VERTICAL
        includeFontPadding = true
    }

    private fun primaryButton(title: String, action: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        textSize = 13f
        setTextColor(Color.WHITE)
        background = rounded(ACCENT, 12)
        setOnClickListener { action() }
    }

    private fun secondaryButton(title: String, action: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        textSize = 13f
        setTextColor(DARK)
        background = rounded(Color.rgb(232, 239, 245), 12)
        setOnClickListener { action() }
    }

    private fun rounded(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        stroke?.let { setStroke(dp(1), it) }
    }

    private fun matchWidth() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun marginTop(value: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(value) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val MAX_LOG_LINES = 250
        val PAGE = Color.rgb(244, 247, 250)
        val DARK = Color.rgb(13, 35, 57)
        val ACCENT = Color.rgb(0, 119, 160)
        val INK = Color.rgb(29, 43, 58)
        val MUTED = Color.rgb(104, 119, 135)
        val BORDER = Color.rgb(226, 232, 238)
    }
}
