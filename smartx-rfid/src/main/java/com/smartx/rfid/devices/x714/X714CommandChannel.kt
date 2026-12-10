package com.smartx.rfid.devices.x714

import com.smartx.rfid.core.CommandResult
import com.smartx.rfid.core.ParamValues
import com.smartx.rfid.core.ReaderCommandSpec
import com.smartx.rfid.core.ReaderCommands
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Canal de comandos do X714: envia texto e correlaciona a resposta pelas linhas recebidas.
 * Uma execução por vez (o protocolo é um fluxo de linhas, sem identificador de requisição).
 *
 * @param send entrega o comando (sem `\n`) ao transporte
 * @param isConnected false = comandos falham na hora, sem esperar timeout
 */
internal class X714CommandChannel(
    private val send: (String) -> Unit,
    private val isConnected: () -> Boolean
) : ReaderCommands {

    private val _lines = MutableSharedFlow<String>(extraBufferCapacity = 256)
    override val lines: Flow<String> = _lines.asSharedFlow()

    override val catalog: List<ReaderCommandSpec> = X714CommandCatalog.commands

    private val mutex = Mutex()

    /** Chamado pelo leitor a cada linha recebida que não é leitura de tag (texto original). */
    fun onLine(line: String) {
        _lines.tryEmit(line)
    }

    override suspend fun execute(id: String, args: Map<String, Any?>, timeoutMs: Long?): CommandResult {
        val spec = find(id) ?: return CommandResult("", emptyList(), false, "Comando desconhecido: $id")
        val values = ParamValues.from(args)
        val errors = spec.validate(values.withDefaults(spec.params))
        if (errors.isNotEmpty()) return CommandResult("", emptyList(), false, errors.joinToString("; "))
        return run(spec.buildCommand(values), spec.responses, spec.endMarker, spec.settleMs, timeoutMs ?: spec.timeoutMs, null)
    }

    override suspend fun sendRaw(command: String, timeoutMs: Long, until: ((String) -> Boolean)?): CommandResult {
        val text = command.filterNot { it == '\r' || it == '\n' || it == '\u0000' }.trim()
        if (text.isEmpty()) return CommandResult("", emptyList(), false, "Comando vazio")
        return run(text, emptyList(), null, RAW_SETTLE_MS, timeoutMs, until)
    }

    private suspend fun run(
        command: String,
        responses: List<String>,
        endMarker: String?,
        settleMs: Long,
        timeoutMs: Long,
        until: ((String) -> Boolean)?
    ): CommandResult = mutex.withLock {
        if (!isConnected()) return@withLock CommandResult(command, emptyList(), false, "Leitor desconectado")

        val sendOnly = responses.isEmpty() && until == null && settleMs == 0L
        val received = ArrayList<String>()
        val finished = CompletableDeferred<String?>() // null = ok; texto = erro do leitor
        var matched = false

        coroutineScope {
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                lines.collect { raw ->
                    val norm = X714Protocol.normalize(raw)
                    synchronized(received) { received += raw }
                    when {
                        until != null -> if (until(raw)) finished.complete(null)

                        responses.isNotEmpty() -> {
                            if (norm.startsWith("#error") || norm.startsWith("#invalid_cmd")) {
                                if (!matched) finished.complete(raw)
                            } else if (responses.any { norm.startsWith(it) }) {
                                matched = true
                                val failed = norm.contains(":error")
                                when {
                                    failed -> finished.complete(raw)
                                    endMarker == null -> finished.complete(null)
                                    norm.startsWith(endMarker.orEmpty()) -> finished.complete(null)
                                }
                            }
                        }

                        // sem respostas conhecidas: a primeira linha já encerra (após a espera extra)
                        else -> if (norm.startsWith("#invalid_cmd") || norm.startsWith("#error")) {
                            finished.complete(raw)
                        } else {
                            finished.complete(null)
                        }
                    }
                }
            }

            send(command)

            val error: String?
            val completed: Boolean
            if (sendOnly) {
                completed = true
                error = null
            } else {
                val outcome = withTimeoutOrNull(timeoutMs) { finished.await() to true }
                if (outcome == null) {
                    completed = false
                    error = "Tempo esgotado (${timeoutMs}ms) sem resposta"
                } else {
                    completed = true
                    error = outcome.first
                    // coleta linhas complementares (ex.: #READER_ERROR, #TAG_INFO)
                    if (settleMs > 0) delay(settleMs)
                }
            }
            collector.cancel()
            CommandResult(command, synchronized(received) { received.toList() }, completed, error)
        }
    }

    private companion object {
        const val RAW_SETTLE_MS = 250L
    }
}
