package com.smartx.rfid.devices.x714

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.Channel

/**
 * Meio físico do X714 (BLE ou serial). O protocolo de texto é o mesmo nos dois;
 * o transporte só abre o enlace, envia texto e entrega o texto recebido.
 */
internal interface X714Transport {

    /** Abre o enlace até estar pronto para enviar comandos. false em falha/timeout (já limpo). */
    suspend fun open(timeoutMs: Long): Boolean

    /** Enfileira [text] (já com `\n`) para envio. */
    fun write(text: String)

    /** Fecha o enlace. Não chama o callback de queda. */
    suspend fun close()
}

// ─────────────────────────────────────────────────────────────────────────────
// BLE (Nordic UART Service)
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Transporte BLE pelo Nordic UART Service:
 *  - Serviço 6E400001, RX (write) 6E400002, TX (notify) 6E400003.
 * Escritas são serializadas (GATT não aceita concorrência) e fragmentadas pelo MTU.
 */
@SuppressLint("MissingPermission")
internal class X714BleTransport(
    private val context: Context,
    private val mac: String,
    private val requestedMtu: Int,
    private val log: (String) -> Unit,
    private val onData: (String) -> Unit,
    private val onClosed: (String) -> Unit
) : X714Transport {

    private val tag = "X714Ble"

    private val serviceUuid = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
    private val rxUuid = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
    private val txUuid = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
    private val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    private var gatt: BluetoothGatt? = null
    @Volatile private var rxChar: BluetoothGattCharacteristic? = null
    @Volatile private var ready: CompletableDeferred<Boolean>? = null
    @Volatile private var closing = false

    private val writeQueue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var writeInProgress = false
    private val writeLock = Any()
    @Volatile private var lastSentChunk: ByteArray? = null
    @Volatile private var writeSentAtMs = 0L

    /** Payload por pacote: 20 B (MTU 23) até negociar o MTU. */
    @Volatile private var mtuPayload = 20

    // Escopo próprio: o watchdog nunca pode ser filho do withContext de open().
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var watchdog: Job? = null

    private fun startWatchdog() {
        watchdog?.cancel()
        watchdog = scope.launch {
            while (isActive) {
                delay(WRITE_TIMEOUT_MS)
                if (writeInProgress && System.currentTimeMillis() - writeSentAtMs > WRITE_TIMEOUT_MS) {
                    Log.w(tag, "write preso por >${WRITE_TIMEOUT_MS}ms — desbloqueando fila")
                    synchronized(writeLock) {
                        writeInProgress = false
                        lastSentChunk = null
                    }
                    drain()
                }
            }
        }
    }

    private fun markReady(ok: Boolean) {
        ready?.complete(ok)
    }

    private val callback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            Log.i(tag, "onConnectionStateChange status=$status newState=$newState")
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    log("GATT conectado — descobrindo serviços BLE...")
                    if (!g.discoverServices()) {
                        log("ERRO: discoverServices() retornou false")
                        markReady(false)
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    log("GATT desconectado (status=$status)")
                    markReady(false)
                    writeQueue.clear()
                    lastSentChunk = null
                    writeInProgress = false
                    // Libera o handle (status 133 = perda abrupta); sem isso a próxima conexão pode falhar.
                    g.close()
                    if (gatt === g) gatt = null
                    rxChar = null
                    if (!closing) onClosed("GATT desconectado (status=$status)")
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("ERRO: descoberta de serviços falhou (status=$status)")
                markReady(false)
                return
            }
            log("${g.services.size} serviço(s) descoberto(s) — procurando NUS...")
            val service = g.getService(serviceUuid)
            if (service == null) {
                log("ERRO: serviço NUS não encontrado. O dispositivo é um X714?")
                markReady(false)
                return
            }
            val txChar = service.getCharacteristic(txUuid)
            val rx = service.getCharacteristic(rxUuid)
            if (txChar == null || rx == null) {
                log("ERRO: características NUS ausentes (TX=$txChar RX=$rx)")
                markReady(false)
                return
            }
            rxChar = rx
            log("NUS encontrado — ativando notificações...")

            // Se retornar false o app fica surdo: onCharacteristicChanged nunca dispara.
            if (!g.setCharacteristicNotification(txChar, true)) {
                log("ERRO: setCharacteristicNotification falhou")
                markReady(false)
                return
            }

            val descriptor = txChar.getDescriptor(cccdUuid)
            if (descriptor == null) {
                log("AVISO: CCCD não encontrado — seguindo sem descriptor")
                negotiateMtu(g)
                return
            }
            val queued = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(descriptor)
            }
            if (queued) log("CCCD enviado — aguardando confirmação...")
            else {
                log("AVISO: writeDescriptor falhou — seguindo sem confirmação")
                negotiateMtu(g)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("AVISO: escrita do CCCD falhou (status=$status) — notificações podem não funcionar")
            } else {
                log("Notificações confirmadas")
            }
            negotiateMtu(g)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                mtuPayload = maxOf(20, mtu - 3) // 3 bytes de overhead ATT
                log("MTU negociado: $mtu bytes (payload ${mtuPayload}B)")
            } else {
                log("MTU não negociado (status=$status) — usando ${mtuPayload}B")
            }
            markReady(true)
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                val chunk = lastSentChunk
                if (chunk != null) {
                    // Um retry do chunk, com prioridade na fila.
                    Log.w(tag, "write falhou (0x${status.toString(16)}) — retentando chunk")
                    lastSentChunk = null
                    synchronized(writeLock) {
                        writeInProgress = false
                        val pending = ArrayList<ByteArray>(writeQueue.size + 1)
                        pending.add(chunk)
                        writeQueue.drainTo(pending)
                        pending.forEach { writeQueue.offer(it) }
                    }
                } else {
                    Log.w(tag, "write falhou (0x${status.toString(16)}) — chunk descartado")
                    synchronized(writeLock) { writeInProgress = false }
                }
            } else {
                lastSentChunk = null
                synchronized(writeLock) { writeInProgress = false }
            }
            drain()
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            onData(String(characteristic.value ?: return, Charsets.UTF_8))
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray
        ) {
            onData(String(value, Charsets.UTF_8))
        }
    }

    private fun negotiateMtu(g: BluetoothGatt) {
        if (requestedMtu <= 23) {
            markReady(true)
            return
        }
        log("Negociando MTU $requestedMtu...")
        if (!g.requestMtu(requestedMtu)) {
            log("MTU: não suportado — usando ${mtuPayload}B (padrão BLE)")
            markReady(true)
        }
    }

    override suspend fun open(timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
        closing = false
        writeQueue.clear()
        writeInProgress = false
        mtuPayload = 20

        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            log("ERRO: Bluetooth indisponível ou desligado")
            return@withContext false
        }
        val device: BluetoothDevice = try {
            adapter.getRemoteDevice(mac)
        } catch (e: IllegalArgumentException) {
            log("ERRO: endereço BLE inválido: $mac")
            return@withContext false
        }

        val deferred = CompletableDeferred<Boolean>()
        ready = deferred
        startWatchdog()
        log("Conectando a $mac...")

        // connectGatt precisa da Main thread para entregar os callbacks corretamente.
        withContext(Dispatchers.Main) {
            gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        }
        if (gatt == null) {
            log("ERRO: connectGatt retornou null")
            cleanup()
            return@withContext false
        }

        val ok = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        if (!ok) {
            log("ERRO: não foi possível abrir o enlace BLE em ${timeoutMs}ms")
            cleanup()
        }
        ok
    }

    override fun write(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val payload = mtuPayload
        var offset = 0
        while (offset < bytes.size) {
            writeQueue.offer(bytes.copyOfRange(offset, minOf(offset + payload, bytes.size)))
            offset += payload
        }
        drain()
    }

    private fun drain() {
        val char = rxChar ?: return
        val g = gatt ?: return
        synchronized(writeLock) {
            if (writeInProgress) return
            val chunk = writeQueue.poll() ?: return
            writeInProgress = true
            lastSentChunk = chunk
            writeSentAtMs = System.currentTimeMillis()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(char, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                @Suppress("DEPRECATION")
                char.value = chunk
                @Suppress("DEPRECATION")
                char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                g.writeCharacteristic(char)
            }
        }
    }

    private fun cleanup() {
        closing = true
        watchdog?.cancel()
        watchdog = null
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (e: Exception) {
            Log.e(tag, "Erro ao fechar GATT", e)
        } finally {
            gatt = null
            rxChar = null
            writeQueue.clear()
            lastSentChunk = null
            writeInProgress = false
        }
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        cleanup()
        scope.cancel()
    }

    private companion object {
        const val WRITE_TIMEOUT_MS = 3_000L
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Serial (porta integrada)
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Transporte pela UART integrada do coletor (`/dev/tty*`), sem biblioteca nativa:
 * configura a porta com `stty`, lê com polling em `available()` e escreve por uma fila
 * com intervalo entre comandos (evita estourar o buffer da UART do leitor).
 *
 * O app precisa de permissão de leitura/escrita no dispositivo (coletores com leitor
 * embutido normalmente liberam a porta ao app; em outros casos é preciso ajustar o SELinux/permissões).
 */
internal class X714SerialTransport(
    private val port: String?,
    private val baud: Int,
    private val configure: Boolean,
    private val intervalMs: Long,
    private val log: (String) -> Unit,
    private val onData: (String) -> Unit,
    private val onClosed: (String) -> Unit
) : X714Transport {

    private val tag = "X714Serial"

    private var input: FileInputStream? = null
    private var output: FileOutputStream? = null
    private var readJob: Job? = null
    private var writeJob: Job? = null
    private val outbox = Channel<String>(Channel.UNLIMITED)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile private var closing = false

    override suspend fun open(timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
        closing = false
        val requestedPath = port?.takeIf { it.isNotBlank() }
        val detectedUsbPorts = usbPortDiagnostics()
        if (requestedPath == null) {
            log(if (detectedUsbPorts.isEmpty()) {
                "Nenhuma ttyACM/ttyUSB encontrada no sysfs; VID/PID USB não pode ser associado a uma porta serial."
            } else {
                "Identificação das portas USB seriais: ${detectedUsbPorts.joinToString(" | ")}"
            })
        }
        val path = requestedPath ?: findByUsbId()?.also {
            log("Porta identificada por USB VID=0x${X714_VID.toString(16)} PID=0x${X714_PID.toString(16)}: $it")
        } ?: run {
            log("USB VID=0x${X714_VID.toString(16)} PID=0x${X714_PID.toString(16)} não localizado; verificando portas seriais disponíveis...")
            val ports = listPorts()
            log("Portas seriais encontradas (${ports.size}): ${ports.joinToString().ifBlank { "nenhuma" }}")
            ports.forEach { candidate ->
                val f = File(candidate)
                log("Porta $candidate: existe=${f.exists()}, leitura=${f.canRead()}, escrita=${f.canWrite()}")
            }
            val accessiblePorts = ports.filter { candidate ->
                val f = File(candidate)
                f.exists() && f.canRead() && f.canWrite()
            }
            log("Portas com acesso de leitura/escrita (${accessiblePorts.size}): ${accessiblePorts.joinToString().ifBlank { "nenhuma" }}")
            chooseSinglePort(accessiblePorts)?.also {
                log("Usando a única porta serial acessível: $it")
            } ?: run {
                if (accessiblePorts.size > 1) {
                    log("Há várias portas acessíveis; identificando o X714 com #ping/#pong, sem enviar comandos de configuração...")
                    probePortsForX714(accessiblePorts, baud, configure, timeoutMs, log)
                } else if (accessiblePorts.isEmpty()) {
                    log("ERRO: nenhuma porta serial acessível pelo app. Confira permissões/SELinux do dispositivo.")
                    null
                } else {
                    null
                }
            }
        }
        if (path == null) {
            log("ERRO: nenhuma porta serial selecionável. Confirme VID/PID, permissões e dispositivos em /dev.")
            return@withContext false
        }
        if (requestedPath != null) log("Usando porta serial informada explicitamente: $path")
        if (!isValidPortPath(path)) {
            log("ERRO: caminho de porta inválido: $path (use /dev/<nome>)")
            return@withContext false
        }
        val file = File(path)
        if (!file.exists()) {
            log("ERRO: porta $path não existe")
            return@withContext false
        }
        log("Verificando acesso a $path (existe=${file.exists()}, leitura=${file.canRead()}, escrita=${file.canWrite()})")
        if (!file.canRead() || !file.canWrite()) {
            log("ERRO: sem permissão de leitura/escrita em $path")
            return@withContext false
        }

        if (configure) {
            log("Configurando $path: baud=$baud, modo raw...")
            if (!configurePort(path, timeoutMs)) {
                log("AVISO: 'stty' falhou em $path — seguindo com a configuração atual da porta")
            } else {
                log("Porta configurada com sucesso")
            }
        }

        try {
            log("Abrindo streams de leitura e escrita em $path...")
            input = FileInputStream(file)
            output = FileOutputStream(file)
        } catch (e: Exception) {
            log("ERRO: não foi possível abrir $path: ${e.message}")
            releaseStreams()
            return@withContext false
        }
        log("Porta $path aberta a ${baud}bps")

        readJob = scope.launch { readLoop() }
        writeJob = scope.launch { writeLoop() }
        true
    }

    private suspend fun readLoop() {
        val stream = input ?: return
        val buffer = ByteArray(1024)
        try {
            while (scope.isActive && !closing) {
                val available = stream.available()
                if (available <= 0) {
                    delay(POLL_MS)
                    continue
                }
                val n = stream.read(buffer, 0, minOf(available, buffer.size))
                if (n < 0) throw java.io.IOException("fim do fluxo")
                if (n > 0) onData(String(buffer, 0, n, Charsets.UTF_8))
            }
        } catch (e: Exception) {
            if (!closing) {
                Log.e(tag, "Erro de leitura", e)
                closing = true
                releaseStreams()
                onClosed("Erro de leitura da porta serial: ${e.message}")
            }
        }
    }

    private suspend fun writeLoop() {
        try {
            for (text in outbox) {
                val out = output ?: break
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                if (intervalMs > 0) delay(intervalMs)
            }
        } catch (e: Exception) {
            if (!closing) {
                Log.e(tag, "Erro de escrita", e)
                closing = true
                releaseStreams()
                onClosed("Erro de escrita da porta serial: ${e.message}")
            }
        }
    }

    override fun write(text: String) {
        outbox.trySend(text)
    }

    private fun configurePort(path: String, timeoutMs: Long): Boolean = try {
        // Argumentos em array: nada passa por shell, então o valor de [path] não injeta comandos.
        val process = ProcessBuilder("stty", "-F", path, baud.toString(), "raw", "-echo")
            .redirectErrorStream(true)
            .start()
        val finished = process.waitFor(timeoutMs.coerceIn(500L, 5_000L), TimeUnit.MILLISECONDS)
        if (!finished) process.destroy()
        finished && process.exitValue() == 0
    } catch (e: Exception) {
        Log.w(tag, "stty indisponível: ${e.message}")
        false
    }

    private fun releaseStreams() {
        try { input?.close() } catch (ignored: Exception) { Log.v(tag, "close input: ${ignored.message}") }
        try { output?.close() } catch (ignored: Exception) { Log.v(tag, "close output: ${ignored.message}") }
        input = null
        output = null
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        closing = true
        outbox.close()
        scope.cancel()
        releaseStreams()
    }

    companion object {
        const val X714_VID = 1
        const val X714_PID = 1
        private const val POLL_MS = 15L
        private const val PROBE_TIMEOUT_MS = 1_200L
        private val PORT_PATH = Regex("^/dev/[A-Za-z0-9_.\\-/]+$")

        /** Aceita só `/dev/...` sem `..`. */
        fun isValidPortPath(path: String): Boolean = PORT_PATH.matches(path) && !path.contains("..")

        /** Portas candidatas do aparelho (para sugerir ao usuário). */
        fun listPorts(): List<String> {
            val prefixes = listOf("ttyACM", "ttyUSB", "ttyS", "ttyHS", "ttyMT", "ttyXR", "ttyGS")
            return File("/dev").listFiles()
                ?.map { it.name }
                ?.filter { name -> prefixes.any { name.startsWith(it) } }
                ?.sorted()
                ?.map { "/dev/$it" }
                .orEmpty()
        }

        /** Fallback automático intencionalmente seguro: só escolhe quando há exatamente uma porta. */
        fun chooseSinglePort(ports: List<String>): String? = ports.distinct().singleOrNull()

        /** Identifica uma porta ambígua sem alterar a configuração do dispositivo conectado. */
        private suspend fun probePortsForX714(
            ports: List<String>,
            baud: Int,
            configure: Boolean,
            timeoutMs: Long,
            log: (String) -> Unit
        ): String? {
            for (path in ports.distinct()) {
                log("Testando protocolo X714 em $path (baud=$baud)...")
                val pong = CompletableDeferred<Boolean>()
                val assembler = X714LineAssembler()
                val probe = X714SerialTransport(
                    path, baud, configure, 0L,
                    { msg -> log("probe $path: $msg") },
                    { text ->
                        if (assembler.feed(text).any { X714Protocol.normalize(it) == "#pong" }) {
                            pong.complete(true)
                        }
                    },
                    { reason -> log("probe $path: enlace encerrado ($reason)") }
                )
                try {
                    if (!probe.open(timeoutMs.coerceIn(500L, 2_000L))) {
                        log("Probe $path: não foi possível abrir a porta")
                        continue
                    }
                    probe.write("#ping\n")
                    val found = withTimeoutOrNull(PROBE_TIMEOUT_MS) { pong.await() } == true
                    if (found) {
                        log("X714 respondeu #pong em $path")
                        return path
                    }
                    log("Sem #pong em $path após ${PROBE_TIMEOUT_MS}ms")
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    log("Probe $path falhou: ${e.message}")
                } finally {
                    probe.close()
                }
            }
            log("Nenhuma porta respondeu como X714. Confira baud, ligação serial e permissões.")
            return null
        }

            /** Diagnóstico dos IDs USB associados às portas seriais USB atualmente enumeradas. */
            fun usbPortDiagnostics(): List<String> = usbSerialTtys().map { tty ->
                val ids = usbIds(tty)
                "/dev/${tty.name} VID=${ids?.first?.let { "0x${it.toString(16).padStart(4, '0')}" } ?: "indisponível"}" +
                    " PID=${ids?.second?.let { "0x${it.toString(16).padStart(4, '0')}" } ?: "indisponível"}"
            }

        /** Porta USB CDC do X714 (VID 1 / PID 1), lida do sysfs; null se não houver ou não for legível. */
        fun findByUsbId(vid: Int = X714_VID, pid: Int = X714_PID): String? {
            return usbSerialTtys().firstOrNull { usbIds(it) == (vid to pid) }?.let { "/dev/${it.name}" }
        }

        private fun usbSerialTtys(): List<File> = File("/sys/class/tty").listFiles()
            ?.filter { it.name.startsWith("ttyACM") || it.name.startsWith("ttyUSB") }
            ?.sortedBy { it.name }
            .orEmpty()

        private fun usbIds(tty: File): Pair<Int, Int>? {
            fun hex(f: File): Int? = try {
                f.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull(16)
            } catch (e: Exception) { null }

            var dir: File? = try { File(tty, "device").canonicalFile } catch (e: Exception) { null }
            repeat(8) {
                val d = dir ?: return@repeat
                val vid = hex(File(d, "idVendor"))
                val pid = hex(File(d, "idProduct"))
                if (vid != null && pid != null) return vid to pid
                dir = d.parentFile
            }
            return null
        }

        /** Primeira porta USB CDC encontrada (ttyACM*, depois ttyUSB*). */
        fun autodetect(): String? {
            val ports = listPorts()
            return ports.firstOrNull { it.startsWith("/dev/ttyACM") }
                ?: ports.firstOrNull { it.startsWith("/dev/ttyUSB") }
        }
    }
}
