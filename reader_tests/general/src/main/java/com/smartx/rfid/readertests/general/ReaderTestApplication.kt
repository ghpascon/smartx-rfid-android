package com.smartx.rfid.readertests.general

import android.app.Application
import com.smartx.rfid.background.ReaderManagerProvider
import com.smartx.rfid.manager.ReaderManager
import com.smartx.rfid.manager.ReaderRegistry

/** Compartilha uma única instância de ReaderManager entre a Activity e o serviço foreground. */
class ReaderTestApplication : Application(), ReaderManagerProvider {
    override val readerManager: ReaderManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ReaderManager(applicationContext, ReaderRegistry.createAll())
    }
}
