package com.frost.tvime

import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest

class TvImeService : InputMethodService() {

    companion object {
        @Volatile
        var activeInstance: TvImeService? = null
            private set
    }

    private lateinit var lanServer: TvLanServer
    private var keyboardView: TvKeyboardView? = null
    private val handler = Handler(Looper.getMainLooper())
    private var showRunnable: Runnable? = null
    private var hasPreedit = false

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        RimeBridge.initIfNeeded(this)

        lanServer = TvLanServer(
            onPreview = { text ->
                keyboardView?.closeQrZoomIfOpen()
                if (!isFakeCustomSearchBox()) {
                    currentInputConnection?.setComposingText(text, 1)
                }
            },
            onCommit = { text, doAction ->
                keyboardView?.closeQrZoomIfOpen()
                RimeBridge.clear()
                syncRimeView(RimeState("", "", emptyList()))

                if (!isFakeCustomSearchBox()) {
                    val ic = currentInputConnection ?: return@TvLanServer
                    if (text.isNotEmpty()) {
                        ic.commitText(text, 1)
                    } else {
                        ic.finishComposingText()
                    }
                    if (doAction) {
                        sendDefaultEditorAction(true)
                        requestHideSelf(0)
                    }
                } else {
                    currentInputConnection?.finishComposingText()
                    injectFakeSearchText(text)
                }
            },
            onBackspace = {
                if (!isFakeCustomSearchBox()) {
                    currentInputConnection?.finishComposingText()
                    currentInputConnection?.deleteSurroundingText(1, 0)
                } else {
                    injectTvKeyEvent(KeyEvent.KEYCODE_DEL)
                }
            },
            onRemoteKey = { keyCode ->
                keyboardView?.closeQrZoomIfOpen()
                if (isInputViewShown) {
                    RimeBridge.clear()
                    syncRimeView(RimeState("", "", emptyList()))
                    requestHideSelf(0)
                }
                val allowed = keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                    keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                    keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                    keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                    keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                    keyCode == KeyEvent.KEYCODE_ENTER ||
                    keyCode == KeyEvent.KEYCODE_BACK
                if (allowed) {
                    currentInputConnection?.finishComposingText()
                    injectTvKeyEvent(keyCode)
                }
            }
        ).also { it.start() }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    fun reloadPreferredSchema() {
        val use14Key = getSharedPreferences("frost_tv_prefs", MODE_PRIVATE)
            .getBoolean("prefer_14key", true)
        RimeBridge.selectSchema(if (use14Key) "rime_frost_14key" else "rime_frost")
        keyboardView?.syncPreferredSchema(use14Key)
        syncRimeView(RimeState("", "", emptyList()))
    }

    override fun onCreateInputView(): View {
        val prefs = getSharedPreferences("frost_tv_prefs", MODE_PRIVATE)
        val prefer14Key = prefs.getBoolean("prefer_14key", true)
        RimeBridge.selectSchema(if (prefer14Key) "rime_frost_14key" else "rime_frost")

        return TvKeyboardView(
            context = this,
            prefer14KeyInit = prefer14Key,
            onSchemaChange = { use14Key ->
                prefs.edit().putBoolean("prefer_14key", use14Key).apply()
                RimeBridge.selectSchema(if (use14Key) "rime_frost_14key" else "rime_frost")
                syncRimeView(RimeState("", "", emptyList()))
            },
            onCharKey = { ch, isPinyinMode ->
                if (!isPinyinMode) {
                    currentInputConnection?.commitText(ch.toString(), 1)
                } else if (ch in 'a'..'z' || (ch == '\'' && hasPreedit)) {
                    applyRimeState(RimeBridge.sendChar(ch))
                } else {
                    if (hasPreedit) applyRimeState(RimeBridge.selectCandidate(0))
                    currentInputConnection?.commitText(ch.toString(), 1)
                }
            },
            onCandidatePick = { idx -> applyRimeState(RimeBridge.selectCandidate(idx)) },
            onPageTurn = { next -> applyRimeState(RimeBridge.pageChange(next)) },
            onBackspace = {
                if (hasPreedit) {
                    RimeBridge.backspace()
                    applyRimeState(RimeBridge.pollState())
                } else {
                    currentInputConnection?.deleteSurroundingText(1, 0)
                }
            },
            onClear = {
                RimeBridge.clear()
                syncRimeView(RimeState("", "", emptyList()))
            },
            onSpace = {
                if (hasPreedit) applyRimeState(RimeBridge.selectCandidate(0))
                else currentInputConnection?.commitText(" ", 1)
            },
            onAction = {
                if (hasPreedit) {
                    applyRimeState(RimeBridge.selectCandidate(0))
                } else {
                    sendDefaultEditorAction(true)
                    requestHideSelf(0)
                }
            }
        ).also {
            keyboardView = it
            it.setQrUrl(lanServer.getWebInputUrl())
        }
    }

