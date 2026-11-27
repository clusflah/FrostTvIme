package com.frost.companion

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class TvCompanionService : Service() {

    companion object {
        const val ACTION_MANUAL_WAKE = "com.frost.companion.ACTION_MANUAL_WAKE"
        private const val FG_CHANNEL_ID = "tv_ime_fg_status"
        private const val FG_NOTIF_ID = 1001

        @Volatile
        var instance: TvCompanionService? = null
            private set

        @Volatile private var pendingCommitPayload: String? = null
        @Volatile private var pendingTimestampMs: Long = 0L

        fun dispatchManualOrNotificationCommit(context: Context, text: String, doAction: Boolean) {
            val payload = JSONObject()
                .put("type", "COMMIT")
                .put("text", text)
                .put("doAction", doAction)
                .toString()

            val svc = instance
            if (svc != null && svc.isTvConnected) {
                svc.sendRawJson(payload)
            } else {
                pendingCommitPayload = payload
                pendingTimestampMs = System.currentTimeMillis()
                svc?.ensureQuickConnect() ?: run {
                    val i = Intent(context, TvCompanionService::class.java).setAction(ACTION_MANUAL_WAKE)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i)
                    else context.startService(i)
                }
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val baseHttpClient = OkHttpClient.Builder()
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    private lateinit var floatingBar: FloatingInputBar
    private lateinit var wifiMonitor: HomeWifiMonitor
    private lateinit var keyguardManager: KeyguardManager

    private var udpSocket: DatagramSocket? = null
    private var ws: WebSocket? = null

    @Volatile private var listeningWifi = false
    @Volatile private var wsConnectingOrConnected = false
    @Volatile private var wsOpen = false

    val isTvConnected: Boolean
        get() = wsOpen

    override fun onCreate() {
        super.onCreate()
        instance = this
        keyguardManager = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        NotificationInputHelper.ensureChannel(this)

        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            FG_NOTIF_ID,
            buildStatusNotification("省电休眠中（等待连接家庭 Wi-Fi）"),
            fgType
        )

        floatingBar = FloatingInputBar(
            context = this,
            onPreview = { text -> sendPreview(text) },
            onSubmit = { text, doAction -> sendCommit(text, doAction) }
        )

        wifiMonitor = HomeWifiMonitor(
            context = this,
            onHomeWifiAvailable = { network -> mainHandler.post { activateLanListening(network) } },
            onHomeWifiLost = { mainHandler.post { hibernateLanListening() } }
        ).also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        wifiMonitor.recheckCurrent()
        if (intent?.action == ACTION_MANUAL_WAKE) {
            ensureQuickConnect()
        }
        return START_STICKY
    }

    private fun activateLanListening(wifiNetwork: Network) {
        hibernateLanListening(updateNotif = false)
        listeningWifi = true
        updateStatusText("家庭 Wi-Fi 待命中 · 等待电视唤醒")

        thread(isDaemon = true, name = "tv-udp-wifi-listener") {
            val socket = runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(45454))
                    runCatching { wifiNetwork.bindSocket(this) }
                }
            }.getOrNull() ?: return@thread

            udpSocket = socket
            val buf = ByteArray(128)
            while (listeningWifi && !socket.isClosed) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                    val msg = String(packet.data, 0, packet.length)
                    if (!wsConnectingOrConnected && msg.startsWith("FROST_TV_IME:")) {
                        val port = msg.substringAfter(":").trim()
                        val tvIp = packet.address.hostAddress ?: continue
                        HomeWifiMonitor.saveLastTvEndpoint(this@TvCompanionService, tvIp, port)
                        connectTvWebSocket(wifiNetwork, tvIp, port)
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }
    }

    private fun hibernateLanListening(updateNotif: Boolean = true) {
        listeningWifi = false
        wsConnectingOrConnected = false
        wsOpen = false
        runCatching { udpSocket?.close() }
        udpSocket = null
        runCatching { ws?.close(1000, "wifi_left") }
        ws = null
        dismissAllPrompts()
        TvInputTileService.requestTileSync(this)
        if (updateNotif) {
            updateStatusText("省电休眠中（未连接家庭 Wi-Fi，已暂停监听）")
        }
    }

    @Synchronized
    private fun connectTvWebSocket(wifiNetwork: Network, tvIp: String, port: String) {
        if (wsConnectingOrConnected || !listeningWifi) return
        wsConnectingOrConnected = true

        val wifiClient = baseHttpClient.newBuilder()
            .socketFactory(wifiNetwork.socketFactory)
            .build()

        val req = Request.Builder().url("ws://$tvIp:$port").build()
        ws = wifiClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                wsOpen = true
                val pending = pendingCommitPayload
                if (pending != null && System.currentTimeMillis() - pendingTimestampMs <= 5000L) {
                    webSocket.send(pending)
                }
                pendingCommitPayload = null
                TvInputTileService.requestTileSync(this@TvCompanionService)
                mainHandler.post { updateStatusText("已连接电视 ($tvIp) · 随时响应输入") }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (json.optString("type")) {
                    "SHOW" -> {
                        val existing = json.optString("text")
                        val hint = json.optString("hint")
                        val action = json.optInt("action")
                        mainHandler.post { routeShowPrompt(existing, hint, action) }
                    }
                    "HIDE" -> mainHandler.post { dismissAllPrompts() }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handleSocketDisconnected(webSocket, "家庭 Wi-Fi 待命中 · 电视已休眠或离线")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleSocketDisconnected(webSocket, "家庭 Wi-Fi 待命中 · 等待电视唤醒")
            }
        })
    }

    @Synchronized
    private fun handleSocketDisconnected(closedSocket: WebSocket, statusMsg: String) {
        if (ws !== closedSocket) return
        ws = null
        wsOpen = false
        wsConnectingOrConnected = false
        TvInputTileService.requestTileSync(this)
        if (listeningWifi) {
            mainHandler.post { updateStatusText(statusMsg) }
        }
    }

    fun ensureQuickConnect() {
        if (wsConnectingOrConnected) return
        wifiMonitor.recheckCurrent()
        val wifiNet = wifiMonitor.getActiveWifiNetwork() ?: return
        val (lastIp, lastPort) = HomeWifiMonitor.getLastTvEndpoint(this) ?: return
        connectTvWebSocket(wifiNet, lastIp, lastPort)
    }

    private fun routeShowPrompt(existingText: String, hint: String, action: Int) {
        val canOverlay = Settings.canDrawOverlays(this)
        val isLocked = keyguardManager.isKeyguardLocked
        val forceNotif = HomeWifiMonitor.isForceNotificationMode(this)

        if (canOverlay && !isLocked && !forceNotif) {
            NotificationInputHelper.cancel(this)
            floatingBar.show(hint, action)
        } else {
            floatingBar.dismiss()
            NotificationInputHelper.showHeadsUpInput(this, existingText, hint, action)
        }
    }

    private fun dismissAllPrompts() {
        floatingBar.dismiss()
        NotificationInputHelper.cancel(this)
    }

    fun dismissExistingPrompts() = dismissAllPrompts()

    fun sendPreview(text: String) {
        ws?.send(JSONObject().put("type", "PREVIEW").put("text", text).toString())
    }

    fun sendCommit(text: String, doAction: Boolean) {
        ws?.send(
            JSONObject()
                .put("type", "COMMIT")
                .put("text", text)
                .put("doAction", doAction)
                .toString()
        )
    }

    fun sendRemoteBackspace() {
        ws?.send(JSONObject().put("type", "BACKSPACE").toString())
    }

    fun sendRemoteKey(keyCode: Int) {
        if (wsOpen) {
            ws?.send(
                JSONObject()
                    .put("type", "KEY")
                    .put("keyCode", keyCode)
                    .toString()
            )
        } else {
            ensureQuickConnect()
        }
    }

    fun sendRawJson(json: String) {
        ws?.send(json)
    }

    fun bindCurrentHomeWifi(): String? = wifiMonitor.bindCurrentWifiAsHome()
    fun clearHomeWifiBinding() = wifiMonitor.clearHomeBinding()
    fun getWifiBindingSummary(): String = wifiMonitor.getBindingSummary()

    private fun updateStatusText(content: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(FG_NOTIF_ID, buildStatusNotification(content))
    }

    private fun buildStatusNotification(content: String) = run {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(FG_CHANNEL_ID, "TV 伴侣待命状态", NotificationManager.IMPORTANCE_MIN)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openAppPi = PendingIntent.getActivity(
            this, 0, Intent(this, CompanionMainActivity::class.java), piFlags
        )
        NotificationCompat.Builder(this, FG_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("TV 输入法伴侣")
            .setContentText(content)
            .setContentIntent(openAppPi)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        instance = null
        wifiMonitor.stop()
        hibernateLanListening(updateNotif = false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
