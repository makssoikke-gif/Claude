package com.example.upscale

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface

/** Подпись модели телефона внизу кадра: белая, а на светлом фоне чёрная. */
object Watermark {
    private const val NAME = "REDMI Note 13"
    private const val BADGE = "Pro 5G"

    /** Возвращает тот же bitmap (если его можно менять) с подписью. */
    fun stamp(source: Bitmap): Bitmap {
        val bitmap = if (source.isMutable) source else source.copy(Bitmap.Config.ARGB_8888, true)
        val unit = minOf(bitmap.width, bitmap.height) / 1000f
        val main = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            textSize = 30f * unit
        }
        val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            textSize = 23f * unit
        }
        val name = main.measureText(NAME)
        val badge = small.measureText(BADGE) + 16f * unit
        val gap = 12f * unit
        val left = (bitmap.width - name - gap - badge) / 2f
        val baseline = bitmap.height - 42f * unit

        // яркость под подписью решает, какого она будет цвета
        val x = left.toInt().coerceIn(0, bitmap.width - 1)
        val y = (baseline - 30f * unit).toInt().coerceIn(0, bitmap.height - 1)
        val w = (name + gap + badge).toInt().coerceIn(1, bitmap.width - x)
        val h = (36f * unit).toInt().coerceIn(1, bitmap.height - y)
        val pixels = IntArray(w * h).also { bitmap.getPixels(it, 0, w, x, y, w, h) }
        var sum = 0L
        for (p in pixels) sum += ((p shr 16 and 255) * 3 + (p shr 8 and 255) * 6 + (p and 255)) / 10
        val color = if (sum / pixels.size > 150) 0xF0000000.toInt() else 0xF0FFFFFF.toInt()

        val canvas = Canvas(bitmap)
        main.color = color
        small.color = color
        canvas.drawText(NAME, left, baseline, main)
        val box = RectF(left + name + gap, baseline - 25f * unit, left + name + gap + badge, baseline + 5f * unit)
        canvas.drawText(BADGE, box.left + 8f * unit, baseline - 2f * unit, small)
        small.style = Paint.Style.STROKE
        small.strokeWidth = 2f * unit
        canvas.drawRoundRect(box, 8f * unit, 8f * unit, small)
        return bitmap
    }
}
