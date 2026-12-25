package com.pocketcast.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import org.json.JSONObject

class PocketCastService : Service() {

    companion object {
        const val CHANNEL_ID = "pocketcast_server_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.pocketcast.app.ACTION_STOP"
        const val PORT = 8080
    }

    inner class LocalBinder : Binder() {
        fun getService(): PocketCastService = this@PocketCastService
    }

    private val binder = LocalBinder()
    private var server: PocketCastServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    var serverUrl: String = "http://127.0.0.1:$PORT/tv"
        private set

    var serverError: String? = null
        private set

    var connectedClientCount: Int = 0
        private set

    var onStatusUpdate: ((JSONObject) -> Unit)? = null
        set(value) {
            field = value
            server?.onStatusUpdate = value
        }

    var onClientCountChanged: ((Int) -> Unit)? = null
        set(value) {
            field = value
            server?.onClientCountChanged = { count ->
                connectedClientCount = count
                value?.invoke(count)
            }
        }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireLocks()
        startServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        super.onDestroy()
        stopServer()
        releaseLocks()
    }

    private fun startServer() {
        refreshServerUrl()
        try {
            server = PocketCastServer(applicationContext, PORT).apply {
                onStatusUpdate = this@PocketCastService.onStatusUpdate
                onClientCountChanged = { count ->
                    connectedClientCount = count
                    this@PocketCastService.onClientCountChanged?.invoke(count)
                }
                start(0, false)
            }
            serverError = null
        } catch (e: Exception) {
            serverError = e.message ?: e.javaClass.simpleName
        }
    }

    fun refreshServerUrl(): String {
        val ip = NetworkUtils.getLocalIpv4Address()
        serverUrl = "http://$ip:$PORT/tv"
        return serverUrl
    }

    private fun stopServer() {
        try {
            server?.stop()
        } catch (_: Exception) {
        }
        server = null
    }

    fun loadLocalVideo(uri: Uri, hasSubtitles: Boolean) {
        server?.cancelActiveTranscode()
        server?.currentVideoUri = uri
        val mediaUrl = "/video?t=${System.currentTimeMillis()}"
        val subsUrl = if (hasSubtitles) "/subs.vtt?t=${System.currentTimeMillis()}" else null
        server?.setCurrentMedia(mediaUrl, subsUrl)
    }

    fun setFixAudio(enabled: Boolean, hasSubtitles: Boolean) {
        server?.fixAudioEnabled = enabled
        val uri = server?.currentVideoUri
        if (uri != null) {
            loadLocalVideo(uri, hasSubtitles)
        }
    }

    fun loadWebUrl(url: String, hasSubtitles: Boolean) {
        server?.cancelActiveTranscode()
        val subsUrl = if (hasSubtitles) "/subs.vtt?t=${System.currentTimeMillis()}" else null
        server?.setCurrentMedia(url, subsUrl)
    }

    fun setSubtitles(uri: Uri?, name: String?) {
        server?.currentSubtitleUri = uri
        server?.currentEmbeddedSubsFile = null
        server?.currentSubtitleName = name
        val subsUrl = if (uri != null) "/subs.vtt?t=${System.currentTimeMillis()}" else null
        server?.currentSubsUrl = subsUrl
        server?.sendCommand(
            "subs",
            mapOf("url" to subsUrl, "subsOffset" to (server?.currentSubsOffset ?: 0.0))
        )
    }

    fun setEmbeddedSubtitles(file: java.io.File?) {
        server?.currentSubtitleUri = null
        server?.currentEmbeddedSubsFile = file
        server?.currentSubtitleName = if (file != null) "Embedded Subtitles" else null
        val subsUrl = if (file != null) "/subs.vtt?t=${System.currentTimeMillis()}" else null
        server?.currentSubsUrl = subsUrl
        server?.sendCommand(
            "subs",
            mapOf("url" to subsUrl, "subsOffset" to (server?.currentSubsOffset ?: 0.0))
        )
    }

    fun setSubsOffset(offsetSeconds: Double) {
        server?.currentSubsOffset = offsetSeconds
        server?.sendCommand("subsOffset", mapOf("offset" to offsetSeconds))
    }

    fun sendCommand(type: String, payload: Map<String, Any?> = emptyMap()) {
        server?.sendCommand(type, payload)
    }

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketCast::ServerWakeLock").apply {
            acquire(6 * 60 * 60 * 1000L) // 6 hours max
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PocketCast::WifiLock").apply {
            acquire()
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {}
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "PocketCast Server",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps local video streaming active when screen is locked"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PocketCastService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PocketCast Running")
            .setContentText("Streaming at $serverUrl")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()
    }
}
