package com.smartx.rfid.license

import android.content.Context
import com.smartx.rfid.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.Base64

class LicenseManagerTest {
    private lateinit var keyPair: KeyPair
    private lateinit var publicKeyPem: String
    private lateinit var manager: LicenseManager
    private val deviceId = "android-sha256:test-device"
    private val clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneId.of("UTC"))

    @Before
    fun setUp() {
        keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        publicKeyPem = pem("PUBLIC KEY", keyPair.public.encoded)
        manager = LicenseManager(mock(Context::class.java), publicKeyPem, { deviceId }, clock)
    }

    @Test
    fun `request string matches Python parse request JSON contract`() {
        val request = manager.buildLicenseRequestString()
        val decoded = String(Base64.getDecoder().decode(request), StandardCharsets.UTF_8)

        assertEquals(
            "{\"hardware_id\": \"$deviceId\", \"public_key\": ${org.json.JSONObject.quote(publicKeyPem)}}",
            decoded
        )
    }

    @Test
    fun `accepts a Python-compatible RSA signed license and exposes custom fields`() {
        val payload = pythonJson(
            expires = "2026-01-03T00:00:00",
            device = deviceId,
            extra = "\"customer\": \"SmartX\", \"features\": [\"rfid\", \"offline\"]"
        )

        val result = manager.loadLicense(sign(payload))

        assertTrue(result is LicenseValidationResult.Valid)
        assertTrue(manager.isLoaded())
        assertTrue(manager.validateLicense())
        assertEquals("SmartX", manager.get("customer"))
        assertEquals(listOf("rfid", "offline"), manager.get("features"))
        assertEquals(deviceId, manager.licenseData?.hardwareId)
        assertEquals(2L, manager.expiresInDays())
    }

    @Test
    fun `parses license delimiter inside signed JSON payload safely`() {
        val payload = pythonJson(
            expires = "2026-01-03T00:00:00",
            device = deviceId,
            extra = "\"note\": \"text containing || delimiter\""
        )

        val result = manager.validate(sign(payload))

        assertTrue(result is LicenseValidationResult.Valid)
        assertEquals("text containing || delimiter", (result as LicenseValidationResult.Valid).license.attributes["note"])
    }

    @Test
    fun `rejects changed payload and clears previously loaded license`() {
        val valid = sign(pythonJson("2026-01-03T00:00:00", deviceId, "\"customer\": \"SmartX\""))
        assertTrue(manager.loadLicense(valid) is LicenseValidationResult.Valid)
        val tampered = alterPayload(valid)

        val result = manager.loadLicense(tampered)

        assertEquals(LicenseValidationError.INVALID_SIGNATURE, (result as LicenseValidationResult.Invalid).error)
        assertFalse(manager.isLoaded())
        assertNull(manager.licenseData)
    }

    @Test
    fun `rejects license linked to another device`() {
        val license = sign(pythonJson("2026-01-03T00:00:00", "different-device", "\"customer\": \"SmartX\""))

        val result = manager.validate(license)

        assertEquals(LicenseValidationError.HARDWARE_MISMATCH, (result as LicenseValidationResult.Invalid).error)
    }

    @Test
    fun `rejects expired Python local datetime`() {
        val license = sign(pythonJson("2025-12-31T23:59:59", deviceId, "\"customer\": \"SmartX\""))

        val result = manager.validate(license)

        assertEquals(LicenseValidationError.EXPIRED, (result as LicenseValidationResult.Invalid).error)
    }

    @Test
    fun `accepts licenses without expiration like Python validator`() {
        val payload = "{\"hardware_id\": \"$deviceId\", \"product\": \"SmartX RFID\"}"

        val result = manager.loadLicense(sign(payload))

        assertTrue(result is LicenseValidationResult.Valid)
        assertTrue(manager.validateLicense())
        assertFalse(manager.isExpired())
        assertNull(manager.expiresInDays())
    }

    @Test
    fun `reports malformed Base64 and invalid configured key`() {
        val malformed = manager.validate("not base64!")
        assertTrue(malformed is LicenseValidationResult.Invalid)

        val invalidKeyManager = LicenseManager(mock(Context::class.java), "not a PEM key", { deviceId }, clock)
        val invalidKey = invalidKeyManager.validate(sign(pythonJson("2026-01-03T00:00:00", deviceId, "")))
        assertEquals(LicenseValidationError.INVALID_PUBLIC_KEY, (invalidKey as LicenseValidationResult.Invalid).error)
    }

    @Test
    fun `configured production public key is valid PEM`() {
        val configured = LicenseManager(mock(Context::class.java), BuildConfig.PUBLIC_LICENSE_KEY, { deviceId }, clock)
        val result = configured.validate(sign(pythonJson("2026-01-03T00:00:00", deviceId, "")))

        assertNotNull(result)
        assertTrue(result is LicenseValidationResult.Invalid)
        assertFalse((result as LicenseValidationResult.Invalid).error == LicenseValidationError.INVALID_PUBLIC_KEY)
    }

    private fun pythonJson(expires: String, device: String, extra: String): String {
        val fields = mutableListOf("\"expires\": \"$expires\"", "\"hardware_id\": \"$device\"")
        if (extra.isNotBlank()) fields += extra
        return fields.sortedBy { it.substringBefore(':') }.joinToString(", ", "{", "}")
    }

    private fun sign(payload: String): String {
        val bytes = payload.toByteArray(StandardCharsets.UTF_8)
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(keyPair.private)
            update(bytes)
            sign()
        }
        return Base64.getEncoder().encodeToString(bytes + byteArrayOf('|'.code.toByte(), '|'.code.toByte()) + signature)
    }

    private fun alterPayload(license: String): String {
        val decoded = Base64.getDecoder().decode(license)
        val signatureLength = (((keyPair.public as java.security.interfaces.RSAPublicKey).modulus.bitLength() + 7) / 8)
        val payloadEnd = decoded.size - signatureLength - 2
        decoded[payloadEnd - 2] = (decoded[payloadEnd - 2].toInt() xor 1).toByte()
        return Base64.getEncoder().encodeToString(decoded)
    }

    private fun pem(label: String, bytes: ByteArray): String = buildString {
        appendLine("-----BEGIN $label-----")
        appendLine(Base64.getEncoder().encodeToString(bytes).chunked(64).joinToString("\n"))
        append("-----END $label-----")
    }
}
