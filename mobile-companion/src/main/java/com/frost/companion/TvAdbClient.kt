package com.frost.companion

import android.content.Context
import android.net.Network
import android.util.Base64
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher

/**
 * 纯 Kotlin 轻量无线 ADB 客户端（直连电视 TCP 5555，支持密钥持久化与物理 Wi-Fi 网卡绑定）：
 * 1. 免电脑为电视端一键开启输入法、锁定默认输入法、开启无障碍服务并授予 WRITE_SECURE_SETTINGS；
 * 2. 提供全局 ADB 按键（电源、音量、菜单、方向键）与滑屏手势通道。
 */
object TvAdbClient {

    private const val A_CNXN = 0x4e584e43
    private const val A_OPEN = 0x4e45504f
    private const val A_OKAY = 0x59414b4f
    private const val A_CLSE = 0x45534c43
    private const val A_WRTE = 0x45545257
    private const val A_AUTH = 0x48545541

    private const val ADB_VERSION = 0x01000000
    private const val MAX_PAYLOAD = 256 * 1024

    private const val ADB_AUTH_TOKEN = 1
    private const val ADB_AUTH_SIGNATURE = 2
    private const val ADB_AUTH_RSAPUBLICKEY = 3

    private const val TV_PKG = "com.frost.tvime"
    private const val TV_IME_ID = "$TV_PKG/.TvImeService"
    private const val TV_A11Y_FULL = "$TV_PKG/$TV_PKG.TvAccessibilityService"
    private const val TV_A11Y_SHORT = "$TV_PKG/.TvAccessibilityService"

