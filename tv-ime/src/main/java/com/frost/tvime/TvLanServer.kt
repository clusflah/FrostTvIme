package com.frost.tvime

import android.os.Handler
import android.os.Looper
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
import kotlin.concurrent.thread

class TvLanServer(
    private val onPreview: (String) -> Unit,
    private val onCommit: (String, Boolean) -> Unit,
    private val onBackspace: () -> Unit,
    private val onRemoteKey: (Int) -> Unit
) {
    companion object {
        const val UDP_PORT = 45454
        const val WS_PORT = 45455
        const val HTTP_PORT = 45456

        @Volatile
        var activeInstance: TvLanServer? = null
            private set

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
                if (name.startsWith("tun") || name.startsWith("tap") || name.startsWith("ppp") ||
                    name.startsWith("utun") || name.startsWith("dummy") || name.startsWith("p2p") ||
                    name.startsWith("docker") || name.startsWith("veth")
                ) continue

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
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wsServer: WebSocketServer? = null
    private var httpSocket: ServerSocket? = null

    @Volatile private var running = false
    @Volatile private var lastSessionPayload: String? = null

    fun start() {
        if (running) return
        running = true
        activeInstance = this
        startWebSocketServer()
        startHttpServer()
        startUdpBeacon()
    }

    fun getConnectedClientCount(): Int = runCatching { wsServer?.connections?.size ?: 0 }.getOrDefault(0)

    private fun startWebSocketServer() {
        wsServer = object : WebSocketServer(InetSocketAddress(WS_PORT)) {
            override fun onStart() {
                isReuseAddr = true
            }

            override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
                lastSessionPayload?.let { payload ->
                    runCatching { conn.send(payload) }
                }
            }

            override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {}
            override fun onError(conn: WebSocket?, ex: Exception) {}

            override fun onMessage(conn: WebSocket, message: String) {
                val json = runCatching { JSONObject(message) }.getOrNull() ?: return
                when (json.optString("type")) {
                    "PREVIEW" -> {
                        val text = json.optString("text")
                        mainHandler.post { onPreview(text) }
                    }
                    "COMMIT" -> {
                        val text = json.optString("text")
                        val doAction = json.optBoolean("doAction", false)
                        mainHandler.post { onCommit(text, doAction) }
                    }
                    "BACKSPACE" -> {
                        mainHandler.post { onBackspace() }
                    }
                    "KEY" -> {
                        val keyCode = json.optInt("keyCode", 0)
                        if (keyCode > 0) {
                            mainHandler.post { onRemoteKey(keyCode) }
                        }
                    }
                }
            }
        }.apply {
            isReuseAddr = true
            start()
        }
    }

    private fun startHttpServer() {
        thread(isDaemon = true, name = "tv-http-web") {
            runCatching {
                val server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(HTTP_PORT))
                }
                httpSocket = server
                val htmlBytes = WEB_CLIENT_HTML.toByteArray(Charsets.UTF_8)

                while (running) {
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
                while (true) {
                    val line = reader.readLine()
                    if (line.isNullOrEmpty()) break
                }

                val out = s.getOutputStream()
                if (requestLine.startsWith("GET /favicon.ico")) {
                    out.write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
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
                out.flush()
            }
        }
    }

    private fun startUdpBeacon() {
        thread(isDaemon = true, name = "tv-udp-beacon") {
            runCatching {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    val payload = "FROST_TV_IME:$WS_PORT".toByteArray()
                    val broadcastAddr = InetAddress.getByName("255.255.255.255")
                    while (running) {
                        runCatching {
                            socket.send(DatagramPacket(payload, payload.size, broadcastAddr, UDP_PORT))
                        }
                        Thread.sleep(3000)
                    }
                }
            }
        }
    }

    fun getWebInputUrl(): String? {
        val ip = resolveLanIpv4() ?: return null
        return "http://$ip:$HTTP_PORT"
    }

    fun broadcastShow(existingText: String, hint: String, action: Int) {
        val msg = JSONObject().apply {
            put("type", "SHOW")
            put("text", existingText)
            put("hint", hint)
            put("action", action)
        }.toString()
        lastSessionPayload = msg
        wsServer?.broadcast(msg)
    }

    fun broadcastHide() {
        val msg = JSONObject().put("type", "HIDE").toString()
        lastSessionPayload = msg
        wsServer?.broadcast(msg)
    }

    fun stop() {
        running = false
        if (activeInstance === this) activeInstance = null
        runCatching { httpSocket?.close() }
        runCatching { wsServer?.stop(500) }
    }
}

