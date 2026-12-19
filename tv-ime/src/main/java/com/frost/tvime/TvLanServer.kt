package com.frost.tvime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.math.abs

class TvLanServer private constructor(private val appContext: Context) {

    companion object {
        const val UDP_PORT = 45454
        const val WS_PORT = 45455
        const val HTTP_PORT = 45456
        const val NSD_SERVICE_TYPE = "_frosttvime._tcp."
        private const val NSD_SERVICE_NAME = "FrostTvIme"

        @Volatile
        var activeInstance: TvLanServer? = null
            private set

        private val activeHosts = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

        @Synchronized
        fun acquireHost(context: Context, hostTag: String): TvLanServer {
            activeHosts.add(hostTag)
            return ensureRunning(context.applicationContext)
        }

        @Synchronized
        fun releaseHost(hostTag: String) {
            activeHosts.remove(hostTag)
            if (activeHosts.isEmpty()) {
                activeInstance?.stopInternal()
            }
        }

        @Synchronized
        fun ensureRunning(context: Context): TvLanServer {
            val appCtx = context.applicationContext
            val existing = activeInstance
            if (existing != null && existing.running) {
                existing.verifyAndHealAsync()
                return existing
            }
            return TvLanServer(appCtx).also {
                activeInstance = it
                it.startInternal()
            }
        }

        fun pokeWakeup(context: Context) {
            val inst = activeInstance
            if (inst != null && inst.running) {
                inst.verifyAndHealAsync(triggerRapidBeacon = true)
            } else if (activeHosts.isNotEmpty()) {
                ensureRunning(context).verifyAndHealAsync(triggerRapidBeacon = true)
            }
        }

        /**
         * 获取真实局域网 IPv4，自动跳过 tun/ppp/utun/docker 等代理或虚拟网卡
         */
        fun resolveLanIpv4(): String? {
            var fallbackIp: String? = null
            val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return null
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!runCatching { nif.isUp && !nif.isLoopback && !nif.isVirtual }.getOrDefault(false)) continue

                val name = nif.name.lowercase()
                if (isVirtualOrTunnelInterface(name)) continue

                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en")) {
                            return host
                        }
                        if (fallbackIp == null) fallbackIp = host
                    }
                }
            }
            return fallbackIp
        }

        /**
         * 同时收集网卡定向子网广播地址（如 192.168.1.255）与受限广播 255.255.255.255，
         * 避免部分路由器丢弃 255.255.255.255 导致手机发现不了换 IP 后的电视。
         */
        fun resolveBroadcastTargets(): List<InetAddress> {
            val targets = LinkedHashSet<InetAddress>()
            val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!runCatching { nif.isUp && !nif.isLoopback && !nif.isVirtual }.getOrDefault(false)) continue
                    if (isVirtualOrTunnelInterface(nif.name.lowercase())) continue

                    runCatching {
                        for (ia in nif.interfaceAddresses) {
                            val addr = ia.address
                            if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                                ia.broadcast?.let { targets.add(it) }
                                val parts = addr.hostAddress?.split('.')
                                if (parts != null && parts.size == 4) {
                                    runCatching {
                                        targets.add(InetAddress.getByName("${parts[0]}.${parts[1]}.${parts[2]}.255"))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
            return targets.toList()
        }

        private const val PREFS_NAME = "frost_tv_prefs"
        private const val KEY_PAIR_TOKEN = "lan_pair_token"
        private const val TOKEN_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

        fun getOrCreatePairingToken(context: Context): String {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val existing = prefs.getString(KEY_PAIR_TOKEN, null)?.trim()?.uppercase()
            if (!existing.isNullOrEmpty() && existing.length >= 6) return existing
            val rng = java.security.SecureRandom()
            val generated = CharArray(8) { TOKEN_ALPHABET[rng.nextInt(TOKEN_ALPHABET.length)] }.concatToString()
            prefs.edit().putString(KEY_PAIR_TOKEN, generated).apply()
            return generated
        }

        private fun isVirtualOrTunnelInterface(name: String): Boolean {
            return name.startsWith("tun") || name.startsWith("tap") || name.startsWith("ppp") ||
                name.startsWith("utun") || name.startsWith("dummy") || name.startsWith("p2p") ||
                name.startsWith("docker") || name.startsWith("veth") || name.startsWith("rmnet")
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val authenticatedConns = Collections.newSetFromMap(ConcurrentHashMap<WebSocket, Boolean>())
    val pairingToken: String = getOrCreatePairingToken(appContext)
    @Volatile private var wsServer: WebSocketServer? = null
    @Volatile private var wsHealthy = false
    @Volatile private var httpSocket: ServerSocket? = null
    @Volatile private var running = false
    @Volatile private var lastShowPayload: String? = null
    @Volatile private var nsdRegistrationListener: NsdManager.RegistrationListener? = null
    @Volatile private var wakeReceiverRegistered = false
    @Volatile private var netCallbackRegistered = false

    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            TvPrivilegeHelper.enforceDefaultImeIfPermitted(appContext)
            verifyAndHealAsync(triggerRapidBeacon = true)
        }
    }

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            verifyAndHealAsync(triggerRapidBeacon = true)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            verifyAndHealAsync(triggerRapidBeacon = false)
        }
    }

    @Synchronized
    private fun startInternal() {
        if (running) return
        running = true
        registerSystemMonitors()
        startWebSocketServer()
        startHttpServer()
        startUdpBeaconLoop()
        registerNsdService()
    }

    private fun registerSystemMonitors() {
        if (!wakeReceiverRegistered) {
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_DREAMING_STOPPED)
                    @Suppress("DEPRECATION")
                    addAction(ConnectivityManager.CONNECTIVITY_ACTION)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appContext.registerReceiver(wakeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    appContext.registerReceiver(wakeReceiver, filter)
                }
                wakeReceiverRegistered = true
            }
        }
        if (!netCallbackRegistered) {
            runCatching {
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val req = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                    .build()
                cm.registerNetworkCallback(req, netCallback)
                netCallbackRegistered = true
            }
        }
    }

    private fun unregisterSystemMonitors() {
        if (wakeReceiverRegistered) {
            runCatching { appContext.unregisterReceiver(wakeReceiver) }
            wakeReceiverRegistered = false
        }
        if (netCallbackRegistered) {
            runCatching {
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(netCallback)
            }
            netCallbackRegistered = false
        }
    }

    fun verifyAndHealAsync(triggerRapidBeacon: Boolean = false) {
        if (!running) return
        thread(isDaemon = true, name = "tv-lan-healer") {
            if (!wsHealthy || wsServer == null) {
                restartWebSocketServer()
            }
            val hs = httpSocket
            if (hs == null || hs.isClosed) {
                startHttpServer()
            }
            if (nsdRegistrationListener == null) {
                registerNsdService()
            }
            if (triggerRapidBeacon) {
                sendSingleBeaconBurst(repeats = 3)
            }
        }
    }

    fun getConnectedClientCount(): Int = authenticatedConns.size

    @Synchronized
    private fun restartWebSocketServer() {
        if (!running) return
        runCatching { wsServer?.stop(200) }
        wsServer = null
        wsHealthy = false
        Thread.sleep(180)
        startWebSocketServer()
    }

    @Synchronized
    private fun startWebSocketServer() {
        if (!running) return
        if (wsServer != null && wsHealthy) return
        runCatching {
            wsServer = object : WebSocketServer(InetSocketAddress(WS_PORT)) {
                override fun onStart() {
                    isReuseAddr = true
                    connectionLostTimeout = 25
                    wsHealthy = true
                }

                override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
                    if (!isWsHandshakeAuthorized(handshake)) {
                        runCatching { conn.close(4003, "Unauthorized") }
                        return
                    }
                    authenticatedConns.add(conn)
                    runCatching { conn.send(buildStatusPacket("HELLO")) }
                    val currentShow = lastShowPayload
                    if (currentShow != null && TvImeService.activeInstance?.isInputViewShown == true) {
                        runCatching { conn.send(currentShow) }
                    }
                }

                override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
                    authenticatedConns.remove(conn)
                }

                override fun onError(conn: WebSocket?, ex: Exception) {
                    if (conn != null) {
                        authenticatedConns.remove(conn)
                    } else {
                        wsHealthy = false
                        mainHandler.postDelayed({ verifyAndHealAsync(triggerRapidBeacon = true) }, 1800)
                    }
                }

                override fun onMessage(conn: WebSocket, message: String) {
                    if (!authenticatedConns.contains(conn)) {
                        runCatching { conn.close(4003, "Unauthorized") }
                        return
                    }
                    val json = runCatching { JSONObject(message) }.getOrNull() ?: return
                    when (json.optString("type")) {
                        "PING" -> {
                            runCatching { conn.send(buildStatusPacket("PONG")) }
                        }
                        "PREVIEW" -> {
                            val text = json.optString("text")
                            mainHandler.post {
                                TvImeService.activeInstance?.handleLanPreview(text)
                            }
                        }
                        "COMMIT" -> {
                            val text = json.optString("text")
                            val doAction = json.optBoolean("doAction", false)
                            mainHandler.post {
                                dispatchCommit(text, doAction)
                            }
                        }
                        "BACKSPACE" -> {
                            mainHandler.post {
                                val handled = TvImeService.activeInstance?.handleLanBackspace() == true
                                if (!handled) {
                                    TvAccessibilityService.activeInstance?.backspaceFallback()
                                }
                            }
                        }
                        "KEY" -> {
                            val keyCode = json.optInt("keyCode", 0)
                            if (keyCode > 0) {
                                mainHandler.post { dispatchRemoteKey(keyCode) }
                            }
                        }
                        "GESTURE" -> {
                            val op = json.optString("op")
                            mainHandler.post { dispatchRemoteGesture(op, json) }
                        }
                        "TOGGLE_KEYBOARD" -> {
                            mainHandler.post {
                                TvImeService.activeInstance?.toggleKeyboardVisibility()
                            }
                        }
                        "SELF_ACTIVATE" -> {
                            mainHandler.post {
                                TvPrivilegeHelper.enableAndSelectImeWithSecureSettings(appContext)
                                TvPrivilegeHelper.enableAccessibilityWithSecureSettings(appContext)
                                runCatching { conn.send(buildStatusPacket("HELLO")) }
                            }
                        }
                    }
                }
            }.apply {
                isReuseAddr = true
                connectionLostTimeout = 25
                start()
            }
        }
    }

    private fun buildStatusPacket(type: String): String {
        val caps = JSONObject().apply {
            put("imeEnabled", TvPrivilegeHelper.isImeEnabled(appContext))
            put("imeSelected", TvPrivilegeHelper.isImeSelected(appContext))
            put("a11y", TvPrivilegeHelper.isAccessibilityEnabled(appContext))
            put("secureSettings", TvPrivilegeHelper.hasWriteSecureSettings(appContext))
        }
        return JSONObject().apply {
            put("type", type)
            put("wsPort", WS_PORT)
            put("caps", caps)
        }.toString()
    }

    private fun dispatchCommit(text: String, doAction: Boolean) {
        TvPrivilegeHelper.enforceDefaultImeIfPermitted(appContext)
        val imeHandled = TvImeService.activeInstance?.handleLanCommit(text, doAction) == true
        if (!imeHandled && text.isNotEmpty()) {
            TvAccessibilityService.activeInstance?.commitTextFallback(
                text = text,
                append = true,
                doAction = doAction
            )
        }
    }

    private fun dispatchRemoteKey(keyCode: Int) {
        TvImeService.activeInstance?.closeQrZoomIfOpen()
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                adjustSystemVolume(AudioManager.ADJUST_RAISE)
                return
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                adjustSystemVolume(AudioManager.ADJUST_LOWER)
                return
            }
            KeyEvent.KEYCODE_VOLUME_MUTE -> {
                adjustSystemVolume(AudioManager.ADJUST_TOGGLE_MUTE)
                return
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (dispatchGlobalMediaKey(keyCode)) return
            }
            KeyEvent.KEYCODE_HOME -> {
                if (TvAccessibilityService.activeInstance?.performGlobalKey(KeyEvent.KEYCODE_HOME) == true) {
                    return
                }
                val ok = runCatching {
                    val home = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_HOME)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    appContext.startActivity(home)
                }.isSuccess
                if (ok) return
            }
            KeyEvent.KEYCODE_APP_SWITCH -> {
                if (TvAccessibilityService.activeInstance?.performGlobalKey(KeyEvent.KEYCODE_APP_SWITCH) == true) {
                    return
                }
            }
            KeyEvent.KEYCODE_BACK -> {
                val ime = TvImeService.activeInstance
                if (ime != null && ime.isInputViewShown) {
                    ime.hideKeyboardFromRemote()
                    return
                }
                if (TvAccessibilityService.activeInstance?.performGlobalKey(KeyEvent.KEYCODE_BACK) == true) {
                    return
                }
            }
        }

        TvImeService.activeInstance?.handleLanRemoteKey(keyCode)
    }

    private fun dispatchRemoteGesture(op: String, json: JSONObject) {
        val a11y = TvAccessibilityService.activeInstance
        when (op) {
            "SWIPE" -> {
                val nx1 = json.optDouble("nx1", 0.5).toFloat()
                val ny1 = json.optDouble("ny1", 0.5).toFloat()
                val nx2 = json.optDouble("nx2", 0.5).toFloat()
                val ny2 = json.optDouble("ny2", 0.5).toFloat()
                val dur = json.optLong("duration", 200L)
                if (a11y != null && a11y.performNormalizedSwipe(nx1, ny1, nx2, ny2, dur)) {
                    return
                }
                // 未开启 TV 无障碍时，自动降级映射为方向键，保证滑动依然有响应
                val dx = nx2 - nx1
                val dy = ny2 - ny1
                val fallbackKey = if (abs(dx) > abs(dy)) {
                    if (dx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                } else {
                    if (dy > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
                }
                dispatchRemoteKey(fallbackKey)
            }
            "TAP" -> {
                val nx = json.optDouble("nx", 0.5).toFloat()
                val ny = json.optDouble("ny", 0.5).toFloat()
                if (a11y != null && a11y.performNormalizedTap(nx, ny)) {
                    return
                }
                dispatchRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER)
            }
        }
    }

    private fun adjustSystemVolume(direction: Int) {
        runCatching {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        }
    }

    private fun dispatchGlobalMediaKey(keyCode: Int): Boolean {
        return runCatching {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val now = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now + 20, KeyEvent.ACTION_UP, keyCode, 0))
            true
        }.getOrDefault(false)
    }

    @Synchronized
    private fun startHttpServer() {
        if (!running) return
        val existing = httpSocket
        if (existing != null && !existing.isClosed) return

        thread(isDaemon = true, name = "tv-http-web") {
            runCatching {
                val server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(HTTP_PORT))
                }
                httpSocket = server
                val htmlBytes = WEB_CLIENT_HTML.toByteArray(Charsets.UTF_8)

                while (running && !server.isClosed) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { handleHttpClient(client, htmlBytes) }
                }
            }
        }
    }

    private fun handleHttpClient(socket: Socket, htmlBytes: ByteArray) {
        socket.use { s ->
            s.soTimeout = 3000
            runCatching {
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                val headers = HashMap<String, String>()
                while (true) {
                    val line = reader.readLine()
                    if (line.isNullOrEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                    }
                }

                val reqParts = requestLine.split(' ')
                val fullPath = reqParts.getOrNull(1).orEmpty()
                val out = s.getOutputStream()
                when {
                    requestLine.startsWith("GET /favicon.ico") -> {
                        out.write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                    }
                    requestLine.startsWith("GET /ping") -> {
                        val body = JSONObject().apply {
                            put("app", "frost_tv_ime")
                            put("wsPort", WS_PORT)
                            put("authRequired", true)
                        }.toString().toByteArray(Charsets.UTF_8)
                        val header = buildString {
                            append("HTTP/1.1 200 OK\r\n")
                            append("Content-Type: application/json; charset=utf-8\r\n")
                            append("Content-Length: ${body.size}\r\n")
                            append("Cache-Control: no-store\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(header.toByteArray(Charsets.UTF_8))
                        out.write(body)
                    }
                    else -> {
                        val candidateToken = headers["x-frost-token"]?.trim().orEmpty()
                            .ifEmpty { extractQueryToken(fullPath) }
                        if (!isTokenMatch(candidateToken)) {
                            val body = "Forbidden: missing or invalid pairing token. Please scan the QR code on TV.".toByteArray(Charsets.UTF_8)
                            val header = buildString {
                                append("HTTP/1.1 403 Forbidden\r\n")
                                append("Content-Type: text/plain; charset=utf-8\r\n")
                                append("Content-Length: ${body.size}\r\n")
                                append("Cache-Control: no-store\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(header.toByteArray(Charsets.UTF_8))
                            out.write(body)
                        } else {
                            val header = buildString {
                                append("HTTP/1.1 200 OK\r\n")
                                append("Content-Type: text/html; charset=utf-8\r\n")
                                append("Content-Length: ${htmlBytes.size}\r\n")
                                append("Cache-Control: no-store\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(header.toByteArray(Charsets.UTF_8))
                            out.write(htmlBytes)
                        }
                    }
                }
                out.flush()
            }
        }
    }

    private fun startUdpBeaconLoop() {
        thread(isDaemon = true, name = "tv-udp-beacon") {
            val payload = "FROST_TV_IME:$WS_PORT".toByteArray(Charsets.UTF_8)
            var tick = 0
            while (running) {
                runCatching {
                    DatagramSocket().use { socket ->
                        socket.broadcast = true
                        for (addr in resolveBroadcastTargets()) {
                            runCatching {
                                socket.send(DatagramPacket(payload, payload.size, addr, UDP_PORT))
                            }
                        }
                    }
                }
                tick++
                if (tick % 10 == 0 && (!wsHealthy || httpSocket?.isClosed != false)) {
                    verifyAndHealAsync(triggerRapidBeacon = false)
                }
                runCatching { Thread.sleep(2800) }
            }
        }
    }

    private fun sendSingleBeaconBurst(repeats: Int) {
        val payload = "FROST_TV_IME:$WS_PORT".toByteArray(Charsets.UTF_8)
        runCatching {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                repeat(repeats.coerceIn(1, 5)) { idx ->
                    for (addr in resolveBroadcastTargets()) {
                        runCatching {
                            socket.send(DatagramPacket(payload, payload.size, addr, UDP_PORT))
                        }
                    }
                    if (idx < repeats - 1) Thread.sleep(250)
                }
            }
        }
    }

    private fun registerNsdService() {
        unregisterNsdService()
        runCatching {
            val nsd = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            val info = NsdServiceInfo().apply {
                serviceName = NSD_SERVICE_NAME
                serviceType = NSD_SERVICE_TYPE
                port = WS_PORT
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    nsdRegistrationListener = null
                }
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            }
            nsdRegistrationListener = listener
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun unregisterNsdService() {
        val listener = nsdRegistrationListener ?: return
        nsdRegistrationListener = null
        runCatching {
            val nsd = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
            nsd?.unregisterService(listener)
        }
    }

    fun getWebInputUrl(): String? {
        val ip = resolveLanIpv4() ?: return null
        return "http://$ip:$HTTP_PORT/?token=$pairingToken"
    }

    private fun isWsHandshakeAuthorized(handshake: ClientHandshake): Boolean {
        val origin = handshake.getFieldValue("Origin")?.trim().orEmpty()
        if (origin.isNotEmpty()) {
            val host = handshake.getFieldValue("Host")?.trim()?.substringBefore(':')?.lowercase().orEmpty()
            val originHost = runCatching { java.net.URI(origin).host?.lowercase().orEmpty() }.getOrDefault("")
            if (host.isEmpty() || originHost != host) return false
        }
        val headerToken = handshake.getFieldValue("X-Frost-Token")?.trim().orEmpty()
        val queryToken = extractQueryToken(handshake.resourceDescriptor.orEmpty())
        val candidate = headerToken.ifEmpty { queryToken }
        return isTokenMatch(candidate)
    }

    private fun isTokenMatch(candidate: String): Boolean {
        val clean = candidate.trim().uppercase()
        if (clean.isEmpty()) return false
        return java.security.MessageDigest.isEqual(
            clean.toByteArray(Charsets.UTF_8),
            pairingToken.toByteArray(Charsets.UTF_8)
        )
    }

    private fun extractQueryToken(resource: String): String {
        val query = resource.substringAfter('?', "")
        if (query.isEmpty()) return ""
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq) == "token") {
                return android.net.Uri.decode(pair.substring(eq + 1)).trim()
            }
        }
        return ""
    }

    private fun broadcastToAuthenticated(msg: String) {
        val snapshot = authenticatedConns.toList()
        for (conn in snapshot) {
            if (conn.isOpen) {
                runCatching { conn.send(msg) }
            } else {
                authenticatedConns.remove(conn)
            }
        }
    }

    fun broadcastShow(existingText: String, hint: String, action: Int) {
        val msg = JSONObject().apply {
            put("type", "SHOW")
            put("text", existingText)
            put("hint", hint)
            put("action", action)
        }.toString()
        lastShowPayload = msg
        broadcastToAuthenticated(msg)
    }

    fun broadcastHide() {
        lastShowPayload = null
        val msg = JSONObject().put("type", "HIDE").toString()
        broadcastToAuthenticated(msg)
    }

    @Synchronized
    private fun stopInternal() {
        running = false
        wsHealthy = false
        lastShowPayload = null
        authenticatedConns.clear()
        if (activeInstance === this) activeInstance = null
        unregisterSystemMonitors()
        unregisterNsdService()
        runCatching { httpSocket?.close() }
        httpSocket = null
        runCatching { wsServer?.stop(400) }
        wsServer = null
    }
}

private const val WEB_CLIENT_HTML = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>TV 扫码输入与滑动遥控</title>
<style>
  :root { color-scheme: dark; }
  * { box-sizing: border-box; margin: 0; padding: 0; -webkit-tap-highlight-color: transparent; }
  body {
    min-height: 100vh;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    background: radial-gradient(circle at 20% 0%, #1d2b3a 0%, #0e1117 65%);
    color: #eceff1;
    display: flex;
    flex-direction: column;
    padding: 16px;
  }
  .card {
    background: rgba(28, 34, 44, 0.76);
    backdrop-filter: blur(20px);
    -webkit-backdrop-filter: blur(20px);
    border: 1px solid rgba(255, 255, 255, 0.12);
    border-radius: 22px;
    padding: 16px;
    box-shadow: 0 12px 32px rgba(0, 0, 0, 0.35);
  }
  .status-row {
    display: flex; align-items: center; justify-content: space-between;
    font-size: 13px; color: #90a4ae; margin-bottom: 12px;
  }
  .dot {
    display: inline-block; width: 8px; height: 8px; border-radius: 50%;
    background: #ffb74d; margin-right: 6px; vertical-align: middle;
  }
  .dot.ok { background: #4fc3f7; box-shadow: 0 0 8px #4fc3f7; }
  .pull-btn {
    background: rgba(255,255,255,0.08); border: none; color: #b0bec5;
    padding: 4px 10px; border-radius: 10px; font-size: 12px; display: none;
  }
  textarea {
    width: 100%; height: 76px; background: rgba(0, 0, 0, 0.28);
    border: 1px solid rgba(129, 212, 250, 0.28); border-radius: 14px;
    padding: 10px 12px; color: #fff; font-size: 16px; line-height: 1.4;
    resize: none; outline: none;
  }
  textarea:focus { border-color: #81d4fa; }
  .actions {
    display: grid; grid-template-columns: 1fr 1.2fr 1.8fr; gap: 8px; margin-top: 10px;
  }
  .pad {
    margin-top: 14px; height: 210px; border-radius: 18px;
    background: linear-gradient(145deg, rgba(20,28,38,0.9), rgba(14,19,27,0.92));
    border: 1px solid rgba(129, 212, 250, 0.22);
    display: flex; align-items: center; justify-content: center;
    color: #78909c; font-size: 14px; user-select: none; touch-action: none;
    text-align: center; padding: 12px;
  }
  .grid4 {
    display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; margin-top: 10px;
  }
  button.act {
    height: 44px; border-radius: 13px; border: 1px solid rgba(255,255,255,0.1);
    font-size: 14px; font-weight: 500; cursor: pointer;
    background: rgba(255, 255, 255, 0.07); color: #cfd8dc;
  }
  button.primary {
    background: linear-gradient(135deg, rgba(79,195,247,0.32), rgba(100,181,246,0.5));
    border-color: rgba(129, 212, 250, 0.55); color: #e1f5fe; font-weight: 600;
  }
  button:active { transform: scale(0.97); opacity: 0.85; }
  .toast {
    text-align: center; font-size: 12px; color: #81d4fa;
    margin-top: 8px; min-height: 16px; opacity: 0; transition: opacity 0.2s;
  }
</style>
</head>
<body>
  <div class="card">
    <div class="status-row">
      <div><span id="dot" class="dot"></span><span id="status">正在连接电视...</span></div>
      <button id="pullBtn" class="pull-btn">载入电视已有文本</button>
    </div>
    <textarea id="box" placeholder="输入内容实时同步至电视..."></textarea>
    <div class="actions">
      <button class="act" id="bsBtn">退格</button>
      <button class="act" id="commitBtn">仅上屏</button>
      <button class="act primary" id="actionBtn">上屏并确认</button>
    </div>
    <div class="pad" id="touchpad">手指在此上下左右滑动选片<br>轻点 = 确认</div>
    <div class="grid4">
      <button class="act" data-key="4">返回</button>
      <button class="act" data-key="3">主页</button>
      <button class="act" data-key="25">音量 -</button>
      <button class="act" data-key="24">音量 +</button>
    </div>
    <div class="toast" id="toast"></div>
  </div>

<script>
  const pairToken = new URLSearchParams(location.search).get("token") || "";
  const wsUrl = "ws://" + location.hostname + ":45455/?token=" + encodeURIComponent(pairToken);
  const box = document.getElementById("box");
  const dot = document.getElementById("dot");
  const statusEl = document.getElementById("status");
  const actionBtn = document.getElementById("actionBtn");
  const pullBtn = document.getElementById("pullBtn");
  const toastEl = document.getElementById("toast");
  const pad = document.getElementById("touchpad");

  let ws = null;
  let tvExisting = "";
  const actionNames = { 2: "上屏并前往", 3: "上屏并搜索", 4: "上屏并发送", 5: "下一项", 6: "上屏并完成" };

  function showToast(msg) {
    toastEl.textContent = msg;
    toastEl.style.opacity = "1";
    clearTimeout(window._t);
    window._t = setTimeout(() => toastEl.style.opacity = "0", 1400);
  }

  function connect() {
    ws = new WebSocket(wsUrl);
    ws.onopen = () => {
      dot.classList.add("ok");
      statusEl.textContent = "已连接电视 · 触控与实时输入就绪";
    };
    ws.onmessage = (e) => {
      try {
        const msg = JSON.parse(e.data);
        if (msg.type === "SHOW") {
          box.placeholder = msg.hint || "在电视上输入...";
          actionBtn.textContent = actionNames[msg.action] || "上屏并确认";
          tvExisting = msg.text || "";
          pullBtn.style.display = tvExisting ? "inline-block" : "none";
          statusEl.textContent = "电视输入框已就绪";
        } else if (msg.type === "HIDE") {
          statusEl.textContent = "已连接 · 可用触控板选片";
        }
      } catch (_) {}
    };
    ws.onclose = (ev) => {
      dot.classList.remove("ok");
      if (ev && ev.code === 4003) {
        statusEl.textContent = "安全配对码无效，请重新扫描电视上的二维码";
        return;
      }
      statusEl.textContent = "连接断开，重连中...";
      setTimeout(connect, 1500);
    };
  }

  function sendJson(obj) {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(obj));
      return true;
    }
    showToast("尚未连上电视");
    return false;
  }

  box.addEventListener("input", () => sendJson({ type: "PREVIEW", text: box.value }));
  pullBtn.addEventListener("click", () => {
    box.value = tvExisting;
    sendJson({ type: "PREVIEW", text: box.value });
    box.focus();
  });
  document.getElementById("bsBtn").addEventListener("click", () => {
    if (box.value.length > 0) {
      box.value = box.value.slice(0, -1);
      sendJson({ type: "PREVIEW", text: box.value });
    } else {
      sendJson({ type: "BACKSPACE" });
    }
  });
  document.getElementById("commitBtn").addEventListener("click", () => {
    if (sendJson({ type: "COMMIT", text: box.value, doAction: false })) {
      box.value = "";
      showToast("已上屏");
    }
  });
  actionBtn.addEventListener("click", () => {
    if (sendJson({ type: "COMMIT", text: box.value, doAction: true })) {
      box.value = "";
      showToast("已提交至电视");
    }
  });
  document.querySelectorAll("[data-key]").forEach((btn) => {
    btn.addEventListener("click", () => sendJson({ type: "KEY", keyCode: parseInt(btn.dataset.key, 10) }));
  });

  let sx = 0, sy = 0, ax = 0, ay = 0, moved = false;
  pad.addEventListener("touchstart", (e) => {
    const t = e.touches[0];
    sx = t.clientX; sy = t.clientY; ax = 0; ay = 0; moved = false;
  }, { passive: true });
  pad.addEventListener("touchmove", (e) => {
    e.preventDefault();
    const t = e.touches[0];
    ax += t.clientX - sx;
    ay += t.clientY - sy;
    sx = t.clientX; sy = t.clientY;
    const step = 30;
    while (Math.abs(ax) >= step || Math.abs(ay) >= step) {
      moved = true;
      if (Math.abs(ax) >= Math.abs(ay)) {
        sendJson({ type: "KEY", keyCode: ax > 0 ? 22 : 21 });
        ax += ax > 0 ? -step : step;
        ay *= 0.35;
      } else {
        sendJson({ type: "KEY", keyCode: ay > 0 ? 20 : 19 });
        ay += ay > 0 ? -step : step;
        ax *= 0.35;
      }
    }
  }, { passive: false });
  pad.addEventListener("touchend", () => {
    if (!moved) sendJson({ type: "KEY", keyCode: 23 });
  });

  connect();
</script>
</body>
</html>
"""
