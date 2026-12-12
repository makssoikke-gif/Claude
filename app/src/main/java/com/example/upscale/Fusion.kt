package com.example.upscale

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt

/** Кадр серии: строки читаются по требованию, чтобы не держать всё в куче Java. */
class Frame(val width: Int, val height: Int, val read: (y0: Int, rows: Int, out: IntArray) -> Unit)

/**
 * Многокадровая склейка: выравнивание с долями пикселя, защита от «призраков»
 * и накопление отсчётов на сетке результата. Без зависимостей от Android.
 */
object Fusion {
    private const val NODE = 64
    private const val STRIP = 128

    private class Plane(val w: Int, val h: Int, val v: ByteArray) {
        fun at(x: Int, y: Int) = v[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)].toInt() and 255

        fun sample(x: Float, y: Float): Float {
            val x0 = floor(x).toInt()
            val y0 = floor(y).toInt()
            val fx = x - x0
            val fy = y - y0
            val a = at(x0, y0) + (at(x0 + 1, y0) - at(x0, y0)) * fx
            val b = at(x0, y0 + 1) + (at(x0 + 1, y0 + 1) - at(x0, y0 + 1)) * fx
            return a + (b - a) * fy
        }

        fun half(): Plane {
            val nw = w / 2
            val nh = h / 2
            val out = ByteArray(nw * nh)
            for (y in 0 until nh) for (x in 0 until nw) {
                out[y * nw + x] = ((at(2 * x, 2 * y) + at(2 * x + 1, 2 * y) + at(2 * x, 2 * y + 1) + at(2 * x + 1, 2 * y + 1)) / 4).toByte()
            }
            return Plane(nw, nh, out)
        }
    }

    private fun smooth(p: Plane, x: Float, y: Float) =
        (2 * p.sample(x, y) + p.sample(x - 0.7f, y) + p.sample(x + 0.7f, y) + p.sample(x, y - 0.7f) + p.sample(x, y + 0.7f)) / 6f

    private fun luma(p: Int) = ((p shr 16 and 255) * 3 + (p shr 8 and 255) * 6 + (p and 255)) / 10

    private fun plane(f: Frame): Plane {
        val out = ByteArray(f.width * f.height)
        val buffer = IntArray(f.width * STRIP)
        for (y0 in 0 until f.height step STRIP) {
            val rows = minOf(STRIP, f.height - y0)
            f.read(y0, rows, buffer)
            for (i in 0 until rows * f.width) out[y0 * f.width + i] = luma(buffer[i]).toByte()
        }
        return Plane(f.width, f.height, out)
    }

    private fun sharpness(p: Plane): Long {
        var sum = 0L
        for (y in 1 until p.h - 1 step 3) for (x in 1 until p.w - 1 step 3) {
            sum += abs(p.at(x + 1, y) - p.at(x - 1, y)) + abs(p.at(x, y + 1) - p.at(x, y - 1))
        }
        return sum
    }

    /** Общий сдвиг кадра: пирамида от мелкой копии к полной. */
    private fun global(ref: List<Plane>, other: List<Plane>): Pair<Int, Int> {
        var dx = 0
        var dy = 0
        for (level in ref.indices.reversed()) {
            val a = ref[level]
            val b = other[level]
            val radius = if (level == ref.lastIndex) 10 else 2
            if (level != ref.lastIndex) { dx *= 2; dy *= 2 }
            val step = maxOf(1, maxOf(a.w, a.h) / 200)
            var best = Long.MAX_VALUE
            var bx = dx
            var by = dy
            for (sy in dy - radius..dy + radius) for (sx in dx - radius..dx + radius) {
                var cost = 0L
                for (y in a.h / 8 until a.h * 7 / 8 step step) for (x in a.w / 8 until a.w * 7 / 8 step step) {
                    cost += abs(a.at(x, y) - b.at(x + sx, y + sy))
                }
                if (cost < best) { best = cost; bx = sx; by = sy }
            }
            dx = bx
            dy = by
        }
        return dx to dy
    }

    /** Уточнение сдвига в узле до долей пикселя (Лукас-Канаде). */
    private fun refine(a: Plane, b: Plane, cx: Int, cy: Int, gx: Int, gy: Int): Pair<Float, Float> {
        var dx = gx.toFloat()
        var dy = gy.toFloat()
        repeat(6) {
            var xx = 0f
            var xy = 0f
            var yy = 0f
            var xt = 0f
            var yt = 0f
            var st = 0f
            var sx = 0f
            var sy = 0f
            var n = 0
            for (y in cy - 24 until cy + 24 step 2) for (x in cx - 24 until cx + 24 step 2) {
                // среднее градиентов обоих кадров и лёгкое размытие уменьшают смещение оценки
                val u = x + dx
                val v = y + dy
                val ix = (smooth(a, x + 1f, y.toFloat()) - smooth(a, x - 1f, y.toFloat()) +
                    smooth(b, u + 1, v) - smooth(b, u - 1, v)) / 4f
                val iy = (smooth(a, x.toFloat(), y + 1f) - smooth(a, x.toFloat(), y - 1f) +
                    smooth(b, u, v + 1) - smooth(b, u, v - 1)) / 4f
                val t = smooth(b, u, v) - smooth(a, x.toFloat(), y.toFloat())
                xx += ix * ix; xy += ix * iy; yy += iy * iy
                xt += ix * t; yt += iy * t
                st += t; sx += ix; sy += iy
                n++
            }
            // разница в яркости кадров не должна сдвигать картинку
            xt -= sx * st / n
            yt -= sy * st / n
            val det = xx * yy - xy * xy
            if (det < 1e4f) return dx to dy
            dx -= ((yy * xt - xy * yt) / det).coerceIn(-1f, 1f)
            dy -= ((xx * yt - xy * xt) / det).coerceIn(-1f, 1f)
        }
        return if (abs(dx - gx) > 6 || abs(dy - gy) > 6) gx.toFloat() to gy.toFloat() else dx to dy
    }

    private class Shifts(val cols: Int, val rows: Int, val x: FloatArray, val y: FloatArray, val noise: Float) {
        fun get(values: FloatArray, px: Float, py: Float): Float {
            val gx = (px / NODE - 0.5f).coerceIn(0f, cols - 1f)
            val gy = (py / NODE - 0.5f).coerceIn(0f, rows - 1f)
            val x0 = gx.toInt()
            val y0 = gy.toInt()
            val x1 = minOf(x0 + 1, cols - 1)
            val y1 = minOf(y0 + 1, rows - 1)
            val a = values[y0 * cols + x0] + (values[y0 * cols + x1] - values[y0 * cols + x0]) * (gx - x0)
            val b = values[y1 * cols + x0] + (values[y1 * cols + x1] - values[y1 * cols + x0]) * (gx - x0)
            return a + (b - a) * (gy - y0)
        }
    }

    private fun median(values: FloatArray, cols: Int, rows: Int) = FloatArray(values.size) { i ->
        val cx = i % cols
        val cy = i / cols
        val near = FloatArray(9) { k ->
            values[(cy + k / 3 - 1).coerceIn(0, rows - 1) * cols + (cx + k % 3 - 1).coerceIn(0, cols - 1)]
        }
        near.sort()
        near[4]
    }

    private fun align(ref: List<Plane>, other: List<Plane>): Shifts {
        val a = ref[0]
        val b = other[0]
        val (gx, gy) = global(ref, other)
        val cols = maxOf(1, a.w / NODE)
        val rows = maxOf(1, a.h / NODE)
        val xs = FloatArray(cols * rows)
        val ys = FloatArray(cols * rows)
        for (j in 0 until rows) for (i in 0 until cols) {
            val (dx, dy) = refine(a, b, i * NODE + NODE / 2, j * NODE + NODE / 2, gx, gy)
            xs[j * cols + i] = dx
            ys[j * cols + i] = dy
        }
        val mx = median(xs, cols, rows)
        val my = median(ys, cols, rows)
        val result = Shifts(cols, rows, mx, my, 0f)
        val errors = ArrayList<Float>()
        for (y in 4 until a.h - 4 step maxOf(1, a.h / 60)) for (x in 4 until a.w - 4 step maxOf(1, a.w / 60)) {
            errors.add(abs(b.sample(x + result.get(mx, x.toFloat(), y.toFloat()), y + result.get(my, x.toFloat(), y.toFloat())) - a.at(x, y)))
        }
        errors.sort()
        return Shifts(cols, rows, mx, my, if (errors.isEmpty()) 2f else errors[errors.size / 2])
    }

    private fun blur(p: Plane, x: Int, y: Int): Int {
        var s = 0
        for (j in -1..1) for (i in -1..1) s += p.at(x + i, y + j)
        return s / 9
    }

    /**
     * margin: поля вокруг нужной области в каждом кадре, scale: 1 или 2.
     * Результат отдаётся полосами через emit.
     */
    fun fuse(frames: List<Frame>, margin: Int, scale: Int, threads: Int,
             emit: (y: Int, rows: Int, pixels: IntArray) -> Unit, progress: (Int) -> Unit,
             reference: Int? = null) {
        val w = frames[0].width
        val h = frames[0].height
        val planes = frames.map { plane(it) }
        val best = reference ?: planes.indices.maxByOrNull { sharpness(planes[it]) }!!
        fun pyramid(p: Plane): List<Plane> {
            val list = mutableListOf(p)
            while (maxOf(list.last().w, list.last().h) > 320 && list.size < 6) list.add(list.last().half())
            return list
        }
        val refPyramid = pyramid(planes[best])
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val shifts = pool.invokeAll(frames.indices.map { k ->
                Callable { if (k == best) null else align(refPyramid, pyramid(planes[k])) }
            }).map { it.get() }
            progress(20)

            // вес отсчёта по квадрату расстояния до узла сетки
            val kernel = FloatArray(257) { exp(-(it / 256f) / (2 * 0.3f * 0.3f)) }
            val outW = (w - 2 * margin) * scale
            val outH = (h - 2 * margin) * scale
            val reach = shifts.filterNotNull().maxOfOrNull { s -> s.y.maxOf { abs(it) } }?.toInt()?.plus(3) ?: 3
            val ref = planes[best]
            for (top in 0 until outH step STRIP) {
                val rows = minOf(STRIP, outH - top)
                val from = maxOf(0, top / scale + margin - reach)
                val to = minOf(h, (top + rows) / scale + margin + reach + 1)
                val pixels = frames.map { f -> IntArray(w * (to - from)).also { f.read(from, to - from, it) } }
                val out = IntArray(outW * rows)
                fun get(k: Int, x: Int, y: Int) =
                    pixels[k][(y.coerceIn(from, to - 1) - from) * w + x.coerceIn(0, w - 1)]

                pool.invokeAll((0 until threads).map { t ->
                    Callable {
                        for (j in t until rows step threads) for (i in 0 until outW) {
                            val rx = (i + 0.5f) / scale - 0.5f + margin
                            val ry = (top + j + 0.5f) / scale - 0.5f + margin
                            val nx = rx.roundToInt()
                            val ny = ry.roundToInt()
                            // запасное значение: обычная интерполяция опорного кадра
                            val x0 = floor(rx).toInt()
                            val y0 = floor(ry).toInt()
                            val fx = rx - x0
                            val fy = ry - y0
                            var r = 0f
                            var g = 0f
                            var b = 0f
                            var sum = 0.03f
                            for (c in 0 until 4) {
                                val p = get(best, x0 + c % 2, y0 + c / 2)
                                val q = sum * (if (c % 2 == 0) 1 - fx else fx) * (if (c / 2 == 0) 1 - fy else fy)
                                r += q * (p shr 16 and 255); g += q * (p shr 8 and 255); b += q * (p and 255)
                            }
                            val base = blur(ref, nx, ny)
                            var low = 255
                            var high = 0
                            for (v in -1..1) for (u in -1..1) {
                                val value = ref.at(nx + u, ny + v)
                                if (value < low) low = value
                                if (value > high) high = value
                            }
                            for (k in frames.indices) {
                                val s = shifts[k]
                                val qx = if (s == null) rx else rx + s.get(s.x, rx, ry)
                                val qy = if (s == null) ry else ry + s.get(s.y, rx, ry)
                                val px = qx.roundToInt()
                                val py = qy.roundToInt()
                                if (px < 0 || py < 0 || px >= w || py >= h) continue
                                val distance = (qx - px) * (qx - px) + (qy - py) * (qy - py)
                                var weight = kernel[(distance * 256).toInt().coerceAtMost(256)]
                                if (s != null) {
                                    // то, что сильно отличается от опорного кадра, двигалось: не берём
                                    val limit = 2.5f * s.noise + 0.25f * (high - low) + 4f
                                    val d = abs(blur(planes[k], px, py) - base) / limit
                                    if (d > 2f) continue
                                    weight *= exp(-d * d * d * d)
                                }
                                val p = get(k, px, py)
                                r += weight * (p shr 16 and 255); g += weight * (p shr 8 and 255); b += weight * (p and 255)
                                sum += weight
                            }
                            out[j * outW + i] = (0xFF shl 24) or ((r / sum + 0.5f).toInt().coerceIn(0, 255) shl 16) or
                                ((g / sum + 0.5f).toInt().coerceIn(0, 255) shl 8) or (b / sum + 0.5f).toInt().coerceIn(0, 255)
                        }
                    }
                }).forEach { it.get() }
                emit(top, rows, out)
                progress(20 + (top + rows) * 80 / outH)
            }
        } finally {
            pool.shutdown()
        }
    }
}