private const val WEB_CLIENT_HTML = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>TV 扫码输入</title>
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
    padding: 18px;
  }
  .card {
    background: rgba(28, 34, 44, 0.72);
    backdrop-filter: blur(20px);
    -webkit-backdrop-filter: blur(20px);
    border: 1px solid rgba(255, 255, 255, 0.12);
    border-radius: 22px;
    padding: 18px;
    box-shadow: 0 12px 32px rgba(0, 0, 0, 0.35);
  }
  .status-row {
    display: flex; align-items: center; justify-content: space-between;
    font-size: 13px; color: #90a4ae; margin-bottom: 14px;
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
    width: 100%; height: 105px; background: rgba(0, 0, 0, 0.26);
    border: 1px solid rgba(129, 212, 250, 0.28); border-radius: 14px;
    padding: 12px 14px; color: #fff; font-size: 17px; line-height: 1.45;
    resize: none; outline: none;
  }
  textarea:focus { border-color: #81d4fa; }
  .actions {
    display: grid; grid-template-columns: 1fr 1.2fr 1.8fr; gap: 10px; margin-top: 14px;
  }
  .dpad {
    display: grid; grid-template-columns: repeat(4, 1fr) 1.3fr 1.1fr; gap: 8px;
    margin-top: 14px; padding-top: 14px; border-top: 1px solid rgba(255,255,255,0.08);
  }
  button.act {
    height: 44px; border-radius: 13px; border: 1px solid rgba(255,255,255,0.1);
    font-size: 15px; font-weight: 500; cursor: pointer;
    background: rgba(255, 255, 255, 0.07); color: #cfd8dc;
  }
  button.primary {
    background: linear-gradient(135deg, rgba(79,195,247,0.32), rgba(100,181,246,0.5));
    border-color: rgba(129, 212, 250, 0.55); color: #e1f5fe; font-weight: 600;
  }
  button:active { transform: scale(0.97); opacity: 0.85; }
  .toast {
    text-align: center; font-size: 13px; color: #81d4fa;
    margin-top: 12px; min-height: 18px; opacity: 0; transition: opacity 0.2s;
  }
</style>
</head>
<body>
  <div class="card">
    <div class="status-row">
      <div><span id="dot" class="dot"></span><span id="status">正在连接电视...</span></div>
      <button id="pullBtn" class="pull-btn">载入电视已有文本</button>
    </div>
    <textarea id="box" placeholder="输入内容将实时同步至电视..." autofocus></textarea>
    <div class="actions">
      <button class="act" id="bsBtn">退格</button>
      <button class="act" id="commitBtn">仅上屏</button>
      <button class="act primary" id="actionBtn">上屏并确认</button>
    </div>
    <div class="dpad">
      <button class="act" data-key="21">←</button>
      <button class="act" data-key="19">↑</button>
      <button class="act" data-key="20">↓</button>
      <button class="act" data-key="22">→</button>
      <button class="act primary" data-key="23">确认</button>
      <button class="act" data-key="4">返回</button>
    </div>
    <div class="toast" id="toast"></div>
  </div>

<script>
  const wsUrl = "ws://" + location.hostname + ":45455";
  const box = document.getElementById("box");
  const dot = document.getElementById("dot");
  const statusEl = document.getElementById("status");
  const actionBtn = document.getElementById("actionBtn");
  const pullBtn = document.getElementById("pullBtn");
  const toastEl = document.getElementById("toast");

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
      statusEl.textContent = "已连接电视 · 实时预览中";
      box.focus();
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
          statusEl.textContent = "电视已收起键盘（可用方向键选片或继续输入）";
        }
      } catch (_) {}
    };
    ws.onclose = () => {
      dot.classList.remove("ok");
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

  box.addEventListener("input", () => {
    sendJson({ type: "PREVIEW", text: box.value });
  });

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
    box.focus();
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
    btn.addEventListener("click", () => {
      sendJson({ type: "KEY", keyCode: parseInt(btn.dataset.key, 10) });
    });
  });

  connect();
</script>
</body>
</html>
"""
