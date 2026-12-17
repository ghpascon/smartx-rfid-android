package com.smartx.rfid.xgrid

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/**
 * Cliente autenticado da API XGrid.
 *
 * O cliente autentica sob demanda e renova o token antes do vencimento. As chamadas de rede
 * são executadas em [Dispatchers.IO], portanto seus métodos devem ser chamados de uma coroutine.
 */
class XGrid @JvmOverloads constructor(
    baseUrl: String,
    private val user: String,
    private val password: String,
    private val connectTimeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
    private val readTimeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS
) {
    /** URL de instalação da API, normalizada sem barras finais. */
    val baseUrl: String = baseUrl.trim().trimEnd('/').also(::validateBaseUrl)

    private val authenticationMutex = Mutex()

    @Volatile
    private var profileName: String? = null

    @Volatile
    private var accessToken: String? = null

    @Volatile
    private var tokenExpiresAt: Instant? = null

    @Volatile
    private var tokenRefreshAt: Instant? = null

    @Volatile
    private var companyName: String? = null

    init {
        require(user.isNotBlank()) { "O usuário do XGrid não pode ser vazio" }
        require(connectTimeoutMillis > 0) { "O timeout de conexão deve ser maior que zero" }
        require(readTimeoutMillis > 0) { "O timeout de leitura deve ser maior que zero" }
    }

    /**
     * Autentica no XGrid. Retorna `false` quando a API informa role `master`; nesse caso nenhum
     * token nem dado de perfil é mantido pelo cliente.
     *
     * Erros de rede, HTTP ou resposta inválida são lançados como [IOException].
     */
    suspend fun login(): Boolean = authenticationMutex.withLock {
        authenticateLocked()
    }

    /** Valida a conexão autenticada consultando `/api/auth/me` com o token Bearer atual. */
    suspend fun checkConnection(): String {
        val token = ensureValidToken()
        return request("GET", "/api/auth/me", payload = null, bearerToken = token)
    }

    /** Envia o payload recebido para `/api/xscan/keepalive` com autenticação Bearer. */
    suspend fun keepAlive(payload: JSONObject): String {
        val token = ensureValidToken()
        return post("/api/xscan/keepalive", payload.toString(), token)
    }

    /** Conveniência para enviar payloads representados como mapa Kotlin. */
    suspend fun keepAlive(payload: Map<String, *>): String = keepAlive(JSONObject(payload))

    /** Nome do perfil retornado pelo último login válido, ou `null` antes da autenticação. */
    fun getProfileName(): String? = profileName

    /** Token de acesso atualmente armazenado, ou `null` antes da autenticação. */
    fun getToken(): String? = accessToken

    /** Instante de expiração do token armazenado, ou `null` antes da autenticação. */
    fun getExpiresAt(): Instant? = tokenExpiresAt

    /** Nome da empresa retornado pelo último login válido, ou `null` se não informado. */
    fun getCompanyName(): String? = companyName

    /** Indica se há um token armazenado que ainda não atingiu o instante de renovação. */
    fun isAuthenticated(): Boolean {
        val token = accessToken ?: return false
        val refreshAt = tokenRefreshAt ?: return false
        return token.isNotBlank() && Instant.now().isBefore(refreshAt)
    }

    private suspend fun ensureValidToken(): String = authenticationMutex.withLock {
        val currentToken = accessToken
        val refreshAt = tokenRefreshAt
        if (currentToken != null && refreshAt != null && Instant.now().isBefore(refreshAt)) {
            return@withLock currentToken
        }

        if (!authenticateLocked()) {
            throw IOException("A conta XGrid com role master não pode autenticar neste cliente")
        }
        accessToken ?: throw IOException("A autenticação do XGrid não retornou um token válido")
    }

    /** Deve ser chamado com [authenticationMutex] adquirido. */
    private suspend fun authenticateLocked(): Boolean {
        clearCredentials()
        val requestBody = JSONObject()
            .put("username", user)
            .put("password", password)
        val responseBody = post("/api/auth/login", requestBody.toString(), bearerToken = null)
        val response = try {
            JSONObject(responseBody)
        } catch (error: Exception) {
            throw IOException("Resposta inválida do login XGrid: JSON malformado", error)
        }

        val role = response.optString("role").trim()
        if (role.equals("master", ignoreCase = true)) return false

        val token = response.optString("token").trim()
        if (token.isEmpty() || response.isNull("expires_at")) {
            throw IOException("Resposta inválida do login XGrid: token ou expires_at ausente")
        }
        val expiresAt = try {
            parseExpiration(response.getString("expires_at"))
        } catch (error: Exception) {
            throw IOException("Resposta inválida do login XGrid: expires_at inválido", error)
        }
        val now = Instant.now()
        if (!expiresAt.isAfter(now)) {
            throw IOException("O XGrid retornou um token expirado")
        }

        profileName = response.optNullableString("profile_name")
        companyName = response.optNullableString("company_name")
        accessToken = token
        tokenExpiresAt = expiresAt
        val remainingSeconds = Duration.between(now, expiresAt).seconds.coerceAtLeast(1)
        val refreshLeadSeconds = minOf(TOKEN_REFRESH_LEAD_SECONDS, (remainingSeconds / 10).coerceAtLeast(1))
        tokenRefreshAt = expiresAt.minusSeconds(refreshLeadSeconds)
        return true
    }

    private suspend fun post(path: String, payload: String, bearerToken: String?): String =
        request("POST", path, payload, bearerToken)

    private suspend fun request(
        method: String,
        path: String,
        payload: String?,
        bearerToken: String?
    ): String =
        withContext(Dispatchers.IO) {
            val connection = (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = connectTimeoutMillis
                readTimeout = readTimeoutMillis
                doOutput = payload != null
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                bearerToken?.let { setRequestProperty("Authorization", "Bearer $it") }
            }

            try {
                payload?.let { body ->
                    connection.outputStream.use { output ->
                        output.write(body.toByteArray(StandardCharsets.UTF_8))
                    }
                }
                val statusCode = connection.responseCode
                val responseStream = if (statusCode in 200..299) {
                    connection.inputStream
                } else {
                    connection.errorStream
                }
                val responseBody = responseStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (statusCode !in 200..299) {
                    val detail = responseBody.take(MAX_ERROR_BODY_LENGTH)
                    throw IOException("XGrid retornou HTTP $statusCode${if (detail.isBlank()) "" else ": $detail"}")
                }
                responseBody
            } finally {
                connection.disconnect()
            }
        }

    private fun clearCredentials() {
        profileName = null
        accessToken = null
        tokenExpiresAt = null
        tokenRefreshAt = null
        companyName = null
    }

    private fun parseExpiration(value: String): Instant = try {
        Instant.parse(value)
    } catch (error: DateTimeParseException) {
        OffsetDateTime.parse(value).toInstant()
    }

    private fun JSONObject.optNullableString(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

    private fun validateBaseUrl(url: String) {
        require(url.isNotBlank()) { "A URL base do XGrid não pode ser vazia" }
        val parsed = runCatching { URL(url) }.getOrElse {
            throw IllegalArgumentException("A URL base do XGrid é inválida", it)
        }
        require(parsed.protocol.equals("http", ignoreCase = true) || parsed.protocol.equals("https", ignoreCase = true)) {
            "A URL base do XGrid deve começar com http:// ou https://"
        }
        require(parsed.host.isNotBlank()) { "A URL base do XGrid deve conter um host válido" }
        require(parsed.query == null && parsed.ref == null) {
            "A URL base do XGrid não pode conter query string ou fragmento"
        }
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 15_000
        const val TOKEN_REFRESH_LEAD_SECONDS = 30L
        const val MAX_ERROR_BODY_LENGTH = 2_000
    }
}
