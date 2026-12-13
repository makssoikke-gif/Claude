package com.example.upscale

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.*
import android.os.VibrationEffect
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt

/** Отклик интерфейса вибромотором: щелчок выбора, нажатие, удар. */
object Feel {
    private var haptics: Haptics? = null

    fun init(context: Context) { if (haptics == null) haptics = Haptics(context.applicationContext) }

    private fun play(primitive: Int, scale: Float) { haptics?.play(Beat(0, primitive, scale)) }
    fun tick() = play(VibrationEffect.Composition.PRIMITIVE_TICK, 0.5f)
    fun click() = play(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.65f)
    fun heavy() = play(VibrationEffect.Composition.PRIMITIVE_THUD, 0.8f)
}

/** Кнопка пружинит под пальцем. Нажатие по-прежнему обрабатывает onClick. */
@SuppressLint("ClickableViewAccessibility")
fun View.springy(): View {
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                Feel.tick()
                v.animate().scaleX(0.88f).scaleY(0.88f).setDuration(80).setInterpolator(DecelerateInterpolator()).start()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                v.animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(OvershootInterpolator(3f)).start()
        }
        false
    }
    return this
}

/** «Мельница» режимов: по кругу, видно три, выбранный посередине. */
@SuppressLint("ViewConstructor")
class ModeWheel(context: Context, private val items: List<Pair<Int, String>>, private val onPick: (Int) -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var position = 0f
    private var animator: ValueAnimator? = null
    private var tracker: VelocityTracker? = null
    private var downX = 0f
    private var downPosition = 0f
    private var dragging = false
    private var ticked = 0
    private var selected = items[0].first

    private val spacing get() = width * 0.3f
    private fun item(index: Int) = items[Math.floorMod(index, items.size)]

    fun show(mode: Int) {
        selected = mode
        val index = items.indexOfFirst { it.first == mode }.coerceAtLeast(0)
        var delta = Math.floorMod(index - position.roundToInt(), items.size)
        if (delta > items.size / 2) delta -= items.size
        animateTo(position.roundToInt() + delta)
    }

    /** Свайп по видоискателю: соседний режим. */
    fun step(direction: Int) = pick(position.roundToInt() + direction)

    private fun pick(index: Int) {
        animateTo(index)
        val mode = item(index).first
        if (mode != selected) {
            selected = mode
            Feel.click()
            onPick(mode)
        }
    }

    private fun animateTo(index: Int) {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(position, index.toFloat()).apply {
            duration = 340
            interpolator = OvershootInterpolator(1.3f)
            addUpdateListener { position = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                animator?.cancel()
                tracker = VelocityTracker.obtain()
                downX = e.x
                downPosition = position
                dragging = false
                ticked = position.roundToInt()
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(e.x - downX) > slop) dragging = true
                if (dragging) {
                    position = downPosition - (e.x - downX) / spacing
                    if (position.roundToInt() != ticked) { ticked = position.roundToInt(); Feel.tick() }
                    invalidate()
                }
            }
        }
        tracker?.addMovement(e)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            tracker?.computeCurrentVelocity(1000)
            val velocity = tracker?.xVelocity ?: 0f
            tracker?.recycle()
            tracker = null
            val target = if (dragging) (position - velocity * 0.1f / spacing).roundToInt()
                .coerceIn(downPosition.roundToInt() - 2, downPosition.roundToInt() + 2)
                else (position + (e.x - width / 2f) / spacing).roundToInt()
            pick(target)
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        val middle = position.roundToInt()
        for (index in middle - 2..middle + 2) {
            val d = index - position
            val away = abs(d)
            if (away > 1.6f) continue
            val near = 1f - minOf(1f, away)
            paint.textSize = dp(14f + 3f * near)
            paint.typeface = if (away < 0.5f) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            paint.color = if (away < 0.5f) ACCENT else Color.WHITE
            paint.alpha = (255 * (if (away <= 1f) 1f - 0.45f * away else 0.55f * (1.6f - away) / 0.6f)).toInt()
            c.drawText(item(index).second, width / 2f + d * spacing, height * 0.55f, paint)
        }
        paint.color = ACCENT
        paint.alpha = 255
        c.drawCircle(width / 2f, height * 0.82f, dp(2.5f), paint)
    }
}
