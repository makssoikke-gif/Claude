package com.example.upscale

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.*

const val ACCENT = 0xFFFFC107.toInt()

fun View.dp(v: Float) = v * resources.displayMetrics.density

/** Окно видоискателя: превью 3:4 заполняет его целиком, лишнее обрезается. */
class Viewfinder(context: Context, private val texture: View, private val overlay: View) : ViewGroup(context) {
    /** сюда ставится превью видео, поверх фото-превью */
    val video = FrameLayout(context)

    init { addView(texture); addView(video); addView(overlay) }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val h = MeasureSpec.getSize(heightSpec)
        setMeasuredDimension(w, h)
        val tw = maxOf(w, ceil(h * 3 / 4f).toInt())
        texture.measure(exactly(tw), exactly(tw * 4 / 3))
        video.measure(exactly(w), exactly(h))
        overlay.measure(exactly(w), exactly(h))
    }

    private fun exactly(v: Int) = MeasureSpec.makeMeasureSpec(v, MeasureSpec.EXACTLY)

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val x = (r - l - texture.measuredWidth) / 2
        val y = (b - t - texture.measuredHeight) / 2
        texture.layout(x, y, x + texture.measuredWidth, y + texture.measuredHeight)
        video.layout(0, 0, r - l, b - t)
        overlay.layout(0, 0, r - l, b - t)
    }
}

/** Видоискатель лежит под панелями: место ему задаёт пустой слот, а 16:9 может заезжать под кнопки. */
@SuppressLint("ViewConstructor")
class CameraRoot(context: Context, private val finder: View, private val column: ViewGroup, private val slot: View,
    private val menu: View, private val menuTop: Int) : FrameLayout(context) {
    /** высота / ширина */
    var ratio = 4f / 3f
        set(v) { if (field != v) { field = v; requestLayout() } }

    init {
        addView(finder)
        addView(column)
        addView(menu, LayoutParams(-1, -2).apply { setMargins(dp(8f).toInt(), menuTop, dp(8f).toInt(), 0) })
    }

    // раскладываем сами: лишний проход с другим размером сбрасывал бы буфер превью
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val areaTop = paddingTop
        val areaBottom = bottom - top - paddingBottom
        val areaWidth = right - left - paddingLeft - paddingRight
        column.layout(paddingLeft, areaTop, paddingLeft + column.measuredWidth, areaTop + column.measuredHeight)
        val margin = dp(8f).toInt()
        menu.layout(paddingLeft + margin, areaTop + menuTop,
            paddingLeft + margin + menu.measuredWidth, areaTop + menuTop + menu.measuredHeight)
        var w = areaWidth
        var h = (w * ratio).toInt()
        if (h > areaBottom - areaTop) { h = areaBottom - areaTop; w = (h / ratio).toInt() }
        val center = column.top + (slot.top + slot.bottom) / 2
        val y = (center - h / 2).coerceIn(areaTop, maxOf(areaTop, areaBottom - h))
        val x = paddingLeft + (areaWidth - w) / 2
        finder.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        finder.layout(x, y, x + w, y + h)
    }
}

