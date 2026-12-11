package com.smartx.rfid.readertests.license

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.smartx.rfid.license.LicenseData
import com.smartx.rfid.license.LicenseManager
import com.smartx.rfid.license.LicenseValidationResult
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Ferramenta manual para testar o fluxo Android → emissor Python → validação Android. */
class LicenseTestActivity : Activity() {
    private lateinit var licenseManager: LicenseManager
    private lateinit var requestValue: TextView
    private lateinit var deviceValue: TextView
    private lateinit var licenseInput: EditText
    private lateinit var statusTitle: TextView
    private lateinit var statusDetails: TextView
    private lateinit var resultValue: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        licenseManager = LicenseManager(applicationContext)
        window.statusBarColor = Color.rgb(13, 35, 57)
        window.navigationBarColor = Color.rgb(244, 247, 250)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        setContentView(buildScreen())
        refreshRequest()
    }

    private fun buildScreen(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(PAGE)
            clipToPadding = false
            setPadding(dp(18), dp(16), dp(18), dp(28))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        scroll.addView(content)

        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(24), dp(22), dp(22))
            background = rounded(DARK, 22)
        }
        hero.addView(label("SMARTX  /  DEVELOPER TOOLS", 11, Color.rgb(151, 196, 220), true))
        hero.addView(label("License Lab", 29, Color.WHITE, true).apply {
            setPadding(0, dp(7), 0, dp(4))
        })
        hero.addView(label(
            "Gere o pedido neste Android, emita a licença pelo Python e valide a assinatura aqui.",
            14,
            Color.rgb(220, 230, 238),
            false
        ))
        content.addView(hero, matchWidth())

        content.addView(sectionTitle("01  ·  Pedido de ativação"))
        val requestCard = card()
        requestCard.addView(label("ID DO DISPOSITIVO", 11, MUTED, true))
        deviceValue = monoValue()
        requestCard.addView(deviceValue, marginTop(6))
        requestCard.addView(label("STRING PARA ENVIAR AO EMISSOR PYTHON", 11, MUTED, true).apply {
            setPadding(0, dp(16), 0, dp(6))
        })
        requestValue = monoValue(maxLines = 5)
        requestCard.addView(requestValue)
        requestCard.addView(buttonRow(
            secondaryButton("Atualizar pedido", ::refreshRequest),
            primaryButton("Copiar pedido") { copyToClipboard("Pedido de licença", requestValue.text.toString()) }
        ), marginTop(14))
        content.addView(requestCard, matchWidth())

        content.addView(sectionTitle("02  ·  Validar licença"))
        val validationCard = card()
        validationCard.addView(label("LICENÇA EMITIDA PELO PYTHON", 11, MUTED, true))
        licenseInput = EditText(this).apply {
            hint = "Cole aqui a string Base64 da licença"
            setTextColor(INK)
            setHintTextColor(Color.rgb(142, 153, 165))
            textSize = 14f
            gravity = Gravity.TOP or Gravity.START
            minLines = 4
            maxLines = 8
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setPadding(dp(13), dp(12), dp(13), dp(12))
            background = rounded(Color.rgb(247, 249, 251), 12, BORDER)
        }
        validationCard.addView(licenseInput, marginTop(8))
        validationCard.addView(buttonRow(
            secondaryButton("Limpar") {
                licenseInput.text.clear()
                showIdleStatus()
            },
            primaryButton("Validar licença", ::validateLicense)
        ), marginTop(12))
        val statusPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = rounded(Color.rgb(247, 249, 251), 12, BORDER)
        }
        statusTitle = label("Aguardando validação", 14, INK, true)
        statusDetails = label("A licença será verificada localmente com a chave pública configurada.", 13, MUTED, false)
        statusPanel.addView(statusTitle)
        statusPanel.addView(statusDetails, marginTop(4))
        validationCard.addView(statusPanel, marginTop(14))
        resultValue = label("", 13, INK, false).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(0, dp(12), 0, 0)
        }
        validationCard.addView(resultValue)
        content.addView(validationCard, matchWidth())

        content.addView(label(
            "O ID exibido já está em SHA-256. No emissor Python, use o hardware_id recebido no pedido ao chamar create_license().",
            12,
            MUTED,
            false
        ).apply { setPadding(dp(4), dp(16), dp(4), 0) }, matchWidth())
        return scroll
    }

    private fun refreshRequest() {
        try {
            deviceValue.text = licenseManager.getHardwareId()
            requestValue.text = licenseManager.buildLicenseRequestString()
            showIdleStatus()
        } catch (error: Exception) {
            deviceValue.text = "Indisponível"
            requestValue.text = ""
            statusTitle.text = "Não foi possível gerar o pedido"
            statusTitle.setTextColor(ERROR)
            statusDetails.text = error.message ?: "ANDROID_ID indisponível"
        }
    }

    private fun validateLicense() {
        hideKeyboard()
        val value = licenseInput.text.toString().trim()
        if (value.isEmpty()) {
            showStatus("Cole uma licença para validar", "Nenhuma licença foi informada.", ERROR)
            resultValue.text = ""
            return
        }

        when (val result = licenseManager.loadLicense(value)) {
            is LicenseValidationResult.Valid -> showValidLicense(result.license)
            is LicenseValidationResult.Invalid -> {
                showStatus("Licença não aprovada", "${result.error}: ${result.message}", ERROR)
                resultValue.text = ""
            }
        }
    }

    private fun showValidLicense(license: LicenseData) {
        val expiration = license.expiresAt?.let {
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss", Locale.getDefault())
                .withZone(ZoneId.systemDefault()).format(it)
        } ?: "Sem expiração"
        showStatus("Licença válida", "Assinatura, dispositivo e validade confirmados.", SUCCESS)
        resultValue.text = buildString {
            appendLine("HARDWARE ID  ${license.hardwareId}")
            appendLine("EXPIRA EM    $expiration")
            license.attributes.filterKeys { it != "hardware_id" && it != "expires" }
                .forEach { (key, value) -> appendLine("$key  $value") }
        }.trimEnd()
    }

    private fun showIdleStatus() {
        statusTitle.text = "Aguardando validação"
        statusTitle.setTextColor(INK)
        statusDetails.text = "A licença será verificada localmente com a chave pública configurada."
        resultValue.text = ""
    }

    private fun showStatus(title: String, details: String, color: Int) {
        statusTitle.text = title
        statusTitle.setTextColor(color)
        statusDetails.text = details
    }

    private fun copyToClipboard(label: String, value: String) {
        if (value.isBlank()) {
            Toast.makeText(this, "Não há conteúdo para copiar", Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, "$label copiado", Toast.LENGTH_SHORT).show()
    }

    private fun hideKeyboard() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(licenseInput.windowToken, 0)
        licenseInput.clearFocus()
    }

    private fun sectionTitle(value: String) = label(value, 15, INK, true).apply {
        setPadding(dp(3), dp(23), dp(3), dp(10))
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(17), dp(17), dp(17), dp(17))
        background = rounded(Color.WHITE, 18, BORDER)
        elevation = dp(2).toFloat()
    }

    private fun monoValue(maxLines: Int = 3) = label("", 12, INK, false).apply {
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        this.maxLines = maxLines
        setPadding(dp(12), dp(11), dp(12), dp(11))
        background = rounded(Color.rgb(247, 249, 251), 11, BORDER)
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

    private fun buttonRow(first: Button, second: Button) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(first, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        addView(second, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(8) })
    }

    private fun rounded(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        stroke?.let { setStroke(dp(1), it) }
    }

    private fun matchWidth() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun marginTop(value: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp(value)
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private val PAGE = Color.rgb(244, 247, 250)
        private val DARK = Color.rgb(13, 35, 57)
        private val ACCENT = Color.rgb(0, 119, 160)
        private val INK = Color.rgb(29, 43, 58)
        private val MUTED = Color.rgb(104, 119, 135)
        private val BORDER = Color.rgb(226, 232, 238)
        private val SUCCESS = Color.rgb(24, 132, 89)
        private val ERROR = Color.rgb(187, 54, 54)
    }
}
