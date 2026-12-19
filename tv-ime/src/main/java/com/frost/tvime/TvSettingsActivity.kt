package com.frost.tvime

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

class TvSettingsActivity : Activity() {

    private val refreshHandler = Handler(Looper.getMainLooper())
    private lateinit var enableBadge: TextView
    private lateinit var selectBadge: TextView
    private lateinit var a11yBadge: TextView
    private lateinit var adbGuardBadge: TextView
    private lateinit var schemaBadge: TextView
    private lateinit var updateBadge: TextView
    private lateinit var mirrorBadge: TextView
    private lateinit var lanStatusTv: TextView
    private lateinit var lanUrlTv: TextView
    private lateinit var adbHintTv: TextView
    private lateinit var qrImageView: ImageView
    private var lastQrUrl: String? = null
    private var isCheckingUpdate = false
    private var cachedRelease: AppUpdateManager.ReleaseInfo? = null

    private val pollTask = object : Runnable {
        override fun run() {
            refreshUiState()
            refreshHandler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TvLanServer.acquireHost(applicationContext, "settings")
        TvLanServer.pokeWakeup(applicationContext)

        val dp = resources.displayMetrics.density

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0B1017"))
            setPadding((42 * dp).toInt(), (28 * dp).toInt(), (42 * dp).toInt(), (28 * dp).toInt())
        }

        val leftScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.38f).apply {
                marginEnd = (28 * dp).toInt()
            }
        }

        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (12 * dp).toInt())
        }

        val currentVersion = AppUpdateManager.getCurrentVersionName(this)
        val titleTv = TextView(this).apply {
            text = "白霜 TV 双模输入法  v$currentVersion"
            textSize = 22f
            setTextColor(Color.parseColor("#ECEFF1"))
        }
        val subTitleTv = TextView(this).apply {
            text = "白霜 14/26 键盲打 · 手机自动弹窗 · 大屏滑动遥控 · 无障碍与 ADB 防掉线守护"
            textSize = 12.5f
            setTextColor(Color.parseColor("#78909C"))
            setPadding(0, (5 * dp).toInt(), 0, (14 * dp).toInt())
        }

        leftCol.addView(titleTv)
        leftCol.addView(subTitleTv)

        val (enableCard, badge1) = createSettingCard(
            title = "1. 在系统设置中勾选启用",
            subtitle = "首次安装需开启「白霜TV双模输入法」（已授 ADB 权限则点击直接激活）"
        ) {
            if (TvPrivilegeHelper.hasWriteSecureSettings(this)) {
                val ok = TvPrivilegeHelper.enableAndSelectImeWithSecureSettings(this)
                Toast.makeText(
                    this,
                    if (ok) "已通过 ADB 权限自动启用并设为默认输入法" else "自动启用失败，跳转系统设置",
                    Toast.LENGTH_SHORT
                ).show()
                if (ok) {
                    refreshUiState()
                    return@createSettingCard
                }
            }
            openImeEnableSettings()
        }
        enableBadge = badge1
        leftCol.addView(enableCard)

        val (selectCard, badge2) = createSettingCard(
            title = "2. 切换为当前默认输入法",
            subtitle = "弹出系统输入法选择器并设为默认（已授 ADB 权限可免弹窗直设）"
        ) {
            if (TvPrivilegeHelper.hasWriteSecureSettings(this)) {
                if (TvPrivilegeHelper.enableAndSelectImeWithSecureSettings(this)) {
                    Toast.makeText(this, "已一键锁定为系统默认输入法", Toast.LENGTH_SHORT).show()
                    refreshUiState()
                    return@createSettingCard
                }
            }
            if (!TvPrivilegeHelper.isImeEnabled(this)) {
                Toast.makeText(this, "请先完成第 1 步启用输入法", Toast.LENGTH_SHORT).show()
                openImeEnableSettings()
            } else {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showInputMethodPicker()
            }
        }
        selectBadge = badge2
        leftCol.addView(selectCard)

        val (a11yCard, badgeA11y) = createSettingCard(
            title = "3. 开启无障碍增强服务（推荐）",
            subtitle = "长效保活不断连 · 解锁手机触控板全局滑动、主页/返回键与非标搜索框直填"
        ) { handleAccessibilityCardClick() }
        a11yBadge = badgeA11y
        leftCol.addView(a11yCard)

        val (adbCard, badgeAdb) = createSettingCard(
            title = "4. ADB 权限防重置守护（可选满血）",
            subtitle = "防止电视待机/重启后流氓固件篡改默认输入法 · 支持一键免菜单自激活"
        ) { handleAdbGuardCardClick() }
        adbGuardBadge = badgeAdb
        leftCol.addView(adbCard)

        val (schemaCard, badge3) = createSettingCard(
            title = "5. 默认遥控器拼音布局",
            subtitle = "按确认键在「白霜 14 键并键」与「白霜 26 键全拼」间切换"
        ) {
            val prefs = getSharedPreferences("frost_tv_prefs", MODE_PRIVATE)
            val next = !prefs.getBoolean("prefer_14key", true)
            prefs.edit().putBoolean("prefer_14key", next).apply()
            TvImeService.activeInstance?.reloadPreferredSchema()
            refreshUiState()
        }
        schemaBadge = badge3
        leftCol.addView(schemaCard)

        val testInput = EditText(this).apply {
            hint = "6. 移至此处按确认键：现场测试遥控器打字与手机自动弹窗..."
            setHintTextColor(Color.parseColor("#8090A4AE"))
            setTextColor(Color.parseColor("#ECEFF1"))
            textSize = 15f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding((18 * dp).toInt(), (13 * dp).toInt(), (18 * dp).toInt(), (13 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (10 * dp).toInt() }
            background = buildCardDrawable(focused = false)
            onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                v.background = buildCardDrawable(hasFocus)
                v.animate().scaleX(if (hasFocus) 1.02f else 1f)
                    .scaleY(if (hasFocus) 1.02f else 1f).setDuration(120).start()
            }
        }
        leftCol.addView(testInput)

        val (updateCard, badge4) = createSettingCard(
            title = "7. 检查应用更新",
            subtitle = "当前版本 v$currentVersion · 支持国内加速镜像自动切换与一键安装"
        ) { triggerUpdateCheck(silent = false) }
        updateBadge = badge4
        updateBadge(updateBadge, "检查更新", true)
        leftCol.addView(updateCard)

        val (mirrorCard, badgeMirror) = createSettingCard(
            title = "8. 更新加速镜像设置",
            subtitle = "国内直连 GitHub 超时时，可切换内置镜像或自定义代理前缀"
        ) {
            AppUpdateManager.showMirrorConfigDialog(this) {
                cachedRelease = null
                refreshUiState()
            }
        }
        mirrorBadge = badgeMirror
        leftCol.addView(mirrorCard)

        val (githubCard, badge5) = createSettingCard(
            title = "9. GitHub 主页与 Releases 下载",
            subtitle = AppUpdateManager.RELEASES_URL
        ) { showGitHubQrDialog("GitHub 开源主页与 Releases", AppUpdateManager.RELEASES_URL) }
        updateBadge(badge5, "扫码 / 打开", true)
        leftCol.addView(githubCard)

        adbHintTv = TextView(this).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#607D8B"))
            setPadding((4 * dp).toInt(), (4 * dp).toInt(), 0, 0)
            text = "提示：手机打开「白霜TV输入伴侣 -> 无线 ADB 增强」输入本机 IP，可免电脑一键完成激活与防篡改授权。"
        }
        leftCol.addView(adbHintTv)
        leftScroll.addView(leftCol)

        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.82f)
            setPadding((22 * dp).toInt(), (24 * dp).toInt(), (22 * dp).toInt(), (24 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 22 * dp
                setColor(Color.parseColor("#141C27"))
                setStroke((1 * dp).toInt(), Color.parseColor("#24FFFFFF"))
            }
        }

        qrImageView = ImageView(this).apply {
            val size = (172 * dp).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size)
        }

        lanStatusTv = TextView(this).apply {
            textSize = 14.5f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#81D4FA"))
            setPadding(0, (14 * dp).toInt(), 0, (6 * dp).toInt())
        }

        lanUrlTv = TextView(this).apply {
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#90A4AE"))
        }

        rightCol.addView(qrImageView)
        rightCol.addView(lanStatusTv)
        rightCol.addView(lanUrlTv)

        root.addView(leftScroll)
        root.addView(rightCol)
        setContentView(root)

        enableCard.requestFocus()
        triggerUpdateCheck(silent = true)
    }

    private fun handleAccessibilityCardClick() {
        if (TvPrivilegeHelper.isAccessibilityEnabled(this)) {
            openAccessibilitySettings(showAlreadyOnToast = true)
            return
        }
        if (TvPrivilegeHelper.hasWriteSecureSettings(this)) {
            val ok = TvPrivilegeHelper.enableAccessibilityWithSecureSettings(this)
            if (ok) {
                Toast.makeText(this, "已通过 ADB 权限一键开启无障碍增强服务！", Toast.LENGTH_SHORT).show()
                refreshUiState()
                return
            }
        }
        openAccessibilitySettings(showAlreadyOnToast = false)
    }

    private fun openAccessibilitySettings(showAlreadyOnToast: Boolean) {
        val ok = runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.isSuccess
        if (ok) {
            val tip = if (showAlreadyOnToast) {
                "无障碍增强运行中，可在系统无障碍列表中查看"
            } else {
                "请在无障碍列表中找到「白霜TV遥控与防断连增强」并开启"
            }
            Toast.makeText(this, tip, Toast.LENGTH_LONG).show()
        } else {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("当前电视隐藏了无障碍菜单")
                .setMessage(
                    "精简版电视固件隐藏了系统无障碍设置入口。\n\n" +
                        "最简开启方式：\n" +
                        "打开手机端「白霜TV输入伴侣」-> 点击「无线 ADB 增强与一键激活」，输入电视 IP（${TvLanServer.resolveLanIpv4() ?: "局域网IP"}）即可免电脑一键开启！"
                )
                .setPositiveButton("知道了", null)
                .show()
        }
    }

    private fun handleAdbGuardCardClick() {
        val ip = TvLanServer.resolveLanIpv4() ?: "<电视局域网IP>"
        val hasPerm = TvPrivilegeHelper.hasWriteSecureSettings(this)
        if (hasPerm) {
            val curGuard = TvPrivilegeHelper.isAutoGuardEnabled(this)
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("ADB 安全设置权限已就绪")
                .setMessage(
                    "当前防篡改自动守护：${if (curGuard) "已开启（推荐）" else "已暂停"}\n\n" +
                        "开启后，每次电视断电重启、待机亮屏或被流氓系统改回自带输入法时，白霜都会自动恢复为默认输入法。"
                )
                .setPositiveButton(if (curGuard) "立即一键全激活修复" else "开启防篡改守护") { _, _ ->
                    TvPrivilegeHelper.setAutoGuardEnabled(this, true)
                    TvPrivilegeHelper.enableAndSelectImeWithSecureSettings(this)
                    TvPrivilegeHelper.enableAccessibilityWithSecureSettings(this)
                    refreshUiState()
                    Toast.makeText(this, "已锁定默认输入法并开启无障碍增强", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton(if (curGuard) "暂停自动守护" else "仅激活一次") { _, _ ->
                    TvPrivilegeHelper.setAutoGuardEnabled(this, !curGuard)
                    if (!curGuard) TvPrivilegeHelper.enableAndSelectImeWithSecureSettings(this)
                    refreshUiState()
                }
                .setNegativeButton("关闭", null)
                .show()
        } else {
            val grantCmd = "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("开启 ADB 防重置守护权限（一次授权永久生效）")
                .setMessage(
                    "授予 WRITE_SECURE_SETTINGS 后（电视断电重启不会掉权限）：\n" +
                        "• 彻底防止电视待机/重启后默认输入法变回自带键盘\n" +
                        "• 免进系统隐藏菜单，一键自动开启输入法与无障碍服务\n\n" +
                        "【方式一：用手机伴侣免电脑一键授权（推荐）】\n" +
                        "1. 在电视系统设置中开启「ADB 调试 / 网络调试」\n" +
                        "2. 打开手机伴侣 App -> 点击「无线 ADB 增强与一键激活」-> 输入 $ip 一键完成！\n\n" +
                        "【方式二：电脑命令行授权】\n" +
                        "adb connect $ip:5555\n$grantCmd"
                )
                .setPositiveButton("刷新检测状态") { _, _ -> refreshUiState() }
                .setNegativeButton("关闭", null)
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        TvPrivilegeHelper.enforceDefaultImeIfPermitted(this)
        TvLanServer.pokeWakeup(applicationContext)
        refreshUiState()
        refreshHandler.postDelayed(pollTask, 2000)
        AppUpdateManager.resumePendingInstallIfPermitted(this)
    }

    private fun triggerUpdateCheck(silent: Boolean) {
        if (!silent) {
            cachedRelease?.let { release ->
                AppUpdateManager.showUpdateDialog(this, release, AppUpdateManager.getCurrentVersionName(this))
                return
            }
        }
        if (isCheckingUpdate) {
            if (!silent) Toast.makeText(this, "正在检查更新，请稍候...", Toast.LENGTH_SHORT).show()
            return
        }
        isCheckingUpdate = true
        if (!silent) {
            updateBadge(updateBadge, "检查中...", true)
        }
        AppUpdateManager.checkForUpdate(this) { result ->
            isCheckingUpdate = false
            if (isFinishing || isDestroyed) return@checkForUpdate
            when (result) {
                is AppUpdateManager.CheckResult.UpdateAvailable -> {
                    cachedRelease = result.release
                    updateBadge(updateBadge, "发现 ${result.release.tagName}", false)
                    if (!silent) {
                        AppUpdateManager.showUpdateDialog(this, result.release, result.currentVersion) { url ->
                            showGitHubQrDialog("GitHub Release ${result.release.tagName}", url)
                        }
                    }
                }
                is AppUpdateManager.CheckResult.UpToDate -> {
                    cachedRelease = null
                    updateBadge(updateBadge, "已是最新", true)
                    if (!silent) {
                        Toast.makeText(this, "当前已是最新版本（v${result.currentVersion}）", Toast.LENGTH_SHORT).show()
                    }
                }
                is AppUpdateManager.CheckResult.Error -> {
                    if (!silent) {
                        updateBadge(updateBadge, "检查失败", false)
                        AppUpdateManager.showCheckErrorDialog(
                            activity = this,
                            errorMessage = result.message,
                            onRetryAfterMirrorChange = {
                                cachedRelease = null
                                refreshUiState()
                                triggerUpdateCheck(silent = false)
                            },
                            onOpenReleases = { url ->
                                showGitHubQrDialog("GitHub Releases 下载页", url)
                            }
                        )
                    }
                }
            }
        }
    }

    private fun showGitHubQrDialog(title: String, targetUrl: String) {
        val dp = resources.displayMetrics.density
        val matrix = runCatching {
            val hints = mapOf(
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
                EncodeHintType.MARGIN to 0
            )
            QRCodeWriter().encode(targetUrl, BarcodeFormat.QR_CODE, 0, 0, hints)
        }.getOrNull()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding((22 * dp).toInt(), (20 * dp).toInt(), (22 * dp).toInt(), (10 * dp).toInt())
        }
        val qrSize = (180 * dp).toInt()
        box.addView(ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(qrSize, qrSize)
            setImageDrawable(VectorQrDrawable(matrix))
        })
        box.addView(TextView(this).apply {
            text = "手机扫码打开或直接在电视浏览器访问：\n$targetUrl"
            textSize = 13.5f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#CFD8DC"))
            setPadding(0, (14 * dp).toInt(), 0, 0)
        })

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("打开 Releases 页") { _, _ ->
                AppUpdateManager.openUrlInBrowser(this, targetUrl)
            }
            .setNeutralButton("打开项目主页") { _, _ ->
                AppUpdateManager.openUrlInBrowser(this, AppUpdateManager.REPO_URL)
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    override fun onPause() {
        refreshHandler.removeCallbacks(pollTask)
        super.onPause()
    }

    override fun onDestroy() {
        TvLanServer.releaseHost("settings")
        super.onDestroy()
    }

    private fun openImeEnableSettings() {
        val ok = runCatching {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }.isSuccess
        if (!ok) {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            Toast.makeText(this, "当前电视系统隐藏了输入法设置页，建议用手机伴侣「无线 ADB 增强」一键激活", Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshUiState() {
        val enabled = TvPrivilegeHelper.isImeEnabled(this)
        val selected = TvPrivilegeHelper.isImeSelected(this)
        val a11yOn = TvPrivilegeHelper.isAccessibilityEnabled(this)
        val hasSecure = TvPrivilegeHelper.hasWriteSecureSettings(this)
        val guardOn = TvPrivilegeHelper.isAutoGuardEnabled(this)
        val use14Key = getSharedPreferences("frost_tv_prefs", MODE_PRIVATE)
            .getBoolean("prefer_14key", true)

        updateBadge(enableBadge, if (enabled) "已启用" else if (hasSecure) "一键启用" else "去开启", enabled)
        updateBadge(selectBadge, if (selected) "当前默认" else if (hasSecure) "一键设为默认" else "点击切换", selected)
        updateBadge(
            a11yBadge,
            when {
                a11yOn -> "运行中"
                hasSecure -> "一键开启"
                else -> "去开启"
            },
            a11yOn
        )
        updateBadge(
            adbGuardBadge,
            when {
                hasSecure && guardOn -> "已授权 · 守护中"
                hasSecure -> "已授权（守护关）"
                else -> "未授权 · 查看"
            },
            hasSecure && guardOn
        )
        updateBadge(schemaBadge, if (use14Key) "白霜 14 键" else "白霜 26 键", true)
        updateBadge(mirrorBadge, AppUpdateManager.getMirrorDisplayName(this), true)

        val ip = TvLanServer.resolveLanIpv4()
        val server = TvLanServer.activeInstance
        val clients = server?.getConnectedClientCount() ?: 0

        if (ip == null) {
            lanStatusTv.text = "未检测到局域网连接"
            lanUrlTv.text = "请将电视连接至家庭 Wi-Fi 或有线网络"
            updateQrCode(null)
        } else {
            val pairToken = TvLanServer.getOrCreatePairingToken(this)
            val webUrl = "http://$ip:${TvLanServer.HTTP_PORT}/?token=$pairToken"
            updateQrCode(webUrl)
            lanStatusTv.text = when {
                clients > 0 -> "联动已连接 ($clients 台手机) · IP $ip"
                !selected && !a11yOn -> "本机 IP：$ip（设为默认或开启无障碍后后台常驻）"
                else -> "联动待命中 ($ip) · 手机自动发现就绪"
            }
            lanUrlTv.text = "安全配对码：$pairToken\n扫码网页遥控：http://$ip:${TvLanServer.HTTP_PORT}\n自动发现：UDP ${TvLanServer.UDP_PORT} + mDNS / WS ${TvLanServer.WS_PORT}"
        }
    }

    private fun createSettingCard(
        title: String,
        subtitle: String,
        onClick: () -> Unit
    ): Pair<LinearLayout, TextView> {
        val dp = resources.displayMetrics.density
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (12 * dp).toInt())
            background = buildCardDrawable(focused = false)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (10 * dp).toInt() }

            onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                v.background = buildCardDrawable(hasFocus)
                v.animate().scaleX(if (hasFocus) 1.02f else 1f)
                    .scaleY(if (hasFocus) 1.02f else 1f).setDuration(120).start()
            }
            setOnClickListener { onClick() }
        }

        val textWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textWrap.addView(TextView(this).apply {
            text = title
            textSize = 15.5f
            setTextColor(Color.parseColor("#ECEFF1"))
        })
        textWrap.addView(TextView(this).apply {
            text = subtitle
            textSize = 12f
            setTextColor(Color.parseColor("#90A4AE"))
            setPadding(0, (3 * dp).toInt(), 0, 0)
        })

        val badge = TextView(this).apply {
            textSize = 12.5f
            setPadding((11 * dp).toInt(), (5 * dp).toInt(), (11 * dp).toInt(), (5 * dp).toInt())
        }

        card.addView(textWrap)
        card.addView(badge)
        return card to badge
    }

    private fun updateBadge(badge: TextView, label: String, active: Boolean) {
        val dp = resources.displayMetrics.density
        badge.text = label
        badge.setTextColor(Color.parseColor(if (active) "#80DEEA" else "#FFCC80"))
        badge.background = GradientDrawable().apply {
            cornerRadius = 12 * dp
            setColor(Color.parseColor(if (active) "#2426C6DA" else "#29FFA726"))
        }
    }

    private fun buildCardDrawable(focused: Boolean): GradientDrawable {
        val dp = resources.displayMetrics.density
        return GradientDrawable().apply {
            cornerRadius = 16 * dp
            setColor(Color.parseColor(if (focused) "#24354A" else "#151D28"))
            setStroke(
                (if (focused) 2f * dp else 1f * dp).toInt(),
                Color.parseColor(if (focused) "#CC81D4FA" else "#1FFFFFFF")
            )
        }
    }

    private fun updateQrCode(url: String?) {
        if (url == lastQrUrl && qrImageView.drawable != null) return
        lastQrUrl = url
        val matrix = if (url == null) null else runCatching {
            val hints = mapOf(
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
                EncodeHintType.MARGIN to 0
            )
            QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 0, 0, hints)
        }.getOrNull()
        qrImageView.setImageDrawable(VectorQrDrawable(matrix))
    }

    private class VectorQrDrawable(private val matrix: BitMatrix?) : Drawable() {
        private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F5FFFFFF") }
        private val darkPaint = Paint().apply { isAntiAlias = false; color = Color.parseColor("#10141A") }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val size = b.width().coerceAtMost(b.height()).toFloat()
            canvas.drawRoundRect(0f, 0f, size, size, size * 0.09f, size * 0.09f, cardPaint)
            val m = matrix ?: return
            val total = m.width + 4
            val cell = size / total
            val start = cell * 2f
            for (y in 0 until m.width) {
                val py = start + y * cell
                for (x in 0 until m.width) {
                    if (m.get(x, y)) {
                        val px = start + x * cell
                        canvas.drawRect(px, py, px + cell + 0.4f, py + cell + 0.4f, darkPaint)
                    }
                }
            }
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
