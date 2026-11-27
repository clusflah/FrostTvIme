package com.frost.companion

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast

class ClipboardSendActivity : Activity() {

    companion object {
        const val EXTRA_IME_ACTION = "extra_ime_action"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        setContentView(View(this))
        handler.postDelayed({ finishSilently() }, 800)
    }

    override fun onResume() {
        super.onResume()
        if (hasWindowFocus()) consumeClipboardAndSend()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) consumeClipboardAndSend()
    }

    private fun consumeClipboardAndSend() {
        if (handled) return
        handled = true
        handler.removeCallbacksAndMessages(null)

        val payload = ClipboardHelper.readForQuickSend(this)
        if (payload != null) {
            val imeAction = intent.getIntExtra(EXTRA_IME_ACTION, EditorInfo.IME_ACTION_NONE)
            val doAction = imeAction == EditorInfo.IME_ACTION_SEARCH
            TvCompanionService.dispatchManualOrNotificationCommit(this, payload.text, doAction)
            NotificationInputHelper.cancel(this)

            val tip = if (payload.isExtractedOtp) {
                "已提取验证码发往电视：${payload.text}"
            } else {
                "已推送剪贴板至电视（${payload.text.length} 字符）"
            }
            Toast.makeText(applicationContext, tip, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(applicationContext, "剪贴板为空（若在锁屏界面请先解锁）", Toast.LENGTH_SHORT).show()
        }

        finishSilently()
    }

    private fun finishSilently() {
        if (!isFinishing) {
            finish()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
        }
    }
}
