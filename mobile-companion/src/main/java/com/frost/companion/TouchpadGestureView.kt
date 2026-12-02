package com.frost.companion

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 大尺寸毛玻璃手势触控滑动板：
 * - 模式 A（默认）：丝滑步进方向键模式（手指上下左右连续滑动连发 ↑↓←→，轻点=确认，双指轻点=返回，长按=菜单）
 * - 模式 B：电视真实滑屏模式（将滑动手势映射为电视屏幕坐标滑动，适合短视频/网页滚动）
 */
class TouchpadGestureView(
    context: Context,
    private val onStepKey: (Int) -> Unit,
    private val onRealSwipe: (Float, Float, Float, Float, Long) -> Unit,
    private val onCenterTap: () -> Unit,
    private val onTwoFingerBack: () -> Unit,
    private val onLongPressMenu: () -> Unit
) : View(context) {

    var realSwipeMode: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val dp = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())

    private val bgRect = RectF()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D6131A24")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3D81D4FA")
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * dp
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#12FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1f * dp
    }
    private val hintTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99B0BEC5")
        textSize = 14.5f * dp
        textAlign = Paint.Align.CENTER
    }
    private val hintSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6690A4AE")
        textSize = 12f * dp
        textAlign = Paint.Align.CENTER
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 16f * dp
        textAlign = Paint.Align.CENTER
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#884FC3F7")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 4.5f * dp
    }
    private val thumbHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3381D4FA")
        style = Paint.Style.FILL
    }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5581D4FA")
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * dp
    }

    private val trailPoints = ArrayDeque<PointF>()
    private val trailPath = Path()

    private var isTouching = false
    private var touchX = 0f
    private var touchY = 0f
    private var downX = 0f
    private var downY = 0f
    private var lastMoveX = 0f
    private var lastMoveY = 0f
    private var downTimeMs = 0L
    private var maxMoveDist = 0f
    private var steppedInGesture = false
    private var maxPointerCount = 1
    private var longPressTriggered = false

    private var accumDx = 0f
    private var accumDy = 0f

    private var activeArrowDir = 0
    private var rippleRadius = 0f
    private var rippleCx = 0f
    private var rippleCy = 0f

    private val clearArrowRunnable = Runnable {
        activeArrowDir = 0
        invalidate()
    }

    private val longPressRunnable = Runnable {
        if (isTouching && maxPointerCount == 1 && maxMoveDist < 11f * dp && !steppedInGesture) {
            longPressTriggered = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            triggerTapRipple(touchX, touchY)
            onLongPressMenu()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val inset = 2f * dp
        bgRect.set(inset, inset, w - inset, h - inset)
        val radius = 24f * dp
        canvas.drawRoundRect(bgRect, radius, radius, bgPaint)
        canvas.drawRoundRect(bgRect, radius, radius, borderPaint)

        // 中心微弱十字准星辅助线
        val cx = w * 0.5f
        val cy = h * 0.5f
        canvas.drawCircle(cx, cy, 34f * dp, gridPaint)

        // 四向边缘微光指示符
        drawEdgeArrow(canvas, "↑", cx, 26f * dp, activeArrowDir == KeyEvent.KEYCODE_DPAD_UP)
        drawEdgeArrow(canvas, "↓", cx, h - 14f * dp, activeArrowDir == KeyEvent.KEYCODE_DPAD_DOWN)
        drawEdgeArrow(canvas, "←", 22f * dp, cy + 5f * dp, activeArrowDir == KeyEvent.KEYCODE_DPAD_LEFT)
        drawEdgeArrow(canvas, "→", w - 22f * dp, cy + 5f * dp, activeArrowDir == KeyEvent.KEYCODE_DPAD_RIGHT)

        val title = if (realSwipeMode) {
            "真实滑屏手势区 · 滑动电视画面"
        } else {
            "全屏手势触控板 · 上下左右滑动选片"
        }
        val sub = "轻点 = 确认 OK   ·   双指轻点 = 返回   ·   长按 = 菜单"
        canvas.drawText(title, cx, cy - 4f * dp, hintTitlePaint)
        canvas.drawText(sub, cx, cy + 18f * dp, hintSubPaint)

        if (trailPoints.size >= 2) {
            trailPath.reset()
            val first = trailPoints.first()
            trailPath.moveTo(first.x, first.y)
            for (i in 1 until trailPoints.size) {
                val pt = trailPoints[i]
                trailPath.lineTo(pt.x, pt.y)
            }
            canvas.drawPath(trailPath, trailPaint)
        }

        if (isTouching) {
            canvas.drawCircle(touchX, touchY, 22f * dp, thumbHaloPaint)
        }

        if (rippleRadius > 0f) {
            canvas.drawCircle(rippleCx, rippleCy, rippleRadius, ripplePaint)
        }
    }

    private fun drawEdgeArrow(canvas: Canvas, symbol: String, x: Float, y: Float, highlighted: Boolean) {
        arrowPaint.color = if (highlighted) {
            Color.parseColor("#FF81D4FA")
        } else {
            Color.parseColor("#38B0BEC5")
        }
        canvas.drawText(symbol, x, y, arrowPaint)
    }

    private fun flashArrow(keyCode: Int) {
        activeArrowDir = keyCode
        mainHandler.removeCallbacks(clearArrowRunnable)
        mainHandler.postDelayed(clearArrowRunnable, 220)
        invalidate()
    }

    private fun triggerTapRipple(x: Float, y: Float) {
        rippleCx = x
        rippleCy = y
        rippleRadius = 10f * dp
        val anim = object : Runnable {
            override fun run() {
                rippleRadius += 9f * dp
                if (rippleRadius < 56f * dp) {
                    invalidate()
                    mainHandler.postDelayed(this, 16)
                } else {
                    rippleRadius = 0f
                    invalidate()
                }
            }
        }
        mainHandler.post(anim)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 阻止外层 ScrollView 抢夺触控板内的上下滑动手势
                parent?.requestDisallowInterceptTouchEvent(true)
                isTouching = true
                downX = event.x
                downY = event.y
                lastMoveX = event.x
                lastMoveY = event.y
                touchX = event.x
                touchY = event.y
                downTimeMs = event.eventTime
                maxMoveDist = 0f
                steppedInGesture = false
                longPressTriggered = false
                maxPointerCount = 1
                accumDx = 0f
                accumDy = 0f
                trailPoints.clear()
                trailPoints.addLast(PointF(event.x, event.y))

                mainHandler.removeCallbacks(longPressRunnable)
                mainHandler.postDelayed(longPressRunnable, 520)
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount > maxPointerCount) {
                    maxPointerCount = event.pointerCount
                }
                mainHandler.removeCallbacks(longPressRunnable)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (maxPointerCount > 1) return true
                val x = event.x
                val y = event.y
                touchX = x
                touchY = y

                val distFromDown = hypot((x - downX).toDouble(), (y - downY).toDouble()).toFloat()
                if (distFromDown > maxMoveDist) maxMoveDist = distFromDown
                if (maxMoveDist > 11f * dp) {
                    mainHandler.removeCallbacks(longPressRunnable)
                }

                trailPoints.addLast(PointF(x, y))
                while (trailPoints.size > 14) {
                    trailPoints.removeFirst()
                }

                if (!realSwipeMode) {
                    val stepPx = 27f * dp
                    accumDx += (x - lastMoveX)
                    accumDy += (y - lastMoveY)
                    lastMoveX = x
                    lastMoveY = y

                    var guard = 0
                    while ((abs(accumDx) >= stepPx || abs(accumDy) >= stepPx) && guard < 4) {
                        guard++
                        steppedInGesture = true
                        if (abs(accumDx) >= abs(accumDy)) {
                            val key = if (accumDx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                            accumDx += if (accumDx > 0) -stepPx else stepPx
                            accumDy *= 0.32f
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            flashArrow(key)
                            onStepKey(key)
                        } else {
                            val key = if (accumDy > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
                            accumDy += if (accumDy > 0) -stepPx else stepPx
                            accumDx *= 0.32f
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            flashArrow(key)
                            onStepKey(key)
                        }
                    }
                } else {
                    lastMoveX = x
                    lastMoveY = y
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                mainHandler.removeCallbacks(longPressRunnable)
                isTouching = false
                trailPoints.clear()
                val elapsed = (event.eventTime - downTimeMs).coerceAtLeast(40L)

                if (!longPressTriggered) {
                    if (maxPointerCount >= 2 && elapsed < 360L && maxMoveDist < 24f * dp) {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onTwoFingerBack()
                    } else if (realSwipeMode && maxMoveDist >= 20f * dp) {
                        val w = width.coerceAtLeast(1).toFloat()
                        val h = height.coerceAtLeast(1).toFloat()
                        val nx1 = (downX / w).coerceIn(0.08f, 0.92f)
                        val ny1 = (downY / h).coerceIn(0.08f, 0.92f)
                        val nx2 = (event.x / w).coerceIn(0.08f, 0.92f)
                        val ny2 = (event.y / h).coerceIn(0.08f, 0.92f)
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onRealSwipe(nx1, ny1, nx2, ny2, elapsed.coerceIn(90L, 550L))
                    } else if (!steppedInGesture && maxMoveDist < 11f * dp && elapsed < 320L) {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        triggerTapRipple(event.x, event.y)
                        onCenterTap()
                    }
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                mainHandler.removeCallbacks(longPressRunnable)
                isTouching = false
                trailPoints.clear()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
