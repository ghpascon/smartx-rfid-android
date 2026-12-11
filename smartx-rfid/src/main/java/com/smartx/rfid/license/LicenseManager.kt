package com.smartx.rfid.license

import android.content.Context
import android.provider.Settings
import com.smartx.rfid.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/**
 * Cria pedidos de ativação Android e valida licenças emitidas pelo LicenseManager Python.
 *
 * O formato compatível é Base64(payload UTF-8 + "||" + assinatura RSA), com payload JSON,
 * RSA PKCS#1 v1.5 e SHA-256. A chave privada nunca deve ser incluída no aplicativo.
 */
class LicenseManager @JvmOverloads constructor(
    context: Context,
    val publicKeyPem: String = BuildConfig.PUBLIC_LICENSE_KEY,
    private val hardwareIdProvider: () -> String = { androidHardwareId(context.applicationContext) },
    private val clock: Clock = Clock.systemDefaultZone()
) {
    private val parsedPublicKey: PublicKey? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        runCatching { parsePublicKey(publicKeyPem) }.getOrNull()
    }

    var licenseData: LicenseData? = null
        private set

    /** ID estável por dispositivo, calculado a partir do ANDROID_ID e não do ID de instalação. */
    fun getHardwareId(): String = hardwareIdProvider().also {
        require(it.isNotBlank()) { "O identificador do dispositivo está vazio" }
    }

    /**
     * Gera Base64(JSON) compatível com `parse_license_request_string()` do Python.
     * O ID retornado deve ser passado ao emissor Python como `hardware_id` ao criar a licença.
     */
    @JvmOverloads
    fun buildLicenseRequestString(hardwareId: String = getHardwareId()): String {
        require(hardwareId.isNotBlank()) { "O identificador do dispositivo está vazio" }
        require(publicKeyPem.isNotBlank()) { "A chave pública não está configurada" }
        // A ordem e os espaços correspondem ao json.dumps(..., sort_keys=True) do Python.
        val json = "{\"hardware_id\": ${JSONObject.quote(hardwareId)}, " +
            "\"public_key\": ${JSONObject.quote(publicKeyPem)}}"
        return Base64.getEncoder().encodeToString(json.toByteArray(StandardCharsets.UTF_8))
    }

    /** Valida sem alterar o estado carregado. Use [loadLicense] para guardar a licença aprovada. */
    @JvmOverloads
    fun validate(licenseString: String, expectedHardwareId: String = getHardwareId()): LicenseValidationResult {
        if (expectedHardwareId.isBlank()) {
            return invalid(LicenseValidationError.INVALID_DEVICE_ID, "O identificador do dispositivo está vazio")
        }
        val key = parsedPublicKey ?: return invalid(
            LicenseValidationError.INVALID_PUBLIC_KEY,
            "A chave pública configurada não é uma chave RSA SubjectPublicKeyInfo válida"
        )

        val decoded = try {
            Base64.getMimeDecoder().decode(licenseString.trim())
        } catch (_: IllegalArgumentException) {
            return invalid(LicenseValidationError.INVALID_FORMAT, "A licença não está em Base64 válido")
        }

        val rsaKey = key as? RSAPublicKey ?: return invalid(
            LicenseValidationError.INVALID_PUBLIC_KEY,
            "A chave pública configurada não é RSA"
        )
        val signatureLength = (rsaKey.modulus.bitLength() + 7) / 8
        val separatorIndex = decoded.size - signatureLength - SEPARATOR.size
        if (separatorIndex <= 0 || decoded[separatorIndex] != SEPARATOR[0] ||
            decoded[separatorIndex + 1] != SEPARATOR[1]
        ) {
            return invalid(LicenseValidationError.INVALID_FORMAT, "Formato de licença incompatível")
        }

        val payloadBytes = decoded.copyOfRange(0, separatorIndex)
        val signatureBytes = decoded.copyOfRange(separatorIndex + SEPARATOR.size, decoded.size)
        val signatureValid = runCatching {
            Signature.getInstance(SIGNATURE_ALGORITHM).run {
                initVerify(key)
                update(payloadBytes)
                verify(signatureBytes)
            }
        }.getOrDefault(false)
        if (!signatureValid) {
            return invalid(LicenseValidationError.INVALID_SIGNATURE, "Assinatura da licença inválida")
        }

        val license = try {
            parseLicense(payloadBytes)
        } catch (_: Exception) {
            return invalid(LicenseValidationError.INVALID_PAYLOAD, "O conteúdo assinado da licença é inválido")
        }

        if (license.hardwareId != expectedHardwareId) {
            return invalid(LicenseValidationError.HARDWARE_MISMATCH, "A licença pertence a outro dispositivo")
        }
        if (license.expiresAt != null && !clock.instant().isBefore(license.expiresAt)) {
            return invalid(LicenseValidationError.EXPIRED, "A licença expirou")
        }
        return LicenseValidationResult.Valid(license)
    }

    /** Valida e mantém os dados somente se a assinatura, o dispositivo e a expiração forem válidos. */
    fun loadLicense(licenseString: String): LicenseValidationResult {
        licenseData = null
        val result = validate(licenseString)
        if (result is LicenseValidationResult.Valid) licenseData = result.license
        return result
    }

    /** Revalida a validade temporal e o vínculo do dispositivo da licença carregada. */
    fun validateLicense(): Boolean {
        val loaded = licenseData ?: return false
        if (loaded.expiresAt != null && !clock.instant().isBefore(loaded.expiresAt)) return false
        return runCatching { loaded.hardwareId == getHardwareId() }.getOrDefault(false)
    }

    fun isLoaded(): Boolean = licenseData != null

    fun isExpired(): Boolean {
        val loaded = licenseData ?: return true
        val expiration = loaded.expiresAt ?: return false
        return !clock.instant().isBefore(expiration)
    }

    fun expiresInDays(): Long? = licenseData?.expiresAt?.let { expiration ->
        maxOf(0L, java.time.Duration.between(clock.instant(), expiration).toDays())
    }

    fun get(key: String, default: Any? = null): Any? = licenseData?.attributes?.get(key) ?: default

    private fun parseLicense(payloadBytes: ByteArray): LicenseData {
        val json = JSONObject(String(payloadBytes, StandardCharsets.UTF_8))
        val hardwareId = json.opt("hardware_id") as? String
            ?: throw IllegalArgumentException("hardware_id ausente")
        val expiresAt = if (json.has("expires") && !json.isNull("expires")) {
            parseExpiration(json.getString("expires"))
        } else {
            null
        }
        val attributes = json.toMap()
        return LicenseData(hardwareId, expiresAt, attributes)
    }

    private fun parseExpiration(value: String): Instant {
        try {
            return Instant.parse(value)
        } catch (_: DateTimeParseException) {
            // datetime.now().isoformat() do Python normalmente não inclui fuso horário.
        }
        try {
            return OffsetDateTime.parse(value).toInstant()
        } catch (_: DateTimeParseException) {
            return LocalDateTime.parse(value).atZone(clock.zone).toInstant()
        }
    }

    private fun JSONObject.toMap(): Map<String, Any?> = keys().asSequence().associateWith { key ->
        jsonValue(opt(key))
    }

    private fun jsonValue(value: Any?): Any? = when (value) {
        JSONObject.NULL -> null
        is JSONObject -> value.toMap()
        is JSONArray -> (0 until value.length()).map { jsonValue(value.opt(it)) }
        else -> value
    }

    private fun parsePublicKey(pem: String): PublicKey {
        val encoded = pem
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .filterNot(Char::isWhitespace)
        val der = Base64.getMimeDecoder().decode(encoded)
        return KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der))
    }

    private fun invalid(error: LicenseValidationError, message: String) =
        LicenseValidationResult.Invalid(error, message)

    companion object {
        private const val SIGNATURE_ALGORITHM = "SHA256withRSA"
        private val SEPARATOR = byteArrayOf('|'.code.toByte(), '|'.code.toByte())

        /**
         * Android ID é scoped pelo usuário/dispositivo e assinatura do app. O hash evita expor o
         * valor cru; seu resultado é o ID que deve acompanhar o pedido e ser assinado pelo Python.
         */
        @JvmStatic
        fun androidHardwareId(context: Context): String {
            val androidId = Settings.Secure.getString(
                context.applicationContext.contentResolver,
                Settings.Secure.ANDROID_ID
            )?.trim().orEmpty()
            require(androidId.isNotEmpty() && androidId != LEGACY_INVALID_ANDROID_ID) {
                "ANDROID_ID indisponível neste dispositivo"
            }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(androidId.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte) }
            return "android-sha256:$digest"
        }

        private const val LEGACY_INVALID_ANDROID_ID = "9774d56d682e549c"
    }
}

data class LicenseData(
    val hardwareId: String,
    val expiresAt: Instant?,
    val attributes: Map<String, Any?>
)

sealed class LicenseValidationResult {
    data class Valid(val license: LicenseData) : LicenseValidationResult()
    data class Invalid(val error: LicenseValidationError, val message: String) : LicenseValidationResult()
}

enum class LicenseValidationError {
    INVALID_DEVICE_ID,
    INVALID_FORMAT,
    INVALID_PUBLIC_KEY,
    INVALID_SIGNATURE,
    INVALID_PAYLOAD,
    HARDWARE_MISMATCH,
    EXPIRED
}
