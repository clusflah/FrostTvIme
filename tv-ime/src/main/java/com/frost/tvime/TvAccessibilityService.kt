package com.frost.tvime

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.TargetApi
import android.database.ContentObserver
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo

class TvAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var activeInstance: TvAccessibilityService? = null
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var imeObserver: ContentObserver? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        TvLanServer.acquireHost(applicationContext, "a11y")
        TvPrivilegeHelper.enforceDefaultImeIfPermitted(this)
        registerDefaultImeGuardObserver()
    }

    private fun registerDefaultImeGuardObserver() {
        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                mainHandler.postDelayed({
                    TvPrivilegeHelper.enforceDefaultImeIfPermitted(this@TvAccessibilityService)
                }, 250)
            }
        }
        runCatching {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD),
                false,
                observer
            )
            imeObserver = observer
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val ev = event ?: return
        if (ev.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            TvPrivilegeHelper.enforceDefaultImeIfPermitted(this)
        }

        // 当默认输入法意外未激活时，利用无障碍焦点感知兜底触发手机端弹窗
        if (ev.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
            ev.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED
        ) {
            val imeActive = TvImeService.activeInstance != null && TvPrivilegeHelper.isImeSelected(this)
            if (!imeActive) {
                val src = ev.source ?: return
                try {
                    if (src.isEditable && src.isFocused && !src.isPassword) {
                        val existing = src.text?.toString() ?: ""
                        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            src.hintText?.toString() ?: "在电视上输入..."
                        } else {
                            "在电视上输入..."
                        }
                        TvLanServer.ensureRunning(applicationContext)
                            .broadcastShow(existing, hint, EditorInfo.IME_ACTION_SEARCH)
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    runCatching { src.recycle() }
                }
            }
        }
    }

    override fun onInterrupt() {}

    fun performGlobalKey(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            KeyEvent.KEYCODE_HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            KeyEvent.KEYCODE_APP_SWITCH -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            KeyEvent.KEYCODE_MENU -> {
                // 部分电视桌面将通知/快捷设置映射为菜单，优先交给输入连接，无障碍仅做兜底
                false
            }
            else -> false
        }
    }

    fun performNormalizedSwipe(
        nx1: Float,
        ny1: Float,
        nx2: Float,
        ny2: Float,
        durationMs: Long
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val dm = resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(1).toFloat()
        val h = dm.heightPixels.coerceAtLeast(1).toFloat()
        val x1 = (nx1.coerceIn(0.02f, 0.98f) * w)
        val y1 = (ny1.coerceIn(0.02f, 0.98f) * h)
        val x2 = (nx2.coerceIn(0.02f, 0.98f) * w)
        val y2 = (ny2.coerceIn(0.02f, 0.98f) * h)
        return Api24GestureDispatcher.dispatchLineGesture(this, x1, y1, x2, y2, durationMs.coerceIn(60L, 800L))
    }

    fun performNormalizedTap(nx: Float, ny: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val dm = resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(1).toFloat()
        val h = dm.heightPixels.coerceAtLeast(1).toFloat()
        val x = (nx.coerceIn(0.01f, 0.99f) * w)
        val y = (ny.coerceIn(0.01f, 0.99f) * h)
        return Api24GestureDispatcher.dispatchTapGesture(this, x, y)
    }

    /**
     * 当 InputConnection 不可用或处于非标输入框时，通过无障碍节点直接填入文本（支持中文）
     */
    fun commitTextFallback(text: String, append: Boolean = true, doAction: Boolean = false): Boolean {
        val focused = findFocusedEditableNode() ?: return false
        return try {
            val current = if (append) (focused.text?.toString() ?: "") else ""
            val merged = if (append && current.isNotEmpty()) current + text else text
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, merged)
            }
            val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (ok && doAction && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            ok
        } finally {
            @Suppress("DEPRECATION")
            runCatching { focused.recycle() }
        }
    }

    fun backspaceFallback(): Boolean {
        val focused = findFocusedEditableNode() ?: return false
        return try {
            val cur = focused.text?.toString() ?: ""
            if (cur.isEmpty()) return false
            val next = cur.substring(0, cur.length - 1)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next)
            }
            focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally {
            @Suppress("DEPRECATION")
            runCatching { focused.recycle() }
        }
    }

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val inputFocused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (inputFocused != null && inputFocused.isEditable) {
            @Suppress("DEPRECATION")
            if (inputFocused !== root) runCatching { root.recycle() }
            return inputFocused
        }
        @Suppress("DEPRECATION")
        if (inputFocused != null && inputFocused !== root) runCatching { inputFocused.recycle() }

        val found = searchFirstEditable(root)
        @Suppress("DEPRECATION")
        if (found !== root) runCatching { root.recycle() }
        return found
    }

    private fun searchFirstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isFocused) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val hit = searchFirstEditable(child)
            if (hit != null) {
                @Suppress("DEPRECATION")
                if (hit !== child) runCatching { child.recycle() }
                return hit
            }
            @Suppress("DEPRECATION")
            runCatching { child.recycle() }
        }
        return null
    }

    override fun onDestroy() {
        imeObserver?.let { obs -> runCatching { contentResolver.unregisterContentObserver(obs) } }
        imeObserver = null
        if (activeInstance === this) activeInstance = null
        TvLanServer.releaseHost("a11y")
        super.onDestroy()
    }

    @TargetApi(Build.VERSION_CODES.N)
    private object Api24GestureDispatcher {
        fun dispatchLineGesture(
            service: AccessibilityService,
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
            durationMs: Long
        ): Boolean {
            return runCatching {
                val path = Path().apply {
                    moveTo(x1, y1)
                    lineTo(x2, y2)
                }
                val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                service.dispatchGesture(gesture, null, null)
            }.getOrDefault(false)
        }

        fun dispatchTapGesture(service: AccessibilityService, x: Float, y: Float): Boolean {
            return runCatching {
                val path = Path().apply {
                    moveTo(x, y)
                    lineTo(x + 0.5f, y + 0.5f)
                }
                val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                service.dispatchGesture(gesture, null, null)
            }.getOrDefault(false)
        }
    }
}
