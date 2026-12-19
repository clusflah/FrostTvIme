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
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class TvCompanionService : Service() {

    data class TvRemoteCapabilities(
        val imeEnabled: Boolean = false,
        val imeSelected: Boolean = false,
        val a11y: Boolean = false,
        val secureSettings: Boolean = false
    )

    companion object {
        const val ACTION_MANUAL_WAKE = "com.frost.companion.ACTION_MANUAL_WAKE"
        const val ACTION_FORCE_SCAN = "com.frost.companion.ACTION_FORCE_SCAN"
        private const val FG_CHANNEL_ID = "tv_ime_fg_status"
        private const val FG_NOTIF_ID = 1001
        private const val UDP_DISCOVERY_PORT = 45454
        private const val DEFAULT_WS_PORT = 45455
        private const val DEFAULT_HTTP_PORT = 45456
        private const val NSD_SERVICE_TYPE = "_frosttvime._tcp."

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
                svc?.ensureQuickConnect(forceScan = true) ?: run {
                    val i = Intent(context, TvCompanionService::class.java).setAction(ACTION_MANUAL_WAKE)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i)
                    else context.startService(i)
                }
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val baseHttpClient = OkHttpClient.Builder()
        .connectTimeout(2200, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private lateinit var floatingBar: FloatingInputBar
    private lateinit var wifiMonitor: HomeWifiMonitor
    private lateinit var keyguardManager: KeyguardManager

    private val udpGeneration = AtomicInteger(0)
    private val scanningSubnet = AtomicBoolean(false)

    @Volatile private var udpSocket: DatagramSocket? = null
    @Volatile private var udpLoopAlive = false
    @Volatile private var nsdDiscoveryListener: NsdManager.DiscoveryListener? = null
    @Volatile private var ws: WebSocket? = null

    @Volatile private var listeningWifi = false
    @Volatile private var wsConnectingOrConnected = false
    @Volatile private var wsConnectStartedMs = 0L
    @Volatile private var wsOpen = false
    @Volatile private var connectedTvIp: String? = null
    @Volatile private var authRejectedKey: String? = null
    @Volatile private var lastPongMs: Long = 0L
    @Volatile var tvCapabilities: TvRemoteCapabilities = TvRemoteCapabilities()
        private set

    val isTvConnected: Boolean
        get() = wsOpen

    val currentTvIp: String?
        get() = connectedTvIp ?: HomeWifiMonitor.getLastTvEndpoint(this)?.first

    val isScanningLan: Boolean
        get() = scanningSubnet.get()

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
            onSubmit = { text, doAction -> sendCommit(text, doAction) },
            onOpenBigRemote = {
                val intent = Intent(this, RemoteControlActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                startActivity(intent)
            }
        )

        wifiMonitor = HomeWifiMonitor(
            context = this,
            onHomeWifiAvailable = { network -> mainHandler.post { ensureLanListeningHealthy(network) } },
            onHomeWifiLost = { mainHandler.post { hibernateLanListening() } }
        ).also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_FORCE_SCAN -> ensureQuickConnect(forceScan = true)
            ACTION_MANUAL_WAKE -> ensureQuickConnect(forceScan = true)
            else -> {
                wifiMonitor.recheckCurrent(forceCallback = true)
                ensureQuickConnect(forceScan = false)
            }
        }
        return START_STICKY
    }

    /**
     * 确保 UDP 广播监听、mDNS 服务发现与 WebSocket 连接全部处于健康状态；
     * 若之前在后台被手机系统冻结中断了 Socket，此处会自动重建恢复，不会再静默假死。
     */
    private fun ensureLanListeningHealthy(wifiNetwork: Network) {
        if (!listeningWifi || !udpLoopAlive || udpSocket?.isClosed != false) {
            startSelfHealingUdpListener(wifiNetwork)
        }
        if (nsdDiscoveryListener == null) {
            startNsdDiscovery(wifiNetwork)
        }
        resetStaleConnectLockIfNeeded()
        if (!wsOpen && !wsConnectingOrConnected) {
            updateStatusText("家庭 Wi-Fi 待命中 · 正在自动寻找电视...")
            triggerFastReconnectOrScan(wifiNetwork, forceSubnetScan = false)
        } else if (wsOpen) {
            probeWebSocketAlive(wifiNetwork)
        }
    }

    private fun startSelfHealingUdpListener(wifiNetwork: Network) {
        listeningWifi = true
        val myGen = udpGeneration.incrementAndGet()
        runCatching { udpSocket?.close() }
        udpSocket = null

        thread(isDaemon = true, name = "tv-udp-wifi-listener-$myGen") {
            udpLoopAlive = true
            val buf = ByteArray(160)
            try {
                while (listeningWifi && udpGeneration.get() == myGen) {
                    val socket = runCatching {
                        DatagramSocket(null).apply {
                            reuseAddress = true
                            soTimeout = 15_000
                            bind(InetSocketAddress(UDP_DISCOVERY_PORT))
                            runCatching { wifiNetwork.bindSocket(this) }
                        }
                    }.getOrNull()

                    if (socket == null) {
                        runCatching { Thread.sleep(1500) }
                        continue
                    }
                    udpSocket = socket

                    try {
                        while (listeningWifi && udpGeneration.get() == myGen && !socket.isClosed) {
                            val packet = DatagramPacket(buf, buf.size)
                            try {
                                socket.receive(packet)
                            } catch (_: java.net.SocketTimeoutException) {
                                resetStaleConnectLockIfNeeded()
                                continue
                            }
                            val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                            if (msg.startsWith("FROST_TV_IME:")) {
                                val port = msg.substringAfter(":").trim().ifEmpty { "$DEFAULT_WS_PORT" }
                                val tvIp = packet.address?.hostAddress ?: continue
                                HomeWifiMonitor.saveLastTvEndpoint(this@TvCompanionService, tvIp, port)
                                resetStaleConnectLockIfNeeded()
                                if (!wsConnectingOrConnected && authRejectedKey != "$tvIp:${HomeWifiMonitor.getPairingToken(this@TvCompanionService)}") {
                                    connectTvWebSocket(wifiNetwork, tvIp, port)
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // 手机后台解冻或网卡抖动时关闭旧 Socket，外层循环将自动重绑复活！
                    } finally {
                        runCatching { socket.close() }
                        if (udpSocket === socket) udpSocket = null
                    }

                    if (listeningWifi && udpGeneration.get() == myGen) {
                        runCatching { Thread.sleep(1200) }
                    }
                }
            } finally {
                if (udpGeneration.get() == myGen) {
                    udpLoopAlive = false
                }
            }
        }
    }

    private fun startNsdDiscovery(wifiNetwork: Network) {
        stopNsdDiscovery()
        runCatching {
            val nsd = getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {}
                override fun onServiceFound(service: NsdServiceInfo) {
                    if (!service.serviceType.contains("_frosttvime")) return
                    runCatching {
                        @Suppress("DEPRECATION")
                        nsd.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                                val host = serviceInfo.host
                                if (host is Inet4Address) {
                                    val ip = host.hostAddress ?: return
                                    val port = serviceInfo.port.takeIf { it > 0 }?.toString() ?: "$DEFAULT_WS_PORT"
                                    HomeWifiMonitor.saveLastTvEndpoint(this@TvCompanionService, ip, port)
                                    resetStaleConnectLockIfNeeded()
                                    if (!wsConnectingOrConnected && listeningWifi) {
                                        connectTvWebSocket(wifiNetwork, ip, port)
                                    }
                                }
                            }
                        })
                    }
                }
                override fun onServiceLost(service: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    nsdDiscoveryListener = null
                }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            nsdDiscoveryListener = listener
            nsd.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun stopNsdDiscovery() {
        val listener = nsdDiscoveryListener ?: return
        nsdDiscoveryListener = null
        runCatching {
            val nsd = getSystemService(Context.NSD_SERVICE) as? NsdManager
            nsd?.stopServiceDiscovery(listener)
        }
    }

    private fun hibernateLanListening(updateNotif: Boolean = true) {
        listeningWifi = false
        udpGeneration.incrementAndGet()
        udpLoopAlive = false
        wsConnectingOrConnected = false
        wsOpen = false
        connectedTvIp = null
        tvCapabilities = TvRemoteCapabilities()
        stopNsdDiscovery()
        runCatching { udpSocket?.close() }
        udpSocket = null
        runCatching { ws?.close(1000, "wifi_left") }
        ws = null
        TvAdbClient.disconnect()
        dismissAllPrompts()
        TvInputTileService.requestTileSync(this)
        if (updateNotif) {
            updateStatusText("省电休眠中（未连接家庭 Wi-Fi，已暂停监听）")
        }
    }

    private fun resetStaleConnectLockIfNeeded() {
        if (wsConnectingOrConnected && !wsOpen) {
            val elapsed = System.currentTimeMillis() - wsConnectStartedMs
            if (elapsed > 3800L) {
                runCatching { ws?.cancel() }
                ws = null
                wsConnectingOrConnected = false
            }
        }
    }

    private fun probeWebSocketAlive(wifiNetwork: Network) {
        val currentSocket = ws ?: return
        val beforeMs = lastPongMs
        val sent = runCatching {
            currentSocket.send(JSONObject().put("type", "PING").toString())
        }.getOrDefault(false)

        if (!sent) {
            forceDropDeadSocketAndReconnect(currentSocket, wifiNetwork)
            return
        }
        mainHandler.postDelayed({
            if (ws === currentSocket && wsOpen && lastPongMs == beforeMs) {
                // 超过 1.8 秒未收到电视 PONG，判定为电视待机造成的半开僵尸连接，立即重建并扫描新 IP
                forceDropDeadSocketAndReconnect(currentSocket, wifiNetwork)
            }
        }, 1800)
    }

    private fun forceDropDeadSocketAndReconnect(deadSocket: WebSocket, wifiNetwork: Network) {
        synchronized(this) {
            if (ws === deadSocket) {
                runCatching { deadSocket.cancel() }
                ws = null
                wsOpen = false
                connectedTvIp = null
                wsConnectingOrConnected = false
                TvInputTileService.requestTileSync(this)
            }
        }
        triggerFastReconnectOrScan(wifiNetwork, forceSubnetScan = true)
    }

    @Synchronized
    private fun connectTvWebSocket(wifiNetwork: Network, tvIp: String, port: String) {
        resetStaleConnectLockIfNeeded()
        if (wsConnectingOrConnected || !listeningWifi) return
        wsConnectingOrConnected = true
        wsConnectStartedMs = System.currentTimeMillis()

        val wifiClient = baseHttpClient.newBuilder()
            .socketFactory(wifiNetwork.socketFactory)
            .build()

        val pairToken = HomeWifiMonitor.getPairingToken(this)
        val reqBuilder = Request.Builder().url("ws://$tvIp:$port")
        if (pairToken.isNotEmpty()) {
            reqBuilder.header("X-Frost-Token", pairToken)
        }
        val req = reqBuilder.build()
        ws = wifiClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                wsOpen = true
                connectedTvIp = tvIp
                authRejectedKey = null
                lastPongMs = System.currentTimeMillis()
                HomeWifiMonitor.saveLastTvEndpoint(this@TvCompanionService, tvIp, port)

                val pending = pendingCommitPayload
                if (pending != null && System.currentTimeMillis() - pendingTimestampMs <= 6000L) {
                    webSocket.send(pending)
                }
                pendingCommitPayload = null
                TvInputTileService.requestTileSync(this@TvCompanionService)
                mainHandler.post { updateStatusText("已连接电视 ($tvIp) · 随时响应弹窗与滑动遥控") }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                lastPongMs = System.currentTimeMillis()
                val json = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (json.optString("type")) {
                    "HELLO", "PONG" -> {
                        json.optJSONObject("caps")?.let { c ->
                            tvCapabilities = TvRemoteCapabilities(
                                imeEnabled = c.optBoolean("imeEnabled", false),
                                imeSelected = c.optBoolean("imeSelected", false),
                                a11y = c.optBoolean("a11y", false),
                                secureSettings = c.optBoolean("secureSettings", false)
                            )
                        }
                    }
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
                handleSocketDisconnected(webSocket, "家庭 Wi-Fi 待命中 · 电视休眠或离线")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val status = if (code == 4003) {
                    authRejectedKey = "$tvIp:$pairToken"
                    "电视拒绝连接：请点击「重连/配对」填写电视安全配对码"
                } else {
                    "家庭 Wi-Fi 待命中 · 等待电视唤醒"
                }
                handleSocketDisconnected(webSocket, status)
            }
        })
    }

    @Synchronized
    private fun handleSocketDisconnected(closedSocket: WebSocket, statusMsg: String) {
        if (ws !== closedSocket) return
        ws = null
        wsOpen = false
        connectedTvIp = null
        wsConnectingOrConnected = false
        tvCapabilities = TvRemoteCapabilities()
        TvInputTileService.requestTileSync(this)
        if (listeningWifi) {
            mainHandler.post { updateStatusText(statusMsg) }
        }
    }

    /**
     * 主动唤醒重连（打开 App、打开大屏遥控器、点击通知或下拉磁贴时均会调用）：
     * 1. 确保 Wi-Fi 监听线程存活；
     * 2. 若当前已连接则发送 PING 校验非僵尸连接；
     * 3. 若未连接则先用 850ms 快速尝试上次缓存/手动指定的电视 IP；
     * 4. 若路由器重分配了电视 IP 导致连不上，立即并发扫描当前 /24 局域网网段秒寻新电视！
     */
    fun ensureQuickConnect(forceScan: Boolean = false) {
        if (forceScan) authRejectedKey = null
        wifiMonitor.recheckCurrent(forceCallback = false)
        val wifiNet = wifiMonitor.getActiveWifiNetwork() ?: return
        if (!listeningWifi || !udpLoopAlive || udpSocket?.isClosed != false) {
            startSelfHealingUdpListener(wifiNet)
        }
        if (nsdDiscoveryListener == null) {
            startNsdDiscovery(wifiNet)
        }
        resetStaleConnectLockIfNeeded()
        if (wsOpen) {
            probeWebSocketAlive(wifiNet)
            return
        }
        triggerFastReconnectOrScan(wifiNet, forceSubnetScan = forceScan)
    }

    fun connectToSpecificIp(ip: String, port: String = "$DEFAULT_WS_PORT") {
        authRejectedKey = null
        HomeWifiMonitor.setManualTvIp(this, ip)
        wifiMonitor.recheckCurrent(forceCallback = false)
        val wifiNet = wifiMonitor.getActiveWifiNetwork() ?: return
        synchronized(this) {
            runCatching { ws?.cancel() }
            ws = null
            wsOpen = false
            connectedTvIp = null
            wsConnectingOrConnected = false
        }
        connectTvWebSocket(wifiNet, ip, port)
    }

    private fun triggerFastReconnectOrScan(wifiNet: Network, forceSubnetScan: Boolean) {
        thread(isDaemon = true, name = "tv-fast-reconnect") {
            val candidates = LinkedHashSet<Pair<String, String>>()
            HomeWifiMonitor.getManualTvIp(this)?.let { candidates.add(it to "$DEFAULT_WS_PORT") }
            HomeWifiMonitor.getDiscoveredTvIp(this)?.let { candidates.add(it to "$DEFAULT_WS_PORT") }
            HomeWifiMonitor.getLastTvEndpoint(this)?.let { candidates.add(it) }

            for ((ip, portStr) in candidates) {
                if (wsOpen) return@thread
                val portNum = portStr.toIntOrNull() ?: DEFAULT_WS_PORT
                if (isTcpPortOpen(wifiNet, ip, portNum, timeoutMs = 800)) {
                    connectTvWebSocket(wifiNet, ip, "$portNum")
                    return@thread
                }
            }

            if (forceSubnetScan || candidates.isNotEmpty() || !wsOpen) {
                scanSubnetForTv(wifiNet)
            }
        }
    }

    private fun scanSubnetForTv(wifiNet: Network) {
        if (wsOpen || !scanningSubnet.compareAndSet(false, true)) return
        val (prefix, selfIp) = wifiMonitor.getIpv4SubnetPrefix(wifiNet) ?: run {
            scanningSubnet.set(false)
            return
        }

        val pool = Executors.newFixedThreadPool(28) { r ->
            Thread(r, "tv-lan-scan").apply { isDaemon = true }
        }
        val foundIp = java.util.concurrent.atomic.AtomicReference<String?>(null)

        try {
            val futures = (1..254).mapNotNull { hostId ->
                val candidate = "$prefix.$hostId"
                if (candidate == selfIp) return@mapNotNull null
                pool.submit {
                    if (foundIp.get() != null || wsOpen) return@submit
                    if (isTcpPortOpen(wifiNet, candidate, DEFAULT_WS_PORT, timeoutMs = 340)) {
                        if (verifyFrostHttpPing(wifiNet, candidate) || foundIp.get() == null) {
                            foundIp.compareAndSet(null, candidate)
                        }
                    }
                }
            }
            for (f in futures) {
                if (foundIp.get() != null || wsOpen) break
                runCatching { f.get(4200, TimeUnit.MILLISECONDS) }
            }
        } finally {
            pool.shutdownNow()
            scanningSubnet.set(false)
        }

        val hit = foundIp.get()
        if (hit != null && !wsOpen && listeningWifi) {
            HomeWifiMonitor.saveLastTvEndpoint(this, hit, "$DEFAULT_WS_PORT")
            connectTvWebSocket(wifiNet, hit, "$DEFAULT_WS_PORT")
        }
    }

    private fun isTcpPortOpen(wifiNet: Network, ip: String, port: Int, timeoutMs: Int): Boolean {
        return runCatching {
            Socket().use { s ->
                runCatching { wifiNet.bindSocket(s) }
                s.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        }.getOrDefault(false)
    }

    private fun verifyFrostHttpPing(wifiNet: Network, ip: String): Boolean {
        return runCatching {
            Socket().use { s ->
                runCatching { wifiNet.bindSocket(s) }
                s.soTimeout = 500
                s.connect(InetSocketAddress(ip, DEFAULT_HTTP_PORT), 400)
                s.getOutputStream().write("GET /ping HTTP/1.1\r\nHost: $ip\r\nConnection: close\r\n\r\n".toByteArray())
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                val text = reader.readText()
                text.contains("frost_tv_ime")
            }
        }.getOrDefault(false)
    }

    private fun routeShowPrompt(existingText: String, hint: String, action: Int) {
        if (RemoteControlActivity.isForeground) {
            return
        }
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
        if (wsOpen) {
            ws?.send(
                JSONObject()
                    .put("type", "COMMIT")
                    .put("text", text)
                    .put("doAction", doAction)
                    .toString()
            )
        } else {
            dispatchManualOrNotificationCommit(this, text, doAction)
        }
    }

    fun sendRemoteBackspace() {
        if (wsOpen) {
            ws?.send(JSONObject().put("type", "BACKSPACE").toString())
        } else {
            sendViaAdbIfEnabled(KeyEvent.KEYCODE_DEL)
            ensureQuickConnect(forceScan = true)
        }
    }

    fun sendToggleTvKeyboard() {
        if (wsOpen) {
            ws?.send(JSONObject().put("type", "TOGGLE_KEYBOARD").toString())
        } else {
            ensureQuickConnect(forceScan = true)
        }
    }

    fun sendRemoteKey(keyCode: Int) {
        val powerKeys = keyCode == KeyEvent.KEYCODE_POWER ||
            keyCode == KeyEvent.KEYCODE_SLEEP ||
            keyCode == KeyEvent.KEYCODE_WAKEUP

        if (powerKeys) {
            sendViaAdbIfEnabled(keyCode, forceEvenIfToggleOff = true)
            if (!wsOpen) ensureQuickConnect(forceScan = true)
            return
        }

        if (wsOpen) {
            val sent = ws?.send(
                JSONObject()
                    .put("type", "KEY")
                    .put("keyCode", keyCode)
                    .toString()
            ) == true
            // 当开启了无线 ADB 增强，且电视尚未开启无障碍或默认输入法掉了时，用 ADB 兜底系统按键
            if (HomeWifiMonitor.isAdbEnhancedEnabled(this)) {
                val needAdbAssist = !sent ||
                    keyCode == KeyEvent.KEYCODE_MENU ||
                    (!tvCapabilities.imeSelected && !tvCapabilities.a11y)
                if (needAdbAssist) {
                    sendViaAdbIfEnabled(keyCode)
                }
            }
        } else {
            sendViaAdbIfEnabled(keyCode)
            ensureQuickConnect(forceScan = true)
        }
    }

    fun sendRemoteSwipe(
        nx1: Float,
        ny1: Float,
        nx2: Float,
        ny2: Float,
        durationMs: Long = 210L
    ) {
        if (wsOpen && tvCapabilities.a11y) {
            ws?.send(
                JSONObject()
                    .put("type", "GESTURE")
                    .put("op", "SWIPE")
                    .put("nx1", nx1.toDouble())
                    .put("ny1", ny1.toDouble())
                    .put("nx2", nx2.toDouble())
                    .put("ny2", ny2.toDouble())
                    .put("duration", durationMs)
                    .toString()
            )
            return
        }
        if (HomeWifiMonitor.isAdbEnhancedEnabled(this)) {
            val tvIp = currentTvIp
            if (!tvIp.isNullOrEmpty()) {
                TvAdbClient.sendNormalizedSwipeAsync(
                    context = this,
                    host = tvIp,
                    port = HomeWifiMonitor.getAdbPort(this),
                    wifiNetwork = wifiMonitor.getActiveWifiNetwork(),
                    nx1 = nx1,
                    ny1 = ny1,
                    nx2 = nx2,
                    ny2 = ny2,
                    durationMs = durationMs
                )
                return
            }
        }
        if (wsOpen) {
            ws?.send(
                JSONObject()
                    .put("type", "GESTURE")
                    .put("op", "SWIPE")
                    .put("nx1", nx1.toDouble())
                    .put("ny1", ny1.toDouble())
                    .put("nx2", nx2.toDouble())
                    .put("ny2", ny2.toDouble())
                    .put("duration", durationMs)
                    .toString()
            )
        } else {
            ensureQuickConnect(forceScan = true)
        }
    }

    private fun sendViaAdbIfEnabled(keyCode: Int, forceEvenIfToggleOff: Boolean = false) {
        if (!forceEvenIfToggleOff && !HomeWifiMonitor.isAdbEnhancedEnabled(this)) return
        val tvIp = currentTvIp ?: return
        TvAdbClient.sendKeyAsync(
            context = this,
            host = tvIp,
            port = HomeWifiMonitor.getAdbPort(this),
            wifiNetwork = wifiMonitor.getActiveWifiNetwork(),
            keyCode = keyCode
        )
    }

    fun getActiveWifiNetwork(): Network? = wifiMonitor.getActiveWifiNetwork()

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
        val openRemotePi = PendingIntent.getActivity(
            this, 1, Intent(this, RemoteControlActivity::class.java), piFlags
        )
        NotificationCompat.Builder(this, FG_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("TV 输入法伴侣")
            .setContentText(content)
            .setContentIntent(openAppPi)
            .addAction(android.R.drawable.ic_menu_compass, "打开大屏遥控器", openRemotePi)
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
