package com.smartx.rfid.background

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.smartx.rfid.R
import com.smartx.rfid.manager.ReaderManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Mantém o processo do app em primeiro plano enquanto a conexão RFID deve permanecer ativa.
 * A Application do app deve implementar [ReaderManagerProvider] e entregar um manager singleton.
 * Inicie o serviço durante a ação explícita de conexão, enquanto a Activity ainda está visível.
 */
class ReaderBackgroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var triggerJob: Job? = null
    private var stateJob: Job? = null
    private var manager: ReaderManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var notificationText = DEFAULT_TEXT

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        manager = (application as? ReaderManagerProvider)?.readerManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopReaderService()
            return START_NOT_STICKY
        }

        try {
            startAsForeground()
        } catch (e: Exception) {
            Log.e(TAG, "Android recusou o serviço foreground RFID", e)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val readerManager = manager
        if (readerManager == null) {
            notificationText = "Configure ReaderManagerProvider na Application"
            updateNotification()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        setCpuAwake(intent?.getBooleanExtra(EXTRA_KEEP_CPU_AWAKE, true) ?: true)

        if (triggerJob == null) {
            triggerJob = serviceScope.launch {
                readerManager.triggerEvents.collect { event ->
                    notificationText = "${event.readerId}: gatilho ${if (event.pressed) "pressionado" else "liberado"}"
                    updateNotification()
                }
            }
            stateJob = serviceScope.launch {
                readerManager.state.collect { state ->
                    val reader = state.activeReader?.displayName ?: "Aguardando leitor"
                    notificationText = if (state.isInventorying) "$reader — lendo tags" else "$reader — serviço ativo"
                    updateNotification()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        triggerJob?.cancel()
        stateJob?.cancel()
        releaseWakeLock()
        serviceScope.cancel()
        manager = null
        super.onDestroy()
    }

    private fun startAsForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopReaderService() {
        val readerManager = manager
        if (readerManager == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        serviceScope.launch {
            runCatching { readerManager.disconnect() }
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun buildNotification(): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_rfid_background)
        .setContentTitle("SmartX RFID")
        .setContentText(notificationText)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .addAction(
            0,
            "Parar",
            PendingIntent.getService(
                this,
                STOP_REQUEST_CODE,
                Intent(this, ReaderBackgroundService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        .build()

    private fun updateNotification() {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL_ID, "Leitor RFID ativo", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
    }

    private fun setCpuAwake(enabled: Boolean) {
        if (!enabled) {
            releaseWakeLock()
            return
        }
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:rfid-background")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            if (lock.isHeld) lock.release()
        }
        wakeLock = null
    }

    companion object {
        private const val TAG = "ReaderBackgroundService"
        private const val ACTION_START = "com.smartx.rfid.background.START"
        private const val ACTION_STOP = "com.smartx.rfid.background.STOP"
        private const val CHANNEL_ID = "smartx_rfid_reader"
        private const val NOTIFICATION_ID = 7401
        private const val STOP_REQUEST_CODE = 7402
        private const val DEFAULT_TEXT = "Conexão RFID em segundo plano"
        private const val EXTRA_KEEP_CPU_AWAKE = "keep_cpu_awake"

        /** Deve ser chamado por ação explícita do usuário com o app visível. */
        fun start(context: Context, keepCpuAwake: Boolean = true) {
            val intent = Intent(context, ReaderBackgroundService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_KEEP_CPU_AWAKE, keepCpuAwake)
            ContextCompat.startForegroundService(context, intent)
        }

        /** Para o serviço e desconecta o leitor compartilhado pelo ReaderManagerProvider. */
        fun stop(context: Context) {
            context.startService(Intent(context, ReaderBackgroundService::class.java).setAction(ACTION_STOP))
        }
    }
}
