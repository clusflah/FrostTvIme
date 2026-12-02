package com.frost.companion

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * 手机端大尺寸 · 可滑动全能遥控与实时输入面板
 */
class RemoteControlActivity : Activity() {

    companion object {
        const val EXTRA_AUTO_FOCUS_INPUT = "extra_auto_focus_input"

        @Volatile
        var isForeground: Boolean = false
            private set
    }

    private val handler = Handler(Looper.getMainLooper())

    private lateinit var statusTv: TextView
    private lateinit var styleChip: TextView
    private lateinit var swipeModeChip: TextView
    private lateinit var inputBox: EditText
    private lateinit var sendBtn: TextView
    private lateinit var touchpadView: TouchpadGestureView
    private lateinit var dpadContainer: LinearLayout

    private var useDpadGrid = false
    private var realSwipeMode = false
    private var lastSentHint: String? = null
    private var repeatKeyRunnable: Runnable? = null

    private val statusRefresher = object : Runnable {
        override fun run() {
            val svc = TvCompanionService.instance
            val connected = svc?.isTvConnected == true
            val scanning = svc?.isScanningLan == true
            val ip = svc?.currentTvIp
            val adbOn = HomeWifiMonitor.isAdbEnhancedEnabled(this@RemoteControlActivity)
            val caps = svc?.tvCapabilities

            val badgeSuffix = buildString {
                if (caps?.a11y == true) append(" · 无障碍")
                if (adbOn) append(" · ADB")
            }

            statusTv.text = when {
                connected -> {
                    val sent = lastSentHint
                    if (sent != null) "● 已上屏「$sent」· 滑动选片$badgeSuffix"
                    else "● 已连接 ${ip ?: "电视"}$badgeSuffix"
                }
                scanning -> "◌ 正在扫描局域网寻找电视..."
                adbOn && !ip.isNullOrEmpty() -> "◐ ADB 直连备用 ($ip) · 点此重连输入法"
                else -> "◌ 未连接电视（点此秒扫重连或手动填 IP）"
            }
            statusTv.setTextColor(
                Color.parseColor(
                    when {
                        connected -> "#80DEEA"
                        adbOn && !ip.isNullOrEmpty() -> "#B39DDB"
                        else -> "#FFCC80"
                    }
                )
            )
            handler.postDelayed(this, 900)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransitionAnim()

        useDpadGrid = HomeWifiMonitor.isDpadGridStyle(this)
        realSwipeMode = HomeWifiMonitor.isRealSwipeMode(this)

        val svcIntent = Intent(this, TvCompanionService::class.java).apply {
            action = TvCompanionService.ACTION_MANUAL_WAKE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svcIntent)
        else startService(svcIntent)
        TvCompanionService.instance?.ensureQuickConnect(forceScan = true)
        TvCompanionService.instance?.dismissExistingPrompts()

        val autoFocusInput = intent?.getBooleanExtra(EXTRA_AUTO_FOCUS_INPUT, false) == true

        window.apply {
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.45f)
            setSoftInputMode(
                if (autoFocusInput) {
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                } else {
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                }
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                attributes.blurBehindRadius = 40
            }
        }

        val dp = resources.displayMetrics.density
        val screenH = resources.displayMetrics.heightPixels

        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { finishSilently() }
        }

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 26 * dp
                setColor(Color.parseColor("#EE141A23"))
                setStroke((1 * dp).toInt(), Color.parseColor("#33FFFFFF"))
            }
        }

        // 顶部拖拽指示横条
        val dragPill = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = 3 * dp
                setColor(Color.parseColor("#38FFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams((40 * dp).toInt(), (4 * dp).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (10 * dp).toInt()
            }
        }
        sheet.addView(dragPill)

        // 1. 顶部状态与模式切换行
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, (10 * dp).toInt())
        }

        statusTv = TextView(this).apply {
            textSize = 12.5f
            setPadding((4 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                showQuickConnectOrManualIpDialog()
            }
        }

        swipeModeChip = buildHeaderChip("") {
            realSwipeMode = !realSwipeMode
            HomeWifiMonitor.setRealSwipeMode(this, realSwipeMode)
            touchpadView.realSwipeMode = realSwipeMode
            syncRemoteModeUi()
            val tip = if (realSwipeMode) {
                "已切换为：真实滑屏手势（适合电视刷短视频/滚网页，需开启TV无障碍或ADB）"
            } else {
                "已切换为：方向键连发滑动（最适合选海报/切焦点）"
            }
            Toast.makeText(this, tip, Toast.LENGTH_SHORT).show()
        }

        styleChip = buildHeaderChip("") {
            useDpadGrid = !useDpadGrid
            HomeWifiMonitor.setDpadGridStyle(this, useDpadGrid)
            syncRemoteModeUi()
        }

        val closeChip = buildHeaderChip("✕", marginEndDp = 0) {
            finishSilently()
        }

        headerRow.addView(statusTv)
        headerRow.addView(swipeModeChip)
        headerRow.addView(styleChip)
        headerRow.addView(closeChip)
        sheet.addView(headerRow)

        // 2. 顶部快捷实时输入栏
        val inputBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((12 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 16 * dp
                setColor(Color.parseColor("#1D2634"))
                setStroke((1 * dp).toInt(), Color.parseColor("#2E81D4FA"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (12 * dp).toInt() }
        }

        inputBox = EditText(this).apply {
            hint = "点此打字实时同步电视（如 qyn）..."
            setHintTextColor(Color.parseColor("#8090A4AE"))
            setTextColor(Color.parseColor("#F5ECEFF1"))
            textSize = 15.5f
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val str = s?.toString() ?: ""
                    if (str.isNotEmpty()) lastSentHint = null
                    updateSendBtnLabel()
                    TvCompanionService.instance?.sendPreview(str)
                }
            })

            setOnEditorActionListener { v, _, _ ->
                val text = v.text.toString()
                if (text.isNotEmpty()) {
                    commitTextAndCollapseKeyboard(text, doAction = true)
                } else {
                    hidePhoneKeyboard()
                }
                true
            }
        }

        val pasteChip = buildInputActionBtn("剪贴板", "#E0F2F1", "#22FFFFFF", marginEndDp = 6) {
            sendClipboardQuickly()
        }.apply {
            setOnLongClickListener {
                val raw = ClipboardHelper.readRaw(this@RemoteControlActivity)
                if (raw != null) {
                    inputBox.setText(raw)
                    inputBox.setSelection(raw.length)
                    Toast.makeText(this@RemoteControlActivity, "已填入输入框，检查后点上屏", Toast.LENGTH_SHORT).show()
                }
                true
            }
        }

        sendBtn = buildInputActionBtn("搜索", "#E1F5FE", "#3881D4FA", marginEndDp = 0) {
            val text = inputBox.text?.toString() ?: ""
            if (text.isNotEmpty()) {
                commitTextAndCollapseKeyboard(text, doAction = true)
            } else {
                TvCompanionService.instance?.sendRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER)
            }
        }

        inputBar.addView(inputBox)
        inputBar.addView(pasteChip)
        inputBar.addView(sendBtn)
        sheet.addView(inputBar)

        // 3. 可上下顺滑滚动的大遥控主体（触控板内部已拦截手势，互不干扰）
        val bodyScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val remoteBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val heroHeight = (258 * dp).toInt().coerceAtMost((screenH * 0.36f).toInt())

        touchpadView = TouchpadGestureView(
            context = this,
            onStepKey = { keyCode -> TvCompanionService.instance?.sendRemoteKey(keyCode) },
            onRealSwipe = { nx1, ny1, nx2, ny2, dur ->
                TvCompanionService.instance?.sendRemoteSwipe(nx1, ny1, nx2, ny2, dur)
            },
            onCenterTap = {
                hidePhoneKeyboard()
                TvCompanionService.instance?.sendRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER)
            },
            onTwoFingerBack = {
                TvCompanionService.instance?.sendRemoteKey(KeyEvent.KEYCODE_BACK)
            },
            onLongPressMenu = {
                TvCompanionService.instance?.sendRemoteKey(KeyEvent.KEYCODE_MENU)
            }
        ).apply {
            realSwipeMode = this@RemoteControlActivity.realSwipeMode
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                heroHeight
            ).apply { bottomMargin = (12 * dp).toInt() }
        }

        dpadContainer = buildLargeDpadGrid(heroHeight)

        remoteBody.addView(touchpadView)
        remoteBody.addView(dpadContainer)

        // 第一排：大尺寸高频导航三键（返回 / 主页 / 菜单）
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (10 * dp).toInt() }
        }
        navRow.addView(buildRemoteKeyBtn("◁  返回", KeyEvent.KEYCODE_BACK, heightDp = 54, weight = 1f))
        navRow.addView(buildRemoteKeyBtn("⌂  主页", KeyEvent.KEYCODE_HOME, heightDp = 54, weight = 1f, isAccent = true))
        navRow.addView(buildRemoteKeyBtn("☰  菜单", KeyEvent.KEYCODE_MENU, heightDp = 54, weight = 1f, marginEndDp = 0))
        remoteBody.addView(navRow)

        // 第二排：音量与媒体控制（音量加减支持长按连续调节！）
        val mediaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (10 * dp).toInt() }
        }
        mediaRow.addView(buildRemoteKeyBtn("🔉 音量-", KeyEvent.KEYCODE_VOLUME_DOWN, heightDp = 48, weight = 1f, repeatable = true))
        mediaRow.addView(buildRemoteKeyBtn("🔇 静音", KeyEvent.KEYCODE_VOLUME_MUTE, heightDp = 48, weight = 0.9f))
        mediaRow.addView(buildRemoteKeyBtn("⏯ 播/停", KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, heightDp = 48, weight = 0.95f))
        mediaRow.addView(buildRemoteKeyBtn("🔊 音量+", KeyEvent.KEYCODE_VOLUME_UP, heightDp = 48, weight = 1f, repeatable = true, marginEndDp = 0))
        remoteBody.addView(mediaRow)

        // 第三排：实用辅助工具行（退格 / 仅上屏 / 电视软键盘显隐 / 电视休眠）
        val utilRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        utilRow.addView(buildCustomActionBtn("⌫ 退格", heightDp = 44, weight = 1f) {
            val cur = inputBox.text?.toString() ?: ""
            if (cur.isNotEmpty()) {
                inputBox.text.delete(cur.length - 1, cur.length)
            } else {
                TvCompanionService.instance?.sendRemoteBackspace()
            }
        })
        utilRow.addView(buildCustomActionBtn("仅上屏", heightDp = 44, weight = 1f) {
            val cur = inputBox.text?.toString() ?: ""
            if (cur.isNotEmpty()) {
                commitTextAndCollapseKeyboard(cur, doAction = false)
            } else {
                Toast.makeText(this, "输入框为空，可在上方输入后点此仅上屏不回车", Toast.LENGTH_SHORT).show()
            }
        })
        utilRow.addView(buildCustomActionBtn("⌨ 电视键盘", heightDp = 44, weight = 1.05f) {
            TvCompanionService.instance?.sendToggleTvKeyboard()
        })
        utilRow.addView(buildCustomActionBtn("⏻ 电视休眠", heightDp = 44, weight = 1.05f, marginEndDp = 0) {
            if (!HomeWifiMonitor.isAdbEnhancedEnabled(this)) {
                Toast.makeText(this, "电源键建议在主界面开启「无线 ADB 增强」以获得最佳兼容性", Toast.LENGTH_SHORT).show()
            }
            TvCompanionService.instance?.sendRemoteKey(KeyEvent.KEYCODE_POWER)
        })
        remoteBody.addView(utilRow)

        bodyScroll.addView(remoteBody)
        sheet.addView(bodyScroll)

        val sheetLp = FrameLayout.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.96f).toInt(),
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = (12 * dp).toInt() }

        scrim.addView(sheet, sheetLp)
        setContentView(scrim)

        syncRemoteModeUi()
        updateSendBtnLabel()

        ViewCompat.setOnApplyWindowInsetsListener(scrim) { _, insets ->
            val bottomInset = insets.getInsets(
                WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.systemBars()
            ).bottom
            sheetLp.bottomMargin = bottomInset + (10 * dp).toInt()
            sheet.layoutParams = sheetLp
            insets
        }

        if (autoFocusInput) {
            inputBox.post {
                inputBox.requestFocus()
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(inputBox, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun buildLargeDpadGrid(totalHeightPx: Int): LinearLayout {
        val dp = resources.displayMetrics.density
        val rowH = ((totalHeightPx - (16 * dp).toInt()) / 3).coerceAtLeast((52 * dp).toInt())

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (12 * dp).toInt() }

            val r1 = LinearLayout(this@RemoteControlActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * dp).toInt() }
            }
            r1.addView(buildSpacerCell(1f, marginEndDp = 8))
            r1.addView(buildDpadCell("▲", KeyEvent.KEYCODE_DPAD_UP, rowH, 1.15f, repeatable = true))
            r1.addView(buildSpacerCell(1f, marginEndDp = 0))

            val r2 = LinearLayout(this@RemoteControlActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * dp).toInt() }
            }
            r2.addView(buildDpadCell("◀", KeyEvent.KEYCODE_DPAD_LEFT, rowH, 1f, repeatable = true))
            r2.addView(
                buildDpadCell(
                    label = "确认 OK",
                    keyCode = KeyEvent.KEYCODE_DPAD_CENTER,
                    heightPx = rowH,
                    weight = 1.15f,
                    repeatable = false,
                    isCenterPrimary = true
                )
            )
            r2.addView(buildDpadCell("▶", KeyEvent.KEYCODE_DPAD_RIGHT, rowH, 1f, repeatable = true, marginEndDp = 0))

            val r3 = LinearLayout(this@RemoteControlActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            r3.addView(buildSpacerCell(1f, marginEndDp = 8))
            r3.addView(buildDpadCell("▼", KeyEvent.KEYCODE_DPAD_DOWN, rowH, 1.15f, repeatable = true))
            r3.addView(buildSpacerCell(1f, marginEndDp = 0))

            addView(r1)
            addView(r2)
            addView(r3)
        }
    }

    private fun buildSpacerCell(weight: Float, marginEndDp: Int): View {
        val dp = resources.displayMetrics.density
        return View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, weight).apply {
                marginEnd = (marginEndDp * dp).toInt()
            }
        }
    }

    private fun buildDpadCell(
        label: String,
        keyCode: Int,
        heightPx: Int,
        weight: Float,
        repeatable: Boolean,
        isCenterPrimary: Boolean = false,
        marginEndDp: Int = 8
    ): TextView {
        val dp = resources.displayMetrics.density
        val normalBg = GradientDrawable().apply {
            cornerRadius = 18 * dp
            setColor(Color.parseColor(if (isCenterPrimary) "#2E81D4FA" else "#1D2634"))
            setStroke(
                (1 * dp).toInt(),
                Color.parseColor(if (isCenterPrimary) "#6681D4FA" else "#24FFFFFF")
            )
        }
        val pressedBg = GradientDrawable().apply {
            cornerRadius = 18 * dp
            setColor(Color.parseColor(if (isCenterPrimary) "#5281D4FA" else "#38FFFFFF"))
        }

        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = if (isCenterPrimary) 16f else 19f
            setTextColor(Color.parseColor(if (isCenterPrimary) "#E1F5FE" else "#ECEFF1"))
            background = normalBg
            layoutParams = LinearLayout.LayoutParams(0, heightPx, weight).apply {
                marginEnd = (marginEndDp * dp).toInt()
            }
            attachKeyTouchBehavior(this, normalBg, pressedBg, keyCode, repeatable)
        }
    }

    private fun buildRemoteKeyBtn(
        label: String,
        keyCode: Int,
        heightDp: Int,
        weight: Float,
        repeatable: Boolean = false,
        isAccent: Boolean = false,
        marginEndDp: Int = 8
    ): TextView {
        val dp = resources.displayMetrics.density
        val normalBg = GradientDrawable().apply {
            cornerRadius = 15 * dp
            setColor(Color.parseColor(if (isAccent) "#2681D4FA" else "#1B2330"))
            setStroke((1 * dp).toInt(), Color.parseColor(if (isAccent) "#4D81D4FA" else "#20FFFFFF"))
        }
        val pressedBg = GradientDrawable().apply {
            cornerRadius = 15 * dp
            setColor(Color.parseColor(if (isAccent) "#4881D4FA" else "#36FFFFFF"))
        }
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 14f
            setTextColor(Color.parseColor(if (isAccent) "#E1F5FE" else "#ECEFF1"))
            background = normalBg
            layoutParams = LinearLayout.LayoutParams(0, (heightDp * dp).toInt(), weight).apply {
                marginEnd = (marginEndDp * dp).toInt()
            }
            attachKeyTouchBehavior(this, normalBg, pressedBg, keyCode, repeatable)
        }
    }

    private fun buildCustomActionBtn(
        label: String,
        heightDp: Int,
        weight: Float,
        marginEndDp: Int = 8,
        onClick: () -> Unit
    ): TextView {
        val dp = resources.displayMetrics.density
        val normalBg = GradientDrawable().apply {
            cornerRadius = 14 * dp
            setColor(Color.parseColor("#161D28"))
            setStroke((1 * dp).toInt(), Color.parseColor("#1EFFFFFF"))
        }
        val pressedBg = GradientDrawable().apply {
            cornerRadius = 14 * dp
            setColor(Color.parseColor("#30FFFFFF"))
        }
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 13f
            setTextColor(Color.parseColor("#CFD8DC"))
            background = normalBg
            layoutParams = LinearLayout.LayoutParams(0, (heightDp * dp).toInt(), weight).apply {
                marginEnd = (marginEndDp * dp).toInt()
            }
            @SuppressLint("ClickableViewAccessibility")
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.background = pressedBg
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.background = normalBg
                }
                false
            }
            setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachKeyTouchBehavior(
        view: TextView,
        normalBg: GradientDrawable,
        pressedBg: GradientDrawable,
        keyCode: Int,
        repeatable: Boolean
    ) {
        if (repeatable) {
            view.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.background = pressedBg
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        hidePhoneKeyboard()
                        TvCompanionService.instance?.sendRemoteKey(keyCode)
                        stopRepeatKey()
                        repeatKeyRunnable = object : Runnable {
                            override fun run() {
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                TvCompanionService.instance?.sendRemoteKey(keyCode)
                                handler.postDelayed(this, 115)
                            }
                        }.also { handler.postDelayed(it, 340) }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.background = normalBg
                        stopRepeatKey()
                        true
                    }
                    else -> false
                }
            }
        } else {
            view.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.background = pressedBg
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.background = normalBg
                }
                false
            }
            view.setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                hidePhoneKeyboard()
                TvCompanionService.instance?.sendRemoteKey(keyCode)
            }
        }
    }

    private fun buildHeaderChip(label: String, marginEndDp: Int = 6, onClick: () -> Unit): TextView {
        val dp = resources.displayMetrics.density
        return TextView(this).apply {
            text = label
            textSize = 11.5f
            setTextColor(Color.parseColor("#CFD8DC"))
            setPadding((9 * dp).toInt(), (5 * dp).toInt(), (9 * dp).toInt(), (5 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 11 * dp
                setColor(Color.parseColor("#1FFFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (marginEndDp * dp).toInt() }
            setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
        }
    }

    private fun buildInputActionBtn(
        label: String,
        textHex: String,
        bgHex: String,
        marginEndDp: Int,
        onClick: () -> Unit
    ): TextView {
        val dp = resources.displayMetrics.density
        return TextView(this).apply {
            text = label
            textSize = 13.5f
            setTextColor(Color.parseColor(textHex))
            setPadding((11 * dp).toInt(), (7 * dp).toInt(), (11 * dp).toInt(), (7 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(Color.parseColor(bgHex))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (marginEndDp * dp).toInt() }
            setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
        }
    }

    private fun commitTextAndCollapseKeyboard(text: String, doAction: Boolean) {
        sendBtn.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        TvCompanionService.dispatchManualOrNotificationCommit(this, text, doAction)
        lastSentHint = if (text.length > 8) text.take(8) + "…" else text
        inputBox.setText("")
        inputBox.clearFocus()
        hidePhoneKeyboard()
        updateSendBtnLabel()
        handler.removeCallbacks(statusRefresher)
        handler.post(statusRefresher)
    }

    private fun sendClipboardQuickly() {
        val payload = ClipboardHelper.readForQuickSend(this)
        if (payload == null) {
            Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
            return
        }
        val tip = if (payload.isExtractedOtp) {
            "已提取验证码上屏：${payload.text}"
        } else {
            "已推送剪贴板（${payload.text.length} 字符）"
        }
        Toast.makeText(this, tip, Toast.LENGTH_SHORT).show()
        commitTextAndCollapseKeyboard(payload.text, doAction = false)
    }

    private fun syncRemoteModeUi() {
        touchpadView.visibility = if (useDpadGrid) View.GONE else View.VISIBLE
        dpadContainer.visibility = if (useDpadGrid) View.VISIBLE else View.GONE
        styleChip.text = if (useDpadGrid) "切触控板" else "切方向盘"
        swipeModeChip.visibility = if (useDpadGrid) View.GONE else View.VISIBLE
        swipeModeChip.text = if (realSwipeMode) "真实滑屏" else "选片滑动"
    }

    private fun updateSendBtnLabel() {
        val hasText = !inputBox.text.isNullOrEmpty()
        sendBtn.text = if (hasText) "上屏搜索" else "确认"
    }

    private fun showQuickConnectOrManualIpDialog() {
        val dp = resources.displayMetrics.density
        val edit = EditText(this).apply {
            hint = "例如 192.168.1.108（留空则自动扫描）"
            setText(HomeWifiMonitor.getManualTvIp(this@RemoteControlActivity) ?: (TvCompanionService.instance?.currentTvIp ?: ""))
            setSelection(text.length)
            isSingleLine = true
            setTextColor(Color.parseColor("#ECEFF1"))
            setHintTextColor(Color.parseColor("#8090A4AE"))
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (12 * dp).toInt())
        }
        val wrap = FrameLayout(this).apply {
            setPadding((18 * dp).toInt(), (8 * dp).toInt(), (18 * dp).toInt(), 0)
            addView(edit)
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("重连或指定电视 IP")
            .setMessage("若路由器重新分配了电视 IP，可点「全网段秒扫重连」，或直接输入电视画面显示的局域网 IP：")
            .setView(wrap)
            .setPositiveButton("直连该 IP") { _, _ ->
                val ip = edit.text?.toString()?.trim().orEmpty()
                if (ip.isEmpty()) {
                    HomeWifiMonitor.setManualTvIp(this, null)
                    TvCompanionService.instance?.ensureQuickConnect(forceScan = true)
                } else {
                    TvCompanionService.instance?.connectToSpecificIp(ip)
                }
                Toast.makeText(this, "正在连接电视...", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("全网段秒扫重连") { _, _ ->
                HomeWifiMonitor.setManualTvIp(this, null)
                TvCompanionService.instance?.ensureQuickConnect(forceScan = true)
                Toast.makeText(this, "正在扫描当前 Wi-Fi 网段寻找电视...", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun hidePhoneKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(inputBox.windowToken, 0)
    }

    private fun stopRepeatKey() {
        repeatKeyRunnable?.let { handler.removeCallbacks(it) }
        repeatKeyRunnable = null
    }

    override fun onResume() {
        super.onResume()
        isForeground = true
        TvCompanionService.instance?.ensureQuickConnect(forceScan = false)
        handler.post(statusRefresher)
    }

    override fun onPause() {
        isForeground = false
        stopRepeatKey()
        handler.removeCallbacks(statusRefresher)
        super.onPause()
    }

    private fun disableTransitionAnim() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun finishSilently() {
        stopRepeatKey()
        hidePhoneKeyboard()
        if (!isFinishing) {
            finish()
            disableTransitionAnim()
        }
    }
}
