package com.frost.companion

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class FloatingInputBar(
    private val context: Context,
    private val onPreview: (String) -> Unit,
    private val onSubmit: (String, Boolean) -> Unit,
    private val onOpenBigRemote: (() -> Unit)? = null
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    private var rootView: View? = null
    private var editText: EditText? = null

    fun show(hint: String, action: Int) {
        if (rootView != null) {
            editText?.hint = hint
            return
        }

        val dp = context.resources.displayMetrics.density
        val container = object : LinearLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismiss()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.action == MotionEvent.ACTION_OUTSIDE) {
                    dismiss()
                    return true
                }
                return super.onTouchEvent(event)
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 22 * dp
                setColor(Color.parseColor("#D91C2026"))
                setStroke((1 * dp).toInt(), Color.parseColor("#33FFFFFF"))
            }
        }

        val input = EditText(context).apply {
            this.hint = hint.ifEmpty { "输入内容或点右侧发剪贴板..." }
            setHintTextColor(Color.parseColor("#80B0BEC5"))
            setTextColor(Color.parseColor("#F2ECEFF1"))
            textSize = 16f
            background = null
            isSingleLine = true
            imeOptions = if (action != EditorInfo.IME_ACTION_NONE) action else EditorInfo.IME_ACTION_SEND
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    onPreview(s?.toString() ?: "")
                }
            })

            setOnEditorActionListener { v, _, _ ->
                onSubmit(v.text.toString(), true)
                dismiss()
                true
            }
        }

        val remoteBtn = TextView(context).apply {
            text = "遥控"
            setTextColor(Color.parseColor("#CFD8DC"))
            textSize = 13.5f
            setPadding((10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor(Color.parseColor("#1FFFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (6 * dp).toInt() }
            setOnClickListener {
                dismiss()
                onOpenBigRemote?.invoke()
            }
        }

        val pasteBtn = TextView(context).apply {
            text = "剪贴板"
            setTextColor(Color.parseColor("#FFE0F2F1"))
            textSize = 13.5f
            setPadding((10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor(Color.parseColor("#24FFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (6 * dp).toInt() }

            setOnClickListener {
                val payload = ClipboardHelper.readForQuickSend(context)
                if (payload == null) {
                    Toast.makeText(context, "剪贴板为空", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                onSubmit(payload.text, action == EditorInfo.IME_ACTION_SEARCH)
                val tip = if (payload.isExtractedOtp) {
                    "已提取验证码上屏：${payload.text}"
                } else {
                    "已发送剪贴板（${payload.text.length} 字符）"
                }
                Toast.makeText(context, tip, Toast.LENGTH_SHORT).show()
                dismiss()
            }

            setOnLongClickListener {
                val raw = ClipboardHelper.readRaw(context)
                if (raw == null) {
                    Toast.makeText(context, "剪贴板为空", Toast.LENGTH_SHORT).show()
                } else {
                    input.setText(raw)
                    input.setSelection(raw.length)
                    Toast.makeText(context, "已粘贴至输入框，可检查后上屏", Toast.LENGTH_SHORT).show()
                }
                true
            }
        }

        val sendBtn = TextView(context).apply {
            text = if (action == EditorInfo.IME_ACTION_SEARCH) "搜索" else "上屏"
            setTextColor(Color.parseColor("#FF81D4FA"))
            textSize = 14.5f
            setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor(Color.parseColor("#2681D4FA"))
            }
            setOnClickListener {
                onSubmit(input.text.toString(), action == EditorInfo.IME_ACTION_SEARCH)
                dismiss()
            }
        }

        container.addView(input)
        if (onOpenBigRemote != null) {
            container.addView(remoteBtn)
        }
        container.addView(pasteBtn)
        container.addView(sendBtn)

        val lp = WindowManager.LayoutParams(
            (context.resources.displayMetrics.widthPixels * 0.94f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (18 * dp).toInt()
            dimAmount = 0.2f
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                flags = flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                blurBehindRadius = 36
            }
        }

        wm.addView(container, lp)
        rootView = container
        editText = input

        container.post {
            input.requestFocus()
            imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun dismiss() {
        val view = rootView ?: return
        editText?.let { imm.hideSoftInputFromWindow(it.windowToken, 0) }
        runCatching { wm.removeView(view) }
        rootView = null
        editText = null
    }
}
