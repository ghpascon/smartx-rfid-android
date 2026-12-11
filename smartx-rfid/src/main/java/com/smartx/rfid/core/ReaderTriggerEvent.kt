package com.smartx.rfid.core

/** Evento de pressionar/soltar gatilho recebido pelo ReaderManager. */
data class ReaderTriggerEvent(
    val readerId: String,
    val pressed: Boolean,
    val timestampMs: Long = System.currentTimeMillis()
)