/** Уголки кадра, сетка, рамка фокуса с ползунком яркости и отсчёт таймера. */
class Overlay(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var focus: PointF? = null
    private val hide = Runnable { focus = null; invalidate() }
    var locked = false
        private set
    var grid = false
        set(v) { field = v; invalidate() }
    var countdown = 0
        set(v) { field = v; invalidate() }
    /** положение солнца на ползунке 0..1; меньше нуля: ползунка нет */
    var brightness = -1f
        set(v) { field = v; invalidate() }

    val hasFocus get() = focus != null

    fun showFocus(x: Float, y: Float, lock: Boolean) {
        focus = PointF(x, y)
        locked = lock
        keep()
        invalidate()
    }

    /** Обычная рамка гаснет сама, заблокированная остаётся. */
    fun keep() {
        removeCallbacks(hide)
        if (!locked) postDelayed(hide, 3000)
    }

    fun hold() = removeCallbacks(hide)

    fun hideFocus() {
        removeCallbacks(hide)
        focus = null
        locked = false
        invalidate()
    }

    val sliderLength get() = dp(120f)

    private fun sliderX(f: PointF) = if (f.x + dp(72f) < width) f.x + dp(56f) else f.x - dp(56f)

    fun onSlider(x: Float, y: Float): Boolean {
        val f = focus ?: return false
        return brightness >= 0f && abs(x - sliderX(f)) < dp(24f) && abs(y - f.y) < sliderLength / 2 + dp(20f)
    }

    private fun corners(c: Canvas, l: Float, t: Float, r: Float, b: Float, arm: Float) {
        for ((x, dx) in listOf(l to arm, r to -arm)) for ((y, dy) in listOf(t to arm, b to -arm)) {
            c.drawLine(x, y, x + dx, y, paint)
            c.drawLine(x, y, x, y + dy, paint)
        }
    }

    override fun onDraw(c: Canvas) {
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = 0x66FFFFFF
        paint.strokeWidth = dp(1.5f)
        val edge = dp(1f)
        corners(c, edge, edge, width - edge, height - edge, dp(24f))
        if (grid) {
            paint.strokeWidth = dp(1f)
            for (i in 1..2) {
                c.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), paint)
                c.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, paint)
            }
        }
        focus?.let { drawFocus(c, it) }
        if (countdown > 0) {
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            paint.textSize = dp(96f)
            paint.textAlign = Paint.Align.CENTER
            c.drawText("$countdown", width / 2f, height / 2f, paint)
        }
    }

    private fun drawFocus(c: Canvas, f: PointF) {
        paint.style = Paint.Style.STROKE
        paint.color = ACCENT
        paint.strokeWidth = dp(2f)
        val half = dp(36f)
        corners(c, f.x - half, f.y - half, f.x + half, f.y + half, dp(13f))
        if (locked) {
            c.drawArc(f.x - dp(5f), f.y - dp(11f), f.x + dp(5f), f.y + dp(3f), 180f, 180f, false, paint)
            paint.style = Paint.Style.FILL
            c.drawRect(f.x - dp(8f), f.y - dp(3f), f.x + dp(8f), f.y + dp(8f), paint)
        }
        if (brightness < 0f) return
        val x = sliderX(f)
        val top = f.y - sliderLength / 2
        val sun = f.y + sliderLength / 2 - brightness * sliderLength
        val gap = dp(15f)
        paint.style = Paint.Style.STROKE
        paint.color = 0x88FFC107.toInt()
        if (sun - gap > top) c.drawLine(x, top, x, sun - gap, paint)
        if (sun + gap < top + sliderLength) c.drawLine(x, sun + gap, x, top + sliderLength, paint)
        paint.color = ACCENT
        for (i in 0..7) {
            val a = i * Math.PI / 4
            val dx = cos(a).toFloat()
            val dy = sin(a).toFloat()
            c.drawLine(x + dx * dp(8f), sun + dy * dp(8f), x + dx * dp(11f), sun + dy * dp(11f), paint)
        }
        paint.style = Paint.Style.FILL
        c.drawCircle(x, sun, dp(5f), paint)
    }
}

/** Значки кнопок, нарисованные линиями. */
@SuppressLint("ViewConstructor")
class Icon(context: Context, private val kind: Kind) : View(context) {
    enum class Kind { FLASH, IMPORT, CHEVRON, EXPOSURE, WAND, FLIP, SERIES, HANDLE }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var color = Color.WHITE
        set(v) { field = v; invalidate() }
    /** вспышка: 0 выкл, 1 авто, 2 вкл; серия: число кадров */
    var state = 0
        set(v) { field = v; invalidate() }

    override fun onDraw(c: Canvas) {
        c.translate(width / 2f, height / 2f)
        val u = dp(1f)
        paint.color = color
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2 * u
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = c.drawLine(x1 * u, y1 * u, x2 * u, y2 * u, paint)
        fun text(s: String, x: Float, y: Float, size: Float) {
            paint.style = Paint.Style.FILL
            paint.textSize = size * u
            paint.textAlign = Paint.Align.CENTER
            paint.typeface = Typeface.DEFAULT_BOLD
            c.drawText(s, x * u, y * u, paint)
        }
        when (kind) {
            Kind.FLASH -> {
                val bolt = Path().apply {
                    moveTo(2 * u, -12 * u); lineTo(-7 * u, 2 * u); lineTo(-1 * u, 2 * u)
                    lineTo(-2 * u, 12 * u); lineTo(7 * u, -2 * u); lineTo(1 * u, -2 * u); close()
                }
                if (state == 3) paint.style = Paint.Style.FILL_AND_STROKE
                c.drawPath(bolt, paint)
                paint.style = Paint.Style.STROKE
                if (state == 0) line(-9f, -11f, 9f, 11f)
                if (state == 1) text("A", 10f, 12f, 11f)
            }
            Kind.IMPORT -> {
                c.drawRoundRect(-11 * u, -10 * u, 11 * u, 10 * u, 3 * u, 3 * u, paint)
                line(-8f, 6f, -2f, -1f); line(-2f, -1f, 2f, 3f); line(2f, 3f, 5f, 0f); line(5f, 0f, 9f, 5f)
                c.drawCircle(4 * u, -4 * u, 2 * u, paint)
            }
            Kind.CHEVRON -> {
                paint.style = Paint.Style.FILL
                paint.color = 0xFF262626.toInt()
                c.drawRoundRect(-22 * u, -15 * u, 22 * u, 15 * u, 15 * u, 15 * u, paint)
                paint.style = Paint.Style.STROKE
                paint.color = color
                line(-7f, -3f, 0f, 4f); line(0f, 4f, 7f, -3f)
            }
            Kind.EXPOSURE -> {
                c.drawCircle(0f, 0f, 11 * u, paint)
                line(-4f, -3f, 4f, -3f); line(0f, -7f, 0f, 1f); line(-4f, 5f, 4f, 5f)
            }
            Kind.WAND -> {
                line(-1f, -1f, 10f, 10f)
                line(-3f, -11f, -3f, -7f); line(-11f, -3f, -7f, -3f); line(-9f, -9f, -6f, -6f)
                line(4f, -10f, 2f, -7f); line(-10f, 4f, -7f, 2f)
            }
            Kind.FLIP -> {
                line(-9f, 9f, -9f, -10f); line(-13f, -6f, -9f, -10f); line(-5f, -6f, -9f, -10f)
                line(-9f, 9f, -1f, 9f)
                line(9f, -9f, 9f, 10f); line(5f, 6f, 9f, 10f); line(13f, 6f, 9f, 10f)
                line(9f, -9f, 1f, -9f)
            }
            Kind.SERIES -> {
                c.drawRoundRect(-12 * u, -5 * u, 3 * u, 10 * u, 2 * u, 2 * u, paint)
                line(-8f, -9f, 7f, -9f); line(7f, -9f, 7f, 6f)
                text("$state", 14f, -2f, 11f)
            }
            Kind.HANDLE -> {
                paint.strokeWidth = 3 * u
                paint.color = 0xAAFFFFFF.toInt()
                line(-14f, 0f, 14f, 0f)
            }
        }
    }
}

