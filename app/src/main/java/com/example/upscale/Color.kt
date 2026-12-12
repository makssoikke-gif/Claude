package com.example.upscale

import android.graphics.*

/** Параметры цвета, снятые в момент снимка. */
class Look(val mode: Int, val temperature: Int, val tint: Int, val saturation: Int, val contrast: Int, val brightness: Int) {
    constructor(p: Prefs) : this(p.colorMode, p.color("temp"), p.color("tint"), p.color("sat"), p.color("contrast"), p.color("bright"))

    val active get() = mode != 0

    fun manualMatrix(): ColorMatrix {
        val t = temperature / 100f
        val g = tint / 100f
        val m = ColorMatrix().apply { setSaturation(1 + saturation / 100f) }
        m.postConcat(ColorMatrix().apply { setScale(1 + 0.25f * t, 1 - 0.2f * g, 1 - 0.25f * t, 1f) })
        val k = 1 + contrast / 200f
        val shift = 128 * (1 - k) + brightness * 0.6f
        m.postConcat(ColorMatrix(floatArrayOf(
            k, 0f, 0f, 0f, shift,
            0f, k, 0f, 0f, shift,
            0f, 0f, k, 0f, shift,
            0f, 0f, 0f, 1f, 0f)))
        return m
    }

    /** Авто: мягкий баланс белого по «серому миру» и растяжка уровней. */
    private fun autoMatrix(source: Bitmap): ColorMatrix {
        val small = Bitmap.createScaledBitmap(source, 128, 128, true)
        val px = IntArray(128 * 128).also { small.getPixels(it, 0, 128, 0, 0, 128, 128) }
        var r = 0L
        var g = 0L
        var b = 0L
        val histogram = IntArray(256)
        for (p in px) {
            val pr = p shr 16 and 255
            val pg = p shr 8 and 255
            val pb = p and 255
            r += pr; g += pg; b += pb
            histogram[(pr * 3 + pg * 6 + pb) / 10]++
        }
        val gray = (r + g + b) / 3f
        fun gain(sum: Long) = (1 + (gray / maxOf(sum, 1L) - 1) * 0.5f).coerceIn(0.85f, 1.18f)
        fun percentile(share: Float): Int {
            var seen = 0
            for (i in 0..255) { seen += histogram[i]; if (seen >= px.size * share) return i }
            return 255
        }
        val low = percentile(0.005f).coerceAtMost(30)
        val high = percentile(0.995f).coerceAtLeast(215)
        val k = 255f / (high - low)
        val m = ColorMatrix().apply { setScale(gain(r), gain(g), gain(b), 1f) }
        m.postConcat(ColorMatrix(floatArrayOf(
            k, 0f, 0f, 0f, -low * k,
            0f, k, 0f, 0f, -low * k,
            0f, 0f, k, 0f, -low * k,
            0f, 0f, 0f, 1f, 0f)))
        return m
    }

    fun apply(source: Bitmap): Bitmap {
        if (!active) return source
        val matrix = if (mode == 1) autoMatrix(source) else manualMatrix()
        val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(source, 0f, 0f, Paint().apply { colorFilter = ColorMatrixColorFilter(matrix) })
        return out
    }
}
