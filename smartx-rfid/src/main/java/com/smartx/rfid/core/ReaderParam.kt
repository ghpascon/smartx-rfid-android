package com.smartx.rfid.core

/** Tipo de um parâmetro; o app usa para escolher o widget (switch, campo numérico, lista...). */
enum class ParamType {
    /** `true`/`false` (aceita também `on`/`off`, `1`/`0`, `yes`/`no`). */
    BOOLEAN,

    /** Número inteiro, opcionalmente limitado por [ReaderParam.min] e [ReaderParam.max]. */
    INT,

    /** Texto livre. [ReaderParam.options], se houver, são apenas sugestões. */
    TEXT,

    /** Texto sensível (senha): o app deve mascarar na tela e não registrar em log. */
    PASSWORD,

    /** Um valor entre [ReaderParam.options] (restritivo). */
    CHOICE
}

/** Opção de um parâmetro [ParamType.CHOICE] (ou sugestão de um [ParamType.TEXT]). */
data class ParamOption(val value: String, val label: String = value)

/**
 * Descrição de um parâmetro (de conexão ou de comando).
 *
 * O app NÃO precisa conhecer o leitor: lê a lista de [ReaderParam] com
 * [IRfidReader.connectionParams] (ou do catálogo de comandos) e monta a tela sozinho.
 *
 * @property key identificador estável, usado em [ParamValues]
 * @property defaultValue valor padrão; `null` = "não enviar/alterar nada no leitor"
 * @property group agrupador sugerido para organizar a tela (ex.: "serial", "inventory")
 * @property advanced true para campos raros, que o app pode esconder por padrão
 * @property multiline texto com várias linhas (um item por linha)
 * @property pattern expressão regular que o valor inteiro deve respeitar (opcional)
 */
data class ReaderParam(
    val key: String,
    val label: String,
    val type: ParamType = ParamType.TEXT,
    val defaultValue: String? = null,
    val description: String = "",
    val group: String = "general",
    val options: List<ParamOption> = emptyList(),
    val min: Int? = null,
    val max: Int? = null,
    val unit: String? = null,
    val required: Boolean = false,
    val advanced: Boolean = false,
    val multiline: Boolean = false,
    val pattern: String? = null
) {

    /** Valida [value]; devolve a mensagem de erro (em português) ou `null` se estiver ok. */
    fun validate(value: String?): String? {
        if (value.isNullOrBlank()) {
            return if (required) "$label: campo obrigatório" else null
        }
        when (type) {
            ParamType.BOOLEAN ->
                if (ParamValues.parseBoolean(value) == null) return "$label: use true/false (ou on/off)"

            ParamType.INT -> {
                val n = value.trim().toIntOrNull() ?: return "$label: informe um número inteiro"
                if (min != null && n < min) return "$label: mínimo $min${unit.orEmpty().prefixed()}"
                if (max != null && n > max) return "$label: máximo $max${unit.orEmpty().prefixed()}"
            }

            ParamType.CHOICE ->
                if (options.none { it.value.equals(value.trim(), ignoreCase = true) }) {
                    return "$label: valores aceitos: ${options.joinToString { it.value }}"
                }

            ParamType.TEXT, ParamType.PASSWORD -> Unit
        }
        if (pattern != null && !Regex(pattern).matches(value.trim())) return "$label: formato inválido"
        return null
    }

    private fun String.prefixed() = if (isEmpty()) "" else " $this"

    companion object {
        /** Chave padrão do tempo máximo de conexão (ms), reconhecida pelos leitores que a suportam. */
        const val KEY_CONNECT_TIMEOUT_MS = "connect_timeout_ms"

        /** Parâmetro padrão de tempo limite de conexão. */
        fun connectTimeout(defaultMs: Long): ReaderParam = ReaderParam(
            key = KEY_CONNECT_TIMEOUT_MS,
            label = "Tempo limite de conexão",
            type = ParamType.INT,
            defaultValue = defaultMs.toString(),
            description = "Tempo máximo esperando o leitor ficar pronto.",
            group = "connection",
            min = 1_000,
            max = 120_000,
            unit = "ms",
            advanced = true
        )
    }
}

/**
 * Valores de parâmetros (chave -> texto), imutável. Serve para conexão e para comandos.
 *
 * Tudo é guardado como texto para ser simples de persistir (SharedPreferences/DataStore/JSON)
 * e de receber de uma tela dinâmica.
 */
class ParamValues private constructor(private val map: Map<String, String>) {

    val isEmpty: Boolean get() = map.isEmpty()
    val keys: Set<String> get() = map.keys

    operator fun contains(key: String): Boolean = map.containsKey(key)

    /** Texto bruto ou `null` se ausente. Valores em branco contam como ausentes. */
    fun getString(key: String): String? = map[key]?.takeIf { it.isNotBlank() }

    /** Texto bruto, preservando valor em branco (ex.: limpar um prefixo). `null` se ausente. */
    fun getRaw(key: String): String? = map[key]

    fun getInt(key: String): Int? = getString(key)?.trim()?.toIntOrNull()

    fun getBoolean(key: String): Boolean? = parseBoolean(getString(key))

    fun getInt(key: String, default: Int): Int = getInt(key) ?: default

    fun getLong(key: String, default: Long): Long = getString(key)?.trim()?.toLongOrNull() ?: default

    fun getBoolean(key: String, default: Boolean): Boolean = getBoolean(key) ?: default

    /** Cópia com [key] definido (`null` remove). */
    fun with(key: String, value: Any?): ParamValues {
        val next = LinkedHashMap(map)
        if (value == null) next.remove(key) else next[key] = value.toString()
        return ParamValues(next)
    }

    /** Cópia com todos os [values] aplicados por cima dos atuais. */
    fun withAll(values: Map<String, Any?>): ParamValues {
        var out = this
        values.forEach { (k, v) -> out = out.with(k, v) }
        return out
    }

    /** Completa as chaves ausentes com o `defaultValue` do [schema] (quando não nulo). */
    fun withDefaults(schema: List<ReaderParam>): ParamValues {
        val next = LinkedHashMap(map)
        schema.forEach { p ->
            if (!next.containsKey(p.key) && p.defaultValue != null) next[p.key] = p.defaultValue
        }
        return ParamValues(next)
    }

    /** Valida os valores presentes contra o [schema]; lista vazia = tudo certo. Chaves fora do schema são ignoradas. */
    fun validate(schema: List<ReaderParam>): List<String> =
        schema.mapNotNull { it.validate(map[it.key]) }

    fun toMap(): Map<String, String> = LinkedHashMap(map)

    override fun equals(other: Any?): Boolean = other is ParamValues && other.map == map
    override fun hashCode(): Int = map.hashCode()

    /** Não imprime os valores, para não vazar senhas em logs. */
    override fun toString(): String = "ParamValues(keys=${map.keys})"

    companion object {
        val EMPTY = ParamValues(emptyMap())

        fun of(vararg pairs: Pair<String, Any?>): ParamValues = EMPTY.withAll(pairs.toMap())

        fun from(map: Map<String, Any?>): ParamValues = EMPTY.withAll(map)

        /** `true/false`, `on/off`, `1/0`, `yes/no` (sem diferenciar maiúsculas); `null` se inválido. */
        fun parseBoolean(value: String?): Boolean? = when (value?.trim()?.lowercase()) {
            "true", "on", "1", "yes", "sim" -> true
            "false", "off", "0", "no", "nao", "não" -> false
            else -> null
        }
    }
}
