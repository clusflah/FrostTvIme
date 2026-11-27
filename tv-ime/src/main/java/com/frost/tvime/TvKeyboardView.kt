package com.frost.tvime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.KeyEvent
import android.view.View
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

class TvKeyboardView(
    context: Context,
    prefer14KeyInit: Boolean = true,
    private val onSchemaChange: (use14Key: Boolean) -> Unit,
    private val onCharKey: (Char, isPinyinMode: Boolean) -> Unit,
    private val onCandidatePick: (Int) -> Unit,
    private val onPageTurn: (Boolean) -> Unit,
    private val onBackspace: () -> Unit,
    private val onClear: () -> Unit,
    private val onSpace: () -> Unit,
    private val onAction: () -> Unit,
    private val onEnglishCaseChange: (uppercase: Boolean) -> Unit = {},
    private val onModeChange: (LayoutMode) -> Unit = {}
) : View(context) {

    enum class LayoutMode { PINYIN_14, PINYIN_26, ENGLISH_26, SYMBOL }

    private var prefer14Key = prefer14KeyInit
    var currentMode: LayoutMode = if (prefer14KeyInit) LayoutMode.PINYIN_14 else LayoutMode.PINYIN_26
        private set

    private val pinyin14Rows = arrayOf(
        arrayOf("QW", "ER", "TY", "UI", "OP", "退格"),
        arrayOf("AS", "DF", "GH", "JK", "L", "空格"),
        arrayOf("ZX", "CV", "BN", "M", "分词'", "确认"),
        arrayOf("26键", "英文", "123", "，", "。", "清空")
    )

    private val pinyin26Rows = arrayOf(
        arrayOf("q", "w", "e", "r", "t", "y", "u", "i"),
        arrayOf("o", "p", "a", "s", "d", "f", "g", "h"),
        arrayOf("j", "k", "l", "z", "x", "c", "v", "b"),
        arrayOf("n", "m", "14键", "英文", "123", "清空", "退格", "确认")
    )

    private val english26Rows = arrayOf(
        arrayOf("q", "w", "e", "r", "t", "y", "u", "i"),
        arrayOf("o", "p", "a", "s", "d", "f", "g", "h"),
        arrayOf("j", "k", "l", "z", "x", "c", "v", "b"),
        arrayOf("n", "m", "中文", "123", "大写", "空格", "退格", "确认")
    )

    private val symbolRows = arrayOf(
        arrayOf("1", "2", "3", "4", "5", "6", "7", "8"),
        arrayOf("9", "0", "@", ".", "_", "-", "/", ":"),
        arrayOf("!", "?", "#", "$", "%", "&", "*", "+"),
        arrayOf("=", "~", "中文", "英文", "空格", "清空", "退格", "确认")
    )

    private var inCandidateBar = false
    private var qrFocused = false
    private var qrZoomed = false
    private var englishUppercase = false
    val isEnglishUppercase: Boolean
        get() = englishUppercase
    private var candIndex = 0
    private var keyRow = 0
    private var keyCol = 0

    private var preeditText = ""
    private var candidates: List<String> = emptyList()

    private var qrUrl: String? = null
    private var qrMatrix: BitMatrix? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E8141820") }
    private val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#EB0F131A") }
    private val topLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#26FFFFFF"); strokeWidth = 2f }
    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#14FFFFFF") }
    private val fnKeyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#22263238") }
    private val activeFnKeyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2E26C6DA") }
    private val focusFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#3D64B5F6") }
    private val focusStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC81D4FA")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E6ECEFF1")
        textAlign = Paint.Align.CENTER
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99B0BEC5")
        textAlign = Paint.Align.LEFT
    }
    private val qrCardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F5FFFFFF") }
    private val qrDarkPaint = Paint().apply {
        isAntiAlias = false
        color = Color.parseColor("#FF10141A")
        style = Paint.Style.FILL
    }

    fun syncPreferredSchema(use14Key: Boolean) {
        prefer14Key = use14Key
        if (currentMode == LayoutMode.PINYIN_14 || currentMode == LayoutMode.PINYIN_26) {
            switchMode(if (use14Key) LayoutMode.PINYIN_14 else LayoutMode.PINYIN_26)
        }
    }

    fun setQrUrl(url: String?) {
        if (url == qrUrl) return
        qrUrl = url
        qrMatrix = if (url.isNullOrEmpty()) {
            qrFocused = false
            qrZoomed = false
            null
        } else {
            runCatching {
                val hints = mapOf(
                    EncodeHintType.CHARACTER_SET to "UTF-8",
                    EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
                    EncodeHintType.MARGIN to 0
                )
                QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 0, 0, hints)
            }.getOrNull()
        }
        invalidate()
    }

    fun closeQrZoomIfOpen(): Boolean {
        if (qrZoomed) {
            qrZoomed = false
            invalidate()
            return true
        }
        return false
    }

    private fun activeGrid(): Array<Array<String>> = when (currentMode) {
        LayoutMode.PINYIN_14 -> pinyin14Rows
        LayoutMode.PINYIN_26 -> pinyin26Rows
        LayoutMode.ENGLISH_26 -> english26Rows
        LayoutMode.SYMBOL -> symbolRows
    }

    private fun switchMode(target: LayoutMode) {
        currentMode = target
        val cols = activeGrid()[0].size
        if (keyCol >= cols) keyCol = cols - 1
        inCandidateBar = false
        qrFocused = false
        onModeChange(target)
        invalidate()
    }

    fun updateRimeUi(preedit: String, cands: List<String>) {
        preeditText = preedit
        candidates = cands
        if (candidates.isEmpty()) {
            inCandidateBar = false
            candIndex = 0
        } else if (candIndex >= candidates.size) {
            candIndex = candidates.size - 1
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val screenH = resources.displayMetrics.heightPixels
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (screenH * 0.41f).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        canvas.drawLine(0f, 1f, w, 1f, topLinePaint)

        val padH = w * 0.055f
        val headerH = h * 0.27f
        val matrix = qrMatrix

        val qrSize = if (matrix != null) headerH * 0.86f else 0f
        val qrRight = w - padH - 6f
        val qrLeft = qrRight - qrSize
        val qrTop = (headerH - qrSize) * 0.54f
        if (matrix != null) {
            drawQrBox(canvas, matrix, qrLeft, qrTop, qrSize, focused = qrFocused && !qrZoomed)
        }

        val leftAreaRight = if (matrix != null) qrLeft - 20f else w - padH
        val leftAreaW = leftAreaRight - padH

        subTextPaint.textSize = h * 0.058f
        val modeTag = when (currentMode) {
            LayoutMode.PINYIN_14 -> "[白霜 14 键]"
            LayoutMode.PINYIN_26 -> "[白霜 26 键]"
            LayoutMode.ENGLISH_26 -> if (englishUppercase) "[英文直输 · 大写]" else "[英文直输 · 小写]"
            LayoutMode.SYMBOL -> "[数字符号]"
        }
        val topInfo = when {
            preeditText.isNotEmpty() -> "$modeTag  $preeditText"
            qrFocused -> "$modeTag  按确认键放大二维码 · 手机浏览器或微信扫码输入 ($qrUrl)"
            qrUrl != null -> "$modeTag  手机伴侣自动弹窗 · 免装 App 可扫右上角二维码 ($qrUrl)"
            else -> "$modeTag  遥控器按上键选词（当前未连接局域网）"
        }
        canvas.drawText(topInfo, padH, headerH * 0.40f, subTextPaint)

        textPaint.textSize = h * 0.074f
        if (candidates.isNotEmpty()) {
            val slotW = leftAreaW / 6f
            val candTop = headerH * 0.50f
            val candBottom = headerH * 0.93f
            for (i in candidates.indices.take(6)) {
                val left = padH + i * slotW + 5f
                val right = padH + (i + 1) * slotW - 5f
                if (inCandidateBar && !qrFocused && candIndex == i) {
                    canvas.drawRoundRect(left, candTop, right, candBottom, 12f, 12f, focusFillPaint)
                    canvas.drawRoundRect(left, candTop, right, candBottom, 12f, 12f, focusStrokePaint)
                }
                val baseline = (candTop + candBottom) / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText("${i + 1}. ${candidates[i]}", (left + right) / 2f, baseline, textPaint)
            }
        }

        val rows = activeGrid()
        val colCount = rows[0].size
        val gridTop = headerH + 6f
        val gridH = h - gridTop - 14f
        val cellW = (w - padH * 2) / colCount
        val cellH = gridH / 4f

        for (r in 0 until 4) {
            for (c in 0 until colCount) {
                val left = padH + c * cellW + 6f
                val top = gridTop + r * cellH + 5f
                val right = padH + (c + 1) * cellW - 6f
                val bottom = gridTop + (r + 1) * cellH - 5f
                val focused = !inCandidateBar && !qrFocused && !qrZoomed && keyRow == r && keyCol == c

                val rawLabel = rows[r][c]
                val isDualLetter = currentMode == LayoutMode.PINYIN_14 &&
                    rawLabel.length == 2 && rawLabel[0] in 'A'..'Z'
                val isCapsKey = currentMode == LayoutMode.ENGLISH_26 && rawLabel == "大写"

                val bg = when {
                    focused -> focusFillPaint
                    isCapsKey && englishUppercase -> activeFnKeyPaint
                    r == 3 || (currentMode == LayoutMode.PINYIN_14 && c == 5) -> fnKeyPaint
                    else -> keyPaint
                }
                canvas.drawRoundRect(left, top, right, bottom, 14f, 14f, bg)
                if (focused) {
                    canvas.drawRoundRect(left, top, right, bottom, 14f, 14f, focusStrokePaint)
                }

                val displayLabel = when {
                    isDualLetter -> "${rawLabel[0]}  ${rawLabel[1]}"
                    isCapsKey -> if (englishUppercase) "小写" else "大写"
                    currentMode == LayoutMode.ENGLISH_26 && englishUppercase &&
                        rawLabel.length == 1 && rawLabel[0] in 'a'..'z' -> rawLabel.uppercase()
                    else -> rawLabel
                }
                textPaint.textSize = if (isDualLetter || rawLabel.length == 1) h * 0.080f else h * 0.066f
                val baseline = (top + bottom) / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(displayLabel, (left + right) / 2f, baseline, textPaint)
            }
        }

        if (qrZoomed && matrix != null) {
            canvas.drawRect(0f, 0f, w, h, overlayPaint)
            val bigSize = h * 0.68f
            val bx = (w - bigSize) / 2f
            val by = h * 0.08f
            drawQrBox(canvas, matrix, bx, by, bigSize, focused = true)

            textPaint.textSize = h * 0.065f
            canvas.drawText(
                "手机相机 / 微信扫码直接输入  ($qrUrl)  ·  按返回键关闭",
                w / 2f,
                by + bigSize + h * 0.13f,
                textPaint
            )
        }
    }

    private fun drawQrBox(
        canvas: Canvas,
        matrix: BitMatrix,
        left: Float,
        top: Float,
        size: Float,
        focused: Boolean
    ) {
        val corner = (size * 0.10f).coerceAtMost(18f)
        if (focused) {
            canvas.drawRoundRect(
                left - 5f, top - 5f, left + size + 5f, top + size + 5f,
                corner + 4f, corner + 4f, focusStrokePaint
            )
        }
        canvas.drawRoundRect(left, top, left + size, top + size, corner, corner, qrCardPaint)

        val matrixW = matrix.width
        val totalModules = matrixW + 4
        val cell = size / totalModules
        val startX = left + cell * 2f
        val startY = top + cell * 2f

        for (y in 0 until matrixW) {
            val py = startY + y * cell
            val pyEnd = py + cell + 0.4f
            for (x in 0 until matrixW) {
                if (matrix.get(x, y)) {
                    val px = startX + x * cell
                    canvas.drawRect(px, py, px + cell + 0.4f, pyEnd, qrDarkPaint)
                }
            }
        }
    }

    fun handleDpadKey(keyCode: Int): Boolean {
        if (qrZoomed) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                qrZoomed = false
                invalidate()
                return true
            }
            return false
        }

        if (qrFocused) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    qrFocused = false; invalidate(); return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (candidates.isNotEmpty()) {
                        qrFocused = false
                        inCandidateBar = true
                        candIndex = candidates.size - 1
                    } else {
                        qrFocused = false
                        keyCol = (activeGrid()[0].size - 2).coerceAtLeast(0)
                    }
                    invalidate(); return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    qrZoomed = true; invalidate(); return true
                }
            }
            return false
        }

        if (inCandidateBar) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (candIndex > 0) candIndex-- else { onPageTurn(false); candIndex = 0 }
                    invalidate(); return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (candIndex < candidates.size - 1) {
                        candIndex++
                    } else if (qrMatrix != null) {
                        inCandidateBar = false
                        qrFocused = true
                    } else {
                        onPageTurn(true); candIndex = 0
                    }
                    invalidate(); return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    inCandidateBar = false; invalidate(); return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    onCandidatePick(candIndex); return true
                }
            }
            return false
        }

        val colCount = activeGrid()[0].size
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (keyRow > 0) {
                    keyRow--
                } else if (keyCol == colCount - 1 && qrMatrix != null) {
                    qrFocused = true
                } else if (candidates.isNotEmpty()) {
                    inCandidateBar = true; candIndex = 0
                } else {
                    keyRow = 3
                }
                invalidate(); return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> { keyRow = (keyRow + 1) % 4; invalidate(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { keyCol = (keyCol + colCount - 1) % colCount; invalidate(); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { keyCol = (keyCol + 1) % colCount; invalidate(); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                triggerCurrentKey(); return true
            }
        }
        return false
    }

    private fun triggerCurrentKey() {
        val label = activeGrid()[keyRow][keyCol]
        when (label) {
            "26键" -> {
                prefer14Key = false
                onSchemaChange(false)
                switchMode(LayoutMode.PINYIN_26)
            }
            "14键" -> {
                prefer14Key = true
                onSchemaChange(true)
                switchMode(LayoutMode.PINYIN_14)
            }
            "英文" -> { onClear(); switchMode(LayoutMode.ENGLISH_26) }
            "中文" -> {
                onClear()
                onSchemaChange(prefer14Key)
                switchMode(if (prefer14Key) LayoutMode.PINYIN_14 else LayoutMode.PINYIN_26)
            }
            "123" -> { onClear(); switchMode(LayoutMode.SYMBOL) }
            "大写" -> {
                englishUppercase = !englishUppercase
                onEnglishCaseChange(englishUppercase)
                invalidate()
            }
            "分词'" -> onCharKey('\'', true)
            "空格" -> onSpace()
            "清空" -> onClear()
            "退格" -> onBackspace()
            "确认" -> onAction()
            else -> {
                val isPinyin = currentMode == LayoutMode.PINYIN_14 || currentMode == LayoutMode.PINYIN_26
                val ch = when {
                    currentMode == LayoutMode.PINYIN_14 && label[0] in 'A'..'Z' -> label[0].lowercaseChar()
                    currentMode == LayoutMode.ENGLISH_26 && englishUppercase && label[0] in 'a'..'z' -> label[0].uppercaseChar()
                    else -> label[0]
                }
                onCharKey(ch, isPinyin)
            }
        }
    }
}
