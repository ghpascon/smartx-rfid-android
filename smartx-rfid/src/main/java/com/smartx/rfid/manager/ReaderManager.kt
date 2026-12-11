package com.smartx.rfid.manager

import android.content.Context
import android.util.Log
import com.smartx.rfid.core.ConnectionRequest
import com.smartx.rfid.core.ConnectionSchema
import com.smartx.rfid.core.IRfidReader
import com.smartx.rfid.core.ReaderCommands
import com.smartx.rfid.core.ReaderConfig
import com.smartx.rfid.core.ReaderConnectionState
import com.smartx.rfid.core.ReaderTriggerEvent
import com.smartx.rfid.core.connectionSchemas
import com.smartx.rfid.tags.TagCollector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Ponto único de acesso aos leitores RFID.
 *
 * Responsável por: lista de leitores disponíveis, conexão (com tentativas e log), inventário,
 * configuração, gatilho físico e coleta de tags ([tags]). O app conversa apenas com esta classe
 * e com [IRfidReader] — nunca com leitores concretos.
 *
 * ```
 * val manager = ReaderManager(appContext, ReaderRegistry.create(listOf("C72", "ZEBRA")))
 * manager.connect(reader, ConnectionRequest(ConnectionOption.BLUETOOTH, mac))
 * manager.startInventory()
 * manager.tags.tags.collect { ... }
 * ```
 *
 * Crie uma instância por processo (ex.: na `Application`) para que serviços e telas compartilhem
 * os mesmos leitores.
 */
