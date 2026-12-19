package com.frost.tvime

import android.inputmethodservice.InputMethodService
import android.os.Build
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
import android.view.inputmethod.InputMethodManager
import java.util.Locale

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
    private val enWordBuffer = StringBuilder()
    private var enPage = 0
    private var enCandidates: List<String> = emptyList()

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        RimeBridge.initIfNeeded(this)
        EnglishPredictor.initAsync(this)
        lanServer = TvLanServer.acquireHost(applicationContext, "ime")
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    fun closeQrZoomIfOpen(): Boolean = keyboardView?.closeQrZoomIfOpen() == true

    fun hideKeyboardFromRemote() {
        keyboardView?.closeQrZoomIfOpen()
        RimeBridge.clear()
        clearEnglishPrediction(updateUi = false)
        syncRimeView(RimeState("", "", emptyList()))
        requestHideSelf(0)
    }

    fun toggleKeyboardVisibility() {
        if (isInputViewShown) {
            hideKeyboardFromRemote()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            requestShowSelf(InputMethodManager.SHOW_FORCED)
        } else {
            @Suppress("DEPRECATION")
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            @Suppress("DEPRECATION")
            imm?.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
        }
    }

    fun handleLanPreview(text: String) {
        keyboardView?.closeQrZoomIfOpen()
        if (!isFakeCustomSearchBox()) {
            currentInputConnection?.setComposingText(text, 1)
        }
    }

    fun handleLanCommit(text: String, doAction: Boolean): Boolean {
        keyboardView?.closeQrZoomIfOpen()
        RimeBridge.clear()
        clearEnglishPrediction(updateUi = false)
        syncRimeView(RimeState("", "", emptyList()))

        val ic = currentInputConnection ?: return false
        if (!isFakeCustomSearchBox()) {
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
            ic.finishComposingText()
            injectFakeSearchText(text)
            if (doAction) {
                injectTvKeyEvent(KeyEvent.KEYCODE_ENTER)
            }
        }
        return true
    }

    fun handleLanBackspace(): Boolean {
        clearEnglishPrediction(updateUi = isEnglishMode())
        val ic = currentInputConnection ?: return false
        if (!isFakeCustomSearchBox()) {
            ic.finishComposingText()
            ic.deleteSurroundingText(1, 0)
        } else {
            injectTvKeyEvent(KeyEvent.KEYCODE_DEL)
        }
        return true
    }

    fun handleLanRemoteKey(keyCode: Int): Boolean {
        keyboardView?.closeQrZoomIfOpen()
        if (isInputViewShown) {
            RimeBridge.clear()
            clearEnglishPrediction(updateUi = false)
            syncRimeView(RimeState("", "", emptyList()))
            requestHideSelf(0)
        }
        currentInputConnection?.finishComposingText()
        return injectTvKeyEvent(keyCode)
    }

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
                    if (isEnglishMode() && (ch in 'a'..'z' || ch in 'A'..'Z')) {
                        enWordBuffer.append(ch)
                        enPage = 0
                        refreshEnglishPredictions()
                    } else {
                        clearEnglishPrediction(updateUi = isEnglishMode())
                    }
                } else if (ch in 'a'..'z' || (ch == '\'' && hasPreedit)) {
                    clearEnglishPrediction(updateUi = false)
                    applyRimeState(RimeBridge.sendChar(ch))
                } else {
                    clearEnglishPrediction(updateUi = false)
                    if (hasPreedit) applyRimeState(RimeBridge.selectCandidate(0))
                    currentInputConnection?.commitText(ch.toString(), 1)
                }
            },
            onCandidatePick = { idx ->
                if (isEnglishMode() && enCandidates.isNotEmpty()) {
                    commitEnglishCandidate(idx)
                } else {
                    applyRimeState(RimeBridge.selectCandidate(idx))
                }
            },
            onPageTurn = { next ->
                if (isEnglishMode() && enWordBuffer.isNotEmpty()) {
                    if (next && EnglishPredictor.hasMorePages(enWordBuffer.toString(), enPage)) {
                        enPage++
                        refreshEnglishPredictions()
                    } else if (!next && enPage > 0) {
                        enPage--
                        refreshEnglishPredictions()
                    }
                } else {
                    applyRimeState(RimeBridge.pageChange(next))
                }
            },
            onBackspace = {
                if (hasPreedit) {
                    RimeBridge.backspace()
                    applyRimeState(RimeBridge.pollState())
                } else {
                    currentInputConnection?.deleteSurroundingText(1, 0)
                    if (isEnglishMode() && enWordBuffer.isNotEmpty()) {
                        enWordBuffer.deleteCharAt(enWordBuffer.length - 1)
                        enPage = 0
                        refreshEnglishPredictions()
                    }
                }
            },
            onClear = {
                RimeBridge.clear()
                clearEnglishPrediction(updateUi = false)
                syncRimeView(RimeState("", "", emptyList()))
            },
            onSpace = {
                if (hasPreedit) {
                    applyRimeState(RimeBridge.selectCandidate(0))
                } else {
                    currentInputConnection?.commitText(" ", 1)
                    clearEnglishPrediction(updateUi = isEnglishMode())
                }
            },
            onAction = {
                if (hasPreedit) {
                    applyRimeState(RimeBridge.selectCandidate(0))
                } else {
                    clearEnglishPrediction(updateUi = isEnglishMode())
                    sendDefaultEditorAction(true)
                    requestHideSelf(0)
                }
            },
            onEnglishCaseChange = {
                if (isEnglishMode() && enWordBuffer.isNotEmpty()) {
                    refreshEnglishPredictions()
                }
            },
            onModeChange = {
                clearEnglishPrediction(updateUi = false)
                keyboardView?.updateRimeUi("", emptyList())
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

    private fun isEnglishMode(): Boolean =
        keyboardView?.currentMode == TvKeyboardView.LayoutMode.ENGLISH_26

    private fun clearEnglishPrediction(updateUi: Boolean) {
        enWordBuffer.setLength(0)
        enPage = 0
        enCandidates = emptyList()
        if (updateUi) {
            keyboardView?.updateRimeUi("", emptyList())
        }
    }

    private fun refreshEnglishPredictions() {
        if (enWordBuffer.isEmpty()) {
            enCandidates = emptyList()
            keyboardView?.updateRimeUi("", emptyList())
            return
        }
        val upper = keyboardView?.isEnglishUppercase == true
        val raw = enWordBuffer.toString()
        enCandidates = EnglishPredictor.predict(raw, uppercase = upper, page = enPage, pageSize = 6)
        val headerPrefix = if (upper) raw.uppercase(Locale.US) else raw.lowercase(Locale.US)
        keyboardView?.updateRimeUi(headerPrefix, enCandidates)
    }

    private fun commitEnglishCandidate(idx: Int) {
        val word = enCandidates.getOrNull(idx) ?: return
        val ic = currentInputConnection
        val typedLen = enWordBuffer.length
        if (typedLen > 0) {
            ic?.deleteSurroundingText(typedLen, 0)
        }
        ic?.commitText(word, 1)
        clearEnglishPrediction(updateUi = true)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        lanServer = TvLanServer.ensureRunning(applicationContext)
        keyboardView?.setQrUrl(lanServer.getWebInputUrl())
        if (info == null || (info.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_NULL) return

        RimeBridge.clear()
        clearEnglishPrediction(updateUi = false)
        syncRimeView(RimeState("", "", emptyList()))

        showRunnable?.let { handler.removeCallbacks(it) }
        showRunnable = Runnable {
            val inputClass = info.inputType and InputType.TYPE_MASK_CLASS
            val inputVariation = info.inputType and InputType.TYPE_MASK_VARIATION
            val isPasswordField = (inputClass == InputType.TYPE_CLASS_TEXT && (
                inputVariation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                inputVariation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                inputVariation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            )) || (inputClass == InputType.TYPE_CLASS_NUMBER && inputVariation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
            val existing = if (isPasswordField) {
                ""
            } else {
                currentInputConnection?.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString() ?: ""
            }
            val hint = info.hintText?.toString() ?: "在电视上输入..."
            val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
            lanServer.broadcastShow(existing, hint, action)
        }.also { handler.postDelayed(it, 260) }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        showRunnable?.let { handler.removeCallbacks(it) }
        keyboardView?.closeQrZoomIfOpen()
        RimeBridge.clear()
        clearEnglishPrediction(updateUi = false)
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
            clearEnglishPrediction(updateUi = isEnglishMode())
            requestHideSelf(0)
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_DEL) {
            if (hasPreedit) {
                RimeBridge.backspace()
                applyRimeState(RimeBridge.pollState())
                return true
            }
            if (isEnglishMode() && enWordBuffer.isNotEmpty()) {
                currentInputConnection?.deleteSurroundingText(1, 0)
                enWordBuffer.deleteCharAt(enWordBuffer.length - 1)
                enPage = 0
                refreshEnglishPredictions()
                return true
            }
        }
        if (keyCode in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_6) {
            val idx = keyCode - KeyEvent.KEYCODE_1
            if (hasPreedit) {
                applyRimeState(RimeBridge.selectCandidate(idx))
                return true
            }
            if (isEnglishMode() && enCandidates.isNotEmpty()) {
                commitEnglishCandidate(idx)
                return true
            }
        }
        if (keyboardView?.handleDpadKey(keyCode) == true) return true
        return super.onKeyDown(keyCode, event)
    }

    private fun isFakeCustomSearchBox(): Boolean {
        val info = currentInputEditorInfo ?: return true
        return (info.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_NULL
    }

    private fun injectTvKeyEvent(keyCode: Int): Boolean {
        val ic = currentInputConnection ?: return false
        val now = SystemClock.uptimeMillis()
        val source = if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU) {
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
        val dOk = ic.sendKeyEvent(down)
        val uOk = ic.sendKeyEvent(up)
        return dOk || uOk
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
        TvLanServer.releaseHost("ime")
        super.onDestroy()
    }
}
