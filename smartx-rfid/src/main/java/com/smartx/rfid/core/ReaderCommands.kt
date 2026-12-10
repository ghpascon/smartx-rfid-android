package com.smartx.rfid.core

import kotlinx.coroutines.flow.Flow

/**
 * Especificação de um comando que o leitor entende, para o app montar telas e execuções
 * dinâmicas sem conhecer o protocolo.
 *
 * @property id identificador estável (ex.: "read_power")
 * @property group agrupador sugerido (ex.: "tags", "rf", "network")
 * @property template texto enviado ao leitor. Sintaxe:
 *  - `{param}`: substituído pelo valor do parâmetro (booleanos viram `on`/`off`);
 *  - `{param:texto}`: vira `texto` se o parâmetro booleano for verdadeiro, senão vazio;
 *  - `[ ...{param}... ]`: trecho opcional, só incluído se todos os `{param}` dentro dele tiverem valor.
 * @property params parâmetros aceitos
 * @property responses prefixos (minúsculos, sem espaços) que indicam a resposta esperada.
 *                     Vazio = envia e (opcionalmente) espera [settleMs]
 * @property endMarker prefixo que encerra respostas de várias linhas
 * @property timeoutMs tempo máximo esperando a resposta
 * @property settleMs espera extra após a resposta, para coletar linhas complementares
 * @property query true se apenas consulta (sem efeito no leitor/tag)
 * @property dangerous true se irreversível: exige o parâmetro `confirm` = true
 */
data class ReaderCommandSpec(
    val id: String,
    val label: String,
    val group: String,
    val template: String,
    val description: String = "",
    val params: List<ReaderParam> = emptyList(),
    val responses: List<String> = emptyList(),
    val endMarker: String? = null,
    val timeoutMs: Long = 3_000L,
    val settleMs: Long = 0L,
    val query: Boolean = false,
    val dangerous: Boolean = false
) {

    /** Valida os argumentos; lista vazia = ok. */
    fun validate(args: ParamValues): List<String> {
        val errors = ArrayList(args.validate(params))
        if (dangerous && args.getBoolean("confirm") != true) {
            errors += "Comando irreversível: informe confirm=true para executar"
        }
        return errors
    }

    /** Monta o texto do comando (sem o `\n` final) a partir de [args] (com os padrões já aplicados). */
    fun buildCommand(args: ParamValues): String {
        val withDefaults = args.withDefaults(params)
        val types = params.associate { it.key to it.type }

        fun resolve(name: String, literal: String?): String {
            val raw = withDefaults.getRaw(name)?.trim().orEmpty()
                .filterNot { it == '\r' || it == '\n' || it == '\u0000' } // evita injetar outro comando
            if (literal != null) return if (ParamValues.parseBoolean(raw) == true) literal else ""
            if (raw.isEmpty()) return ""
            return if (types[name] == ParamType.BOOLEAN) {
                when (ParamValues.parseBoolean(raw)) {
                    true -> "on"
                    false -> "off"
                    null -> raw
                }
            } else raw
        }

        fun expand(text: String): String = PLACEHOLDER.replace(text) { m ->
            resolve(m.groupValues[1], m.groups[2]?.value)
        }

        // Uma única passada: valores informados pelo app nunca são reinterpretados como template.
        val out = StringBuilder()
        var last = 0
        for (m in OPTIONAL.findAll(template)) {
            out.append(expand(template.substring(last, m.range.first)))
            val inner = m.groupValues[1]
            val filled = PLACEHOLDER.findAll(inner)
                .all { resolve(it.groupValues[1], it.groups[2]?.value).isNotEmpty() }
            if (filled) out.append(expand(inner))
            last = m.range.last + 1
        }
        out.append(expand(template.substring(last)))
        return out.toString()
    }

    private companion object {
        val OPTIONAL = Regex("\\[([^\\[\\]]*)\\]")
        val PLACEHOLDER = Regex("\\{([A-Za-z0-9_]+)(?::([^\\}]*))?\\}")
    }
}

/** Resultado da execução de um comando. */
data class CommandResult(
    /** Texto enviado ao leitor. */
    val command: String,
    /** Linhas recebidas durante a execução (resposta e eventos), no texto original do leitor. */
    val lines: List<String>,
    /** true se a resposta esperada chegou (ou, em comandos sem resposta, se foi enviado). */
    val completed: Boolean,
    /** Mensagem de erro (validação local, tempo esgotado ou erro informado pelo leitor). */
    val error: String? = null
) {
    val ok: Boolean get() = completed && error == null

    val timedOut: Boolean get() = !completed && error != null

    /** Primeira linha cujo texto (sem diferenciar maiúsculas/espaços) começa com [prefix]; devolve o que vem depois. */
    fun valueOf(prefix: String): String? {
        val wanted = prefix.lowercase().replace(" ", "")
        for (line in lines) {
            val norm = line.lowercase().replace(" ", "")
            if (norm.startsWith(wanted)) {
                val idx = line.indexOf(':')
                return if (idx >= 0 && wanted.contains(':')) line.substring(idx + 1).trim()
                else line.drop(prefix.length).trim()
            }
        }
        return null
    }

    /** Linhas `#chave:valor` como mapa (chave em minúsculas, sem `#`); linhas repetidas mantêm a última. */
    fun fields(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (line in lines) {
            val t = line.trim()
            if (!t.startsWith("#")) continue
            val idx = t.indexOf(':')
            if (idx <= 1) continue
            out[t.substring(1, idx).trim().lowercase()] = t.substring(idx + 1).trim()
        }
        return out
    }

    /** Pares `chave=valor` (separados por `;`) de todas as linhas, ex.: `#CFG:rf_mode=5` ou `#READER_INFO:fw=1;type=2`. */
    fun assignments(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (line in lines) {
            val idx = line.indexOf(':')
            val body = if (idx >= 0) line.substring(idx + 1) else line
            body.split(';').forEach { part ->
                val eq = part.indexOf('=')
                if (eq > 0) out[part.substring(0, eq).trim().lowercase()] = part.substring(eq + 1).trim()
            }
        }
        return out
    }
}

/**
 * Canal de comandos de um leitor que fala um protocolo de texto (ex.: X714).
 * Acessível por [IRfidReader.commands]; `null` quando o leitor não oferece comandos.
 */
interface ReaderCommands {

    /** Comandos conhecidos, para montar menus/telas dinamicamente. */
    val catalog: List<ReaderCommandSpec>

    /** Respostas e eventos recebidos do leitor (sem as leituras de tags), linhas no texto original. */
    val lines: Flow<String>

    /** Procura um comando do [catalog] pelo id. */
    fun find(id: String): ReaderCommandSpec? = catalog.firstOrNull { it.id == id }

    /** Nomes dos grupos do catálogo, na ordem em que aparecem. */
    fun groups(): List<String> = catalog.map { it.group }.distinct()

    /**
     * Executa um comando do catálogo. [args] são validados e aplicados no `template`.
     * @param timeoutMs sobrescreve o tempo limite do comando
     */
    suspend fun execute(
        id: String,
        args: Map<String, Any?> = emptyMap(),
        timeoutMs: Long? = null
    ): CommandResult

    /**
     * Envia um texto cru ao leitor. Sem [until], retorna na primeira linha de resposta
     * (com uma pequena espera para linhas complementares) ou no [timeoutMs].
     */
    suspend fun sendRaw(
        command: String,
        timeoutMs: Long = 3_000L,
        until: ((String) -> Boolean)? = null
    ): CommandResult
}
