package com.frost.companion

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class CompanionMainActivity : Activity() {

    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var statusTv: TextView
    private lateinit var a11yBtn: Button
    private lateinit var batteryBtn: Button
    private lateinit var adbBtn: Button
    private lateinit var reconnectBtn: Button
    private lateinit var updateBtn: Button
    private lateinit var mirrorBtn: Button
    private var isCheckingUpdate = false
    private var cachedRelease: AppUpdateManager.ReleaseInfo? = null

    private val pollTask = object : Runnable {
        override fun run() {
            refreshSummary()
            uiHandler.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }

        val startIntent = Intent(this, TvCompanionService::class.java).apply {
            action = TvCompanionService.ACTION_MANUAL_WAKE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(startIntent)
        else startService(startIntent)

        val dp = resources.displayMetrics.density
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F131A"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (44 * dp).toInt(), (20 * dp).toInt(), (28 * dp).toInt())
        }

        val currentVersion = AppUpdateManager.getCurrentVersionName(this)
        val titleTv = TextView(this).apply {
            text = "白霜 TV 输入伴侣  v$currentVersion"
            textSize = 22f
            setTextColor(Color.parseColor("#ECEFF1"))
        }

        statusTv = TextView(this).apply {
            textSize = 13.5f
            setLineSpacing(0f, 1.25f)
            setTextColor(Color.parseColor("#B0BEC5"))
            setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 16 * dp
                setColor(Color.parseColor("#161E29"))
                setStroke((1 * dp).toInt(), Color.parseColor("#24FFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (12 * dp).toInt()
                bottomMargin = (14 * dp).toInt()
            }
        }

        root.addView(titleTv)
        root.addView(statusTv)

        // 核心超大主入口：打开大尺寸可滑动全功能遥控面板
        root.addView(
            makeHeroBtn(
                title = "打开大屏滑动遥控器 & 主动输入",
                subtitle = "全屏手势触控板滑动选片 · 实时打字上屏 · 音量/主页/菜单全按键"
            ) {
                startActivity(Intent(this, RemoteControlActivity::class.java))
            }
        )

        reconnectBtn = makeActionBtn("立即秒扫重连电视 / 手动指定电视 IP") {
            showReconnectAndManualIpDialog()
        }
        root.addView(reconnectBtn)

        // 权限增强区标题
        root.addView(makeSectionLabel("权限增强与长效防掉线"))

        adbBtn = makeActionBtn("无线 ADB 增强 & 免电脑一键激活电视权限", accent = true) {
            showWirelessAdbCenterDialog()
        }
        root.addView(adbBtn)

        a11yBtn = makeActionBtn("开启手机无障碍保活服务（防系统两天冻结断连）") {
            openPhoneAccessibilitySettings()
        }
        root.addView(a11yBtn)

        batteryBtn = makeActionBtn("开启后台省电无限制（忽略电池优化白名单）") {
            requestIgnoreBatteryOptimizations()
        }
        root.addView(batteryBtn)

        root.addView(makeActionBtn("开启悬浮窗权限（未开启则自动用通知栏兜底）") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })

        // 快捷方式与网络策略区
        root.addView(makeSectionLabel("快捷入口与网络省电策略"))

        val forceNotifSwitch = Switch(this).apply {
            text = "始终使用横幅通知输入（游戏/观影免打扰）"
            textSize = 14.5f
            setTextColor(Color.parseColor("#CFD8DC"))
            isChecked = HomeWifiMonitor.isForceNotificationMode(this@CompanionMainActivity)
            setPadding((4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (14 * dp).toInt())
            setOnCheckedChangeListener { _, checked ->
                HomeWifiMonitor.setForceNotificationMode(this@CompanionMainActivity, checked)
            }
        }
        root.addView(forceNotifSwitch)

        root.addView(makeActionBtn("添加「TV 滑动遥控」磁贴到下拉控制中心") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val sbm = getSystemService(StatusBarManager::class.java)
                sbm.requestAddTileService(
                    ComponentName(this, TvInputTileService::class.java),
                    "TV 滑动遥控",
                    Icon.createWithResource(this, R.drawable.ic_qs_tv_input),
                    mainExecutor
                ) { result ->
                    val msg = when (result) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "已添加至控制中心"
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "磁贴已在控制中心内，下拉即可点击"
                        else -> "未添加，也可下拉控制中心点编辑手动拖入"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(this, "请下拉控制中心 -> 点击右上角编辑 -> 拖入「TV 滑动遥控」", Toast.LENGTH_LONG).show()
            }
        })

        root.addView(makeActionBtn("绑定当前 Wi-Fi 为家庭网络（离家零耗电）") {
            val res = TvCompanionService.instance?.bindCurrentHomeWifi()
            Toast.makeText(
                this,
                if (res != null) "已锁定家庭网络：$res" else "请先连接家里的 Wi-Fi 再点击绑定",
                Toast.LENGTH_SHORT
            ).show()
            refreshSummary()
        })

        root.addView(makeActionBtn("解除家庭网络限制（任意 Wi-Fi 均可连接）") {
            TvCompanionService.instance?.clearHomeWifiBinding()
            Toast.makeText(this, "已切换为任意局域网 Wi-Fi 激活", Toast.LENGTH_SHORT).show()
            refreshSummary()
        })

        root.addView(makeActionBtn("本机测试：弹出横幅 RemoteInput 通知") {
            NotificationInputHelper.showHeadsUpInput(this, "", "测试搜索片名...", EditorInfo.IME_ACTION_SEARCH)
        })

        // 更新与关于区
        root.addView(makeSectionLabel("版本更新与开源主页"))

        updateBtn = makeActionBtn("检查应用更新（当前 v$currentVersion）") {
            triggerUpdateCheck(silent = false)
        }
        root.addView(updateBtn)

        mirrorBtn = makeActionBtn("更新加速镜像：${AppUpdateManager.getMirrorDisplayName(this)}") {
            AppUpdateManager.showMirrorConfigDialog(this) {
                cachedRelease = null
                mirrorBtn.text = "更新加速镜像：${AppUpdateManager.getMirrorDisplayName(this)}"
            }
        }
        root.addView(mirrorBtn)

        root.addView(makeActionBtn("打开 GitHub Releases 下载页") {
            AppUpdateManager.openUrlInBrowser(this, AppUpdateManager.RELEASES_URL)
        })

        root.addView(makeActionBtn("GitHub 开源主页（clusflah/FrostTvIme）") {
            AppUpdateManager.openUrlInBrowser(this, AppUpdateManager.REPO_URL)
        })

        scroll.addView(root)
        setContentView(scroll)

        triggerUpdateCheck(silent = true)
    }

    override fun onResume() {
        super.onResume()
        TvCompanionService.instance?.ensureQuickConnect(forceScan = false)
        refreshSummary()
        uiHandler.removeCallbacks(pollTask)
        uiHandler.postDelayed(pollTask, 1500)
        AppUpdateManager.resumePendingInstallIfPermitted(this)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(pollTask)
        super.onPause()
    }

    private fun openPhoneAccessibilitySettings() {
        val ok = runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.isSuccess
        if (ok) {
            Toast.makeText(this, "请在「已下载的应用/服务」中开启【白霜TV伴侣后台防断连保活】", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "无法直接打开无障碍设置，请在系统设置中搜索「无障碍」", Toast.LENGTH_LONG).show()
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        if (CompanionAccessibilityService.isIgnoringBatteryOptimizations(this)) {
            Toast.makeText(this, "已在省电白名单中，后台常驻不受限", Toast.LENGTH_SHORT).show()
            return
        }
        val ok = runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        }.isSuccess
        if (!ok) {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun showReconnectAndManualIpDialog() {
        val dp = resources.displayMetrics.density
        val edit = EditText(this).apply {
            hint = "电视局域网 IP（如 192.168.1.108，留空自动扫描）"
            setText(HomeWifiMonitor.getManualTvIp(this@CompanionMainActivity) ?: (TvCompanionService.instance?.currentTvIp ?: ""))
            setSelection(text.length)
            isSingleLine = true
            setTextColor(Color.parseColor("#ECEFF1"))
            setHintTextColor(Color.parseColor("#8090A4AE"))
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (12 * dp).toInt())
        }
        val tokenEdit = EditText(this).apply {
            hint = "电视安全配对码（见电视端设置页，如 A7K9M2X4）"
            setText(HomeWifiMonitor.getPairingToken(this@CompanionMainActivity))
            setSelection(text.length)
            isSingleLine = true
            setTextColor(Color.parseColor("#ECEFF1"))
            setHintTextColor(Color.parseColor("#8090A4AE"))
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (12 * dp).toInt())
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (8 * dp).toInt(), (18 * dp).toInt(), 0)
            addView(edit)
            addView(tokenEdit)
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("电视安全配对与固定 IP")
            .setMessage("请在下方填写电视端设置页显示的 8 位「安全配对码」（仅需配置一次）；如需指定固定 IP 也可一并填写：")
            .setView(wrap)
            .setPositiveButton("保存并连接") { _, _ ->
                HomeWifiMonitor.setPairingToken(this, tokenEdit.text?.toString())
                val ip = edit.text?.toString()?.trim().orEmpty()
                if (ip.isEmpty()) {
                    HomeWifiMonitor.setManualTvIp(this, null)
                    TvCompanionService.instance?.ensureQuickConnect(forceScan = true)
                    Toast.makeText(this, "已保存配对码，正在自动扫描电视...", Toast.LENGTH_SHORT).show()
                } else {
                    TvCompanionService.instance?.connectToSpecificIp(ip)
                    Toast.makeText(this, "已保存配对码，正在直连 $ip...", Toast.LENGTH_SHORT).show()
                }
                refreshSummary()
            }
            .setNeutralButton("全网段秒扫重连") { _, _ ->
                HomeWifiMonitor.setPairingToken(this, tokenEdit.text?.toString())
                HomeWifiMonitor.setManualTvIp(this, null)
                TvCompanionService.instance?.ensureQuickConnect(forceScan = true)
                Toast.makeText(this, "正在并发扫描局域网寻找电视...", Toast.LENGTH_SHORT).show()
                refreshSummary()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showWirelessAdbCenterDialog() {
        val dp = resources.displayMetrics.density
        val defaultIp = TvCompanionService.instance?.currentTvIp ?: ""
        val defaultPort = HomeWifiMonitor.getAdbPort(this)
        val initialHostPort = if (defaultIp.isNotEmpty()) "$defaultIp:$defaultPort" else ""

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt(), (6 * dp).toInt())
        }

        val guideTv = TextView(this).apply {
            textSize = 13f
            setLineSpacing(0f, 1.2f)
            setTextColor(Color.parseColor("#CFD8DC"))
            text = "需先在电视「设置 -> 开发者选项 / 账号安全」开启【ADB 调试 / 网络调试】。\n" +
                "首次连接时请在电视弹窗上点【允许】（勾选一律允许）。"
        }

        val addrInput = EditText(this).apply {
            hint = "电视 IP:端口（例如 192.168.1.108:5555）"
            setText(initialHostPort)
            setSelection(text.length)
            isSingleLine = true
            textSize = 15f
            setTextColor(Color.parseColor("#ECEFF1"))
            setHintTextColor(Color.parseColor("#8090A4AE"))
            setPadding(0, (14 * dp).toInt(), 0, (10 * dp).toInt())
        }

        val adbRemoteCheck = CheckBox(this).apply {
            text = "开启无线 ADB 遥控增强（支持电源休眠键 & 输入法离线时全局盲控）"
            textSize = 13.5f
            setTextColor(Color.parseColor("#CFD8DC"))
            isChecked = HomeWifiMonitor.isAdbEnhancedEnabled(this@CompanionMainActivity)
            setOnCheckedChangeListener { _, checked ->
                HomeWifiMonitor.setAdbEnhancedEnabled(this@CompanionMainActivity, checked)
                refreshSummary()
            }
        }

        val progressTv = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#81D4FA"))
            setPadding(0, (10 * dp).toInt(), 0, (4 * dp).toInt())
            val clipOk = CompanionAccessibilityService.hasBackgroundClipboardOps(this@CompanionMainActivity)
            text = "手机侧后台静默读剪贴板权限：${if (clipOk) "已授权" else "未授权（点下方按钮可复制授权命令）"}"
        }

        box.addView(guideTv)
        box.addView(addrInput)
        box.addView(adbRemoteCheck)
        box.addView(progressTv)

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("无线 ADB 增强中心")
            .setView(box)
            .setPositiveButton("一键激活电视全部权限", null)
            .setNeutralButton("仅测试 ADB 连接", null)
            .setNegativeButton("复制手机剪贴板ADB命令") { _, _ ->
                val cmd = "adb shell appops set $packageName READ_CLIPBOARD_IN_BACKGROUND allow"
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("adb_cmd", cmd))
                Toast.makeText(this, "已复制命令：$cmd", Toast.LENGTH_LONG).show()
            }
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val parsed = TvAdbClient.parseHostPort(addrInput.text?.toString().orEmpty(), 5555)
                if (parsed == null) {
                    Toast.makeText(this, "请先输入电视局域网 IP", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val (host, port) = parsed
                HomeWifiMonitor.saveLastTvEndpoint(this, host, "45455")
                HomeWifiMonitor.setAdbPort(this, port)
                HomeWifiMonitor.setAdbEnhancedEnabled(this, adbRemoteCheck.isChecked)

                progressTv.setTextColor(Color.parseColor("#FFCC80"))
                progressTv.text = "正在通过无线 ADB 连接 $host:$port..."

                TvAdbClient.oneClickActivateAndGrantTv(
                    context = this,
                    host = host,
                    port = port,
                    wifiNetwork = TvCompanionService.instance?.getActiveWifiNetwork(),
                    onProgress = { stepMsg ->
                        uiHandler.post { progressTv.text = stepMsg }
                    },
                    onResult = { ok, resultMsg ->
                        uiHandler.post {
                            progressTv.setTextColor(Color.parseColor(if (ok) "#80DEEA" else "#FFAB91"))
                            progressTv.text = resultMsg
                            if (ok) {
                                TvCompanionService.instance?.connectToSpecificIp(host)
                            }
                            refreshSummary()
                        }
                    }
                )
            }

            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val parsed = TvAdbClient.parseHostPort(addrInput.text?.toString().orEmpty(), 5555)
                if (parsed == null) {
                    Toast.makeText(this, "请先输入电视局域网 IP", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val (host, port) = parsed
                HomeWifiMonitor.setAdbPort(this, port)
                progressTv.setTextColor(Color.parseColor("#FFCC80"))
                progressTv.text = "正在握手连接 $host:$port..."

                TvAdbClient.testAndConnect(
                    context = this,
                    host = host,
                    port = port,
                    wifiNetwork = TvCompanionService.instance?.getActiveWifiNetwork(),
                    onWaitingAuthPrompt = {
                        uiHandler.post {
                            progressTv.text = "请在电视屏幕上用遥控器点击【允许 USB 调试】..."
                        }
                    },
                    onResult = { ok, msg ->
                        uiHandler.post {
                            progressTv.setTextColor(Color.parseColor(if (ok) "#80DEEA" else "#FFAB91"))
                            progressTv.text = msg
                            refreshSummary()
                        }
                    }
                )
            }
        }
        dialog.show()
    }

    private fun triggerUpdateCheck(silent: Boolean) {
        val currentVersion = AppUpdateManager.getCurrentVersionName(this)
        if (!silent) {
            cachedRelease?.let { release ->
                AppUpdateManager.showUpdateDialog(this, release, currentVersion)
                return
            }
        }
        if (isCheckingUpdate) {
            if (!silent) Toast.makeText(this, "正在检查更新，请稍候...", Toast.LENGTH_SHORT).show()
            return
        }
        isCheckingUpdate = true
        if (!silent) {
            updateBtn.text = "正在检查更新..."
        }
        AppUpdateManager.checkForUpdate(this) { result ->
            isCheckingUpdate = false
            if (isFinishing || isDestroyed) return@checkForUpdate
            when (result) {
                is AppUpdateManager.CheckResult.UpdateAvailable -> {
                    cachedRelease = result.release
                    updateBtn.text = "发现新版本 ${result.release.tagName}（点击立即更新）"
                    if (!silent) {
                        AppUpdateManager.showUpdateDialog(this, result.release, result.currentVersion)
                    }
                }
                is AppUpdateManager.CheckResult.UpToDate -> {
                    cachedRelease = null
                    updateBtn.text = "检查应用更新（当前 v${result.currentVersion} 已是最新）"
                    if (!silent) {
                        Toast.makeText(this, "当前已是最新版本（v${result.currentVersion}）", Toast.LENGTH_SHORT).show()
                    }
                }
                is AppUpdateManager.CheckResult.Error -> {
                    updateBtn.text = "检查应用更新（当前 v$currentVersion）"
                    if (!silent) {
                        AppUpdateManager.showCheckErrorDialog(this, result.message) {
                            cachedRelease = null
                            mirrorBtn.text = "更新加速镜像：${AppUpdateManager.getMirrorDisplayName(this)}"
                            triggerUpdateCheck(silent = false)
                        }
                    }
                }
            }
        }
    }

    private fun refreshSummary() {
        val svc = TvCompanionService.instance
        val connected = svc?.isTvConnected == true
        val scanning = svc?.isScanningLan == true
        val ip = svc?.currentTvIp
        val caps = svc?.tvCapabilities

        val overlayOk = if (Settings.canDrawOverlays(this)) "悬浮输入条优先" else "横幅通知兜底"
        val phoneA11yOn = CompanionAccessibilityService.isEnabled(this)
        val batteryOk = CompanionAccessibilityService.isIgnoringBatteryOptimizations(this)
        val adbOn = HomeWifiMonitor.isAdbEnhancedEnabled(this)
        val adbLive = TvAdbClient.isConnected

        val linkLine = when {
            connected -> "已连接电视 (${ip ?: "局域网"})"
            scanning -> "正在并发扫描当前 Wi-Fi 网段寻找电视..."
            !ip.isNullOrEmpty() -> "待命中（上次电视 $ip · 点下方可秒扫重连）"
            else -> "等待发现电视（请确认同处一个家庭网络）"
        }

        val tvCapLine = if (connected && caps != null) {
            val imeStr = if (caps.imeSelected) "默认输入法✓" else "非当前输入法!"
            val a11yStr = if (caps.a11y) "TV无障碍✓" else "TV无障碍未开"
            val secStr = if (caps.secureSettings) "ADB防重置✓" else "未授防重置"
            "$imeStr · $a11yStr · $secStr"
        } else {
            if (adbOn) "无线 ADB 增强已启用${if (adbLive) "（在线）" else ""}" else "连上电视后显示 TV 端权限状态"
        }

        val keepAliveLine = buildString {
            append(if (phoneA11yOn) "无障碍保活✓" else "无障碍未开")
            append(" · ")
            append(if (batteryOk) "省电白名单✓" else "省电受限")
            append(" · ")
            append(overlayOk)
        }

        val wifiRule = svc?.getWifiBindingSummary() ?: "服务启动中..."
        statusTv.text = "连接状态：$linkLine\n电视状态：$tvCapLine\n手机保活：$keepAliveLine\n网络策略：$wifiRule"

        a11yBtn.text = if (phoneA11yOn) {
            "手机无障碍保活服务：已开启（长效防冻结中）"
        } else {
            "开启手机无障碍保活服务（防系统两天冻结断连）"
        }

        batteryBtn.text = if (batteryOk) {
            "后台省电白名单：已加入（不受系统冻结限制）"
        } else {
            "开启后台省电无限制（忽略电池优化白名单）"
        }

        adbBtn.text = if (adbOn) {
            "无线 ADB 增强：已开启 · 点此一键激活电视全部权限"
        } else {
            "无线 ADB 增强 & 免电脑一键激活电视权限"
        }
    }

    private fun makeSectionLabel(title: String) = TextView(this).apply {
        val dp = resources.displayMetrics.density
        text = title
        textSize = 12.5f
        setTextColor(Color.parseColor("#78909C"))
        setPadding((4 * dp).toInt(), (10 * dp).toInt(), 0, (8 * dp).toInt())
    }

    private fun makeHeroBtn(title: String, subtitle: String, onClick: () -> Unit) = LinearLayout(this).apply {
        val dp = resources.displayMetrics.density
        orientation = LinearLayout.VERTICAL
        isClickable = true
        isFocusable = true
        setPadding((18 * dp).toInt(), (16 * dp).toInt(), (18 * dp).toInt(), (16 * dp).toInt())
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.parseColor("#2B445E"), Color.parseColor("#1C2D42"))
        ).apply {
            cornerRadius = 18 * dp
            setStroke((1.3f * dp).toInt(), Color.parseColor("#7781D4FA"))
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = (12 * dp).toInt() }

        addView(TextView(this@CompanionMainActivity).apply {
            text = title
            textSize = 17f
            setTextColor(Color.parseColor("#E1F5FE"))
        })
        addView(TextView(this@CompanionMainActivity).apply {
            text = subtitle
            textSize = 12.5f
            setTextColor(Color.parseColor("#B0BEC5"))
            setPadding(0, (4 * dp).toInt(), 0, 0)
        })
        setOnClickListener { onClick() }
    }

    private fun makeActionBtn(label: String, accent: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        val dp = resources.displayMetrics.density
        text = label
        isAllCaps = false
        textSize = 14.5f
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor(if (accent) "#E1F5FE" else "#CFD8DC"))
        background = GradientDrawable().apply {
            cornerRadius = 14 * dp
            setColor(Color.parseColor(if (accent) "#22364A" else "#1D2633"))
            setStroke((1 * dp).toInt(), Color.parseColor(if (accent) "#5581D4FA" else "#2681D4FA"))
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = (10 * dp).toInt() }
        layoutParams = lp
        setOnClickListener { onClick() }
    }
}
