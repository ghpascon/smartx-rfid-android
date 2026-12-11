package com.smartx.rfid.core

/**
 * Descreve comportamentos específicos de cada modelo, para que o app tome decisões
 * sem precisar conhecer a classe concreta do leitor.
 */
data class ReaderCapabilities(
    /**
     * true se o app pode reconectar sozinho ao último leitor usado.
     * Leitores que exigem escolha explícita do usuário (ex.: transporte) devem retornar false.
     */
    val supportsAutoReconnect: Boolean = true,

    /**
    * true se o gatilho físico chega como `KeyEvent` à janela focada (o app deve repassá-lo a
    * `ReaderManager.onTriggerPressed/Released`). Quando false, o caminho por KeyEvent não se
    * aplica; callbacks físicos só existem nos adapters que os implementam explicitamente.
     */
    val usesKeyEventTrigger: Boolean = false,

    /**
     * Keycodes que representam o gatilho físico quando [usesKeyEventTrigger] é true.
     * Vazio = qualquer tecla é tratada como gatilho (comportamento de onTriggerPressed/Released).
     * Usado por `ReaderManager.onKeyDown/onKeyUp`, que ignoram as demais teclas.
     */
    val triggerKeyCodes: Set<Int> = emptySet()
)
