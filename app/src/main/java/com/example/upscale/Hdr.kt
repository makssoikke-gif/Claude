package com.example.upscale

import kotlin.math.abs
import kotlin.math.exp

/**
 * Super HDR: слияние кадров с разной экспозицией. Выравнивание по «медианным» картам
 * (не зависят от яркости), веса по удачности экспозиции, защита от «призраков»
 * и сглаживание весов с опорой на края. Без зависимостей от Android.
 */
object Hdr {
    private fun luma(p: Int) = ((p shr 16 and 255) * 3 + (p shr 8 and 255) * 6 + (p and 255)) / 10

    private class Small(val w: Int, val h: Int, val v: IntArray) {
        fun half() = Small(w / 2, h / 2, IntArray(w / 2 * (h / 2)) { i ->
            val x = i % (w / 2) * 2
            val y = i / (w / 2) * 2
            (v[y * w + x] + v[y * w + x + 1] + v[(y + 1) * w + x] + v[(y + 1) * w + x + 1]) / 4
        })
    }

    private fun shrink(f: Frame, k: Int): Small {
        val w = f.width / k
        val h = f.height / k
        val out = IntArray(w * h)
        val rows = IntArray(f.width * k)
        for (y in 0 until h) {
            f.read(y * k, k, rows)
            for (x in 0 until w) {
                var s = 0
                var n = 0
                for (j in 0 until k step 2) for (i in 0 until k step 2) { s += luma(rows[j * f.width + x * k + i]); n++ }
                out[y * w + x] = s / n
            }
        }
        return Small(w, h, out)
    }

    /**
     * Сдвиг кадра b относительно a в пикселях уменьшенной копии. Яркости b сначала приводятся
     * к яркостям a, сравниваются перепады; выбитые и чёрные участки не участвуют.
     */
    private fun align(a: Small, b: Small): Pair<Int, Int> {
        val table = mapping(b.v, a.v)
        val levels = mutableListOf(a to b)
        while (maxOf(levels.last().first.w, levels.last().first.h) > 200) {
            levels.add(levels.last().first.half() to levels.last().second.half())
        }
        var dx = 0
        var dy = 0
        for (level in levels.indices.reversed()) {
            val (p, q) = levels[level]
            if (level != levels.lastIndex) { dx *= 2; dy *= 2 }
            val radius = if (level == levels.lastIndex) 8 else 2
            val mapped = IntArray(q.v.size) { table[q.v[it]] }
            val step = maxOf(1, maxOf(p.w, p.h) / 200)
            var best = Float.MAX_VALUE
            var bx = dx
            var by = dy
            for (sy in dy - radius..dy + radius) for (sx in dx - radius..dx + radius) {
                var cost = 0L
                var n = 0
                for (y in p.h / 10 until p.h * 9 / 10 step step) for (x in p.w / 10 until p.w * 9 / 10 step step) {
                    val u = (x + sx).coerceIn(0, q.w - 2)
                    val v = (y + sy).coerceIn(0, q.h - 2)
                    val at = y * p.w + x
                    val other = v * q.w + u
                    if (p.v[at] !in 6..248 || q.v[other] !in 6..248) continue
                    val ax = p.v[at + 1] - p.v[at]
                    val ay = p.v[at + p.w] - p.v[at]
                    cost += abs(ax - (mapped[other + 1] - mapped[other])) + abs(ay - (mapped[other + q.w] - mapped[other]))
                    n++
                }
                if (n < 50) continue
                // при равенстве выбираем меньший сдвиг
                val total = cost.toFloat() / n * (1f + 0.003f * (abs(sx) + abs(sy)))
                if (total < best) { best = total; bx = sx; by = sy }
            }
            dx = bx
            dy = by
        }
        return dx to dy
    }

