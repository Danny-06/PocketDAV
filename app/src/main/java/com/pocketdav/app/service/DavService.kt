package com.pocketdav.app.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network as AndroidNetwork
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.pocketdav.app.MainActivity
import com.pocketdav.app.R
import com.pocketdav.app.data.Network
import com.pocketdav.app.data.ServerState
import com.pocketdav.app.data.ServerStatus
import com.pocketdav.app.data.SettingsRepository
import com.pocketdav.app.data.AppSettings
import com.pocketdav.app.server.DavServer
import com.pocketdav.app.server.RequestEvent
import com.pocketdav.app.smb.SmbConfig
import com.pocketdav.app.smb.SmbEvent
import com.pocketdav.app.smb.SmbServer
import com.pocketdav.app.server.ServerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

class DavService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: DavServer? = null
    private var smb: SmbServer? = null
    private var toolsRoot: File? = null
    private var active: AppSettings? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything()
                return START_NOT_STICKY
            }
            else -> if (server == null) startServer()
        }
        return START_STICKY
    }

    private fun startServer() {
        val settings = SettingsRepository.get(this).current
        ServerState.setInfo {
            it.copy(status = ServerStatus.STARTING, error = null, port = settings.port, rootPath = settings.rootPath)
        }
        startInForeground(buildNotification("Starting…"))

        scope.launch {
            try {
                val root = File(settings.rootPath)
                if (!root.isDirectory) error("Shared folder not found:\n${settings.rootPath}")
                val config = ServerConfig(
                    port = settings.port,
                    root = root,
                    readOnly = settings.readOnly,
                    requireAuth = settings.requireAuth,
                    username = settings.username,
                    password = settings.password,
                )
                val s = DavServer(config) { ServerState.record(it) }
                s.start()
                server = s
                active = settings
                toolsRoot = root
                val smbError = startSmb(settings, root)
                acquireLocks()
                watchNetwork()
                ServerState.resetStats()
                val addresses = Network.localAddresses()
                ServerState.setInfo {
                    it.copy(
                        status = ServerStatus.RUNNING,
                        addresses = addresses,
                        startedAt = System.currentTimeMillis(),
                        requireAuth = settings.requireAuth,
                        readOnly = settings.readOnly,
                        smbPort = if (smb != null) settings.smbPort else 0,
                        smbError = smbError,
                        username = settings.username,
                    )
                }
                writeTools(addresses.firstOrNull()?.ip)
                updateNotification()
            } catch (e: Throwable) {
                ServerState.setInfo { it.copy(status = ServerStatus.ERROR, error = e.message ?: e.toString()) }
                stopEverything(keepError = true)
            }
        }
    }

    private fun stopEverything(keepError: Boolean = false) {
        server?.let { s -> scope.launch { runCatching { s.stop() } } }
        server = null
        stopSmbAndTools()
        releaseLocks()
        networkCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        networkCallback = null
        if (!keepError) ServerState.setInfo { it.copy(status = ServerStatus.STOPPED, error = null, addresses = emptyList()) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        server?.let { runCatching { it.stop() } }
        server = null
        stopSmbAndTools()
        releaseLocks()
        if (ServerState.info.value.status != ServerStatus.ERROR) {
            ServerState.setInfo { it.copy(status = ServerStatus.STOPPED, addresses = emptyList()) }
        }
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------ keep alive

    @SuppressLint("WakelockTimeout")
    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketDAV::server")
            .apply { setReferenceCounted(false); acquire() }
        val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(wifiMode, "PocketDAV::wifi")
            ?.apply { setReferenceCounted(false); acquire() }
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock = null
    }

    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: AndroidNetwork) = refreshAddresses()
            override fun onLost(network: AndroidNetwork) = refreshAddresses()
            override fun onLinkPropertiesChanged(network: AndroidNetwork, lp: android.net.LinkProperties) = refreshAddresses()
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }.onSuccess { networkCallback = cb }
    }

    private fun refreshAddresses() {
        if (server == null) return
        val addresses = Network.localAddresses()
        ServerState.setInfo { it.copy(addresses = addresses) }
        scope.launch { writeTools(addresses.firstOrNull()?.ip) }
        updateNotification()
    }

    // ------------------------------------------------------------ SMB + helper files

    /** Starts the SMB server if enabled. Returns an error text, or null. WebDAV keeps running either way. */
    private fun startSmb(settings: AppSettings, root: File): String? {
        if (!settings.smbEnabled) return null
        if (settings.username.isBlank() || settings.password.isBlank()) return "SMB needs a username and password (Settings)."
        return try {
            val s = SmbServer(
                SmbConfig(settings.smbPort, root, settings.readOnly, settings.username, settings.password),
            ) { e -> ServerState.record(e.toRequestEvent()) }
            s.start()
            smb = s
            null
        } catch (e: Throwable) {
            e.message ?: e.toString()
        }
    }

    private fun SmbEvent.toRequestEvent() = RequestEvent(
        id = 0,
        time = System.currentTimeMillis(),
        method = when (kind) {
            SmbEvent.Kind.READ -> "GET"
            SmbEvent.Kind.WRITE -> "PUT"
            SmbEvent.Kind.DELETE -> "DELETE"
            SmbEvent.Kind.MKDIR -> "MKCOL"
            SmbEvent.Kind.RENAME -> "MOVE"
        },
        path = path,
        status = 200,
        client = client,
        bytesIn = bytesIn,
        bytesOut = bytesOut,
        durationMs = 0,
    )

    @Synchronized
    private fun writeTools(ip: String?) {
        val root = toolsRoot ?: return
        val s = active ?: return
        WindowsTools.write(
            root,
            WindowsTools.Params(
                ip = ip,
                davPort = s.port,
                davUser = s.username.takeIf { s.requireAuth },
                davLetter = s.driveLetter,
                smbPort = s.smbPort.takeIf { smb != null },
                smbUser = s.username,
                smbLetter = s.smbDriveLetter,
                smbShare = SmbConfig.DEFAULT_SHARE,
            ),
        )
    }

    @Synchronized
    private fun stopSmbAndTools() {
        smb?.let { runCatching { it.stop() } }
        smb = null
        toolsRoot?.let { WindowsTools.remove(it) }
        toolsRoot = null
        active = null
    }

    // ------------------------------------------------------------ notification

    private fun startInForeground(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private fun updateNotification() {
        val info = ServerState.info.value
        val ip = info.addresses.firstOrNull()?.ip
        val text = if (ip != null) "\\\\$ip@${info.port}\\DavWWWRoot" else "Waiting for Wi-Fi…"
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "WebDAV server", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while PocketDAV is sharing files"
                    setShowBadge(false)
                },
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, DavService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Sharing files over WebDAV")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "server"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_START = "com.pocketdav.app.START"
        private const val ACTION_STOP = "com.pocketdav.app.STOP"

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context, Intent(context, DavService::class.java).setAction(ACTION_START),
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, DavService::class.java).setAction(ACTION_STOP))
        }
    }
}
