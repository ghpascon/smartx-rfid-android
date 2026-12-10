package com.smartx.rfid.devices.x714

/**
 * Transforma o fluxo de texto recebido do X714 (BLE ou serial) em linhas completas.
 *
 * O firmware nem sempre termina cada pacote com `\n` e pode concatenar respostas
 * (ex.: `#ok#setup_done`). Regras:
 *  1. `\r` é removido;
 *  2. um `\n` é inserido antes de cada `#` que não esteja no início de um trecho;
 *  3. um fragmento final que começa com `#` é um comando completo (não fica retido);
 *     um fragmento final sem `#` é mantido até chegar o restante.
 */
internal class X714LineAssembler {

    private val buffer = StringBuilder()

    /** Acrescenta [text] e devolve as linhas completas (aparadas, sem linhas vazias). */
    @Synchronized
    fun feed(text: String): List<String> {
        buffer.append(text)
        val content = buffer.toString()
            .replace("\r", "")
            .replace(SPLIT_BEFORE_HASH, "\n")

        val lines = content.split('\n')
        val lastFragment = if (!content.endsWith('\n')) lines.last() else ""

        buffer.clear()
        if (lastFragment.isNotEmpty() && !lastFragment.startsWith('#')) buffer.append(lastFragment)

        val complete = when {
            content.endsWith('\n') -> lines
            lastFragment.startsWith('#') -> lines
            else -> lines.dropLast(1)
        }
        return complete.map { it.trim() }.filter { it.isNotEmpty() }
    }

    @Synchronized
    fun reset() {
        buffer.setLength(0)
    }

    private companion object {
        val SPLIT_BEFORE_HASH = Regex("(?<=\\S)(?=#)")
    }
}

/** Utilidades do protocolo de texto do X714. */
internal object X714Protocol {

    /** Normaliza uma linha para comparação: minúsculas e sem espaços (padrão do protocolo). */
    fun normalize(line: String): String = line.trim().lowercase().replace(" ", "")

    fun isTag(normalized: String): Boolean = normalized.startsWith("#t+@")

    /** true se a linha (normalizada) indica erro do leitor. */
    fun isError(normalized: String): Boolean =
        normalized.startsWith("#error") ||
            normalized.startsWith("#invalid_cmd") ||
            normalized.startsWith("#reader_error") ||
            normalized.startsWith("#ant_error") ||
            normalized.contains(":error")
}
