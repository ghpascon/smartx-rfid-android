package com.smartx.rfid.devices.x714

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Transporte do X714 pela porta USB (modo host) usando usb-serial-for-android.
 * O X714 se apresenta como USB CDC-ACM com VID 1 / PID 1; o Android exige a autorização do
 * usuário para o dispositivo USB (janela do sistema), pedida aqui automaticamente.
 */
internal class X714UsbTransport(
    private val context: Context,
    private val baud: Int,
    private val intervalMs: Long,
    private val log: (String) -> Unit,
    private val onData: (String) -> Unit,
    private val onClosed: (String) -> Unit
) : X714Transport {

    private val tag = "X714Usb"
    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val outbox = Channel<String>(Channel.UNLIMITED)
    private var port: UsbSerialPort? = null
    @Volatile private var closing = false

    override suspend fun open(timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
        closing = false
        log("USB host: ${describeDevices(context).ifEmpty { listOf("nenhum dispositivo USB conectado") }.joinToString(" | ")}")

        val driver = findDriver(context)
        if (driver == null) {
            log("ERRO: nenhum dispositivo USB do X714 (VID=0x${X714SerialTransport.X714_VID.toString(16).padStart(4, '0')}" +
                " PID=0x${X714SerialTransport.X714_PID.toString(16).padStart(4, '0')}) encontrado. Conecte o cabo USB.")
            return@withContext false
        }
        val device = driver.device
        log("X714 USB encontrado: ${device.deviceName} (${driver.javaClass.simpleName}, ${driver.ports.size} porta(s))")

        if (!ensurePermission(device, maxOf(timeoutMs, PERMISSION_TIMEOUT_MS))) {
            log("ERRO: permissão USB negada ou sem resposta. Toque em OK na janela do Android e tente de novo.")
            return@withContext false
        }
        log("Permissão USB concedida")

        val connection = usbManager.openDevice(device)
        if (connection == null) {
            log("ERRO: UsbManager.openDevice retornou null (sem permissão ou dispositivo ocupado)")
            return@withContext false
        }
        val p = driver.ports.firstOrNull()
        if (p == null) {
            log("ERRO: o driver não expõe nenhuma porta serial")
            connection.close()
            return@withContext false
        }
        try {
            p.open(connection)
            p.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            runCatching { p.dtr = true }
            runCatching { p.rts = true }
        } catch (e: Exception) {
            log("ERRO: não foi possível abrir a porta USB: ${e.message}")
            runCatching { p.close() }
            return@withContext false
        }
        port = p
        log("Porta USB aberta a ${baud}bps (CDC-ACM)")

        scope.launch { readLoop(p) }
        scope.launch { writeLoop(p) }
        true
    }

    private suspend fun ensurePermission(device: UsbDevice, timeoutMs: Long): Boolean {
        if (usbManager.hasPermission(device)) return true
        log("Solicitando permissão USB ao usuário...")
        val action = "${context.packageName}.X714_USB_PERMISSION"
        val result = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action == action) {
                    result.complete(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
                }
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        return try {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pending = PendingIntent.getBroadcast(
                context, 0, Intent(action).setPackage(context.packageName), flags
            )
            usbManager.requestPermission(device, pending)
            withTimeoutOrNull(timeoutMs) { result.await() } == true
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    private suspend fun readLoop(p: UsbSerialPort) {
        val buffer = ByteArray(4096)
        try {
            while (scope.isActive && !closing) {
                val n = p.read(buffer, READ_TIMEOUT_MS)
                if (n > 0) onData(String(buffer, 0, n, Charsets.UTF_8))
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (!closing) {
                Log.e(tag, "Erro de leitura USB", e)
                closing = true
                onClosed("Erro de leitura USB: ${e.message}")
            }
        }
    }

    private suspend fun writeLoop(p: UsbSerialPort) {
        try {
            for (text in outbox) {
                p.write(text.toByteArray(Charsets.UTF_8), WRITE_TIMEOUT_MS)
                if (intervalMs > 0) delay(intervalMs)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (!closing) {
                Log.e(tag, "Erro de escrita USB", e)
                closing = true
                onClosed("Erro de escrita USB: ${e.message}")
            }
        }
    }

    override fun write(text: String) {
        outbox.trySend(text)
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        closing = true
        outbox.close()
        scope.cancel()
        runCatching { port?.close() }
        port = null
    }

    companion object {
        private const val READ_TIMEOUT_MS = 200
        private const val WRITE_TIMEOUT_MS = 2_000
        private const val PERMISSION_TIMEOUT_MS = 30_000L

        private fun x714Prober(): UsbSerialProber = UsbSerialProber(
            ProbeTable().addProduct(
                X714SerialTransport.X714_VID, X714SerialTransport.X714_PID, CdcAcmSerialDriver::class.java
            )
        )

        /** true se o aparelho tem USB host. */
        fun hasUsbHost(context: Context): Boolean =
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)

        /** Driver do X714 (VID 1 / PID 1) entre os dispositivos USB conectados; null se não houver. */
        fun findDriver(context: Context): UsbSerialDriver? {
            val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
            return x714Prober().findAllDrivers(manager).firstOrNull()
        }

        /** Uma linha por dispositivo USB conectado (nome, VID, PID, classe) para o log de diagnóstico. */
        fun describeDevices(context: Context): List<String> {
            val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return emptyList()
            return manager.deviceList.values.map { d ->
                "${d.deviceName} VID=0x${d.vendorId.toString(16).padStart(4, '0')}" +
                    " PID=0x${d.productId.toString(16).padStart(4, '0')} classe=${d.deviceClass}" +
                    " permissão=${manager.hasPermission(d)}"
            }
        }
    }
}
