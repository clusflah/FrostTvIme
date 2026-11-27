package com.frost.companion

import android.annotation.SuppressLint
import android.app.Activity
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
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

class QuickTileInputActivity : Activity() {

    companion object {
        private const val UI_PREFS = "companion_ui_prefs"
        private const val KEY_DPAD_EXPANDED = "tile_dpad_expanded"
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var statusTv: TextView
    private lateinit var dpadToggleBtn: TextView
    private lateinit var inputBox: EditText
    private lateinit var sendBtn: TextView
    private lateinit var dpadSection: LinearLayout

    private var dpadExpanded = true
    private var lastSentHint: String? = null
    private var repeatKeyRunnable: Runnable? = null

    private val statusRefresher = object : Runnable {
        override fun run() {
            val connected = TvCompanionService.instance?.isTvConnected == true
            val sent = lastSentHint
            statusTv.text = when {
                !connected -> "◌ 正在唤醒连接电视..."
                sent != null -> "✓ 已上屏「$sent」· 用下方方向键选片"
                dpadExpanded -> "● 已连接电视 · 输完点上屏可直接选片"
                else -> "● 已连接电视 · 输入内容推送上屏"
            }
            statusTv.setTextColor(Color.parseColor(if (connected) "#80DEEA" else "#FFCC80"))
            handler.postDelayed(this, 900)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransitionAnim()

        val prefs = getSharedPreferences(UI_PREFS, MODE_PRIVATE)
        dpadExpanded = prefs.getBoolean(KEY_DPAD_EXPANDED, true)

        val svcIntent = Intent(this, TvCompanionService::class.java).apply {
            action = TvCompanionService.ACTION_MANUAL_WAKE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svcIntent)
        else startService(svcIntent)
        TvCompanionService.instance?.ensureQuickConnect()
        TvCompanionService.instance?.dismissExistingPrompts()

        window.apply {
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.25f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                attributes.blurBehindRadius = 36
            }
        }

        val dp = resources.displayMetrics.density

        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { finishSilently() }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding((16 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 22 * dp
                setColor(Color.parseColor("#E3181D25"))
                setStroke((1 * dp).toInt(), Color.parseColor("#33FFFFFF"))
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, (6 * dp).toInt())
        }

        statusTv = TextView(this).apply {
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        dpadToggleBtn = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#B0BEC5"))
            setPadding((10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 10 * dp
                setColor(Color.parseColor("#1AFFFFFF"))
            }
            setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                dpadExpanded = !dpadExpanded
                prefs.edit().putBoolean(KEY_DPAD_EXPANDED, dpadExpanded).apply()
                syncDpadVisibility()
            }
        }

        headerRow.addView(statusTv)
        headerRow.addView(dpadToggleBtn)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        inputBox = EditText(this).apply {
            hint = "输首字母或片名（如 qyn）..."
            setHintTextColor(Color.parseColor("#80B0BEC5"))
            setTextColor(Color.parseColor("#F2ECEFF1"))
            textSize = 16f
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
                if (text.isEmpty()) {
                    finishSilently()
                } else {
                    handleCommit(text, doAction = true)
                }
                true
            }
        }

        val bsBtn = buildChipBtn("⌫", "#CFD8DC", "#1FFFFFFF", marginEndDp = 6) {
            val current = inputBox.text?.toString() ?: ""
            if (current.isNotEmpty()) {
                inputBox.text.delete(current.length - 1, current.length)
            } else {
                TvCompanionService.instance?.sendRemoteBackspace()
            }
        }

        val pasteBtn = buildChipBtn("剪贴板", "#E0F2F1", "#24FFFFFF", marginEndDp = 6) {
            val payload = ClipboardHelper.readForQuickSend(this)
            if (payload == null) {
                Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
                return@buildChipBtn
            }
            val tip = if (payload.isExtractedOtp) {
                "已提取验证码上屏：${payload.text}"
            } else {
                "已推送剪贴板（${payload.text.length} 字符）"
            }
            Toast.makeText(this, tip, Toast.LENGTH_SHORT).show()
            handleCommit(payload.text, doAction = false)
        }.apply {
            setOnLongClickListener {
                val raw = ClipboardHelper.readRaw(this@QuickTileInputActivity)
                if (raw != null) {
                    inputBox.setText(raw)
                    inputBox.setSelection(raw.length)
                }
                true
            }
        }

        sendBtn = buildChipBtn("上屏", "#81D4FA", "#2981D4FA", marginEndDp = 0) {
            val text = inputBox.text?.toString() ?: ""
            if (text.isEmpty()) {
                finishSilently()
            } else {
                handleCommit(text, doAction = false)
            }
        }

        inputRow.addView(inputBox)
        inputRow.addView(bsBtn)
        inputRow.addView(pasteBtn)
        inputRow.addView(sendBtn)

        dpadSection = buildMinimalDpadSection()

        card.addView(headerRow)
        card.addView(inputRow)
        card.addView(dpadSection)

        val cardLp = FrameLayout.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.94f).toInt(),
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = (16 * dp).toInt() }

        scrim.addView(card, cardLp)
        setContentView(scrim)

        syncDpadVisibility()

        ViewCompat.setOnApplyWindowInsetsListener(scrim) { _, insets ->
            val bottomInset = insets.getInsets(
                WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.systemBars()
            ).bottom
            cardLp.bottomMargin = bottomInset + (14 * dp).toInt()
            card.layoutParams = cardLp
            insets
        }
    }

    private fun buildMinimalDpadSection(): LinearLayout {
        val dp = resources.displayMetrics.density
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (10 * dp).toInt(), (4 * dp).toInt(), 0)
        }

        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#1AFFFFFF"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                1.coerceAtLeast((0.8f * dp).toInt())
            ).apply { bottomMargin = (10 * dp).toInt() }
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        bar.addView(buildDpadKey("←", KeyEvent.KEYCODE_DPAD_LEFT, weight = 1f, repeatable = true))
        bar.addView(buildDpadKey("↑", KeyEvent.KEYCODE_DPAD_UP, weight = 1f, repeatable = true))
        bar.addView(buildDpadKey("↓", KeyEvent.KEYCODE_DPAD_DOWN, weight = 1f, repeatable = true))
        bar.addView(buildDpadKey("→", KeyEvent.KEYCODE_DPAD_RIGHT, weight = 1f, repeatable = true))
        bar.addView(
            buildDpadKey(
                label = "确认",
                keyCode = KeyEvent.KEYCODE_DPAD_CENTER,
                weight = 1.35f,
                repeatable = false,
                isPrimary = true
            )
        )
        bar.addView(
            buildDpadKey(
                label = "返回",
                keyCode = KeyEvent.KEYCODE_BACK,
                weight = 1.15f,
                repeatable = false,
                marginEndDp = 0
            )
        )

        section.addView(divider)
        section.addView(bar)
        return section
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildDpadKey(
        label: String,
        keyCode: Int,
        weight: Float,
        repeatable: Boolean,
        isPrimary: Boolean = false,
        marginEndDp: Int = 6
    ): TextView {
        val dp = resources.displayMetrics.density
        val normalBg = GradientDrawable().apply {
            cornerRadius = 13 * dp
            setColor(Color.parseColor(if (isPrimary) "#2981D4FA" else "#18FFFFFF"))
            if (isPrimary) setStroke((1 * dp).toInt(), Color.parseColor("#5581D4FA"))
        }
        val pressedBg = GradientDrawable().apply {
            cornerRadius = 13 * dp
            setColor(Color.parseColor(if (isPrimary) "#4D81D4FA" else "#36FFFFFF"))
        }

        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = if (label.length == 1) 17f else 14f
            setTextColor(Color.parseColor(if (isPrimary) "#E1F5FE" else "#ECEFF1"))
            background = normalBg
            layoutParams = LinearLayout.LayoutParams(
                0,
                (42 * dp).toInt(),
                weight
            ).apply { marginEnd = (marginEndDp * dp).toInt() }

            if (repeatable) {
                setOnTouchListener { v, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            v.background = pressedBg
                            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            TvCompanionService.instance?.sendRemoteKey(keyCode)
                            stopRepeatKey()
                            repeatKeyRunnable = object : Runnable {
                                override fun run() {
                                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    TvCompanionService.instance?.sendRemoteKey(keyCode)
                                    handler.postDelayed(this, 110)
                                }
                            }.also { handler.postDelayed(it, 350) }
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
                setOnTouchListener { v, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> v.background = pressedBg
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.background = normalBg
                    }
                    false
                }
                setOnClickListener { v ->
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    TvCompanionService.instance?.sendRemoteKey(keyCode)
                }
            }
        }
    }

    private fun handleCommit(text: String, doAction: Boolean) {
        sendBtn.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        TvCompanionService.dispatchManualOrNotificationCommit(this, text, doAction)

        if (dpadExpanded) {
            lastSentHint = if (text.length > 8) text.take(8) + "…" else text
            inputBox.setText("")
            updateSendBtnLabel()
            handler.removeCallbacks(statusRefresher)
            handler.post(statusRefresher)
        } else {
            finishSilently()
        }
    }

    private fun syncDpadVisibility() {
        dpadSection.visibility = if (dpadExpanded) View.VISIBLE else View.GONE
        dpadToggleBtn.text = if (dpadExpanded) "方向键 ▾" else "方向键 ▸"
        updateSendBtnLabel()
    }

    private fun updateSendBtnLabel() {
        val hasText = !inputBox.text.isNullOrEmpty()
        sendBtn.text = if (!hasText && dpadExpanded) "完成" else "上屏"
    }

    private fun stopRepeatKey() {
        repeatKeyRunnable?.let { handler.removeCallbacks(it) }
        repeatKeyRunnable = null
    }

    override fun onResume() {
        super.onResume()
        handler.post(statusRefresher)
        inputBox.post {
            inputBox.requestFocus()
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(inputBox, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun onPause() {
        stopRepeatKey()
        handler.removeCallbacks(statusRefresher)
        super.onPause()
    }

    private fun buildChipBtn(
        label: String,
        textColorHex: String,
        bgColorHex: String,
        marginEndDp: Int,
        onClick: () -> Unit
    ): TextView {
        val dp = resources.displayMetrics.density
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor(textColorHex))
            textSize = 14f
            setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor(Color.parseColor(bgColorHex))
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
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(inputBox.windowToken, 0)
        if (!isFinishing) {
            finish()
            disableTransitionAnim()
        }
    }
}