    private fun applyRimeState(state: RimeState) {
        if (state.commit.isNotEmpty()) {
            currentInputConnection?.commitText(state.commit, 1)
        }
        syncRimeView(state)
    }

    private fun syncRimeView(state: RimeState) {
        hasPreedit = state.preedit.isNotEmpty()
        keyboardView?.updateRimeUi(state.preedit, state.candidates)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        keyboardView?.setQrUrl(lanServer.getWebInputUrl())
        if (info == null || (info.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_NULL) return

        RimeBridge.clear()
        syncRimeView(RimeState("", "", emptyList()))

        showRunnable?.let { handler.removeCallbacks(it) }
        showRunnable = Runnable {
            val existing = currentInputConnection
                ?.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString() ?: ""
            val hint = info.hintText?.toString() ?: "在电视上输入..."
            val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
            lanServer.broadcastShow(existing, hint, action)
        }.also { handler.postDelayed(it, 300) }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        showRunnable?.let { handler.removeCallbacks(it) }
        keyboardView?.closeQrZoomIfOpen()
        RimeBridge.clear()
        hasPreedit = false
        lanServer.broadcastHide()
        super.onFinishInputView(finishingInput)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (!isInputViewShown) return super.onKeyDown(keyCode, event)

        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (keyboardView?.closeQrZoomIfOpen() == true) return true
            if (hasPreedit) {
                RimeBridge.clear()
                syncRimeView(RimeState("", "", emptyList()))
                return true
            }
            requestHideSelf(0)
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_DEL) {
            if (hasPreedit) {
                RimeBridge.backspace()
                applyRimeState(RimeBridge.pollState())
                return true
            }
        }
        if (hasPreedit && keyCode in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_6) {
            applyRimeState(RimeBridge.selectCandidate(keyCode - KeyEvent.KEYCODE_1))
            return true
        }
        if (keyboardView?.handleDpadKey(keyCode) == true) return true
        return super.onKeyDown(keyCode, event)
    }

    private fun isFakeCustomSearchBox(): Boolean {
        val info = currentInputEditorInfo ?: return true
        return (info.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_NULL
    }

    private fun injectTvKeyEvent(keyCode: Int) {
        val ic = currentInputConnection ?: return
        val now = SystemClock.uptimeMillis()
        val source = if (keyCode == KeyEvent.KEYCODE_BACK) {
            InputDevice.SOURCE_KEYBOARD
        } else {
            InputDevice.SOURCE_DPAD or InputDevice.SOURCE_KEYBOARD
        }
        val down = KeyEvent(
            now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, source
        )
        val up = KeyEvent(
            now, now + 15, KeyEvent.ACTION_UP, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, source
        )
        ic.sendKeyEvent(down)
        ic.sendKeyEvent(up)
    }

    private fun injectFakeSearchText(text: String) {
        for (ch in text) {
            val mappedCode = when (ch) {
                in 'a'..'z' -> KeyEvent.KEYCODE_A + (ch - 'a')
                in 'A'..'Z' -> KeyEvent.KEYCODE_A + (ch - 'A')
                in '0'..'9' -> KeyEvent.KEYCODE_0 + (ch - '0')
                ' ' -> KeyEvent.KEYCODE_SPACE
                '\n', '\r' -> continue
                else -> null
            }
            if (mappedCode != null) {
                injectTvKeyEvent(mappedCode)
            } else {
                currentInputConnection?.commitText(ch.toString(), 1)
            }
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        lanServer.stop()
        super.onDestroy()
    }
}
