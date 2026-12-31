package com.netsharewa.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.netsharewa.core.HotspotStateHolder
import com.netsharewa.core.Prefs
import com.netsharewa.network.UpstreamNetwork
import com.netsharewa.network.WifiDirectManager
import com.netsharewa.network.proxy.ProxyServer
import com.netsharewa.network.proxy.WhatsAppProxy
import com.netsharewa.ui.MainActivity
import kotlinx.coroutines.*

class HotspotService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var proxy: ProxyServer? = null
    private var whatsAppProxy: WhatsAppProxy? = null
    private var wifiDirect: WifiDirectManager? = null
    private var upstream: UpstreamNetwork? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopAll(); stopSelf(); return START_NOT_STICKY }
            else -> startAll()
        }
        return START_STICKY
    }

    private fun startAll() {
        if (proxy != null) return
        createChannel()
        val notification = buildNotification("Iniciando hotspot...")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        acquireLocks()

        val prefs = Prefs(this)
        val up = UpstreamNetwork(this).also { it.start() }
        upstream = up
        val server = ProxyServer(port = prefs.proxyPort, upstream = up)
        proxy = server
        server.start()
        val wa = WhatsAppProxy(server) { HotspotStateHolder.state.value.hostIp }
        whatsAppProxy = wa
        wa.start()
        scope.launch {
            // Da um instante para os listeners subirem e reflete na tela.
            delay(1500)
            val ports = wa.boundPorts
            HotspotStateHolder.update {
                it.copy(waStatus = if (ports.isEmpty()) "WhatsApp: nenhum listener subiu (veja logs)"
                        else "WhatsApp: chat 443/5222 + midia 587 ativos (portas $ports)")
            }
        }
        scope.launch {
            server.stats.flow.collect { s ->
                HotspotStateHolder.update {
                    it.copy(bytesUp = s.bytesUp, bytesDown = s.bytesDown,
                            activeConnections = s.activeConnections)
                }
            }
        }

        wifiDirect = WifiDirectManager(
            context = this,
            onGroup = { group ->
                if (group != null) {
                    HotspotStateHolder.update {
                        it.copy(running = true, ssid = group.ssid, passphrase = group.passphrase,
                                hostIp = group.hostIp, clients = group.clients,
                                proxyPort = prefs.proxyPort, status = "Hotspot ativo", error = null)
                    }
                    updateNotification("${group.ssid} - proxy ${group.hostIp}:${prefs.proxyPort}")
                }
            },
            onError = { msg -> HotspotStateHolder.update { it.copy(error = msg, status = "Erro") } },
        ).also { it.start(prefs.ssidSuffix, prefs.passphrase) }

        HotspotStateHolder.update {
            it.copy(running = true, proxyPort = prefs.proxyPort, status = "Criando grupo Wi-Fi Direct...")
        }
    }

    private fun stopAll() {
        wifiDirect?.stop(); wifiDirect = null
        whatsAppProxy?.stop(); whatsAppProxy = null
        proxy?.stop(); proxy = null
        upstream?.stop(); upstream = null
        releaseLocks()
        scope.coroutineContext.cancelChildren()
        HotspotStateHolder.update { it.copy(running = false, clients = emptyList(), status = "Parado", waStatus = "") }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() { stopAll(); scope.cancel(); super.onDestroy() }

    private fun acquireLocks() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NetShareWA::proxy")
            .apply { setReferenceCounted(false); acquire() }
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                   else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "NetShareWA::wifi")
            .apply { setReferenceCounted(false); acquire() }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wakeLock = null; wifiLock = null
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Hotspot NetShareWA", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, HotspotService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("NetShareWA ativo")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Parar", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    companion object {
        const val ACTION_START = "com.netsharewa.START"
        const val ACTION_STOP = "com.netsharewa.STOP"
        private const val CHANNEL = "hotspot"
        private const val NOTIF_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, HotspotService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }
        fun stop(context: Context) {
            context.startService(Intent(context, HotspotService::class.java).setAction(ACTION_STOP))
        }
    }
}