/** Кнопки зума; при горизонтальном свайпе превращаются в колесо с логарифмической шкалой. */
@SuppressLint("ViewConstructor")
class ZoomWheel(context: Context, private val onZoom: (Float) -> Unit) : View(context) {
    /** сообщает, развёрнуто ли колесо: боковые кнопки на это время прячутся */
    var onWheel: (Boolean) -> Unit = {}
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
    private val close = Runnable { wheel = false; onWheel(false); invalidate() }

    // градусов дуги на каждое удвоение зума
    private val perOctave = 17f

    private fun presets() = (if (minZoom < 0.99f) listOf(minZoom) else emptyList()) + listOf(1f, 2f, 4f)
    private fun marks() = presets() + listOf(10f, 30f)

    fun set(value: Float) {
        val v = value.coerceIn(minZoom, maxZoom)
        if (v == zoom) return
        if (v.toInt() != zoom.toInt()) Feel.tick()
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
                if (!wheel && e.y < height - dp(56f)) return false
                parent.requestDisallowInterceptTouchEvent(true)
                animator?.cancel()
                removeCallbacks(close)
                downX = e.x
                lastX = e.x
            }
            MotionEvent.ACTION_MOVE -> {
                if (!wheel && abs(e.x - downX) > dp(8f)) { wheel = true; onWheel(true) }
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
        val y = height - dp(28f)
        val selected = list.indexOfLast { zoom >= it - 0.01f }.coerceAtLeast(0)
        paint.setShadowLayer(dp(4f), 0f, 0f, Color.BLACK)
        for ((i, value) in list.withIndex()) {
            val on = i == selected
            paint.color = if (on) ACCENT else Color.WHITE
            paint.textSize = dp(if (on) 16f else 15f)
            c.drawText(if (on) label(zoom) + "x" else label(value), x, y + paint.textSize / 3, paint)
            x += step
        }
        paint.clearShadowLayer()
    }

    private fun drawWheel(c: Canvas) {
        val radius = width * 0.9f
        val cx = width / 2f
        val cy = dp(46f) + radius
        paint.color = 0x99000000.toInt()
        c.drawCircle(cx, cy, radius + dp(8f), paint)
        val now = log2(zoom)
        var v = log2(minZoom)
        val marks = marks()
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

class Shutter(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var redness = 0f
    private var square = 0f
    private var morph: ValueAnimator? = null

    /** режим видео: внутри красный круг, во время записи квадрат */
    fun state(video: Boolean, recording: Boolean) {
        val red = if (video) 1f else 0f
        val stop = if (recording) 1f else 0f
        if (red == redness && stop == square) return
        val fromRed = redness
        val fromSquare = square
        morph?.cancel()
        morph = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            addUpdateListener {
                val k = it.animatedValue as Float
                redness = fromRed + (red - fromRed) * k
                square = fromSquare + (stop - fromSquare) * k
                invalidate()
            }
            start()
        }
    }

    override fun setPressed(pressed: Boolean) { super.setPressed(pressed); invalidate() }
    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f
        paint.color = Color.WHITE
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(4f)
        c.drawCircle(cx, cy, r - dp(2f), paint)
        paint.style = Paint.Style.FILL
        paint.color = ArgbEvaluator().evaluate(redness, Color.WHITE, 0xFFF44336.toInt()) as Int
        val full = r - dp(if (isPressed) 14f else 9f)
        val half = full + (r * 0.4f - full) * square
        c.drawRoundRect(cx - half, cy - half, cx + half, cy + half,
            half + (dp(7f) - half) * square, half + (dp(7f) - half) * square, paint)
    }
}