    // ASN.1 DigestInfo header for SHA-1 (15 bytes)
    private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
        0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
    )

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "frost-tv-adb-io").apply { isDaemon = true }
    }

    private val localStreamSeq = AtomicInteger(10)
    private val pendingKeyCount = AtomicInteger(0)

    @Volatile private var activeSocket: Socket? = null
    @Volatile private var activeIn: DataInputStream? = null
    @Volatile private var activeOut: OutputStream? = null
    @Volatile private var connectedEndpoint: String? = null
    @Volatile private var cachedScreenSize: Pair<Int, Int>? = null

    val isConnected: Boolean
        get() {
            val s = activeSocket
            return s != null && s.isConnected && !s.isClosed
        }

    fun getConnectedEndpoint(): String? = if (isConnected) connectedEndpoint else null

    private data class AdbPacket(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray
    )

    fun parseHostPort(rawInput: String, defaultPort: Int = 5555): Pair<String, Int>? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.contains(':')) {
            val host = trimmed.substringBeforeLast(':').trim()
            val port = trimmed.substringAfterLast(':').trim().toIntOrNull() ?: defaultPort
            if (host.isEmpty()) null else host to port.coerceIn(1, 65535)
        } else {
            trimmed to defaultPort.coerceIn(1, 65535)
        }
    }

    fun testAndConnect(
        context: Context,
        host: String,
        port: Int,
        wifiNetwork: Network?,
        onWaitingAuthPrompt: (() -> Unit)? = null,
        onResult: (Boolean, String) -> Unit
    ) {
        val appCtx = context.applicationContext
        ioExecutor.execute {
            val res = runCatching {
                ensureConnectedInternal(appCtx, host, port, wifiNetwork, onWaitingAuthPrompt)
                val model = execShellInternal("getprop ro.product.model").trim().ifEmpty { "Android TV" }
                "已通过无线 ADB 连接至 $model ($host:$port)"
            }
            res.fold(
                onSuccess = { msg -> onResult(true, msg) },
                onFailure = { err -> onResult(false, friendlyError(err, host, port)) }
            )
        }
    }

    /**
     * 免电脑一键在电视上完成：
     * 1. 授予 WRITE_SECURE_SETTINGS 防篡改权限（电视断电重启永久保留）
     * 2. 启用并设为系统默认输入法
     * 3. 自动开启「白霜TV遥控与防断连增强」无障碍服务
     */
    fun oneClickActivateAndGrantTv(
        context: Context,
        host: String,
        port: Int,
        wifiNetwork: Network?,
        onProgress: (String) -> Unit,
        onResult: (Boolean, String) -> Unit
    ) {
        val appCtx = context.applicationContext
        ioExecutor.execute {
            val outcome = runCatching {
                onProgress("正在连接电视无线 ADB ($host:$port)...")
                ensureConnectedInternal(appCtx, host, port, wifiNetwork) {
                    onProgress("请在电视屏幕上用遥控器点击【允许调试】（建议勾选一律允许）...")
                }

                val pkgCheck = execShellInternal("pm path $TV_PKG").trim()
                if (!pkgCheck.contains("package:")) {
                    throw IllegalStateException("电视上尚未安装「白霜TV双模输入法」(com.frost.tvime)，请先在电视安装 TV 端 APK")
                }

                onProgress("正在授予 WRITE_SECURE_SETTINGS 防重置权限...")
                execShellInternal("pm grant $TV_PKG android.permission.WRITE_SECURE_SETTINGS")

                onProgress("正在启用并锁定白霜为默认输入法...")
                execShellInternal("ime enable $TV_IME_ID")
                execShellInternal("ime set $TV_IME_ID")

                onProgress("正在开启 TV 无障碍增强服务...")
                val curA11y = execShellInternal("settings get secure enabled_accessibility_services")
                    .trim()
                    .let { if (it == "null") "" else it }
                val parts = curA11y.split(':').filter { it.isNotBlank() }.toMutableList()
                val hasOurs = parts.any {
                    it.equals(TV_A11Y_FULL, ignoreCase = true) || it.equals(TV_A11Y_SHORT, ignoreCase = true)
                }
                if (!hasOurs) {
                    parts.add(TV_A11Y_FULL)
                    val joined = parts.joinToString(":")
                    execShellInternal("settings put secure enabled_accessibility_services '$joined'")
                }
                execShellInternal("settings put secure accessibility_enabled 1")

                // 唤醒 TV 设置或广播使其立即拉起局域网服务
                execShellInternal("am broadcast -a android.intent.action.BOOT_COMPLETED -p $TV_PKG >/dev/null 2>&1 || true")

                val verifyIme = execShellInternal("settings get secure default_input_method").trim()
                buildString {
                    append("电视端满血权限一键配置完成！\n\n")
                    append("• 默认输入法：${if (verifyIme.startsWith(TV_PKG)) "已锁定为白霜TV输入法" else verifyIme}\n")
                    append("• 防篡改权限：WRITE_SECURE_SETTINGS 已永久生效\n")
                    append("• 无障碍增强：已自动开启（支持触控滑屏与常驻不断连）")
                }
            }
            outcome.fold(
                onSuccess = { summary -> onResult(true, summary) },
                onFailure = { err -> onResult(false, friendlyError(err, host, port)) }
            )
        }
    }

    fun sendKeyAsync(
        context: Context,
        host: String,
        port: Int,
        wifiNetwork: Network?,
        keyCode: Int
    ) {
        if (pendingKeyCount.get() > 6) return
        pendingKeyCount.incrementAndGet()
        val appCtx = context.applicationContext
        ioExecutor.execute {
            try {
                runCatching {
                    ensureConnectedInternal(appCtx, host, port, wifiNetwork, null)
                    execShellInternal("input keyevent $keyCode")
                }.onFailure {
                    closeInternal()
                }
            } finally {
                pendingKeyCount.decrementAndGet()
            }
        }
    }

    fun sendNormalizedSwipeAsync(
        context: Context,
        host: String,
        port: Int,
        wifiNetwork: Network?,
        nx1: Float,
        ny1: Float,
        nx2: Float,
        ny2: Float,
        durationMs: Long
    ) {
        val appCtx = context.applicationContext
        ioExecutor.execute {
            runCatching {
                ensureConnectedInternal(appCtx, host, port, wifiNetwork, null)
                val (w, h) = resolveTvResolutionInternal()
                val x1 = (nx1.coerceIn(0.03f, 0.97f) * w).toInt()
                val y1 = (ny1.coerceIn(0.03f, 0.97f) * h).toInt()
                val x2 = (nx2.coerceIn(0.03f, 0.97f) * w).toInt()
                val y2 = (ny2.coerceIn(0.03f, 0.97f) * h).toInt()
                val dur = durationMs.coerceIn(60L, 800L)
                execShellInternal("input swipe $x1 $y1 $x2 $y2 $dur")
            }.onFailure {
                closeInternal()
            }
        }
    }

    fun disconnect() {
        ioExecutor.execute { closeInternal() }
    }

    @Synchronized
    private fun resolveTvResolutionInternal(): Pair<Int, Int> {
        cachedScreenSize?.let { return it }
        val out = runCatching { execShellInternal("wm size") }.getOrDefault("")
        val regex = Regex("""(\d{3,5})x(\d{3,5})""")
        val m = regex.findAll(out).lastOrNull()
        val pair = if (m != null) {
            val w = m.groupValues[1].toIntOrNull() ?: 1920
            val h = m.groupValues[2].toIntOrNull() ?: 1080
            w to h
        } else {
            1920 to 1080
        }
        cachedScreenSize = pair
        return pair
    }

    @Synchronized
    private fun ensureConnectedInternal(
        context: Context,
        host: String,
        port: Int,
        wifiNetwork: Network?,
        onWaitingAuthPrompt: (() -> Unit)?
    ) {
        val target = "$host:$port"
        if (isConnected && connectedEndpoint == target) return
        closeInternal()

        val keyPair = loadOrGenerateRsaKeyPair(context)
        val socket = Socket()
        try {
            runCatching { wifiNetwork?.bindSocket(socket) }
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), 3200)
            socket.soTimeout = 6000

            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val banner = "host::frost_companion\u0000".toByteArray(Charsets.UTF_8)
            writePacket(output, A_CNXN, ADB_VERSION, MAX_PAYLOAD, banner)

            var sentSignature = false
            while (true) {
                val pkt = readPacket(input)
                when (pkt.command) {
                    A_CNXN -> {
                        socket.soTimeout = 8000
                        activeSocket = socket
                        activeIn = input
                        activeOut = output
                        connectedEndpoint = target
                        cachedScreenSize = null
                        return
                    }
                    A_AUTH -> {
                        if (pkt.arg0 == ADB_AUTH_TOKEN) {
                            if (!sentSignature) {
                                sentSignature = true
                                val sig = signAdbToken(keyPair.private as RSAPrivateKey, pkt.payload)
                                writePacket(output, A_AUTH, ADB_AUTH_SIGNATURE, 0, sig)
                            } else {
                                onWaitingAuthPrompt?.invoke()
                                socket.soTimeout = 45_000
                                val pubKeyStruct = encodeAndroidRsaPublicKey(keyPair.public as RSAPublicKey)
                                val b64 = Base64.encodeToString(pubKeyStruct, Base64.NO_WRAP)
                                val pubPayload = "$b64 frost@companion\u0000".toByteArray(Charsets.UTF_8)
                                writePacket(output, A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, pubPayload)
                            }
                        } else {
                            throw IllegalStateException("未知的 ADB 认证类型: ${pkt.arg0}")
                        }
                    }
                    else -> throw IllegalStateException("意外的 ADB 握手响应: 0x${pkt.command.toString(16)}")
                }
            }
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }

    @Synchronized
    private fun execShellInternal(command: String): String {
        val input = activeIn ?: throw IllegalStateException("ADB 未连接")
        val output = activeOut ?: throw IllegalStateException("ADB 未连接")

        val localId = localStreamSeq.incrementAndGet()
        val openData = "shell:$command\u0000".toByteArray(Charsets.UTF_8)
        writePacket(output, A_OPEN, localId, 0, openData)

        var remoteId = 0
        val sb = StringBuilder()

        while (true) {
            val pkt = readPacket(input)
            when (pkt.command) {
                A_OKAY -> {
                    if (pkt.arg1 == localId) {
                        remoteId = pkt.arg0
                    }
                }
                A_WRTE -> {
                    if (pkt.arg1 == localId) {
                        if (remoteId == 0) remoteId = pkt.arg0
                        sb.append(String(pkt.payload, Charsets.UTF_8))
                        writePacket(output, A_OKAY, localId, remoteId, ByteArray(0))
                    }
                }
                A_CLSE -> {
                    if (pkt.arg1 == localId || pkt.arg1 == 0) {
                        if (remoteId != 0) {
                            runCatching { writePacket(output, A_CLSE, localId, remoteId, ByteArray(0)) }
                        }
                        break
                    }
                }
            }
        }
        return sb.toString()
    }

    @Synchronized
    private fun closeInternal() {
        connectedEndpoint = null
        cachedScreenSize = null
        runCatching { activeSocket?.close() }
        activeSocket = null
        activeIn = null
        activeOut = null
    }

    private fun writePacket(out: OutputStream, command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        var checksum = 0
        for (b in payload) {
            checksum += (b.toInt() and 0xFF)
        }
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(command)
            putInt(arg0)
            putInt(arg1)
            putInt(payload.size)
            putInt(checksum)
            putInt(command.inv())
        }.array()
        out.write(header)
        if (payload.isNotEmpty()) {
            out.write(payload)
        }
        out.flush()
    }

    private fun readPacket(input: DataInputStream): AdbPacket {
        val headerBytes = ByteArray(24)
        input.readFully(headerBytes)
        val hdr = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = hdr.int
        val arg0 = hdr.int
        val arg1 = hdr.int
        val len = hdr.int
        hdr.int // checksum
        hdr.int // magic

        if (len < 0 || len > 4 * 1024 * 1024) {
            throw IllegalStateException("非法 ADB 数据包长度: $len")
        }
        val data = if (len > 0) {
            ByteArray(len).also { input.readFully(it) }
        } else {
            ByteArray(0)
        }
        return AdbPacket(cmd, arg0, arg1, data)
    }

    private fun signAdbToken(privateKey: RSAPrivateKey, token: ByteArray): ByteArray {
        val digestInfo = ByteArray(SHA1_DIGEST_INFO_PREFIX.size + token.size)
        System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, digestInfo, 0, SHA1_DIGEST_INFO_PREFIX.size)
        System.arraycopy(token, 0, digestInfo, SHA1_DIGEST_INFO_PREFIX.size, token.size)

        return runCatching {
            val sig = Signature.getInstance("NONEwithRSA")
            sig.initSign(privateKey)
            sig.update(digestInfo)
            sig.sign()
        }.getOrElse {
            val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            cipher.init(Cipher.ENCRYPT_MODE, privateKey)
            cipher.doFinal(digestInfo)
        }
    }

    /**
     * 编码 Android libcrypto_utils 标准 524 字节 RSAPublicKey 小端结构
     */
    private fun encodeAndroidRsaPublicKey(pub: RSAPublicKey): ByteArray {
        val n = pub.modulus
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0 = n.mod(r32)
        val n0inv = r32.subtract(n0.modInverse(r32)).toLong().toInt()
        val rr = BigInteger.ONE.shiftLeft(4096).mod(n)

        return ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(64) // 2048 bits / 32 bits
            putInt(n0inv)
            put(bigIntToLittleEndian256(n))
            put(bigIntToLittleEndian256(rr))
            putInt(pub.publicExponent.toInt())
        }.array()
    }

    private fun bigIntToLittleEndian256(v: BigInteger): ByteArray {
        val be = v.toByteArray()
        val le = ByteArray(256)
        var src = be.size - 1
        var dst = 0
        while (src >= 0 && dst < 256) {
            le[dst++] = be[src--]
        }
        return le
    }

    private fun loadOrGenerateRsaKeyPair(context: Context): KeyPair {
        val privFile = File(context.filesDir, "frost_adb_rsa.pk8")
        val pubFile = File(context.filesDir, "frost_adb_rsa.pub")
        if (privFile.exists() && pubFile.exists()) {
            runCatching {
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                val pub = kf.generatePublic(X509EncodedKeySpec(pubFile.readBytes()))
                return KeyPair(pub, priv)
            }
        }
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        return kpg.generateKeyPair().also { kp ->
            runCatching {
                privFile.writeBytes(kp.private.encoded)
                pubFile.writeBytes(kp.public.encoded)
            }
        }
    }

    private fun friendlyError(err: Throwable, host: String, port: Int): String {
        val msg = err.message ?: err.javaClass.simpleName
        return when {
            msg.contains("ECONNREFUSED", ignoreCase = true) ||
                msg.contains("Connection refused", ignoreCase = true) ->
                "连接被拒绝 ($host:$port)：请先在电视「设置 -> 开发者选项 / 账号与安全」中打开【ADB 调试 / 网络调试】"
            msg.contains("timed out", ignoreCase = true) ||
                msg.contains("SocketTimeout", ignoreCase = true) ->
                "连接超时 ($host:$port)：请确认电视 IP 正确，或检查电视屏幕上是否弹出了【允许 USB 调试】授权框未点击确定"
            else -> "ADB 连接异常：$msg"
        }
    }
}
