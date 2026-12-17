package com.smartx.rfid.readertests.xgrid

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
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

/** Ferramenta manual para testar autenticação e keepalive do XGrid. */
class XGridTestActivity : Activity() {
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var urlInput: EditText
    private lateinit var usernameInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var healthButton: Button
    private lateinit var loginButton: Button
    private lateinit var connectionTestButton: Button
    private lateinit var keepAliveButton: Button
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
        hero.addView(label("Login e envio de keepalive com payload de diagnóstico RFID.", 14, Color.rgb(220, 230, 238), false))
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
        passwordInput = editField("Senha XGrid", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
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

        content.addView(sectionTitle("02  ·  Log de execução"))
        val logCard = card()
        logCard.addView(label("EVENTOS DE REDE E AUTENTICAÇÃO", 11, MUTED, true))
        logsScroll = ScrollView(this).apply {
            isFillViewport = true
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = rounded(Color.rgb(247, 249, 251), 12, BORDER)
        }
        logs = label("", 12, INK, false).apply {
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            setTextIsSelectable(true)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        logsScroll.addView(logs, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        logCard.addView(logsScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(250)).apply {
            topMargin = dp(9)
        })
        logCard.addView(secondaryButton("Limpar logs") { logs.text = "" }, marginTop(10))
        content.addView(logCard, matchWidth())

        content.addView(label(
            "O app envia para /api/xscan/keepalive um payload de teste semelhante ao XSCAN. As informações do leitor e da configuração são dados fixos de demonstração; somente hardwareId é obtido do dispositivo.",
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
            XGrid(baseUrl, username, password)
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