class ReaderManager(
    context: Context,
    readers: List<IRfidReader> = ReaderRegistry.createAll(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    val tags: TagCollector = TagCollector(scope)
) {

    private val appContext: Context = context.applicationContext ?: context

    /** Leitores disponíveis (mesmas instâncias durante toda a vida do manager). */
    val readers: List<IRfidReader> = readers.toList()

    private val _state = MutableStateFlow(ReaderManagerState())
    val state: StateFlow<ReaderManagerState> = _state.asStateFlow()

    /** Leitor atualmente conectado, se houver. */
    val activeReader: IRfidReader? get() = _state.value.activeReader

    private val _connectionLog = MutableStateFlow<List<String>>(emptyList())

    private val _triggerEvents = MutableSharedFlow<ReaderTriggerEvent>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** Eventos de pressionar/soltar gatilho, incluindo callbacks do SDK e KeyEvents encaminhados. */
    val triggerEvents: SharedFlow<ReaderTriggerEvent> = _triggerEvents.asSharedFlow()

    /** Linhas de log da última conexão (com tempo decorrido). */
    val connectionLog: StateFlow<List<String>> = _connectionLog.asStateFlow()

    @Volatile private var logStartMs = System.currentTimeMillis()
    private val observeJobs = mutableListOf<Job>()

    /**
     * Religa sozinho o leitor que caiu (não chamado por [disconnect]), com o mesmo [ConnectionRequest],
     * após [reconnectDelayMs] e com espera dobrando até [reconnectMaxDelayMs]. Continua tentando até
     * conectar ou até [disconnect]. Ao religar, reaplica a última configuração.
     */
    @Volatile var autoReconnect: Boolean = true
    @Volatile var reconnectDelayMs: Long = 3_000L
    @Volatile var reconnectMaxDelayMs: Long = 30_000L

    @Volatile private var lastRequest: ConnectionRequest? = null
    private var reconnectJob: Job? = null

    fun findById(readerId: String): IRfidReader? = readers.firstOrNull { it.readerId == readerId }

    // -------------------------------------------------------------------------
    // Conexão
    // -------------------------------------------------------------------------

    /**
     * Conecta ao leitor de id [readerId]; veja [connect]. Devolve false (e preenche `lastError`)
     * se o id não existir. Ideal para apps dinâmicos que guardam apenas o id e o [ConnectionRequest].
     */
    suspend fun connect(
        readerId: String,
        request: ConnectionRequest = ConnectionRequest(),
        maxAttempts: Int = 3,
        retryDelayMs: Long = 1000L
    ): Boolean {
        val reader = findById(readerId)
        if (reader == null) {
            _state.update { it.copy(lastError = "Leitor desconhecido: $readerId") }
            return false
        }
        return connect(reader, request, maxAttempts, retryDelayMs)
    }

    /**
     * Descrição das formas de conexão e dos parâmetros aceitos pelo [reader] (ou pelo leitor de id
     * [readerId]), para montar a tela de conexão sem conhecer o modelo.
     */
    fun connectionSchemas(reader: IRfidReader): List<ConnectionSchema> = reader.connectionSchemas()

    fun connectionSchemas(readerId: String): List<ConnectionSchema> =
        findById(readerId)?.connectionSchemas().orEmpty()

    /** Canal de comandos do leitor conectado (catálogo + execução), se ele oferecer. */
    val commands: ReaderCommands? get() = activeReader?.commands

    /** Configuração e informações lidas do leitor conectado (ex.: `rf_mode`, `q_value`, versão). */
    suspend fun readDeviceInfo(): Map<String, String> = activeReader?.readDeviceInfo().orEmpty()

    /**
     * Conecta ao [reader] tentando até [maxAttempts] vezes (ou `request.maxAttempts`). O [request]
     * traz opção, endereço e parâmetros específicos do leitor; ele é validado antes de conectar.
     * Ao conectar: aplica `request.initialConfig` (ou lê e reaplica a configuração do leitor),
     * publica-o como [activeReader] e passa a coletar suas tags. Cancelar a coroutine cancela a conexão.
     *
     * @return true se conectou
     */
    suspend fun connect(
        reader: IRfidReader,
        request: ConnectionRequest = ConnectionRequest(),
        maxAttempts: Int = 3,
        retryDelayMs: Long = 1000L
    ): Boolean {
        if (_state.value.isConnecting) return false

        val problems = reader.validateConnection(request)
        if (problems.isNotEmpty()) {
            logStartMs = System.currentTimeMillis()
            _connectionLog.value = emptyList()
            problems.forEach { log("✗ $it") }
            _state.update { it.copy(lastError = problems.joinToString("; ")) }
            return false
        }

        if (activeReader != null && activeReader !== reader) disconnect()

        val attempts = (request.maxAttempts ?: maxAttempts).coerceAtLeast(1)
        val retryDelay = request.retryDelayMs ?: retryDelayMs

        logStartMs = System.currentTimeMillis()
        _connectionLog.value = emptyList()
        log("Iniciando conexão com ${reader.displayName}...")
        _state.update { it.copy(isConnecting = true, lastError = null) }

        reader.prepareConnection(request)
        reader.logSink = { msg -> log(msg) }
        reader.setTriggerEventListener { pressed -> handleSdkTrigger(reader, pressed) }

        var ok = false
        try {
            for (attempt in 1..attempts) {
                log("Tentativa $attempt de $attempts...")
                ok = try {
                    reader.connect(appContext)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "connect attempt=$attempt reader=${reader.readerId}", e)
                    false
                }
                if (ok) break
                if (attempt < attempts) {
                    log("Tentativa $attempt falhou — nova tentativa em ${retryDelay}ms...")
                    delay(retryDelay)
                }
            }

            if (ok) {
                lastRequest = request
                reconnectJob?.cancel()
                _state.update {
                    it.copy(
                        activeReader = reader,
                        isConnecting = false,
                        isReconnecting = false,
                        connectionState = ReaderConnectionState.CONNECTED
                    )
                }
                observe(reader)
                val initial = request.initialConfig
                val config = if (initial != null) {
                    log("Aplicando configuração inicial...")
                    initial
                } else {
                    log("Lendo configuração do leitor...")
                    reader.readConfig()
                }
                if (!reader.applyConfig(config) && initial != null) {
                    log("AVISO: o leitor não aceitou toda a configuração inicial")
                }
                _state.update { it.copy(config = config) }
                log("✓ Pronto! (%.1fs)".format(elapsedSeconds()))
            } else {
                reader.setTriggerEventListener(null)
                log("✗ Falha ao conectar. Verifique se o leitor está ligado e próximo.")
                _state.update {
                    it.copy(isConnecting = false, lastError = "Falha ao conectar ${reader.displayName}")
                }
            }
        } catch (e: CancellationException) {
            reader.setTriggerEventListener(null)
            _state.update { it.copy(isConnecting = false) }
            log("Conexão cancelada.")
            throw e
        } finally {
            reader.logSink = null
        }
        return ok
    }

    /** Para o inventário, desconecta o leitor ativo e limpa as tags. */
    suspend fun disconnect() {
        val reader = activeReader ?: return
        lastRequest = null // desconexão pedida pelo app: nada de reconectar
        reconnectJob?.cancel()
        runCatching {
            if (reader.isInventorying()) reader.stopInventory()
            reader.disconnect()
        }.onFailure { Log.w(TAG, "disconnect reader=${reader.readerId}", it) }
        reader.setTriggerEventListener(null)
        stopObserving()
        tags.detach()
        tags.clear()
        _state.update {
            it.copy(
                activeReader = null,
                connectionState = ReaderConnectionState.DISCONNECTED,
                isInventorying = false,
                isReconnecting = false
            )
        }
    }

    /** Adiciona uma linha ao log de conexão, prefixada com o tempo decorrido. */
    fun log(message: String) {
        val line = "[+%.2fs] %s".format(elapsedSeconds(), message)
        _connectionLog.update { it + line }
    }

    fun clearError() {
        _state.update { it.copy(lastError = null) }
    }

    // -------------------------------------------------------------------------
    // Inventário
    // -------------------------------------------------------------------------

    /** Inicia o inventário do leitor ativo. */
    fun startInventory(): Boolean {
        val reader = activeReader ?: return false
        val ok = reader.startInventory()
        _state.update { it.copy(isInventorying = ok) }
        return ok
    }

    fun stopInventory() {
        val reader = activeReader ?: return
        if (reader.isInventorying()) reader.stopInventory()
        _state.update { it.copy(isInventorying = false) }
    }

    /** Alterna o inventário. Retorna true se ficou ligado. */
    fun toggleInventory(): Boolean {
        val reader = activeReader ?: return false
        return if (reader.isInventorying()) {
            stopInventory()
            false
        } else {
            startInventory()
        }
    }

    /** Remove as tags coletadas. */
    fun clearTags() = tags.clear()

    /** Gatilho físico pressionado (repasse de KeyEvent ou callback). */
    fun onTriggerPressed(): Boolean {
        val reader = activeReader
        Log.d(TAG, "onTriggerPressed leitor=${reader?.readerId}")
        if (reader == null) return false
        publishTriggerEvent(reader, true)
        val handled = reader.onTriggerPressed()
        _state.update { it.copy(isInventorying = reader.isInventorying()) }
        return handled
    }

    /** Gatilho físico liberado. */
    fun onTriggerReleased(): Boolean {
        val reader = activeReader ?: return false
        publishTriggerEvent(reader, false)
        val handled = reader.onTriggerReleased()
        _state.update { it.copy(isInventorying = reader.isInventorying()) }
        return handled
    }

    /**
     * Repasse direto do `Activity.onKeyDown`: só reage às teclas de gatilho do leitor ativo
     * (`capabilities.triggerKeyCodes`; vazio = qualquer tecla). Retorna true se consumiu a tecla.
     * O teclado repete onKeyDown enquanto o botão é mantido; isso é seguro (início é idempotente).
     */
    fun onKeyDown(keyCode: Int): Boolean {
        val reader = activeReader ?: return false
        val caps = reader.capabilities
        Log.d(TAG, "onKeyDown keyCode=$keyCode leitor=${reader.readerId}")
        if (!caps.usesKeyEventTrigger) return false
        if (caps.triggerKeyCodes.isNotEmpty() && keyCode !in caps.triggerKeyCodes) return false
        return onTriggerPressed()
    }

    /** Repasse direto do `Activity.onKeyUp`; ver [onKeyDown]. */
    fun onKeyUp(keyCode: Int): Boolean {
        val reader = activeReader ?: return false
        val caps = reader.capabilities
        Log.d(TAG, "onKeyUp keyCode=$keyCode leitor=${reader.readerId}")
        if (!caps.usesKeyEventTrigger) return false
        if (caps.triggerKeyCodes.isNotEmpty() && keyCode !in caps.triggerKeyCodes) return false
        return onTriggerReleased()
    }

    // -------------------------------------------------------------------------
    // Configuração
    // -------------------------------------------------------------------------

    /** Lê a configuração do leitor ativo e a publica em [state]. */
    suspend fun readConfig(): ReaderConfig? {
        val reader = activeReader ?: return null
        val config = reader.readConfig()
        _state.update { it.copy(config = config) }
        return config
    }

    /**
     * Aplica [config] ao leitor ativo.
     * @param remember se true, guarda a configuração em [state] quando aplicada com sucesso
     *                 (use false para ajustes temporários, como o modo radar)
     */
    suspend fun applyConfig(config: ReaderConfig, remember: Boolean = true): Boolean {
        val reader = activeReader ?: return false
        val ok = reader.applyConfig(config)
        if (ok && remember) _state.update { it.copy(config = config) }
        return ok
    }

    // -------------------------------------------------------------------------
    // Ciclo de vida
    // -------------------------------------------------------------------------

    /** Libera o manager (cancela coletores). Chame ao encerrar o processo, se necessário. */
    suspend fun release() {
        disconnect()
        scope.cancel()
    }

    // -------------------------------------------------------------------------
    // Internos
    // -------------------------------------------------------------------------

    private fun elapsedSeconds() = (System.currentTimeMillis() - logStartMs) / 1000.0

    private fun publishTriggerEvent(reader: IRfidReader, pressed: Boolean) {
        _triggerEvents.tryEmit(ReaderTriggerEvent(reader.readerId, pressed))
    }

    /** Processa callback originado pelo SDK do leitor e mantém sincronizado o estado público. */
    private fun handleSdkTrigger(reader: IRfidReader, pressed: Boolean) {
        if (activeReader !== reader) return
        publishTriggerEvent(reader, pressed)
        if (pressed) reader.onTriggerPressed() else reader.onTriggerReleased()
        _state.update { state ->
            if (state.activeReader !== reader) state else state.copy(isInventorying = reader.isInventorying())
        }
    }

    private fun observe(reader: IRfidReader) {
        stopObserving()
        observeJobs += scope.launch {
            reader.connectionState.collect { s ->
                _state.update {
                    it.copy(
                        connectionState = s,
                        isConnecting = false,
                        isInventorying = if (s == ReaderConnectionState.DISCONNECTED) false else it.isInventorying
                    )
                }
                if (s == ReaderConnectionState.DISCONNECTED || s == ReaderConnectionState.ERROR) {
                    scheduleReconnect(reader)
                }
            }
        }
        // Inventário pode mudar sem comando do app (ex.: gatilho BLE do X714)
        reader.inventoryStateFlow?.let { flow ->
            observeJobs += scope.launch {
                flow.collect { on -> _state.update { it.copy(isInventorying = on) } }
            }
        }
        tags.attach(reader.tagFlow)
    }

    private fun scheduleReconnect(reader: IRfidReader) {
        val request = lastRequest ?: return
        if (!autoReconnect || activeReader !== reader) return
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            _state.update { it.copy(isReconnecting = true) }
            var wait = reconnectDelayMs.coerceAtLeast(500L)
            var attempt = 0
            try {
                while (isActive && activeReader === reader && lastRequest != null && autoReconnect) {
                    attempt++
                    log("Conexão perdida — reconectando em ${wait / 1000.0}s (tentativa $attempt)...")
                    delay(wait)
                    if (activeReader !== reader || lastRequest == null) break
                    reader.prepareConnection(request)
                    reader.logSink = { msg -> log(msg) }
                    val ok = try {
                        reader.connect(appContext)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "reconnect reader=${reader.readerId}", e)
                        false
                    } finally {
                        reader.logSink = null
                    }
                    if (ok) {
                        _state.update { it.copy(connectionState = ReaderConnectionState.CONNECTED, isReconnecting = false) }
                        runCatching { reader.applyConfig(_state.value.config) }
                        log("✓ Reconectado ao ${reader.displayName}")
                        return@launch
                    }
                    wait = (wait * 2).coerceAtMost(reconnectMaxDelayMs.coerceAtLeast(wait))
                }
            } finally {
                _state.update { it.copy(isReconnecting = false) }
            }
        }
    }

    private fun stopObserving() {
        observeJobs.forEach { it.cancel() }
        observeJobs.clear()
    }

    private companion object {
        const val TAG = "ReaderManager"
    }
}
