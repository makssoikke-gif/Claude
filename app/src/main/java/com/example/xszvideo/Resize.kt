package com.example.xszvideo

import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Общий пул потоков для всех построчных проходов по кадру. */
object Par {
    val threads = max(2, min(8, Runtime.getRuntime().availableProcessors()))
    private val pool = Executors.newFixedThreadPool(threads) { r -> Thread(r, "xsz-par").apply { isDaemon = true } }

    /** Делит [0, n) на куски и считает их параллельно. body получает диапазон [from, to). */
    fun rows(n: Int, chunk: Int = 8, body: (from: Int, to: Int) -> Unit) {
        val jobs = ArrayList<Callable<Unit>>()
        var y = 0
        while (y < n) {
            val from = y
            val to = min(n, y + chunk)
            jobs.add(Callable { body(from, to) })
            y = to
        }
        if (jobs.size <= 1) { jobs.forEach { it.call() }; return }
        pool.invokeAll(jobs).forEach { it.get() }
    }
}

/** Ядро Ланцоша-3 по одной оси. При уменьшении окно растягивается, чтобы не было алиасинга. */
class Axis(val src: Int, val dst: Int) {
    val first = IntArray(dst)
    val count = IntArray(dst)
    val taps: Int
    val weights: FloatArray

    init {
        val scale = src.toDouble() / dst
        val stretch = max(1.0, scale)
        val support = 3.0 * stretch
        taps = ceil(2 * support).toInt() + 1
        weights = FloatArray(dst * taps)
        for (d in 0 until dst) {
            val center = (d + 0.5) * scale - 0.5
            val lo = max(0, ceil(center - support).toInt())
            val hi = min(src - 1, floor(center + support).toInt())
            first[d] = lo
            count[d] = hi - lo + 1
            var sum = 0.0
            for (i in lo..hi) {
                val w = lanczos((i - center) / stretch)
                weights[d * taps + i - lo] = w.toFloat()
                sum += w
            }
            if (sum == 0.0) {
                weights[d * taps] = 1f
                count[d] = 1
            } else {
                for (i in 0 until count[d]) weights[d * taps + i] = (weights[d * taps + i] / sum).toFloat()
            }
        }
    }

    private fun lanczos(x: Double): Double {
        val a = abs(x)
        if (a < 1e-9) return 1.0
        if (a >= 3.0) return 0.0
        val p = PI * x
        return 3.0 * sin(p) * sin(p / 3.0) / (p * p)
    }

    val lastSource get() = IntArray(dst) { first[it] + count[it] - 1 }
}

/** Двумерная перевыборка кадров RGB по 3 байта на пиксель. */
class Resizer(val srcW: Int, val srcH: Int, val dstW: Int, val dstH: Int) {
    private val ax = Axis(srcW, dstW)
    private val ay = Axis(srcH, dstH)

    /**
     * readRow(y, out) кладёт в out строку исходника (srcW*3 байт); writeRow(y, data) принимает строку результата.
     * Обе функции вызываются из нескольких потоков, если threaded.
     */
    fun run(threaded: Boolean, readRow: (Int, ByteArray) -> Unit, writeRow: (Int, ByteArray) -> Unit) {
        val chunk = if (threaded) max(4, dstH / (Par.threads * 4)) else dstH
        val body = { from: Int, to: Int -> band(from, to, readRow, writeRow) }
        if (threaded) Par.rows(dstH, chunk, body) else body(0, dstH)
    }

    private fun band(from: Int, to: Int, readRow: (Int, ByteArray) -> Unit, writeRow: (Int, ByteArray) -> Unit) {
        val top = ay.first[from]
        val bottom = ay.first[to - 1] + ay.count[to - 1] - 1
        val rows = bottom - top + 1
        val line = ByteArray(srcW * 3)
        val horizontal = FloatArray(rows * dstW * 3)
        // по горизонтали каждая нужная строка исходника обрабатывается один раз
        for (r in 0 until rows) {
            readRow(top + r, line)
            var at = r * dstW * 3
            for (x in 0 until dstW) {
                val f = ax.first[x]
                val n = ax.count[x]
                val base = x * ax.taps
                var cr = 0f
                var cg = 0f
                var cb = 0f
                var p = f * 3
                for (i in 0 until n) {
                    val w = ax.weights[base + i]
                    cr += w * (line[p].toInt() and 255)
                    cg += w * (line[p + 1].toInt() and 255)
                    cb += w * (line[p + 2].toInt() and 255)
                    p += 3
                }
                horizontal[at++] = cr
                horizontal[at++] = cg
                horizontal[at++] = cb
            }
        }
        val out = ByteArray(dstW * 3)
        for (y in from until to) {
            val f = ay.first[y] - top
            val n = ay.count[y]
            val base = y * ay.taps
            for (x in 0 until dstW * 3) {
                var s = 0f
                var at = f * dstW * 3 + x
                for (i in 0 until n) {
                    s += ay.weights[base + i] * horizontal[at]
                    at += dstW * 3
                }
                val v = (s + 0.5f).toInt()
                out[x] = (if (v < 0) 0 else if (v > 255) 255 else v).toByte()
            }
            writeRow(y, out)
        }
    }

    companion object {
        /** Целый кадр в целый кадр. */
        fun frame(src: RgbImage, dst: RgbImage) {
            val r = Resizer(src.width, src.height, dst.width, dst.height)
            val local = ThreadLocal<Pair<ByteBuffer, ByteBuffer>>()
            fun views() = local.get() ?: (src.mem.view() to dst.mem.view()).also { local.set(it) }
            r.run(true,
                { y, out -> val b = views().first; b.position(y * src.rowBytes); b.get(out, 0, src.rowBytes) },
                { y, data -> val b = views().second; b.position(y * dst.rowBytes); b.put(data, 0, dst.rowBytes) })
        }
    }
}
