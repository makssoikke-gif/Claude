package com.example.upscale

/**
 * Убирает цветной шум: сглаживает только цветность, ориентируясь на границы в яркости
 * (быстрый guided filter на уменьшенной копии). Яркость каждого пикселя не меняется.
 * Без зависимостей от Android, чтобы алгоритм можно было проверить на компьютере.
 */
object Chroma {
    /** step: во сколько раз уменьшать для расчёта; radius: окно на уменьшенной копии. */
    data class Strength(val step: Int, val radius: Int, val eps: Float)

    /** mode: 0 выкл, 1 по ISO, 2 всегда. iso = 0, если неизвестно. */
    fun strength(mode: Int, iso: Int): Strength? = when {
        mode == 0 -> null
        iso >= 2000 -> Strength(4, 6, 200f)
        iso >= 800 -> Strength(4, 4, 150f)
        mode == 2 -> Strength(4, 3, 120f)
        iso >= 300 -> Strength(2, 4, 80f)
        else -> null
    }

    private const val STRIP = 64

    /**
     * read/write работают полосами строк ARGB (rows * width пикселей), поэтому
     * даже 50 Мп обрабатываются без второй копии кадра в памяти.
     */
    fun clean(width: Int, height: Int, s: Strength,
        read: (y0: Int, rows: Int, out: IntArray) -> Unit,
        write: (y0: Int, rows: Int, pixels: IntArray) -> Unit) {
        // расчётная копия не больше ~1.2 Мп, иначе на больших кадрах не хватит памяти
        val step = maxOf(s.step, kotlin.math.ceil(kotlin.math.sqrt(width.toDouble() * height / 1_200_000)).toInt())
        val radius = maxOf(2, s.radius * s.step / step)
        val sw = (width + step - 1) / step
        val sh = (height + step - 1) / step
        if (sw < 2 || sh < 2) return
        val y = FloatArray(sw * sh)
        val cb = FloatArray(sw * sh)
        val cr = FloatArray(sw * sh)
        val count = IntArray(sw * sh)
        val buf = IntArray(width * STRIP)
        for (y0 in 0 until height step STRIP) {
            val rows = minOf(STRIP, height - y0)
            read(y0, rows, buf)
            for (j in 0 until rows) {
                val row = (y0 + j) / step * sw
                for (i in 0 until width) {
                    val p = buf[j * width + i]
                    val r = p shr 16 and 255
                    val g = p shr 8 and 255
                    val b = p and 255
                    val l = 0.299f * r + 0.587f * g + 0.114f * b
                    val at = row + i / step
                    y[at] += l
                    cb[at] += b - l
                    cr[at] += r - l
                    count[at]++
                }
            }
        }
        for (i in y.indices) {
            y[i] /= count[i].toFloat()
            cb[i] /= count[i].toFloat()
            cr[i] /= count[i].toFloat()
        }

        // guided filter: цвет = a * яркость + b в каждом окне
        val meanY = box(y, sw, sh, radius)
        val varY = box(FloatArray(y.size) { y[it] * y[it] }, sw, sh, radius)
        for (i in varY.indices) varY[i] -= meanY[i] * meanY[i]
        fun fit(c: FloatArray): Pair<FloatArray, FloatArray> {
            val meanC = box(c, sw, sh, radius)
            val cov = box(FloatArray(c.size) { y[it] * c[it] }, sw, sh, radius)
            val a = FloatArray(c.size) { (cov[it] - meanY[it] * meanC[it]) / (maxOf(varY[it], 0f) + s.eps) }
            val b = FloatArray(c.size) { meanC[it] - a[it] * meanY[it] }
            return box(a, sw, sh, radius) to box(b, sw, sh, radius)
        }
        val (aB, bB) = fit(cb)
        val (aR, bR) = fit(cr)

        // координаты билинейной интерполяции коэффициентов
        val x0 = IntArray(width)
        val x1 = IntArray(width)
        val fx = FloatArray(width)
        for (i in 0 until width) {
            val pos = ((i + 0.5f) / step - 0.5f).coerceIn(0f, sw - 1f)
            x0[i] = pos.toInt()
            x1[i] = minOf(x0[i] + 1, sw - 1)
            fx[i] = pos - x0[i]
        }
        for (start in 0 until height step STRIP) {
            val rows = minOf(STRIP, height - start)
            read(start, rows, buf)
            for (j in 0 until rows) {
                val pos = ((start + j + 0.5f) / step - 0.5f).coerceIn(0f, sh - 1f)
                val top = pos.toInt() * sw
                val bottom = minOf(pos.toInt() + 1, sh - 1) * sw
                val fy = pos - pos.toInt()
                for (i in 0 until width) {
                    val p = buf[j * width + i]
                    val r = p shr 16 and 255
                    val g = p shr 8 and 255
                    val b = p and 255
                    val l = 0.299f * r + 0.587f * g + 0.114f * b
                    fun at(m: FloatArray): Float {
                        val u = m[top + x0[i]] + (m[top + x1[i]] - m[top + x0[i]]) * fx[i]
                        val v = m[bottom + x0[i]] + (m[bottom + x1[i]] - m[bottom + x0[i]]) * fx[i]
                        return u + (v - u) * fy
                    }
                    val newB = at(aB) * l + at(bB)
                    val newR = at(aR) * l + at(bR)
                    val red = (l + newR + 0.5f).toInt().coerceIn(0, 255)
                    val blue = (l + newB + 0.5f).toInt().coerceIn(0, 255)
                    // зелёный из уравнения яркости, так она сохраняется
                    val green = (l - (0.299f * newR + 0.114f * newB) / 0.587f + 0.5f).toInt().coerceIn(0, 255)
                    buf[j * width + i] = (p and -0x1000000) or (red shl 16) or (green shl 8) or blue
                }
            }
            write(start, rows, buf)
        }
    }

    /** Среднее по квадратному окну скользящими суммами. */
    private fun box(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size)
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            for (i in -r..r) sum += src[row + i.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[row + x] = sum / (2 * r + 1)
                sum += src[row + minOf(x + r + 1, w - 1)] - src[row + maxOf(x - r, 0)]
            }
        }
        val out = FloatArray(src.size)
        for (x in 0 until w) {
            var sum = 0f
            for (i in -r..r) sum += tmp[i.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out[y * w + x] = sum / (2 * r + 1)
                sum += tmp[minOf(y + r + 1, h - 1) * w + x] - tmp[maxOf(y - r, 0) * w + x]
            }
        }
        return out
    }
}
