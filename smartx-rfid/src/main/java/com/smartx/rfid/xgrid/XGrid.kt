package com.smartx.rfid.xgrid

import android.content.Context
import com.smartx.rfid.license.LicenseManager
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Query

/**
 * Cliente autenticado da API XGrid.
 *
 * O cliente autentica sob demanda e renova o token antes do vencimento. As chamadas de rede
 * são executadas assincronamente pelo Retrofit e podem ser canceladas junto com a coroutine chamadora.
 */
class XGrid @JvmOverloads constructor(
    baseUrl: String,
    private val user: String = "",
    private val password: String = "",
    private val connectTimeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
    private val readTimeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
    context: Context? = null
) {
    /** URL de instalação da API, normalizada sem barras finais. */
    val baseUrl: String = baseUrl.trim().trimEnd('/').also(::validateBaseUrl)
    private val applicationContext: Context? = context?.applicationContext

    /** Cria um cliente associado ao dispositivo para os endpoints que exigem `hardwareId`. */
    @JvmOverloads
    constructor(
        context: Context,
        baseUrl: String,
        user: String = "",
        password: String = "",
        connectTimeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
        readTimeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS
    ) : this(baseUrl, user, password, connectTimeoutMillis, readTimeoutMillis, context)

    private val authenticationMutex = Mutex()
    private val service: XGridService by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val okHttpClient = OkHttpClient.Builder()
            .connectTimeout(connectTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(readTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .build()
        Retrofit.Builder()
            .baseUrl("$baseUrl/")
            .client(okHttpClient)
            .build()
            .create(XGridService::class.java)
    }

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
        return service.getCurrentUser(bearerHeader(token)).readBody()
    }

    /** Verifica se o serviço XGrid está disponível consultando o endpoint público `/health`. */
    suspend fun checkHealth(): String = service.health().readBody()

    /** Envia o payload recebido para `/api/xscan/keepalive` com autenticação Bearer. */
    suspend fun keepAlive(payload: JSONObject): String {
        val token = ensureValidToken()
        return service.keepAlive(
            bearerHeader(token),
            payload.toString().toRequestBody(JSON_MEDIA_TYPE)
        ).readBody()
    }

    /** Conveniência para enviar payloads representados como mapa Kotlin. */
    suspend fun keepAlive(payload: Map<String, *>): String = keepAlive(JSONObject(payload))

    /** Busca objetos pelos EPCs informados em `/api/objects/get_objects_by_epcs`. */
    suspend fun getObjectsByEpcs(epcs: List<String>): List<Map<String, Any?>> {
        val token = ensureValidToken()
        val responseBody = service.getObjectsByEpcs(
            bearerHeader(token),
            JSONArray(epcs).toString().toRequestBody(JSON_MEDIA_TYPE)
        ).readBody()
        return parseObjectsResponse(responseBody)
    }

    /** Busca as ações disponíveis para o dispositivo e retorna somente a lista `actions`. */
    suspend fun getXscanActions(): List<Map<String, Any?>> {
        val token = ensureValidToken()
        val responseBody = service.getXscanActions(
            bearerHeader(token),
            getDeviceHardwareId()
        ).readBody()
        return parseActionsResponse(responseBody)
    }

    /** Executa uma ação XScan com o ID informado e as tags recebidas do leitor. */
    suspend fun executeXscanAction(actionId: Int, tags: List<JSONObject>): String {
        val token = ensureValidToken()
        val payload = JSONObject()
            .put("hardwareId", getDeviceHardwareId())
            .put("action_id", actionId)
            .put("tags", JSONArray(tags))
        return service.executeXscanAction(
            bearerHeader(token),
            payload.toString().toRequestBody(JSON_MEDIA_TYPE)
        ).readBody()
    }

    /** Lista inventários atribuídos ao usuário; por padrão retorna os abertos, até 50 itens. */
    suspend fun getMyInventories(
        includeCompleted: Boolean = false,
        limit: Int = 50,
        offset: Int = 0
    ): Map<String, Any?> {
        require(limit in 1..200) { "O limite de inventários deve estar entre 1 e 200" }
        require(offset >= 0) { "O offset não pode ser negativo" }
        val responseBody = service.getMyInventories(
            bearerHeader(ensureValidToken()), includeCompleted, limit, offset
        ).readBody()
        return parseInventoryResponse(responseBody, "lista de inventários")
    }

    /** Exporta um inventário; por padrão inclui somente tags esperadas ainda não encontradas. */
    suspend fun exportInventory(
        id: Int,
        includeExpected: Boolean = true,
        onlyNotFound: Boolean = true,
        includeObjects: Boolean = false,
        includeResults: Boolean = false,
        limit: Int = 50_000,
        offset: Int = 0
    ): Map<String, Any?> {
        require(id > 0) { "O ID do inventário deve ser maior que zero" }
        require(limit in 1..50_000) { "O limite deve estar entre 1 e 50.000" }
        require(offset >= 0) { "O offset não pode ser negativo" }
        val responseBody = service.exportInventory(
            bearerHeader(ensureValidToken()), id, includeExpected, onlyNotFound,
            includeObjects, includeResults, limit, offset
        ).readBody()
        return parseInventoryResponse(responseBody, "exportação do inventário")
    }

    /** Envia uma única vez a lista completa de EPCs lidos; lista vazia também finaliza a coleta. */
    suspend fun submitInventoryReadings(id: Int, epcs: List<String>): String {
        require(id > 0) { "O ID do inventário deve ser maior que zero" }
        require(epcs.size <= 50_000) { "A lista aceita no máximo 50.000 EPCs" }
        val payload = JSONObject().put("epcs", JSONArray(epcs))
        return service.submitInventoryReadings(
            bearerHeader(ensureValidToken()), id, payload.toString().toRequestBody(JSON_MEDIA_TYPE)
        ).readBody()
    }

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
        if (user.isBlank()) throw IOException("O usuário do XGrid não pode ser vazio")
        clearCredentials()
        val requestBody = JSONObject()
            .put("username", user)
            .put("password", password)
        val responseBody = service.login(
            requestBody.toString().toRequestBody(JSON_MEDIA_TYPE)
        ).readBody()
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

    private fun bearerHeader(token: String): String = "Bearer $token"

    private fun Response<ResponseBody>.readBody(): String {
        if (!isSuccessful) {
            val detail = errorBody()?.use { it.string() }.orEmpty().take(MAX_ERROR_BODY_LENGTH)
            throw IOException("XGrid retornou HTTP ${code()}${if (detail.isBlank()) "" else ": $detail"}")
        }
        return body()?.use { it.string() }.orEmpty()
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

    private fun parseObjectsResponse(responseBody: String): List<Map<String, Any?>> {
        val objects = try {
            JSONArray(responseBody)
        } catch (error: Exception) {
            throw IOException("Resposta inválida do XGrid: lista de objetos esperada", error)
        }
        return (0 until objects.length()).mapIndexed { index, itemIndex ->
            val item = objects.opt(itemIndex) as? JSONObject
                ?: throw IOException("Resposta inválida do XGrid: objeto na posição $index inválido")
            item.toMap()
        }
    }

    /** Extrai e converte a lista `actions` do envelope JSON retornado pela API. */
    private fun parseActionsResponse(responseBody: String): List<Map<String, Any?>> {
        val actions = try {
            JSONObject(responseBody).optJSONArray("actions")
                ?: throw IOException("Resposta inválida do XGrid: lista 'actions' ausente")
        } catch (error: IOException) {
            throw error
        } catch (error: Exception) {
            throw IOException("Resposta inválida do XGrid: JSON de ações inválido", error)
        }
        return (0 until actions.length()).mapIndexed { index, itemIndex ->
            val action = actions.opt(itemIndex) as? JSONObject
                ?: throw IOException("Resposta inválida do XGrid: ação na posição $index inválida")
            action.toMap()
        }
    }

    private fun parseInventoryResponse(responseBody: String, description: String): Map<String, Any?> {
        val response = try {
            JSONObject(responseBody)
        } catch (error: Exception) {
            throw IOException("Resposta inválida do XGrid: $description em JSON inválido", error)
        }
        return response.toMap()
    }

    /** Obtém o ANDROID_ID por meio do mesmo utilitário usado pela API de licenças. */
    private fun getDeviceHardwareId(): String {
        val context = applicationContext
            ?: throw IOException("Este endpoint exige XGrid criado com um Context do dispositivo")
        return try {
            LicenseManager.androidHardwareId(context)
        } catch (error: Exception) {
            throw IOException("Não foi possível obter o identificador do dispositivo", error)
        }
    }

    private fun JSONObject.toMap(): Map<String, Any?> {
        val jsonObject = this
        return buildMap {
            val keys = jsonObject.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                put(key, normalizeJson(jsonObject.get(key)))
            }
        }
    }

    private fun normalizeJson(value: Any?): Any? = when (value) {
        is JSONObject -> value.toMap()
        is JSONArray -> (0 until value.length()).map { normalizeJson(value.get(it)) }
        JSONObject.NULL -> null
        else -> value
    }

    private fun validateBaseUrl(url: String) {
        require(url.isNotBlank()) { "A URL base do XGrid não pode ser vazia" }
        val parsed = runCatching { java.net.URI(url).toURL() }.getOrElse {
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
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

private interface XGridService {
    @GET("health")
    suspend fun health(): Response<ResponseBody>

    @POST("api/auth/login")
    suspend fun login(@Body body: okhttp3.RequestBody): Response<ResponseBody>

    @GET("api/auth/me")
    suspend fun getCurrentUser(@Header("Authorization") bearerToken: String): Response<ResponseBody>

    @POST("api/xscan/keepalive")
    suspend fun keepAlive(
        @Header("Authorization") bearerToken: String,
        @Body payload: okhttp3.RequestBody
    ): Response<ResponseBody>

    @POST("api/objects/get_objects_by_epcs")
    suspend fun getObjectsByEpcs(
        @Header("Authorization") bearerToken: String,
        @Body epcs: okhttp3.RequestBody
    ): Response<ResponseBody>

    @GET("api/xscan/actions")
    suspend fun getXscanActions(
        @Header("Authorization") bearerToken: String,
        @retrofit2.http.Query("hardwareId") hardwareId: String
    ): Response<ResponseBody>

    @POST("api/xscan/actions/execute")
    suspend fun executeXscanAction(
        @Header("Authorization") bearerToken: String,
        @Body payload: okhttp3.RequestBody
    ): Response<ResponseBody>

    @GET("api/inventories/my_inventories")
    suspend fun getMyInventories(
        @Header("Authorization") bearerToken: String,
        @Query("include_completed") includeCompleted: Boolean,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int
    ): Response<ResponseBody>

    @GET("api/inventories/export/{id}")
    suspend fun exportInventory(
        @Header("Authorization") bearerToken: String,
        @retrofit2.http.Path("id") id: Int,
        @Query("include_expected") includeExpected: Boolean,
        @Query("only_not_found") onlyNotFound: Boolean,
        @Query("include_objects") includeObjects: Boolean,
        @Query("include_results") includeResults: Boolean,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int
    ): Response<ResponseBody>

    @POST("api/inventories/{id}/readings")
    suspend fun submitInventoryReadings(
        @Header("Authorization") bearerToken: String,
        @retrofit2.http.Path("id") id: Int,
        @Body payload: okhttp3.RequestBody
    ): Response<ResponseBody>
}