    private fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            var s = 0f
            for (x in -r..r) s += src[y * w + x.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[y * w + x] = s / (2 * r + 1)
                s += src[y * w + minOf(x + r + 1, w - 1)] - src[y * w + maxOf(x - r, 0)]
            }
        }
        for (x in 0 until w) {
            var s = 0f
            for (y in -r..r) s += tmp[y.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out[y * w + x] = s / (2 * r + 1)
                s += tmp[minOf(y + r + 1, h - 1) * w + x] - tmp[maxOf(y - r, 0) * w + x]
            }
        }
        return out
    }

    /** Направляемый фильтр: веса гладкие, но перепады повторяют края самой картинки. */
    private fun guided(guide: FloatArray, p: FloatArray, w: Int, h: Int, r: Int, eps: Float): FloatArray {
        val n = w * h
        val mg = boxBlur(guide, w, h, r)
        val mp = boxBlur(p, w, h, r)
        val gg = boxBlur(FloatArray(n) { guide[it] * guide[it] }, w, h, r)
        val gp = boxBlur(FloatArray(n) { guide[it] * p[it] }, w, h, r)
        val a = FloatArray(n) { (gp[it] - mg[it] * mp[it]) / (gg[it] - mg[it] * mg[it] + eps) }
        val b = FloatArray(n) { mp[it] - a[it] * mg[it] }
        val ma = boxBlur(a, w, h, r)
        val mb = boxBlur(b, w, h, r)
        return FloatArray(n) { (ma[it] * guide[it] + mb[it]).coerceIn(0f, 1f) }
    }

    /** Таблица «яркость в опорном кадре → яркость в другом» по совпадению гистограмм. */
    private fun mapping(from: IntArray, to: IntArray): IntArray {
        fun cumulative(v: IntArray) = IntArray(256).also { c ->
            for (x in v) c[x]++
            for (i in 1..255) c[i] += c[i - 1]
        }
        val a = cumulative(from)
        val b = cumulative(to)
        var j = 0
        return IntArray(256) { i ->
            while (j < 255 && b[j] < a[i]) j++
            j
        }
    }

    /** frames одного размера, reference это средняя экспозиция. Результат полосами через emit. */
    fun merge(frames: List<Frame>, reference: Int, emit: (y: Int, rows: Int, pixels: IntArray) -> Unit, progress: (Int) -> Unit) {
        val width = frames[0].width
        val height = frames[0].height
        val k = maxOf(2, maxOf(width, height) / 640)
        val small = frames.map { shrink(it, k) }
        val w = small[0].w
        val h = small[0].h
        val ref = small[reference]
        val shifts = frames.indices.map { if (it == reference) 0 to 0 else align(ref, small[it]) }
        progress(15)

        val weights = frames.indices.map { f ->
            val (dx, dy) = shifts[f]
            val s = small[f]
            val moved = IntArray(w * h) { i ->
                s.v[(i / w + dy).coerceIn(0, h - 1) * w + (i % w + dx).coerceIn(0, w - 1)]
            }
            val expected = if (f == reference) null else mapping(ref.v, s.v)
            FloatArray(w * h) { i ->
                val y = moved[i] / 255f
                var weight = exp(-(y - 0.5f) * (y - 0.5f) / (2 * 0.22f * 0.22f)) + 0.002f
                if (expected != null) {
                    val r = ref.v[i]
                    // где опорный кадр в порядке, а этот на него не похож, там что-то двигалось
                    if (r in 16..239) {
                        val d = (moved[i] - expected[r]) / 40f
                        weight *= exp(-d * d * d * d)
                    }
                }
                weight
            }
        }
        val total = FloatArray(w * h) { i -> weights.sumOf { it[i].toDouble() }.toFloat() + 1e-6f }
        val guide = FloatArray(w * h) { ref.v[it] / 255f }
        val radius = maxOf(2, maxOf(w, h) / 80)
        val soft = weights.map { m -> guided(guide, FloatArray(w * h) { m[it] / total[it] }, w, h, radius, 0.01f) }
        progress(35)

        val out = IntArray(width * STRIP)
        val offsets = shifts.map { (dx, dy) -> dx * k to dy * k }
        val reach = offsets.maxOf { abs(it.second) }
        val wide = frames.map { IntArray(width * (STRIP + 2 * reach)) }
        for (top in 0 until height step STRIP) {
            val rows = minOf(STRIP, height - top)
            val from = maxOf(0, top - reach)
            val to = minOf(height, top + rows + reach)
            frames.forEachIndexed { f, frame -> frame.read(from, to - from, wide[f]) }
            for (j in 0 until rows) {
                val y = top + j
                val gy = ((y + 0.5f) / k - 0.5f).coerceIn(0f, h - 1f)
                val y0 = gy.toInt()
                val y1 = minOf(y0 + 1, h - 1)
                val fy = gy - y0
                for (x in 0 until width) {
                    val gx = ((x + 0.5f) / k - 0.5f).coerceIn(0f, w - 1f)
                    val x0 = gx.toInt()
                    val x1 = minOf(x0 + 1, w - 1)
                    val fx = gx - x0
                    var r = 0f
                    var g = 0f
                    var b = 0f
                    var sum = 0f
                    for (f in frames.indices) {
                        val m = soft[f]
                        val a = m[y0 * w + x0] + (m[y0 * w + x1] - m[y0 * w + x0]) * fx
                        val c = m[y1 * w + x0] + (m[y1 * w + x1] - m[y1 * w + x0]) * fx
                        val weight = a + (c - a) * fy + 1e-5f
                        val sx = (x + offsets[f].first).coerceIn(0, width - 1)
                        val sy = (y + offsets[f].second).coerceIn(from, to - 1)
                        val p = wide[f][(sy - from) * width + sx]
                        r += weight * (p shr 16 and 255)
                        g += weight * (p shr 8 and 255)
                        b += weight * (p and 255)
                        sum += weight
                    }
                    r /= sum
                    g /= sum
                    b /= sum
                    // слияние немного «плоское»: возвращаем контраст и сочность
                    val l = (r * 3 + g * 6 + b) / 10
                    val t = l / 255f
                    val curve = 255f * (t + 0.18f * t * (1 - t) * (2 * t - 1))
                    val add = curve - l
                    out[j * width + x] = (0xFF shl 24) or
                        ((l + (r - l) * 1.14f + add + 0.5f).toInt().coerceIn(0, 255) shl 16) or
                        ((l + (g - l) * 1.14f + add + 0.5f).toInt().coerceIn(0, 255) shl 8) or
                        (l + (b - l) * 1.14f + add + 0.5f).toInt().coerceIn(0, 255)
                }
            }
            emit(top, rows, out)
            progress(35 + (top + rows) * 65 / height)
        }
    }

    private const val STRIP = 128
}
