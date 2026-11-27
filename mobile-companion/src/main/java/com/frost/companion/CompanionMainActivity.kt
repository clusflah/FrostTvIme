package com.frost.companion

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class CompanionMainActivity : Activity() {

    private lateinit var statusTv: TextView
    private lateinit var updateBtn: Button
    private lateinit var mirrorBtn: Button
    private var isCheckingUpdate = false
    private var cachedRelease: AppUpdateManager.ReleaseInfo? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }

        val startIntent = Intent(this, TvCompanionService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(startIntent)
        else startService(startIntent)

        val dp = resources.displayMetrics.density
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F131A"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22 * dp).toInt(), (48 * dp).toInt(), (22 * dp).toInt(), (28 * dp).toInt())
        }

        val currentVersion = AppUpdateManager.getCurrentVersionName(this)
        val titleTv = TextView(this).apply {
            text = "白霜 TV 输入伴侣  v$currentVersion"
            textSize = 22f
            setTextColor(Color.parseColor("#ECEFF1"))
        }

        statusTv = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#90A4AE"))
            setPadding(0, (12 * dp).toInt(), 0, (22 * dp).toInt())
        }

        val forceNotifSwitch = Switch(this).apply {
            text = "始终使用横幅通知输入（游戏/观影免打扰）"
            textSize = 15f
            setTextColor(Color.parseColor("#CFD8DC"))
            isChecked = HomeWifiMonitor.isForceNotificationMode(this@CompanionMainActivity)
            setPadding(0, (8 * dp).toInt(), 0, (18 * dp).toInt())
            setOnCheckedChangeListener { _, checked ->
                HomeWifiMonitor.setForceNotificationMode(this@CompanionMainActivity, checked)
            }
        }

        root.addView(titleTv)
        root.addView(statusTv)
        root.addView(forceNotifSwitch)

        root.addView(makeActionBtn("开启悬浮窗权限（未开启则自动用通知栏兜底）") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })

        root.addView(makeActionBtn("添加「TV 遥控输入」到下拉控制中心") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val sbm = getSystemService(StatusBarManager::class.java)
                sbm.requestAddTileService(
                    ComponentName(this, TvInputTileService::class.java),
                    "TV 遥控输入",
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
                Toast.makeText(this, "请下拉控制中心 -> 点击右上角编辑 -> 拖入「TV 遥控输入」", Toast.LENGTH_LONG).show()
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

        root.addView(makeActionBtn("本机测试：弹出主动输入与迷你方向键面板") {
            startActivity(Intent(this, QuickTileInputActivity::class.java))
        })

        root.addView(makeActionBtn("本机测试：弹出横幅 RemoteInput 通知") {
            NotificationInputHelper.showHeadsUpInput(this, "", "测试搜索片名...", EditorInfo.IME_ACTION_SEARCH)
        })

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
        window.decorView.postDelayed({ refreshSummary() }, 200)
        AppUpdateManager.resumePendingInstallIfPermitted(this)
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
        val overlayOk = if (Settings.canDrawOverlays(this)) "已开启（优先弹底部输入条）" else "未开启（自动走通知栏横幅兜底）"
        val wifiRule = TvCompanionService.instance?.getWifiBindingSummary() ?: "服务启动中..."
        val linkState = if (TvCompanionService.instance?.isTvConnected == true) "已连接电视" else "等待电视唤醒"
        statusTv.text = "连接状态：$linkState\n弹窗策略：$overlayOk\n省电策略：$wifiRule"
    }

    private fun makeActionBtn(label: String, onClick: () -> Unit) = Button(this).apply {
        val dp = resources.displayMetrics.density
        text = label
        isAllCaps = false
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor("#E1F5FE"))
        background = GradientDrawable().apply {
            cornerRadius = 14 * dp
            setColor(Color.parseColor("#24303E"))
            setStroke((1 * dp).toInt(), Color.parseColor("#3381D4FA"))
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = (12 * dp).toInt() }
        layoutParams = lp
        setOnClickListener { onClick() }
    }
}
