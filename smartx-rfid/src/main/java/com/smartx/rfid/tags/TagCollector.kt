package com.smartx.rfid.tags

import com.smartx.rfid.core.RfidTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coleta, filtra e deduplica (por EPC) as tags vindas de um leitor.
 *
 * - [tags]: lista consolidada, atualizada no máximo a cada [refreshIntervalMs] (throttle de UI)
 * - [events]: cada leitura individual que passou pelo [filter] (sem throttle), útil para
 *   radar, buzzer, contadores etc.
 *
 * Seguro para chamadas de qualquer thread.
 */
class TagCollector(
    private val scope: CoroutineScope,
    private val refreshIntervalMs: Long = DEFAULT_REFRESH_MS
) {

    companion object {
        const val DEFAULT_REFRESH_MS = 200L
        private const val EPC_96_HEX_LENGTH = 24
        private const val TID_PREFIX = "E280"
    }

    /** Filtro atual. Pode ser trocado a qualquer momento; vale para as próximas leituras. */
    @Volatile
    var filter: TagFilter = TagFilter()

    private val map = LinkedHashMap<String, RfidTag>()
    private val lock = Any()
    @Volatile private var dirty = false

    private val _tags = MutableStateFlow<List<RfidTag>>(emptyList())
    val tags: StateFlow<List<RfidTag>> = _tags.asStateFlow()

    private val _events = MutableSharedFlow<RfidTag>(extraBufferCapacity = 64)
    val events: SharedFlow<RfidTag> = _events.asSharedFlow()

    private var attachJob: Job? = null
    private var tickerJob: Job? = null

    /** Quantidade de EPCs únicos coletados (valor imediato, sem throttle). */
    val count: Int get() = synchronized(lock) { map.size }

    /** Cópia imediata das tags coletadas (sem throttle). */
    fun snapshot(): List<RfidTag> = synchronized(lock) { map.values.toList() }

    /** Começa a consumir [source]; substitui qualquer fonte anterior. */
    fun attach(source: Flow<RfidTag>) {
        attachJob?.cancel()
        ensureTicker()
        attachJob = scope.launch { source.collect { add(it) } }
    }

    /** Para de consumir a fonte atual (não limpa as tags coletadas). */
    fun detach() {
        attachJob?.cancel()
        attachJob = null
    }

    /**
     * Processa uma tag manualmente. Retorna false se foi descartada pelo [filter].
     * Tags repetidas incrementam `readCount` e atualizam RSSI/timestamp.
     */
    fun add(tag: RfidTag): Boolean {
        val normalized = normalize(tag) ?: return false
        if (!filter.accepts(normalized)) return false
        synchronized(lock) {
            val existing = map[normalized.epc]
            map[normalized.epc] = if (existing == null) {
                normalized
            } else {
                existing.copy(
                    readCount = existing.readCount + 1,
                    rssi = normalized.rssi,
                    tid = normalized.tid.ifBlank { existing.tid },
                    user = normalized.user.ifBlank { existing.user },
                    antenna = normalized.antenna,
                    timestamp = normalized.timestamp
                )
            }
            dirty = true
        }
        _events.tryEmit(normalized)
        return true
    }

    /** Canonicaliza campos e corrige EPCs que chegaram com o TID anexado ao final. */
    private fun normalize(tag: RfidTag): RfidTag? {
        fun compact(value: String): String = value.trim()
            .filterNot { it.isWhitespace() }
            .uppercase()

        val epc = compact(tag.epc)
        if (epc.isEmpty()) return null
        val tid = compact(tag.tid)

        // EPC de 96 bits = 24 dígitos hex. Se passar disso e o excedente começar com o prefixo de
        // TID Gen2 (E280), é um TID anexado ao EPC por algum SDK: ignora o excedente.
        val epcWithoutAppendedTid = if (
            epc.length > EPC_96_HEX_LENGTH && epc.all(::isHexDigit) &&
            epc.startsWith(TID_PREFIX, startIndex = EPC_96_HEX_LENGTH)
        ) {
            epc.take(EPC_96_HEX_LENGTH)
        } else {
            epc
        }

        // Alguns SDKs reportam EPC+TID no campo EPC mesmo enviando o TID separadamente.
        // Só removemos o sufixo quando ambos são hexadecimais e o EPC restante tem tamanho
        // válido em palavras Gen2 (4 dígitos hex por palavra), evitando cortes heurísticos.
        val cleanEpc = if (tid.isEmpty()) epcWithoutAppendedTid else if (
            tid.isNotEmpty() && epc.length > tid.length &&
            epc.all(::isHexDigit) && tid.all(::isHexDigit) &&
            epc.endsWith(tid) && (epc.length - tid.length) % 4 == 0
        ) {
            epc.dropLast(tid.length)
        } else {
            epcWithoutAppendedTid
        }

        return tag.copy(epc = cleanEpc, tid = tid)
    }

    private fun isHexDigit(char: Char): Boolean = char in '0'..'9' || char in 'A'..'F'

    /** Remove todas as tags coletadas. */
    fun clear() {
        synchronized(lock) {
            map.clear()
            dirty = false
            _tags.value = emptyList()
        }
    }

    private fun ensureTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            while (isActive) {
                delay(refreshIntervalMs)
                synchronized(lock) {
                    if (dirty) {
                        dirty = false
                        _tags.value = map.values.toList()
                    }
                }
            }
        }
    }
}
