package com.example.upscale

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.*
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import kotlin.math.*

const val ACCENT = 0xFFFFC107.toInt()

fun View.dp(v: Float) = v * resources.displayMetrics.density

/** Кадр 3:4 по центру свободного места. */
class AspectFrame(context: Context) : FrameLayout(context) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        var w = MeasureSpec.getSize(widthSpec)
        var h = w * 4 / 3
        val limit = MeasureSpec.getSize(heightSpec)
        if (h > limit) { h = limit; w = h * 3 / 4 }
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }
}

/** Сетка, рамка фокуса и отсчёт таймера. */
class Overlay(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var focus: PointF? = null
    private val hide = Runnable { focus = null; invalidate() }
    var grid = false
        set(v) { field = v; invalidate() }
    var countdown = 0
        set(v) { field = v; invalidate() }

    fun showFocus(x: Float, y: Float) {
        focus = PointF(x, y)
        removeCallbacks(hide)
        postDelayed(hide, 1500)
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        paint.style = Paint.Style.STROKE
        if (grid) {
            paint.color = 0x66FFFFFF
            paint.strokeWidth = dp(1f)
            for (i in 1..2) {
                c.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), paint)
                c.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, paint)
            }
        }
        focus?.let {
            paint.color = ACCENT
            paint.strokeWidth = dp(2f)
            c.drawCircle(it.x, it.y, dp(34f), paint)
        }
        if (countdown > 0) {
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            paint.textSize = dp(96f)
            paint.textAlign = Paint.Align.CENTER
            c.drawText("$countdown", width / 2f, height / 2f, paint)
        }
    }
}

/** Кнопки зума; при горизонтальном свайпе превращаются в колесо с логарифмической шкалой. */
@SuppressLint("ViewConstructor")
class ZoomWheel(context: Context, private val onZoom: (Float) -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var minZoom = 1f
        set(v) { field = v; invalidate() }
    private val maxZoom = 30f
    var zoom = 1f
        private set
    private var wheel = false
    private var downX = 0f
    private var lastX = 0f
    private var animator: ValueAnimator? = null
    private val close = Runnable { wheel = false; invalidate() }

    // градусов дуги на каждое удвоение зума
    private val perOctave = 17f

    private fun presets() = (if (minZoom < 0.99f) listOf(minZoom) else emptyList()) + listOf(1f, 2f, 5f, 10f, 30f)

    fun set(value: Float) {
        val v = value.coerceIn(minZoom, maxZoom)
        if (v == zoom) return
        if (v.toInt() != zoom.toInt()) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        zoom = v
        invalidate()
        onZoom(v)
    }

    private fun label(v: Float) = if (v < 9.95f && abs(v - v.roundToInt()) > 0.05f) "%.1f".format(v) else "${v.roundToInt()}"

    private fun animateTo(target: Float) {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(ln(zoom), ln(target)).apply {
            duration = 250
            addUpdateListener { set(exp(it.animatedValue as Float)) }
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                animator?.cancel()
                removeCallbacks(close)
                downX = e.x
                lastX = e.x
            }
            MotionEvent.ACTION_MOVE -> {
                if (!wheel && abs(e.x - downX) > dp(8f)) wheel = true
                if (wheel) {
                    // тянем шкалу влево, зум растёт
                    set(zoom * 2f.pow((lastX - e.x) / dp(60f)))
                    invalidate()
                }
                lastX = e.x
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (wheel) postDelayed(close, 1200)
                else if (e.actionMasked == MotionEvent.ACTION_UP) {
                    val list = presets()
                    val step = dp(46f)
                    val i = ((e.x - (width - step * list.size) / 2) / step).toInt()
                    if (i in list.indices) animateTo(list[i])
                }
            }
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.DEFAULT_BOLD
        if (wheel) drawWheel(c) else drawPresets(c)
    }

    private fun drawPresets(c: Canvas) {
        val list = presets()
        val step = dp(46f)
        var x = (width - step * list.size) / 2 + step / 2
        val y = height - dp(30f)
        val selected = list.indexOfLast { zoom >= it - 0.01f }.coerceAtLeast(0)
        for ((i, value) in list.withIndex()) {
            val on = i == selected
            paint.color = 0x88000000.toInt()
            c.drawCircle(x, y, dp(if (on) 20f else 15f), paint)
            paint.color = if (on) ACCENT else Color.WHITE
            paint.textSize = dp(if (on) 14f else 12f)
            c.drawText(if (on) label(zoom) + "×" else label(value), x, y + paint.textSize / 3, paint)
            x += step
        }
    }

    private fun drawWheel(c: Canvas) {
        val radius = width * 0.9f
        val cx = width / 2f
        val cy = dp(46f) + radius
        paint.color = 0x99000000.toInt()
        c.drawCircle(cx, cy, radius + dp(8f), paint)
        val now = log2(zoom)
        var v = log2(minZoom)
        val marks = presets()
        fun point(value: Float, r: Float): PointF {
            val a = Math.toRadians(((log2(value) - now) * perOctave - 90).toDouble())
            return PointF(cx + r * cos(a).toFloat(), cy + r * sin(a).toFloat())
        }
        paint.strokeWidth = dp(1f)
        paint.color = 0xAAFFFFFF.toInt()
        while (v <= log2(maxZoom) + 0.001f) {
            val value = 2f.pow(v)
            val a = point(value, radius)
            val b = point(value, radius - dp(9f))
            c.drawLine(a.x, a.y, b.x, b.y, paint)
            v += 0.125f
        }
        paint.textSize = dp(13f)
        for (mark in marks) {
            paint.color = Color.WHITE
            paint.strokeWidth = dp(2f)
            val a = point(mark, radius)
            val b = point(mark, radius - dp(16f))
            c.drawLine(a.x, a.y, b.x, b.y, paint)
            val t = point(mark, radius - dp(32f))
            c.drawText(label(mark), t.x, t.y, paint)
        }
        paint.color = ACCENT
        paint.strokeWidth = dp(3f)
        c.drawLine(cx, dp(30f), cx, dp(62f), paint)
        paint.textSize = dp(20f)
        c.drawText("%.1f×".format(zoom), cx, dp(24f), paint)
    }
}

/** Белая кнопка затвора с кольцом. */
class Shutter(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun setPressed(pressed: Boolean) { super.setPressed(pressed); invalidate() }
    override fun onDraw(c: Canvas) {
        val r = min(width, height) / 2f
        paint.color = Color.WHITE
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(4f)
        c.drawCircle(width / 2f, height / 2f, r - dp(2f), paint)
        paint.style = Paint.Style.FILL
        c.drawCircle(width / 2f, height / 2f, r - dp(if (isPressed) 14f else 9f), paint)
    }
}
