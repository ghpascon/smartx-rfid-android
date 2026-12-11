package com.smartx.rfid.background

import com.smartx.rfid.manager.ReaderManager

/** Implementado pela Application para compartilhar o mesmo manager com o serviço e as telas. */
interface ReaderManagerProvider {
    val readerManager: ReaderManager
}
